package io.flowcatalyst.platform.ingestion;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/// Writes YAML byte for byte as go-yaml v3 (`go.yaml.in/yaml/v3`) writes a
/// node tree with `Encoder.SetIndent(2)` (`docs/spec/ingestion.md` §9.3): the
/// encoder's choice of tag and style for each scalar, then the emitter's (a
/// port of the parts of libyaml's `emitterc.go` a definition file reaches:
/// block mappings and sequences, empty ones in flow style, and plain,
/// single-quoted, double-quoted and literal scalars, no line folding).
///
/// The tree is what `File.YAML` builds from JSON ([Node]): mappings and
/// sequences without tags, scalars tagged `!!str`, `!!int`, `!!float`,
/// `!!bool` or `!!null`, a string holding a line break marked literal.
final class GoYamlEmitter {

    /// A node of the tree to write.
    sealed interface Node {
    }

    /// A scalar with its tag (`!!str` and the rest) and whether a literal block is asked for.
    record Scalar(String tag, String value, boolean literal) implements Node {
    }

    record Sequence(List<Node> items) implements Node {
    }

    /// Keys and values alternate, as in go-yaml's `Node.Content`.
    record Mapping(List<Node> content) implements Node {
    }

    private enum Style { PLAIN, SINGLE_QUOTED, DOUBLE_QUOTED, LITERAL }

    private enum State { DOCUMENT_END, BLOCK_SEQUENCE_ITEM, BLOCK_MAPPING_SIMPLE_VALUE, BLOCK_MAPPING_VALUE, BLOCK_MAPPING_KEY, FLOW }

    private static final int BEST_INDENT = 2;
    private static final int BEST_WIDTH = Integer.MAX_VALUE; // go-yaml v3 sets no width: nothing is folded

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final List<Integer> indents = new ArrayList<>();
    private final List<State> states = new ArrayList<>();
    private int indent = -1;
    private int flowLevel;
    private int column;
    private boolean whitespace = true;
    private boolean indention = true;
    private boolean openEnded;
    private boolean rootContext;
    private boolean simpleKeyContext;

    private GoYamlEmitter() {
    }

    /// The stream of one document holding `root`, as `Encode` then `Close` write it.
    static String write(Node root) {
        GoYamlEmitter e = new GoYamlEmitter();
        e.document(root);
        return e.out.toString(StandardCharsets.UTF_8);
    }

    // ── the encoder: tag and requested style (encode.go `node`) ────────────

    /// What the encoder asks the emitter for: the tag to write (empty when it
    /// is implied) and the style.
    private record Request(String tag, Style style) {
    }

    private static Request request(Scalar s) {
        String tag = s.tag();
        boolean forceQuoting = false;
        if (tag.equals(GoYaml.STR) && s.literal()) {
            tag = "";
        } else {
            String rtag = GoYaml.resolve("", s.value()).tag();
            if (rtag.equals(tag)) {
                tag = "";
            } else if (tag.equals(GoYaml.STR)) {
                tag = "";
                forceQuoting = true;
            }
        }
        Style style = Style.PLAIN;
        if (s.literal() || s.value().contains("\n")) {
            style = Style.LITERAL;
        } else if (forceQuoting) {
            style = Style.DOUBLE_QUOTED;
        }
        return new Request(tag, style);
    }

    // ── the emitter ────────────────────────────────────────────────────────

    private void document(Node root) {
        // DOCUMENT-START, implicit (the first document of the stream).
        states.add(State.DOCUMENT_END);
        emitNode(root, true, false, false, false);
        // DOCUMENT-END, implicit.
        writeIndent();
        // STREAM-END.
        if (openEnded) {
            writeIndicator(bytes("..."), true, false, false);
            writeIndent();
        }
    }

    private void emitNode(Node node, boolean root, boolean sequence, boolean mapping, boolean simpleKey) {
        rootContext = root;
        simpleKeyContext = simpleKey;
        switch (node) {
            case Scalar s -> emitScalar(s);
            case Sequence seq -> {
                if (flowLevel > 0 || seq.items().isEmpty()) {
                    flowSequence(seq);
                } else {
                    blockSequence(seq);
                }
            }
            case Mapping m -> {
                if (flowLevel > 0 || m.content().isEmpty()) {
                    flowMapping(m);
                } else {
                    blockMapping(m);
                }
            }
        }
    }

    private void flowSequence(Sequence seq) {
        writeIndicator(bytes("["), true, true, false);
        increaseIndent(true, false);
        flowLevel++;
        // Only an empty sequence is written in flow style here.
        if (!seq.items().isEmpty()) throw new IllegalStateException("flow sequence with items");
        flowLevel--;
        indent = indents.removeLast();
        if (column == 0) writeIndent();
        writeIndicator(bytes("]"), false, false, false);
        states.removeLast();
    }

    private void flowMapping(Mapping m) {
        writeIndicator(bytes("{"), true, true, false);
        increaseIndent(true, false);
        flowLevel++;
        if (!m.content().isEmpty()) throw new IllegalStateException("flow mapping with entries");
        flowLevel--;
        indent = indents.removeLast();
        writeIndicator(bytes("}"), false, false, false);
        states.removeLast();
    }

    private void blockSequence(Sequence seq) {
        increaseIndent(false, false);
        for (Node item : seq.items()) {
            writeIndent();
            writeIndicator(bytes("-"), true, false, true);
            states.add(State.BLOCK_SEQUENCE_ITEM);
            emitNode(item, false, true, false, false);
        }
        indent = indents.removeLast();
        states.removeLast();
    }

    private void blockMapping(Mapping m) {
        increaseIndent(false, false);
        List<Node> c = m.content();
        for (int i = 0; i + 1 < c.size(); i += 2) {
            Node key = c.get(i);
            Node value = c.get(i + 1);
            writeIndent();
            boolean simple = checkSimpleKey(key);
            if (simple) {
                states.add(State.BLOCK_MAPPING_SIMPLE_VALUE);
                emitNode(key, false, false, true, true);
                writeIndicator(bytes(":"), false, false, false);
            } else {
                writeIndicator(bytes("?"), true, false, true);
                states.add(State.BLOCK_MAPPING_VALUE);
                emitNode(key, false, false, true, false);
                writeIndent();
                writeIndicator(bytes(":"), true, false, true);
            }
            states.add(State.BLOCK_MAPPING_KEY);
            emitNode(value, false, false, true, false);
        }
        indent = indents.removeLast();
        states.removeLast();
    }

    /// libyaml's `check_simple_key`: a key written `key:`, not `? key`.
    private static boolean checkSimpleKey(Node key) {
        return switch (key) {
            case Scalar s -> {
                Request r = request(s);
                byte[] v = utf8(s.value());
                Analysis a = analyze(v);
                if (a.multiline) yield false;
                int length = tagLength(r.tag()) + v.length;
                yield length <= 128;
            }
            case Sequence seq -> seq.items().isEmpty();
            case Mapping m -> m.content().isEmpty();
        };
    }

    /// The handle and suffix of a tag the default directives shorten (`!!int`).
    private static int tagLength(String tag) {
        return tag.isEmpty() ? 0 : tag.length();
    }

    private void emitScalar(Scalar s) {
        Request r = request(s);
        byte[] value = utf8(s.value());
        Analysis a = analyze(value);
        Style style = selectStyle(r, value, a);
        if (!r.tag().isEmpty()) {
            // process_tag: the handle "!!" and the suffix.
            if (!whitespace) put(' ');
            writeAll(bytes("!!"));
            whitespace = false;
            indention = false;
            writeTagContent(bytes(r.tag().substring(2)));
        }
        increaseIndent(true, false);
        switch (style) {
            case PLAIN -> writePlain(value, !simpleKeyContext);
            case SINGLE_QUOTED -> writeSingleQuoted(value, !simpleKeyContext);
            case DOUBLE_QUOTED -> writeDoubleQuoted(value, !simpleKeyContext);
            case LITERAL -> writeLiteral(value);
        }
        indent = indents.removeLast();
        states.removeLast();
    }

    private Style selectStyle(Request r, byte[] value, Analysis a) {
        Style style = r.style();
        if (simpleKeyContext && a.multiline) style = Style.DOUBLE_QUOTED;
        if (style == Style.PLAIN) {
            if (flowLevel > 0 && !a.flowPlainAllowed || flowLevel == 0 && !a.blockPlainAllowed) {
                style = Style.SINGLE_QUOTED;
            }
            if (value.length == 0 && (flowLevel > 0 || simpleKeyContext)) style = Style.SINGLE_QUOTED;
        }
        if (style == Style.SINGLE_QUOTED && !a.singleQuotedAllowed) style = Style.DOUBLE_QUOTED;
        if (style == Style.LITERAL && (!a.blockAllowed || flowLevel > 0 || simpleKeyContext)) style = Style.DOUBLE_QUOTED;
        return style;
    }

    private void increaseIndent(boolean flow, boolean indentless) {
        indents.add(indent);
        if (indent < 0) {
            indent = flow ? BEST_INDENT : 0;
        } else if (!indentless) {
            if (!states.isEmpty() && states.getLast() == State.BLOCK_SEQUENCE_ITEM) {
                indent += 2;
            } else {
                indent = BEST_INDENT * ((indent + BEST_INDENT) / BEST_INDENT);
            }
        }
    }

    // ── scalar analysis (yaml_emitter_analyze_scalar) ──────────────────────

    private static final class Analysis {
        boolean multiline;
        boolean flowPlainAllowed;
        boolean blockPlainAllowed;
        boolean singleQuotedAllowed;
        boolean blockAllowed;
    }

    private static Analysis analyze(byte[] value) {
        Analysis a = new Analysis();
        if (value.length == 0) {
            a.blockPlainAllowed = true;
            a.singleQuotedAllowed = true;
            return a;
        }
        boolean blockIndicators = false;
        boolean flowIndicators = false;
        boolean lineBreaks = false;
        boolean specialCharacters = false;
        boolean tabCharacters = false;
        boolean leadingSpace = false;
        boolean leadingBreak = false;
        boolean trailingSpace = false;
        boolean trailingBreak = false;
        boolean breakSpace = false;
        boolean spaceBreak = false;
        boolean previousSpace = false;
        boolean previousBreak = false;

        if (value.length >= 3 && (value[0] == '-' && value[1] == '-' && value[2] == '-' || value[0] == '.' && value[1] == '.' && value[2] == '.')) {
            blockIndicators = true;
            flowIndicators = true;
        }
        boolean precededByWhitespace = true;
        for (int i = 0, w; i < value.length; i += w) {
            w = width(value[i]);
            boolean followedByWhitespace = i + w >= value.length || isBlank(value, i + w);
            if (i == 0) {
                switch (value[i]) {
                    case '#', ',', '[', ']', '{', '}', '&', '*', '!', '|', '>', '\'', '"', '%', '@', '`' -> {
                        flowIndicators = true;
                        blockIndicators = true;
                    }
                    case '?', ':' -> {
                        flowIndicators = true;
                        if (followedByWhitespace) blockIndicators = true;
                    }
                    case '-' -> {
                        if (followedByWhitespace) {
                            flowIndicators = true;
                            blockIndicators = true;
                        }
                    }
                    default -> {
                    }
                }
            } else {
                switch (value[i]) {
                    case ',', '?', '[', ']', '{', '}' -> flowIndicators = true;
                    case ':' -> {
                        flowIndicators = true;
                        if (followedByWhitespace) blockIndicators = true;
                    }
                    case '#' -> {
                        if (precededByWhitespace) {
                            flowIndicators = true;
                            blockIndicators = true;
                        }
                    }
                    default -> {
                    }
                }
            }
            if (value[i] == '\t') {
                tabCharacters = true;
            } else if (!isPrintable(value, i)) {
                specialCharacters = true;
            }
            if (value[i] == ' ') {
                if (i == 0) leadingSpace = true;
                if (i + width(value[i]) == value.length) trailingSpace = true;
                if (previousBreak) breakSpace = true;
                previousSpace = true;
                previousBreak = false;
            } else if (isBreak(value, i)) {
                lineBreaks = true;
                if (i == 0) leadingBreak = true;
                if (i + width(value[i]) == value.length) trailingBreak = true;
                if (previousSpace) spaceBreak = true;
                previousSpace = false;
                previousBreak = true;
            } else {
                previousSpace = false;
                previousBreak = false;
            }
            precededByWhitespace = isBlankz(value, i);
        }
        a.multiline = lineBreaks;
        a.flowPlainAllowed = true;
        a.blockPlainAllowed = true;
        a.singleQuotedAllowed = true;
        a.blockAllowed = true;
        if (leadingSpace || leadingBreak || trailingSpace || trailingBreak) {
            a.flowPlainAllowed = false;
            a.blockPlainAllowed = false;
        }
        if (trailingSpace) a.blockAllowed = false;
        if (breakSpace) {
            a.flowPlainAllowed = false;
            a.blockPlainAllowed = false;
            a.singleQuotedAllowed = false;
        }
        if (spaceBreak || tabCharacters || specialCharacters) {
            a.flowPlainAllowed = false;
            a.blockPlainAllowed = false;
            a.singleQuotedAllowed = false;
        }
        if (spaceBreak || specialCharacters) a.blockAllowed = false;
        if (lineBreaks) {
            a.flowPlainAllowed = false;
            a.blockPlainAllowed = false;
        }
        if (flowIndicators) a.flowPlainAllowed = false;
        if (blockIndicators) a.blockPlainAllowed = false;
        return a;
    }

    // ── writers ────────────────────────────────────────────────────────────

    private void put(char c) {
        out.write(c);
        column++;
    }

    private void putBreak() {
        out.write('\n');
        column = 0;
        indention = true;
    }

    /// One character (its UTF-8 bytes) from `s` at `i`; answers the next index.
    private int write(byte[] s, int i) {
        int w = width(s[i]);
        out.write(s, i, w);
        column++;
        return i + w;
    }

    private void writeAll(byte[] s) {
        for (int i = 0; i < s.length; ) i = write(s, i);
    }

    private int writeBreak(byte[] s, int i) {
        if (s[i] == '\n') {
            putBreak();
            return i + 1;
        }
        int next = write(s, i);
        column = 0;
        indention = true;
        return next;
    }

    private void writeIndent() {
        int ind = Math.max(indent, 0);
        if (!indention || column > ind || (column == ind && !whitespace)) putBreak();
        while (column < ind) put(' ');
        whitespace = true;
    }

    private void writeIndicator(byte[] indicator, boolean needWhitespace, boolean isWhitespace, boolean isIndention) {
        if (needWhitespace && !whitespace) put(' ');
        writeAll(indicator);
        whitespace = isWhitespace;
        indention = indention && isIndention;
        openEnded = false;
    }

    private void writeTagContent(byte[] value) {
        for (int i = 0; i < value.length; ) {
            byte c = value[i];
            boolean mustWrite = switch (c) {
                case ';', '/', '?', ':', '@', '&', '=', '+', '$', ',', '_', '.', '~', '*', '\'', '(', ')', '[', ']' -> true;
                default -> isAlpha(c);
            };
            if (mustWrite) {
                i = write(value, i);
            } else {
                int w = width(c);
                for (int k = 0; k < w; k++) {
                    int octet = value[i++] & 0xFF;
                    put('%');
                    put(Character.toUpperCase(Character.forDigit(octet >> 4, 16)));
                    put(Character.toUpperCase(Character.forDigit(octet & 0x0F, 16)));
                }
            }
        }
        whitespace = false;
        indention = false;
    }

    private void writePlain(byte[] value, boolean allowBreaks) {
        if (value.length > 0 && !whitespace) put(' ');
        boolean spaces = false;
        boolean breaks = false;
        for (int i = 0; i < value.length; ) {
            if (value[i] == ' ') {
                if (allowBreaks && !spaces && column > BEST_WIDTH && !(i + 1 < value.length && value[i + 1] == ' ')) {
                    writeIndent();
                    i += width(value[i]);
                } else {
                    i = write(value, i);
                }
                spaces = true;
            } else if (isBreak(value, i)) {
                if (!breaks && value[i] == '\n') putBreak();
                i = writeBreak(value, i);
                breaks = true;
            } else {
                if (breaks) writeIndent();
                i = write(value, i);
                indention = false;
                spaces = false;
                breaks = false;
            }
        }
        if (value.length > 0) whitespace = false;
        indention = false;
        if (rootContext) openEnded = true;
    }

    private void writeSingleQuoted(byte[] value, boolean allowBreaks) {
        writeIndicator(bytes("'"), true, false, false);
        boolean spaces = false;
        boolean breaks = false;
        for (int i = 0; i < value.length; ) {
            if (value[i] == ' ') {
                if (allowBreaks && !spaces && column > BEST_WIDTH && i > 0 && i < value.length - 1 && value[i + 1] != ' ') {
                    writeIndent();
                    i += width(value[i]);
                } else {
                    i = write(value, i);
                }
                spaces = true;
            } else if (isBreak(value, i)) {
                if (!breaks && value[i] == '\n') putBreak();
                i = writeBreak(value, i);
                breaks = true;
            } else {
                if (breaks) writeIndent();
                if (value[i] == '\'') put('\'');
                i = write(value, i);
                indention = false;
                spaces = false;
                breaks = false;
            }
        }
        writeIndicator(bytes("'"), false, false, false);
        whitespace = false;
        indention = false;
    }

    private void writeDoubleQuoted(byte[] value, boolean allowBreaks) {
        boolean spaces = false;
        writeIndicator(bytes("\""), true, false, false);
        for (int i = 0; i < value.length; ) {
            if (!isPrintable(value, i) || isBom(value) || isBreak(value, i) || value[i] == '"' || value[i] == '\\') {
                int octet = value[i] & 0xFF;
                int w;
                int v;
                if ((octet & 0x80) == 0) {
                    w = 1;
                    v = octet & 0x7F;
                } else if ((octet & 0xE0) == 0xC0) {
                    w = 2;
                    v = octet & 0x1F;
                } else if ((octet & 0xF0) == 0xE0) {
                    w = 3;
                    v = octet & 0x0F;
                } else {
                    w = 4;
                    v = octet & 0x07;
                }
                for (int k = 1; k < w; k++) v = (v << 6) + (value[i + k] & 0x3F);
                i += w;
                put('\\');
                switch (v) {
                    case 0x00 -> put('0');
                    case 0x07 -> put('a');
                    case 0x08 -> put('b');
                    case 0x09 -> put('t');
                    case 0x0A -> put('n');
                    case 0x0B -> put('v');
                    case 0x0C -> put('f');
                    case 0x0D -> put('r');
                    case 0x1B -> put('e');
                    case 0x22 -> put('"');
                    case 0x5C -> put('\\');
                    case 0x85 -> put('N');
                    case 0xA0 -> put('_');
                    case 0x2028 -> put('L');
                    case 0x2029 -> put('P');
                    default -> {
                        int digits;
                        if (v <= 0xFF) {
                            put('x');
                            digits = 2;
                        } else if (v <= 0xFFFF) {
                            put('u');
                            digits = 4;
                        } else {
                            put('U');
                            digits = 8;
                        }
                        for (int k = (digits - 1) * 4; k >= 0; k -= 4) {
                            put(Character.toUpperCase(Character.forDigit((v >> k) & 0x0F, 16)));
                        }
                    }
                }
                spaces = false;
            } else if (value[i] == ' ') {
                if (allowBreaks && !spaces && column > BEST_WIDTH && i > 0 && i < value.length - 1) {
                    writeIndent();
                    if (value[i + 1] == ' ') put('\\');
                    i += width(value[i]);
                } else {
                    i = write(value, i);
                }
                spaces = true;
            } else {
                i = write(value, i);
                spaces = false;
            }
        }
        writeIndicator(bytes("\""), false, false, false);
        whitespace = false;
        indention = false;
    }

    private void writeLiteral(byte[] value) {
        writeIndicator(bytes("|"), true, false, false);
        // Block scalar hints: an indentation indicator when the text starts
        // with a space or a break, and the chomping indicator.
        if (value.length > 0 && (value[0] == ' ' || isBreak(value, 0))) {
            writeIndicator(new byte[] {(byte) ('0' + BEST_INDENT)}, false, false, false);
        }
        openEnded = false;
        char chomp = 0;
        if (value.length == 0) {
            chomp = '-';
        } else {
            int i = value.length - 1;
            while ((value[i] & 0xC0) == 0x80) i--;
            if (!isBreak(value, i)) {
                chomp = '-';
            } else if (i == 0) {
                chomp = '+';
                openEnded = true;
            } else {
                i--;
                while ((value[i] & 0xC0) == 0x80) i--;
                if (isBreak(value, i)) {
                    chomp = '+';
                    openEnded = true;
                }
            }
        }
        if (chomp != 0) writeIndicator(new byte[] {(byte) chomp}, false, false, false);
        putBreak();
        whitespace = true;
        boolean breaks = true;
        for (int i = 0; i < value.length; ) {
            if (isBreak(value, i)) {
                i = writeBreak(value, i);
                breaks = true;
            } else {
                if (breaks) writeIndent();
                i = write(value, i);
                indention = false;
                breaks = false;
            }
        }
    }

    // ── character classes (yamlprivateh.go) ────────────────────────────────

    private static int width(byte b) {
        if ((b & 0x80) == 0) return 1;
        if ((b & 0xE0) == 0xC0) return 2;
        if ((b & 0xF0) == 0xE0) return 3;
        if ((b & 0xF8) == 0xF0) return 4;
        return 0;
    }

    private static int at(byte[] b, int i) {
        return i < b.length ? b[i] & 0xFF : 0;
    }

    private static boolean isAlpha(byte c) {
        return c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c == '_' || c == '-';
    }

    private static boolean isPrintable(byte[] b, int i) {
        int c = at(b, i);
        int c1 = at(b, i + 1);
        int c2 = at(b, i + 2);
        return c == 0x0A
                || c >= 0x20 && c <= 0x7E
                || c == 0xC2 && c1 >= 0xA0
                || c > 0xC2 && c < 0xED
                || c == 0xED && c1 < 0xA0
                || c == 0xEE
                || c == 0xEF && !(c1 == 0xBB && c2 == 0xBF) && !(c1 == 0xBF && (c2 == 0xBE || c2 == 0xBF));
    }

    /// libyaml's `is_bom` looks at the start of the value whatever `i` is.
    private static boolean isBom(byte[] b) {
        return at(b, 0) == 0xEF && at(b, 1) == 0xBB && at(b, 2) == 0xBF;
    }

    private static boolean isBlank(byte[] b, int i) {
        int c = at(b, i);
        return c == ' ' || c == '\t';
    }

    private static boolean isBreak(byte[] b, int i) {
        int c = at(b, i);
        int c1 = at(b, i + 1);
        int c2 = at(b, i + 2);
        return c == '\r' || c == '\n' || c == 0xC2 && c1 == 0x85 || c == 0xE2 && c1 == 0x80 && (c2 == 0xA8 || c2 == 0xA9);
    }

    private static boolean isBlankz(byte[] b, int i) {
        return isBlank(b, i) || isBreak(b, i) || at(b, i) == 0;
    }

    /// UTF-8, a lone surrogate written as U+FFFD (what Go holds in its place).
    private static byte[] utf8(String s) {
        StringBuilder b = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean lone = Character.isHighSurrogate(c) ? i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))
                    : Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s.charAt(i - 1)));
            if (lone && b == null) b = new StringBuilder(s.substring(0, i));
            if (b != null) b.append(lone ? '�' : c);
        }
        return (b == null ? s : b.toString()).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
