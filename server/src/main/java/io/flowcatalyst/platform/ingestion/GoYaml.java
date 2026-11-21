package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.events.AliasEvent;
import org.snakeyaml.engine.v2.events.CollectionStartEvent;
import org.snakeyaml.engine.v2.events.DocumentStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.MappingStartEvent;
import org.snakeyaml.engine.v2.events.NodeEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.exceptions.Mark;
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.parser.ParserImpl;
import org.snakeyaml.engine.v2.scanner.StreamReader;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/// A definition file's YAML read as the Go platform reads it
/// (`docs/spec/ingestion.md` §9.2): go-yaml v3 (`go.yaml.in/yaml/v3`)
/// decoding each document into Go's `any`, then `encoding/json` writing that
/// value, which is what `ParseFiles` hands the definition's own reader.
///
/// The syntax is read by snakeyaml-engine (YAML 1.2), whose events are composed
/// and decoded here with go-yaml's rules rather than the library's own, because
/// that is where the two disagree on which file means what:
///
/// - a plain scalar is resolved as go-yaml resolves it ([#resolve]): `true` and
///   `false` in three spellings are flags and `yes`/`no`/`on`/`off` are text;
///   `0777` is octal, `0o17`, `0x1F`, `0b101` and `1_000` are whole numbers,
///   `1e400` (out of range) is text, `.inf` and `.nan` are floats that
///   `encoding/json` then refuses; a timestamp (`2001-12-14`) becomes a time,
///   written as RFC 3339 text;
/// - a key given twice in one mapping is an error (by its text, so `"1"` and
///   `1` clash); `<<` merges as go-yaml merges; an alias may name an anchor of
///   an earlier document; aliasing is bounded as go-yaml bounds it;
/// - a mapping whose keys are not all text decodes to a map `encoding/json`
///   writes only when every key is a whole number, a time or text;
/// - `%YAML` other than 1.1 is refused; nesting deeper than 10,000 is refused
///   by the reader and by the JSON writer, as in Go.
///
/// What differs is recorded in `docs/go-mirror/2026-11-21-ingestion.md`
/// ("Slice 3"): the words of a syntax error are snakeyaml-engine's, and the
/// two parsers' syntax may differ on inputs the vectors do not hold.
final class GoYaml {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /// go-yaml's limits: flow nesting and block indentation levels.
    private static final int MAX_DEPTH = 10_000;
    /// `encoding/json`'s nesting limit when it writes a value.
    private static final int MAX_JSON_DEPTH = 10_000;

    private GoYaml() {
    }

    /// The reading or the writing of a document failed: `message` is Go's
    /// words where they are go-yaml's or `encoding/json`'s own and simple, a
    /// description of the same refusal where they are a parser's.
    static final class Failure extends RuntimeException {
        Failure(String message) {
            super(message, null, false, false);
        }
    }

    // ── what a document decodes to (Go's `any`) ────────────────────────────

    /// A `time.Time` from a timestamp; `encoding/json` writes it as `text`.
    record GoTime(String text) {
    }

    /// A `map[interface{}]interface{}`: a mapping whose keys are not all text.
    record AnyMap(LinkedHashMap<Object, Object> entries) {
    }

    // Text-keyed mappings are LinkedHashMap<String, Object>; sequences
    // List<Object>; whole numbers Long (Go int) or BigInteger (Go uint64 above
    // int64); floats Double; flags Boolean; null is nil.

    // ── nodes (go-yaml's Node, as its parser builds them) ──────────────────

    enum Kind { DOCUMENT, SCALAR, MAPPING, SEQUENCE, ALIAS }

    static final int TAGGED = 1;
    static final int DOUBLE_QUOTED = 2;
    static final int SINGLE_QUOTED = 4;
    static final int LITERAL = 8;
    static final int FOLDED = 16;
    static final int FLOW = 32;

    static final class Node {
        final Kind kind;
        final String tag;
        final String value;
        int style;
        final int line;
        final List<Node> content = new ArrayList<>();
        Node alias;

        Node(Kind kind, String tag, String value, int style, int line) {
            this.kind = kind;
            this.tag = tag;
            this.value = value;
            this.style = style;
            this.line = line;
        }

        boolean indicatedString() {
            return kind == Kind.SCALAR && (shortTag(tag).equals(STR)
                    || (tag.isEmpty() || tag.equals("!")) && (style & (SINGLE_QUOTED | DOUBLE_QUOTED | LITERAL | FOLDED)) != 0);
        }

        String shortTagOf() {
            if (indicatedString()) return STR;
            if (tag.isEmpty() || tag.equals("!")) {
                return switch (kind) {
                    case MAPPING -> MAP;
                    case SEQUENCE -> SEQ;
                    case ALIAS -> alias != null ? alias.shortTagOf() : "";
                    case SCALAR -> resolve("", value).tag();
                    case DOCUMENT -> "";
                };
            }
            return shortTag(tag);
        }
    }

    // ── tags and resolution (go-yaml resolve.go) ───────────────────────────

    static final String NULL = "!!null";
    static final String BOOL = "!!bool";
    static final String STR = "!!str";
    static final String INT = "!!int";
    static final String FLOAT = "!!float";
    static final String TIMESTAMP = "!!timestamp";
    static final String SEQ = "!!seq";
    static final String MAP = "!!map";
    static final String BINARY = "!!binary";
    static final String MERGE = "!!merge";
    private static final String LONG_PREFIX = "tag:yaml.org,2002:";

    static String shortTag(String tag) {
        if (tag.startsWith(LONG_PREFIX)) return "!!" + tag.substring(LONG_PREFIX.length());
        return tag;
    }

    static String longTag(String tag) {
        if (tag.startsWith("!!")) return LONG_PREFIX + tag.substring(2);
        return tag;
    }

    private static boolean resolvableTag(String tag) {
        return switch (tag) {
            case "", STR, BOOL, INT, FLOAT, NULL, TIMESTAMP -> true;
            default -> false;
        };
    }

    /// A scalar resolved: its tag and Go value.
    record Resolved(String tag, Object value) {
    }

    private static final Pattern YAML_STYLE_FLOAT = Pattern.compile("^[-+]?(\\.[0-9]+|[0-9]+(\\.[0-9]*)?)([eE][-+]?[0-9]+)?$");

    private static final Map<String, Resolved> RESOLVE_MAP = new HashMap<>();

    static {
        for (String s : List.of("true", "True", "TRUE")) RESOLVE_MAP.put(s, new Resolved(BOOL, Boolean.TRUE));
        for (String s : List.of("false", "False", "FALSE")) RESOLVE_MAP.put(s, new Resolved(BOOL, Boolean.FALSE));
        for (String s : List.of("", "~", "null", "Null", "NULL")) RESOLVE_MAP.put(s, new Resolved(NULL, null));
        for (String s : List.of(".nan", ".NaN", ".NAN")) RESOLVE_MAP.put(s, new Resolved(FLOAT, Double.NaN));
        for (String s : List.of(".inf", ".Inf", ".INF", "+.inf", "+.Inf", "+.INF")) {
            RESOLVE_MAP.put(s, new Resolved(FLOAT, Double.POSITIVE_INFINITY));
        }
        for (String s : List.of("-.inf", "-.Inf", "-.INF")) RESOLVE_MAP.put(s, new Resolved(FLOAT, Double.NEGATIVE_INFINITY));
        RESOLVE_MAP.put("<<", new Resolved(MERGE, "<<"));
    }

    /// go-yaml's `resolveTable`: what the first byte says the scalar may be.
    private static char hint(String in) {
        if (in.isEmpty()) return 'N';
        char c = in.charAt(0);
        if (c == '+' || c == '-') return 'S';
        if (c >= '0' && c <= '9') return 'D';
        if ("yYnNtTfFoO~<".indexOf(c) >= 0) return 'M';
        if (c == '.') return '.';
        return 0;
    }

    /// go-yaml's `resolve(tag, in)`: what a plain scalar (or one with an
    /// explicit tag) is, refusing a value its explicit tag cannot hold.
    static Resolved resolve(String tag, String in) {
        tag = shortTag(tag);
        if (!resolvableTag(tag)) return new Resolved(tag, in);
        Resolved r = resolvePlain(tag, in);
        switch (tag) {
            case "", STR, BINARY -> {
                return r;
            }
            default -> {
                if (tag.equals(r.tag())) return r;
                if (tag.equals(FLOAT) && r.tag().equals(INT) && r.value() instanceof Long l) {
                    return new Resolved(FLOAT, (double) l);
                }
                throw new Failure("yaml: cannot decode " + shortTag(r.tag()) + " `" + in + "` as a " + shortTag(tag));
            }
        }
    }

    private static Resolved resolvePlain(String tag, String in) {
        char hint = hint(in);
        if (hint != 0 && !tag.equals(STR) && !tag.equals(BINARY)) {
            Resolved item = RESOLVE_MAP.get(in);
            if (item != null) return item;
            switch (hint) {
                case 'M' -> {
                    // Neither true, false, null nor a merge: text.
                }
                case '.' -> {
                    Double f = GoNumbers.parseFloat(in);
                    if (f != null) return new Resolved(FLOAT, f);
                }
                case 'D', 'S' -> {
                    if (tag.isEmpty() || tag.equals(TIMESTAMP)) {
                        Optional<String> t = GoTimes.parseTimestamp(in);
                        if (t.isPresent()) return new Resolved(TIMESTAMP, new GoTime(t.get()));
                    }
                    String plain = in.replace("_", "");
                    Long i = GoNumbers.parseInt(plain, 0);
                    if (i != null) return new Resolved(INT, i);
                    BigInteger u = GoNumbers.parseUint(plain, 0);
                    if (u != null) return new Resolved(INT, uintValue(u));
                    if (YAML_STYLE_FLOAT.matcher(plain).matches()) {
                        Double f = GoNumbers.parseFloat(plain);
                        if (f != null) return new Resolved(FLOAT, f);
                    }
                    if (plain.startsWith("0b")) {
                        Long b = GoNumbers.parseInt(plain.substring(2), 2);
                        if (b != null) return new Resolved(INT, b);
                        BigInteger ub = GoNumbers.parseUint(plain.substring(2), 2);
                        if (ub != null) return new Resolved(INT, uintValue(ub));
                    } else if (plain.startsWith("-0b")) {
                        Long b = GoNumbers.parseInt("-" + plain.substring(3), 2);
                        if (b != null) return new Resolved(INT, b);
                    }
                    if (plain.startsWith("0o")) {
                        Long o = GoNumbers.parseInt(plain.substring(2), 8);
                        if (o != null) return new Resolved(INT, o);
                        BigInteger uo = GoNumbers.parseUint(plain.substring(2), 8);
                        if (uo != null) return new Resolved(INT, uintValue(uo));
                    } else if (plain.startsWith("-0o")) {
                        Long o = GoNumbers.parseInt("-" + plain.substring(3), 8);
                        if (o != null) return new Resolved(INT, o);
                    }
                }
                default -> throw new IllegalStateException("resolver table: " + hint);
            }
        }
        return new Resolved(STR, in);
    }

    /// A uint64 that ParseInt refused: above int64, so a BigInteger.
    private static Object uintValue(BigInteger u) {
        return u.bitLength() < 64 ? (Object) u.longValueExact() : u;
    }

    // ── the stream: one document at a time ─────────────────────────────────

    /// The documents of a stream, read and decoded one at a time as Go's
    /// `yaml.Decoder` reads them, so that an error in a later document is
    /// found only after an earlier one has been taken.
    static final class Documents {
        private final ParserImpl parser;
        private final Map<String, Node> anchors = new HashMap<>();
        private boolean started;
        private boolean ended;
        /// Whether the last document read is nested deeper than an ordinary
        /// thread's stack can decode and write (see [#onDeepStack]).
        private boolean deep;

        boolean lastWasDeep() {
            return deep;
        }

        Documents(String text) {
            LoadSettings settings = LoadSettings.builder()
                    .setCodePointLimit(Integer.MAX_VALUE)
                    .setParseComments(false)
                    .setUseMarks(true)
                    // libyaml reads only %YAML 1.1 (snakeyaml-engine would take any 1.x).
                    .setVersionFunction(v -> {
                        if (v.getMajor() != 1 || v.getMinor() != 1) throw new Failure("yaml: found incompatible YAML document");
                        return v;
                    })
                    .build();
            this.parser = new ParserImpl(settings, new StreamReader(settings, text));
        }

        /// The next document decoded, or empty at the end of the stream; a
        /// document that holds nothing (or `null`) is `Optional.of(NOTHING)`.
        Optional<Object> next() {
            if (ended) return Optional.empty();
            try {
                if (!started) {
                    expect(Event.ID.StreamStart);
                    started = true;
                }
                Event e = parser.peekEvent();
                if (e.getEventId() == Event.ID.StreamEnd) {
                    ended = true;
                    return Optional.empty();
                }
                Node doc = document();
                Object value = deep ? onDeepStack(() -> new Decoder().document(doc)) : new Decoder().document(doc);
                return Optional.of(value == null ? NOTHING : value);
            } catch (MarkedYamlEngineException e) {
                ended = true;
                throw new Failure(syntaxMessage(e));
            } catch (YamlEngineException e) {
                ended = true;
                throw new Failure("yaml: " + e.getMessage());
            } catch (Failure e) {
                ended = true;
                throw e;
            }
        }

        private Event expect(Event.ID id) {
            Event e = parser.next();
            if (e.getEventId() != id) throw new Failure("yaml: expected " + id + ", found " + e.getEventId());
            return e;
        }

        private Node document() {
            // A %YAML directive other than 1.1 was refused by the parser (the settings' version function).
            DocumentStartEvent start = (DocumentStartEvent) expect(Event.ID.DocumentStart);
            Node doc = new Node(Kind.DOCUMENT, "", "", 0, line(start));
            doc.content.add(compose());
            expect(Event.ID.DocumentEnd);
            return doc;
        }

        /// go-yaml's parser building nodes: an explicit tag is kept short and
        /// marked tagged, a quoted or block scalar is text, a plain one is
        /// resolved, an anchor names the node from where it starts (so a
        /// collection can contain an alias of itself, which decoding refuses).
        private Node compose() {
            record Open(Node node, boolean flow) {
            }
            List<Open> stack = new ArrayList<>();
            int flowLevel = 0;
            int blockLevel = 0;
            deep = false;
            while (true) {
                Event e = parser.next();
                Node done;
                switch (e.getEventId()) {
                    case Scalar -> {
                        ScalarEvent s = (ScalarEvent) e;
                        int style = switch (s.getScalarStyle()) {
                            case DOUBLE_QUOTED -> DOUBLE_QUOTED;
                            case SINGLE_QUOTED -> SINGLE_QUOTED;
                            case LITERAL -> LITERAL;
                            case FOLDED -> FOLDED;
                            case PLAIN, JSON_SCALAR_STYLE -> 0;
                        };
                        String defaultTag = style == 0 ? (s.getValue().equals("<<") ? MERGE : "") : STR;
                        done = node(Kind.SCALAR, defaultTag, s.getTag().orElse(""), s.getValue(), line(e));
                        done.style |= style;
                        anchor(s, done);
                    }
                    case Alias -> {
                        String name = anchorName(((AliasEvent) e).getAlias().getValue(), e);
                        done = new Node(Kind.ALIAS, "", name, 0, line(e));
                        done.alias = anchors.get(name);
                        if (done.alias == null) throw new Failure("yaml: unknown anchor '" + name + "' referenced");
                    }
                    case MappingStart, SequenceStart -> {
                        CollectionStartEvent c = (CollectionStartEvent) e;
                        boolean mapping = e instanceof MappingStartEvent;
                        Node n = node(mapping ? Kind.MAPPING : Kind.SEQUENCE, mapping ? MAP : SEQ, c.getTag().orElse(""), "", line(e));
                        if (c.isFlow()) n.style |= FLOW;
                        anchor(c, n);
                        if (c.isFlow() || flowLevel > 0) {
                            if (++flowLevel > MAX_DEPTH) {
                                throw new Failure("yaml: line " + line(e) + ": exceeded max depth of " + MAX_DEPTH);
                            }
                        } else if (++blockLevel > MAX_DEPTH) {
                            throw new Failure("yaml: line " + line(e) + ": exceeded max depth of " + MAX_DEPTH);
                        }
                        stack.add(new Open(n, c.isFlow() || flowLevel > 0));
                        if (stack.size() > DEEP_NESTING) deep = true;
                        continue;
                    }
                    case MappingEnd, SequenceEnd -> {
                        Open open = stack.removeLast();
                        if (open.flow()) flowLevel--;
                        else blockLevel--;
                        done = open.node();
                    }
                    default -> throw new Failure("yaml: unexpected " + e.getEventId());
                }
                if (stack.isEmpty()) return done;
                stack.getLast().node().content.add(done);
            }
        }

        private void anchor(NodeEvent e, Node n) {
            e.getAnchor().ifPresent(a -> anchors.put(anchorName(a.getValue(), e), n));
        }

        /// libyaml's anchor and alias names: ASCII letters, digits, `_` and
        /// `-` only (YAML 1.2, and so snakeyaml-engine, takes more).
        private static String anchorName(String name, Event e) {
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (!(c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c == '_' || c == '-')) {
                    throw new Failure("yaml: line " + line(e) + ": did not find expected alphabetic or numeric character");
                }
            }
            return name;
        }

        private static Node node(Kind kind, String defaultTag, String tag, String value, int line) {
            int style = 0;
            if (!tag.isEmpty() && !tag.equals("!")) {
                tag = shortTag(tag);
                style = TAGGED;
            } else if (!defaultTag.isEmpty()) {
                tag = defaultTag;
            } else if (kind == Kind.SCALAR) {
                tag = resolve("", value).tag();
            }
            return new Node(kind, tag, value, style, line);
        }

        private static int line(Event e) {
            return e.getStartMark().map(m -> m.getLine() + 1).orElse(0);
        }
    }

    /// A document that holds nothing (Go's nil `doc`, which `ParseFiles` skips).
    static final Object NOTHING = new Object() {
        @Override
        public String toString() {
            return "nothing";
        }
    };

    private static String syntaxMessage(MarkedYamlEngineException e) {
        Optional<Mark> mark = e.getProblemMark();
        String problem = e.getProblem() == null ? "invalid YAML" : e.getProblem();
        return mark.map(m -> "yaml: line " + (m.getLine() + 1) + ": " + problem).orElse("yaml: " + problem);
    }

    /// Nesting beyond which a document is decoded, and written as JSON, on a
    /// thread of its own with a large stack: go-yaml and `encoding/json` take
    /// nesting to 10,000, which an ordinary thread's stack cannot recurse.
    static final int DEEP_NESTING = 1_000;

    private static final long DEEP_STACK_BYTES = 512L * 1024 * 1024;

    /// Runs `work` on a thread with a stack for nesting to 10,000 and answers
    /// what it answers, or throws what it throws: an `Error` too (a stack that
    /// still overflowed, no memory), which would otherwise end the thread
    /// unseen and read as an empty document.
    static <T> T onDeepStack(java.util.function.Supplier<T> work) {
        Object[] result = new Object[1];
        Throwable[] failure = new Throwable[1];
        Thread t = new Thread(null, () -> {
            try {
                result[0] = work.get();
            } catch (RuntimeException | Error e) {
                failure[0] = e;
            }
        }, "ingestion-yaml-deep", DEEP_STACK_BYTES);
        t.start();
        try {
            t.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure("yaml: interrupted");
        }
        if (failure[0] instanceof RuntimeException e) throw e;
        if (failure[0] instanceof Error e) throw e;
        @SuppressWarnings("unchecked")
        T out = (T) result[0];
        return out;
    }

    // ── decoding into `any` (go-yaml decode.go) ────────────────────────────

    /// One decode of one document: go-yaml's `decoder` with `uniqueKeys` on,
    /// its alias accounting, merges and type errors.
    private static final class Decoder {
        private static final Object BAD = new Object();
        private final IdentityHashMap<Node, Boolean> aliases = new IdentityHashMap<>();
        private final List<String> typeErrors = new ArrayList<>();
        private int decodeCount;
        private int aliasCount;
        private int aliasDepth;
        private Map<Object, Boolean> mergedFields;

        Object document(Node doc) {
            decodeCount++;
            Object out = null;
            if (doc.content.size() == 1) {
                Object v = unmarshal(doc.content.getFirst());
                if (v != BAD) out = v;
            }
            if (!typeErrors.isEmpty()) {
                throw new Failure("yaml: unmarshal errors:\n  " + String.join("\n  ", typeErrors));
            }
            return out;
        }

        private static double allowedAliasRatio(int decodeCount) {
            if (decodeCount <= 400_000) return 0.99;
            if (decodeCount >= 4_000_000) return 0.10;
            return 0.99 - 0.89 * ((double) (decodeCount - 400_000) / 3_600_000);
        }

        private void count() {
            decodeCount++;
            if (aliasDepth > 0) aliasCount++;
            if (aliasCount > 100 && decodeCount > 1000 && (double) aliasCount / decodeCount > allowedAliasRatio(decodeCount)) {
                throw new Failure("yaml: document contains excessive aliasing");
            }
        }

        /// `d.unmarshal(n, out)` with `out` an `interface{}`: the value, or BAD.
        private Object unmarshal(Node n) {
            count();
            return switch (n.kind) {
                case ALIAS -> alias(n, this::unmarshalTarget);
                case SCALAR -> scalar(n);
                case MAPPING -> mapping(n, null);
                case SEQUENCE -> sequence(n);
                case DOCUMENT -> throw new Failure("yaml: cannot decode node with unknown kind 1");
            };
        }

        /// The alias's target, decoded with the same kind of `out` (the
        /// alias already counted once).
        private Object unmarshalTarget(Node target) {
            return unmarshal(target);
        }

        private Object alias(Node n, java.util.function.Function<Node, Object> into) {
            if (aliases.containsKey(n)) throw new Failure("yaml: anchor '" + n.value + "' value contains itself");
            aliases.put(n, Boolean.TRUE);
            aliasDepth++;
            try {
                return into.apply(n.alias);
            } finally {
                aliasDepth--;
                aliases.remove(n);
            }
        }

        private Object scalar(Node n) {
            Object resolved;
            if (n.indicatedString()) {
                resolved = n.value;
            } else {
                Resolved r = resolve(n.tag, n.value);
                resolved = r.value();
                if (r.tag().equals(BINARY)) resolved = binary((String) resolved);
            }
            return resolved;
        }

        private static String binary(String b64) {
            try {
                byte[] data = Base64.getMimeDecoder().decode(stripBreaks(b64));
                if (!strictBase64(stripBreaks(b64))) throw new IllegalArgumentException();
                return new String(data, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new Failure("yaml: !!binary value contains invalid base64 data");
            }
        }

        private static String stripBreaks(String s) {
            return s.replace("\r", "").replace("\n", "");
        }

        /// Go's `base64.StdEncoding`: padded, the standard alphabet only.
        private static boolean strictBase64(String s) {
            if (s.length() % 4 != 0) return false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                boolean ok = c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '+' || c == '/'
                        || c == '=' && i >= s.length() - 2 && (i == s.length() - 1 || s.charAt(s.length() - 1) == '=');
                if (!ok) return false;
            }
            return true;
        }

        /// A key of a text-keyed map: `d.unmarshal(n, out)` with `out` a
        /// `string` (go-yaml takes the scalar's own text), or BAD.
        private Object keyString(Node n) {
            count();
            return switch (n.kind) {
                case ALIAS -> alias(n, this::keyString);
                case SCALAR -> {
                    if (n.indicatedString()) yield n.value;
                    Resolved r = resolve(n.tag, n.value);
                    if (r.value() == null) yield BAD;
                    if (r.tag().equals(BINARY)) yield binary((String) r.value());
                    yield r.value() instanceof String s ? s : n.value;
                }
                case MAPPING, SEQUENCE -> {
                    typeErrors.add("line " + n.line + ": cannot unmarshal " + (n.kind == Kind.MAPPING ? MAP : SEQ) + " into string");
                    yield BAD;
                }
                case DOCUMENT -> throw new Failure("yaml: cannot decode node with unknown kind 1");
            };
        }

        private Object sequence(Node n) {
            List<Object> out = new ArrayList<>(n.content.size());
            for (Node item : n.content) {
                Object v = unmarshal(item);
                if (v != BAD) out.add(v);
            }
            return out;
        }

        /// `d.mapping(n, out)`: `into` is the map a merge decodes into, or
        /// `null` for a new value.
        private Object mapping(Node n, Map<Object, Object> into) {
            int l = n.content.size();
            int before = typeErrors.size();
            for (int i = 0; i < l; i += 2) {
                Node ni = n.content.get(i);
                for (int j = i + 2; j < l; j += 2) {
                    Node nj = n.content.get(j);
                    if (ni.kind == nj.kind && ni.value.equals(nj.value)) {
                        typeErrors.add("line " + nj.line + ": mapping key " + GoText.quote(nj.value) + " already defined at line " + ni.line);
                    }
                }
            }
            if (typeErrors.size() > before) return BAD;

            Map<Object, Object> out;
            boolean textKeys;
            Object result;
            if (into != null) {
                out = into;
                textKeys = !(into instanceof AnyMapEntries);
                result = into;
            } else if (isStringMap(n)) {
                LinkedHashMap<String, Object> m = new LinkedHashMap<>();
                @SuppressWarnings("unchecked")
                Map<Object, Object> raw = (Map<Object, Object>) (Map<?, ?>) m;
                out = raw;
                textKeys = true;
                result = m;
            } else {
                AnyMapEntries m = new AnyMapEntries();
                out = m;
                textKeys = false;
                result = new AnyMap(m);
            }
            boolean mapIsNew = into == null;

            Map<Object, Boolean> merged = mergedFields;
            mergedFields = null;
            Node mergeNode = null;
            for (int i = 0; i < l; i += 2) {
                Node keyNode = n.content.get(i);
                if (isMerge(keyNode)) {
                    mergeNode = n.content.get(i + 1);
                    continue;
                }
                Object k = textKeys ? keyString(keyNode) : unmarshal(keyNode);
                if (k == BAD) continue;
                if (merged != null) {
                    if (merged.containsKey(hashable(k))) continue;
                    merged.put(hashable(k), Boolean.TRUE);
                }
                if (k instanceof List<?> || k instanceof Map<?, ?> || k instanceof AnyMap) {
                    throw new Failure("yaml: invalid map key: " + goSyntax(k));
                }
                Node valueNode = n.content.get(i + 1);
                Object v = unmarshal(valueNode);
                if (v != BAD || valueNode.shortTagOf().equals(NULL) && (mapIsNew || !out.containsKey(k))) {
                    out.put(k, v == BAD ? null : v);
                }
            }
            mergedFields = merged;
            if (mergeNode != null) merge(n, mergeNode, out);
            return result;
        }

        private static Object hashable(Object k) {
            if (k instanceof List<?> || k instanceof Map<?, ?> || k instanceof AnyMap) {
                throw new Failure("yaml: runtime error: hash of unhashable type " + goType(k));
            }
            return k == null ? NIL_KEY : k;
        }

        private static final Object NIL_KEY = new Object();

        private void merge(Node parent, Node merge, Map<Object, Object> out) {
            Map<Object, Boolean> saved = mergedFields;
            if (saved == null) {
                mergedFields = new HashMap<>();
                for (int i = 0; i < parent.content.size(); i += 2) {
                    Object k = unmarshal(parent.content.get(i));
                    if (k != BAD) mergedFields.put(hashable(k), Boolean.TRUE);
                }
            }
            switch (merge.kind) {
                case MAPPING -> into(merge, out);
                case ALIAS -> {
                    if (merge.alias != null && merge.alias.kind != Kind.MAPPING) throw wantMap();
                    into(merge, out);
                }
                case SEQUENCE -> {
                    for (Node ni : merge.content) {
                        if (ni.kind == Kind.ALIAS) {
                            if (ni.alias != null && ni.alias.kind != Kind.MAPPING) throw wantMap();
                        } else if (ni.kind != Kind.MAPPING) {
                            throw wantMap();
                        }
                        into(ni, out);
                    }
                }
                default -> throw wantMap();
            }
            mergedFields = saved;
        }

        /// `d.unmarshal(n, out)` with `out` the map being merged into.
        private void into(Node n, Map<Object, Object> out) {
            count();
            if (n.kind == Kind.ALIAS) {
                alias(n, target -> {
                    into(target, out);
                    return null;
                });
                return;
            }
            mapping(n, out);
        }

        private static Failure wantMap() {
            return new Failure("yaml: map merge requires map or sequence of maps as the value");
        }

        private static boolean isStringMap(Node n) {
            for (int i = 0; i < n.content.size(); i += 2) {
                String t = n.content.get(i).shortTagOf();
                if (!t.equals(STR) && !t.equals(MERGE)) return false;
            }
            return true;
        }

        private static boolean isMerge(Node n) {
            return n.kind == Kind.SCALAR && n.value.equals("<<") && (n.tag.isEmpty() || n.tag.equals("!") || shortTag(n.tag).equals(MERGE));
        }
    }

    /// The entries of an [AnyMap] while it is decoded (a marker type, so a
    /// merge knows its keys are values, not text).
    private static final class AnyMapEntries extends LinkedHashMap<Object, Object> {
    }

    /// Go's `%#v` of a key that cannot be one, for the error's words.
    private static String goSyntax(Object v) {
        if (v == null) return "interface {}(nil)";
        if (v instanceof String s) return GoText.quote(s);
        if (v instanceof List<?> l) {
            List<String> parts = new ArrayList<>();
            for (Object o : l) parts.add(goSyntax(o));
            return "[]interface {}{" + String.join(", ", parts) + "}";
        }
        if (v instanceof Map<?, ?> m) {
            List<String> parts = new ArrayList<>();
            m.forEach((k, x) -> parts.add(goSyntax(k) + ":" + goSyntax(x)));
            return "map[string]interface {}{" + String.join(", ", parts) + "}";
        }
        if (v instanceof AnyMap a) {
            List<String> parts = new ArrayList<>();
            a.entries().forEach((k, x) -> parts.add(goSyntax(k) + ":" + goSyntax(x)));
            return "map[interface {}]interface {}{" + String.join(", ", parts) + "}";
        }
        return String.valueOf(v);
    }

    private static String goType(Object v) {
        if (v instanceof List<?>) return "[]interface {}";
        if (v instanceof AnyMap) return "map[interface {}]interface {}";
        return "map[string]interface {}";
    }

    // ── `encoding/json` writing the decoded value ──────────────────────────

    /// `json.Marshal(v)` read back as a JSON value: text-keyed maps in Go's
    /// key order, numbers as Go writes them (a float with no fraction is a
    /// whole number to the reader, as in Go), times as RFC 3339 text.
    ///
    /// @throws Failure Go's words: `json: unsupported value: NaN` (`+Inf`,
    ///                 `-Inf`), a map key that is not text, a whole number or a
    ///                 time, nesting deeper than 10,000
    static JsonNode toJson(Object v) {
        return new JsonWriter().write(v, 1, "");
    }

    private static final class JsonWriter {
        /// How long Go's output is so far: the offset Go's error names.
        private long written;

        JsonNode write(Object v, int depth, String pointer) {
            if (depth > MAX_JSON_DEPTH) throw new Failure("exceeded max depth");
            return switch (v) {
                case null -> {
                    written += 4;
                    yield NODES.nullNode();
                }
                case Boolean b -> {
                    written += b ? 4 : 5;
                    yield NODES.booleanNode(b);
                }
                case Long l -> number(Long.toString(l));
                case BigInteger u -> number(u.toString());
                case Double d -> {
                    if (d.isNaN()) throw new Failure("json: unsupported value: NaN");
                    if (d.isInfinite()) throw new Failure("json: unsupported value: " + (d > 0 ? "+Inf" : "-Inf"));
                    yield number(GoJson.formatFloat(d));
                }
                case String s -> text(s);
                case GoTime t -> text(t.text());
                case List<?> list -> {
                    ArrayNode a = NODES.arrayNode();
                    written++;
                    int n = 0;
                    for (Object item : list) {
                        if (n > 0) written++;
                        a.add(write(item, depth + 1, pointer + "/" + n));
                        n++;
                    }
                    written++;
                    yield a;
                }
                case AnyMap m -> object(textKeys(m, pointer), depth, pointer);
                case Map<?, ?> m -> {
                    TreeMap<String, Object> sorted = new TreeMap<>(SettingValue.GO_KEY_ORDER);
                    m.forEach((k, x) -> sorted.put((String) k, x));
                    yield object(sorted, depth, pointer);
                }
                default -> throw new IllegalStateException("not a decoded YAML value: " + v.getClass());
            };
        }

        /// A `map[interface{}]interface{}`'s keys as `encoding/json` names
        /// them: text as it is, a whole number in decimal, a time as its text.
        private TreeMap<String, Object> textKeys(AnyMap m, String pointer) {
            TreeMap<String, Object> sorted = new TreeMap<>(SettingValue.GO_KEY_ORDER);
            for (Map.Entry<Object, Object> e : m.entries().entrySet()) {
                String key = switch (e.getKey()) {
                    case String s -> s;
                    case Long l -> Long.toString(l);
                    case BigInteger u -> u.toString();
                    case GoTime t -> t.text();
                    case null, default -> throw new Failure("json: unsupported value: jsontext: object member name must be a string within "
                            + GoText.quote(pointer) + " after offset " + (written + 2));
                };
                sorted.put(key, e.getValue());
            }
            return sorted;
        }

        private ObjectNode object(TreeMap<String, Object> sorted, int depth, String pointer) {
            ObjectNode o = NODES.objectNode();
            written++;
            int n = 0;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (n++ > 0) written++;
                text(e.getKey());
                written++;
                o.set(e.getKey(), write(e.getValue(), depth + 1, pointer + "/" + e.getKey().replace("~", "~0").replace("/", "~1")));
            }
            written++;
            return o;
        }

        private JsonNode number(String text) {
            written += text.length();
            return Json.MAPPER.readTree(text);
        }

        private JsonNode text(String s) {
            StringBuilder b = new StringBuilder();
            GoJson.string(s, b);
            written += b.toString().getBytes(StandardCharsets.UTF_8).length;
            return NODES.stringNode(s);
        }
    }

    // ── Go's number parsing (strconv) ──────────────────────────────────────

    /// `strconv.ParseInt`, `ParseUint` and `ParseFloat` as go-yaml calls them:
    /// `null` where Go answers an error.
    static final class GoNumbers {

        private GoNumbers() {
        }

        static Long parseInt(String s, int base) {
            if (s.isEmpty()) return null;
            boolean neg = false;
            String digits = s;
            if (s.charAt(0) == '+') {
                digits = s.substring(1);
            } else if (s.charAt(0) == '-') {
                neg = true;
                digits = s.substring(1);
            }
            BigInteger un = parseUint(digits, base);
            if (un == null) return null;
            BigInteger cutoff = BigInteger.ONE.shiftLeft(63);
            if (!neg && un.compareTo(cutoff) >= 0) return null;
            if (neg && un.compareTo(cutoff) > 0) return null;
            return neg ? un.negate().longValue() : un.longValue();
        }

        static BigInteger parseUint(String s, int base) {
            if (s.isEmpty()) return null;
            boolean base0 = base == 0;
            String s0 = s;
            if (base0) {
                base = 10;
                if (s.charAt(0) == '0') {
                    if (s.length() >= 3 && Character.toLowerCase(s.charAt(1)) == 'b') {
                        base = 2;
                        s = s.substring(2);
                    } else if (s.length() >= 3 && Character.toLowerCase(s.charAt(1)) == 'o') {
                        base = 8;
                        s = s.substring(2);
                    } else if (s.length() >= 3 && Character.toLowerCase(s.charAt(1)) == 'x') {
                        base = 16;
                        s = s.substring(2);
                    } else {
                        base = 8;
                        s = s.substring(1);
                    }
                }
            }
            BigInteger max = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
            BigInteger n = BigInteger.ZERO;
            boolean underscores = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                int d;
                if (c == '_' && base0) {
                    underscores = true;
                    continue;
                } else if (c >= '0' && c <= '9') {
                    d = c - '0';
                } else if (Character.toLowerCase(c) >= 'a' && Character.toLowerCase(c) <= 'z') {
                    d = Character.toLowerCase(c) - 'a' + 10;
                } else {
                    return null;
                }
                if (d >= base) return null;
                n = n.multiply(BigInteger.valueOf(base)).add(BigInteger.valueOf(d));
                if (n.compareTo(max) > 0) return null;
            }
            if (underscores && !underscoreOk(s0)) return null;
            return n;
        }

        /// `strconv.ParseFloat(s, 64)` for decimal text (go-yaml calls it
        /// only on text that starts with `.` or matches its float pattern):
        /// underscores between digits allowed, `±Inf` (out of range) refused.
        static Double parseFloat(String s) {
            int i = 0;
            if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
            boolean sawDigits = false;
            boolean sawDot = false;
            boolean underscores = false;
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '_') {
                    underscores = true;
                } else if (c == '.') {
                    if (sawDot) break;
                    sawDot = true;
                } else if (c >= '0' && c <= '9') {
                    sawDigits = true;
                } else {
                    break;
                }
            }
            if (!sawDigits) return null;
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                if (i >= s.length() || s.charAt(i) < '0' || s.charAt(i) > '9') return null;
                for (; i < s.length() && (s.charAt(i) >= '0' && s.charAt(i) <= '9' || s.charAt(i) == '_'); i++) {
                    if (s.charAt(i) == '_') underscores = true;
                }
            }
            if (i != s.length()) return null;
            if (underscores && !underscoreOk(s)) return null;
            double f = Double.parseDouble(s.replace("_", ""));
            return Double.isInfinite(f) ? null : f;
        }

        /// `strconv.underscoreOK`: each `_` between digits (after a base prefix).
        static boolean underscoreOk(String s) {
            char saw = '^';
            int i = 0;
            if (!s.isEmpty() && (s.charAt(0) == '-' || s.charAt(0) == '+')) s = s.substring(1);
            boolean hex = false;
            if (s.length() >= 2 && s.charAt(0) == '0') {
                char b = Character.toLowerCase(s.charAt(1));
                if (b == 'b' || b == 'o' || b == 'x') {
                    i = 2;
                    saw = '0';
                    hex = b == 'x';
                }
            }
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c >= '0' && c <= '9' || hex && Character.toLowerCase(c) >= 'a' && Character.toLowerCase(c) <= 'f') {
                    saw = '0';
                    continue;
                }
                if (c == '_') {
                    if (saw != '0') return false;
                    saw = '_';
                    continue;
                }
                if (saw == '_') return false;
                saw = '!';
            }
            return saw != '_';
        }
    }

    // ── go-yaml's timestamps (time.Parse with its four layouts) ────────────

    /// What go-yaml takes for a timestamp, as `encoding/json` writes the
    /// `time.Time` (RFC 3339 with the fraction's trailing zeros dropped, `Z`
    /// for a zero offset).
    static final class GoTimes {

        private GoTimes() {
        }

        static Optional<String> parseTimestamp(String s) {
            int i = 0;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') i++;
            if (i != 4 || i == s.length() || s.charAt(i) != '-') return Optional.empty();
            for (int layout = 0; layout < 4; layout++) {
                Optional<String> t = parse(s, layout);
                if (t.isPresent()) return t;
            }
            return Optional.empty();
        }

        /// Layouts: 0 `2006-1-2T15:4:5.999999999Z07:00`, 1 the same with `t`,
        /// 2 `2006-1-2 15:4:5.999999999`, 3 `2006-1-2`.
        private static Optional<String> parse(String s, int layout) {
            int[] pos = {0};
            Integer year = fixed(s, pos, 4);
            if (year == null || !lit(s, pos, '-')) return Optional.empty();
            Integer month = num(s, pos);
            if (month == null || month < 1 || month > 12 || !lit(s, pos, '-')) return Optional.empty();
            Integer day = num(s, pos);
            if (day == null) return Optional.empty();
            int hour = 0;
            int minute = 0;
            int second = 0;
            String frac = "";
            int offset = 0;
            if (layout < 3) {
                char sep = layout == 0 ? 'T' : layout == 1 ? 't' : ' ';
                if (!lit(s, pos, sep)) return Optional.empty();
                Integer h = num(s, pos);
                if (h == null || h > 23 || !lit(s, pos, ':')) return Optional.empty();
                Integer m = num(s, pos);
                if (m == null || m > 59 || !lit(s, pos, ':')) return Optional.empty();
                Integer sec = num(s, pos);
                if (sec == null || sec > 59) return Optional.empty();
                hour = h;
                minute = m;
                second = sec;
                if (pos[0] + 1 < s.length() && (s.charAt(pos[0]) == '.' || s.charAt(pos[0]) == ',')
                        && Character.isDigit(s.charAt(pos[0] + 1)) && s.charAt(pos[0] + 1) <= '9') {
                    int start = ++pos[0];
                    while (pos[0] < s.length() && s.charAt(pos[0]) >= '0' && s.charAt(pos[0]) <= '9') pos[0]++;
                    frac = s.substring(start, Math.min(pos[0], start + 9));
                }
                if (layout < 2) {
                    if (pos[0] >= s.length()) return Optional.empty();
                    if (s.charAt(pos[0]) == 'Z') {
                        pos[0]++;
                    } else {
                        if (pos[0] + 6 > s.length()) return Optional.empty();
                        char sign = s.charAt(pos[0]);
                        if (sign != '+' && sign != '-') return Optional.empty();
                        pos[0]++;
                        Integer oh = fixed(s, pos, 2);
                        if (oh == null || !lit(s, pos, ':')) return Optional.empty();
                        Integer om = fixed(s, pos, 2);
                        if (om == null || oh > 24 || om > 60) return Optional.empty();
                        offset = (sign == '-' ? -1 : 1) * (oh * 3600 + om * 60);
                    }
                }
            }
            if (pos[0] != s.length()) return Optional.empty();
            if (day < 1 || day > java.time.YearMonth.of(year, month).lengthOfMonth()) return Optional.empty();
            StringBuilder b = new StringBuilder();
            b.append(String.format("%04d-%02d-%02dT%02d:%02d:%02d", year, month, day, hour, minute, second));
            String f = frac.replaceAll("0+$", "");
            if (!f.isEmpty()) b.append('.').append(f);
            if (offset == 0) {
                b.append('Z');
            } else {
                int a = Math.abs(offset);
                b.append(offset < 0 ? '-' : '+').append(String.format("%02d:%02d", a / 3600, (a % 3600) / 60));
            }
            return Optional.of(b.toString());
        }

        private static boolean lit(String s, int[] pos, char c) {
            if (pos[0] < s.length() && s.charAt(pos[0]) == c) {
                pos[0]++;
                return true;
            }
            return false;
        }

        private static Integer fixed(String s, int[] pos, int n) {
            if (pos[0] + n > s.length()) return null;
            int v = 0;
            for (int i = 0; i < n; i++) {
                char c = s.charAt(pos[0] + i);
                if (c < '0' || c > '9') return null;
                v = v * 10 + (c - '0');
            }
            pos[0] += n;
            return v;
        }

        /// Go's `getnum(value, false)`: one or two digits.
        private static Integer num(String s, int[] pos) {
            if (pos[0] >= s.length() || s.charAt(pos[0]) < '0' || s.charAt(pos[0]) > '9') return null;
            int v = s.charAt(pos[0]++) - '0';
            if (pos[0] < s.length() && s.charAt(pos[0]) >= '0' && s.charAt(pos[0]) <= '9') {
                v = v * 10 + (s.charAt(pos[0]++) - '0');
            }
            return v;
        }
    }
}
