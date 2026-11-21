package io.flowcatalyst.platform.ingestion;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/// A pattern a runtime reports for a setting, read as Go's `regexp` (RE2, Perl
/// flags) reads it (`docs/spec/ingestion.md` §11.4), so that the platform
/// checks a value against it exactly where Go does. The JVM has no RE2 here,
/// so the pattern is parsed with Go's syntax rules and, for the part of RE2
/// whose meaning this reader is sure of, written out as a
/// [java.util.regex.Pattern] that matches the same texts: every literal as a
/// code point, every class as explicit ranges, every anchor and boundary as
/// the assertion Go means, so no construct is left to Java's own reading.
///
/// [#compile] answers one of three things ([Reading]):
///
/// - [Reading.Refused]: Go does not compile it (a lookaround, a backreference,
///   a possessive quantifier, an escape RE2 does not have). Go then leaves the
///   value to the runtime, and so does this port.
/// - [Reading.Unread]: Go compiles it, but this reader does not reproduce
///   its meaning (a Unicode property under case folding, `\C`, a class too large
///   to fold). The value is left to the runtime too: a deviation from Go, which
///   would check it.
/// - [Reading.Java]: the Java pattern that matches what Go's does.
public final class Re2 {

    private Re2() {
    }

    /// What reading a pattern came to.
    public sealed interface Reading {
        /// Go's `regexp.Compile` refuses it.
        record Refused(String why) implements Reading {
        }

        /// Go compiles it; this reader does not say what it matches.
        record Unread(String why) implements Reading {
        }

        /// The same language as a Java pattern.
        record Java(Pattern pattern) implements Reading {
        }
    }

    /// Bounds the work of one match: Java's backtracking can take exponential
    /// time where RE2 takes linear, and a pattern is a runtime's to choose.
    static final int MAX_STEPS = 2_000_000;

    /// Whether `text` matches `pattern` within [#MAX_STEPS] reads of the text;
    /// empty when it did not finish.
    public static java.util.Optional<Boolean> find(Pattern pattern, String text) {
        try {
            Matcher m = pattern.matcher(new Bounded(text));
            return java.util.Optional.of(m.find());
        } catch (TooLong e) {
            return java.util.Optional.empty();
        }
    }

    private static final class TooLong extends RuntimeException {
        TooLong() {
            super(null, null, false, false);
        }
    }

    private static final class Bounded implements CharSequence {
        private final String s;
        private final int[] steps;

        Bounded(String s) {
            this(s, new int[1]);
        }

        private Bounded(String s, int[] steps) {
            this.s = s;
            this.steps = steps;
        }

        @Override
        public int length() {
            return s.length();
        }

        @Override
        public char charAt(int index) {
            if (++steps[0] > MAX_STEPS) throw new TooLong();
            return s.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Bounded(s.substring(start, end), steps);
        }

        @Override
        public String toString() {
            return s;
        }
    }

    /// Reads `pattern` as Go reads `regexp.Compile(pattern)`.
    public static Reading compile(String pattern) {
        try {
            String java = new Parser(pattern).whole();
            try {
                return new Reading.Java(Pattern.compile(java));
            } catch (PatternSyntaxException e) {
                return new Reading.Unread("not expressible: " + e.getDescription());
            }
        } catch (GoRefuses e) {
            return new Reading.Refused(e.getMessage());
        } catch (NotRead e) {
            return new Reading.Unread(e.getMessage());
        }
    }

    private static final class GoRefuses extends RuntimeException {
        GoRefuses(String why) {
            super(why, null, false, false);
        }
    }

    private static final class NotRead extends RuntimeException {
        NotRead(String why) {
            super(why, null, false, false);
        }
    }

    // ── the classes Go knows by name ───────────────────────────────────────

    private static final int MAX_RUNE = 0x10FFFF;
    /// Go's `\s`: `[\t\n\f\r ]` (no vertical tab, unlike Java's).
    private static final int[] SPACE = {'\t', '\n', '\f', '\f', '\r', '\r', ' ', ' '};
    private static final int[] DIGIT = {'0', '9'};
    private static final int[] WORD = {'0', '9', 'A', 'Z', '_', '_', 'a', 'z'};
    private static final Map<String, int[]> POSIX = Map.ofEntries(
            Map.entry("alnum", new int[] {'0', '9', 'A', 'Z', 'a', 'z'}),
            Map.entry("alpha", new int[] {'A', 'Z', 'a', 'z'}),
            Map.entry("ascii", new int[] {0, 0x7F}),
            Map.entry("blank", new int[] {'\t', '\t', ' ', ' '}),
            Map.entry("cntrl", new int[] {0, 0x1F, 0x7F, 0x7F}),
            Map.entry("digit", new int[] {'0', '9'}),
            Map.entry("graph", new int[] {'!', '~'}),
            Map.entry("lower", new int[] {'a', 'z'}),
            Map.entry("print", new int[] {' ', '~'}),
            Map.entry("punct", new int[] {'!', '/', ':', '@', '[', '`', '{', '~'}),
            Map.entry("space", new int[] {'\t', '\r', ' ', ' '}),
            Map.entry("upper", new int[] {'A', 'Z'}),
            Map.entry("word", new int[] {'0', '9', 'A', 'Z', '_', '_', 'a', 'z'}),
            Map.entry("xdigit", new int[] {'0', '9', 'A', 'F', 'a', 'f'}));

    /// The code points Go's simple case folding joins with each ASCII letter
    /// beyond its own other case (`unicode.SimpleFold`): the Kelvin sign with
    /// `k`, the long s with `s`.
    private static final Map<Integer, int[]> ASCII_FOLD_EXTRA = Map.of((int) 'k', new int[] {0x212A}, (int) 's', new int[] {0x17F});

    // ── the parser (Go regexp/syntax, Perl flags) ─────────────────────────

    private static final class Parser {
        private final int[] cps;
        private int pos;

        Parser(String pattern) {
            this.cps = pattern.codePoints().map(cp -> cp >= 0xD800 && cp <= 0xDFFF ? 0xFFFD : cp).toArray();
        }

        /// Flags of the current group: fold case, multi-line, dot matches \n.
        private record Flags(boolean fold, boolean multi, boolean dotNl) {
        }

        String whole() {
            StringBuilder out = new StringBuilder();
            alternation(out, new Flags(false, false, false), 0);
            if (pos < cps.length) {
                // only a ')' stops an alternation at depth 0
                throw new GoRefuses("unexpected )");
            }
            return out.toString();
        }

        private boolean more() {
            return pos < cps.length;
        }

        private int peek() {
            return cps[pos];
        }

        private boolean at(String s) {
            int[] want = s.codePoints().toArray();
            if (pos + want.length > cps.length) return false;
            for (int i = 0; i < want.length; i++) {
                if (cps[pos + i] != want[i]) return false;
            }
            return true;
        }

        /// An alternation up to a `)` (not consumed) or the end. Flags set by a
        /// bare `(?i)` last to the end of the enclosing group.
        private void alternation(StringBuilder out, Flags start, int depth) {
            Flags[] flags = {start};
            out.append("(?:");
            Repeat canRepeat = Repeat.NOTHING;
            while (more()) {
                int c = peek();
                if (c == ')') {
                    if (depth == 0) throw new GoRefuses("unexpected )");
                    break;
                }
                if (c == '|') {
                    pos++;
                    out.append('|');
                    canRepeat = Repeat.NOTHING;
                    continue;
                }
                if (c == '*' || c == '+' || c == '?' || (c == '{' && repeatAhead() != null)) {
                    switch (canRepeat) {
                        case NOTHING -> throw new GoRefuses("missing argument to repetition operator");
                        case ASSERTION -> throw new NotRead("a repeated assertion");
                        case ATOM -> {
                            // a repetition of what precedes it
                        }
                    }
                    String q = quantifier();
                    out.append(q);
                    // A repetition of a repetition (a++, a**, x{2}{3}) is refused next time round:
                    // nothing is left to repeat (Go: invalid nested repetition operator).
                    canRepeat = Repeat.NOTHING;
                    continue;
                }
                canRepeat = atom(out, flags, depth);
            }
            out.append(')');
        }

        /// What a quantifier would repeat: nothing (Go refuses it), an
        /// assertion (not read here), or an atom.
        private enum Repeat {
            NOTHING, ASSERTION, ATOM
        }

        /// One atom, written to `out`; what a quantifier after it would repeat.
        private Repeat atom(StringBuilder out, Flags[] flags, int depth) {
            Flags f = flags[0];
            int c = cps[pos++];
            switch (c) {
                case '(' -> {
                    return group(out, flags, depth) ? Repeat.ATOM : Repeat.NOTHING;
                }
                case '[' -> {
                    out.append(cls(f));
                    return Repeat.ATOM;
                }
                case '.' -> {
                    out.append(f.dotNl() ? "[\\x{0}-\\x{10FFFF}]" : "[\\x{0}-\\x{9}\\x{B}-\\x{10FFFF}]");
                    return Repeat.ATOM;
                }
                case '^' -> {
                    out.append(f.multi() ? "(?:\\A|(?<=\\n))" : "\\A");
                    return Repeat.ASSERTION;
                }
                case '$' -> {
                    out.append(f.multi() ? "(?=\\n|\\z)" : "\\z");
                    return Repeat.ASSERTION;
                }
                case '\\' -> {
                    return escape(out, f);
                }
                default -> {
                    out.append(literal(c, f));
                    return Repeat.ATOM;
                }
            }
        }

        private boolean group(StringBuilder out, Flags[] flags, int depth) {
            Flags inner = flags[0];
            if (more() && peek() == '?') {
                pos++;
                if (at("P<") || (at("<") && !at("<=") && !at("<!"))) {
                    pos += at("P<") ? 2 : 1;
                    int start = pos;
                    while (more() && peek() != '>') pos++;
                    if (!more()) throw new GoRefuses("invalid named capture");
                    String name = new String(cps, start, pos - start);
                    pos++;
                    if (name.isEmpty() || !name.chars().allMatch(ch -> ch == '_' || ch < 0x80 && Character.isLetterOrDigit(ch))) {
                        throw new GoRefuses("invalid named capture");
                    }
                    alternation(out, inner, depth + 1);
                    return close();
                }
                // flags: (?flags) or (?flags:re)
                boolean neg = false;
                boolean any = false;
                boolean fold = inner.fold();
                boolean multi = inner.multi();
                boolean dot = inner.dotNl();
                while (true) {
                    if (!more()) throw new GoRefuses("missing closing )");
                    int ch = cps[pos++];
                    switch (ch) {
                        case 'i' -> fold = !neg;
                        case 'm' -> multi = !neg;
                        case 's' -> dot = !neg;
                        case 'U' -> {
                            // ungreedy: which match is found, not whether one is (the match is anchored whole)
                        }
                        case '-' -> {
                            if (neg) throw new GoRefuses("invalid or unsupported Perl syntax");
                            neg = true;
                            any = false;
                            continue;
                        }
                        case ':' -> {
                            if (neg && !any) throw new GoRefuses("invalid or unsupported Perl syntax");
                            alternation(out, new Flags(fold, multi, dot), depth + 1);
                            return close();
                        }
                        case ')' -> {
                            if (neg && !any) throw new GoRefuses("invalid or unsupported Perl syntax");
                            flags[0] = new Flags(fold, multi, dot);
                            return false;
                        }
                        default -> throw new GoRefuses("invalid or unsupported Perl syntax");
                    }
                    any = true;
                }
            }
            alternation(out, inner, depth + 1);
            return close();
        }

        private boolean close() {
            if (!more() || peek() != ')') throw new GoRefuses("missing closing )");
            pos++;
            return true;
        }

        /// `{n}`, `{n,}`, `{n,m}` at the position, as {min, max (-1: none)}; `null`
        /// when the brace does not start one (Go then reads it as a literal).
        private int[] repeatAhead() {
            int p = pos;
            if (p >= cps.length || cps[p] != '{') return null;
            p++;
            int s = p;
            while (p < cps.length && cps[p] >= '0' && cps[p] <= '9') p++;
            if (p == s) return null;
            long min = number(s, p);
            long max;
            if (p < cps.length && cps[p] == ',') {
                p++;
                int t = p;
                while (p < cps.length && cps[p] >= '0' && cps[p] <= '9') p++;
                max = p == t ? -1 : number(t, p);
            } else {
                max = min;
            }
            if (p >= cps.length || cps[p] != '}') return null;
            return new int[] {(int) Math.min(min, Integer.MAX_VALUE), (int) Math.min(max, Integer.MAX_VALUE), p + 1};
        }

        private long number(int from, int to) {
            if (to - from > 8) return Integer.MAX_VALUE;
            long n = 0;
            for (int i = from; i < to; i++) n = n * 10 + (cps[i] - '0');
            return n;
        }

        private String quantifier() {
            int c = peek();
            String q;
            if (c == '{') {
                int[] r = repeatAhead();
                if (r[0] > 1000 || r[1] > 1000 || (r[1] >= 0 && r[1] < r[0])) throw new GoRefuses("invalid repeat count");
                pos = r[2];
                q = "{" + r[0] + (r[1] == r[0] ? "" : "," + (r[1] < 0 ? "" : Integer.toString(r[1]))) + "}";
            } else {
                pos++;
                q = Character.toString(c);
            }
            if (more() && peek() == '?') pos++; // non-greedy: the same texts match
            return q;
        }

        private Repeat escape(StringBuilder out, Flags f) {
            if (!more()) throw new GoRefuses("trailing backslash at end of expression");
            int c = cps[pos++];
            switch (c) {
                case 'A' -> {
                    out.append("\\A");
                    return Repeat.ASSERTION;
                }
                case 'z' -> {
                    out.append("\\z");
                    return Repeat.ASSERTION;
                }
                case 'b' -> {
                    out.append("(?:(?<=[0-9A-Za-z_])(?![0-9A-Za-z_])|(?<![0-9A-Za-z_])(?=[0-9A-Za-z_]))");
                    return Repeat.ASSERTION;
                }
                case 'B' -> {
                    out.append("(?:(?<=[0-9A-Za-z_])(?=[0-9A-Za-z_])|(?<![0-9A-Za-z_])(?![0-9A-Za-z_]))");
                    return Repeat.ASSERTION;
                }
                case 'Q' -> {
                    StringBuilder lit = new StringBuilder();
                    while (more() && !at("\\E")) lit.append(literal(cps[pos++], f));
                    if (more()) pos += 2;
                    out.append("(?:").append(lit).append(")");
                    return lit.isEmpty() ? Repeat.NOTHING : Repeat.ATOM;
                }
                case 'C' -> throw new GoRefuses("invalid escape sequence: \\C");
                default -> {
                    pos--;
                    Ranges r = classEscape(f);
                    if (r != null) {
                        out.append(r.java());
                        return Repeat.ATOM;
                    }
                    out.append(literal(charEscape(), f));
                    return Repeat.ATOM;
                }
            }
        }

        /// `\d \s \w`, their negations, `\p` and `\P` at the position (after the
        /// backslash), or `null` when it is not one.
        private Ranges classEscape(Flags f) {
            int c = peek();
            int[] perl = switch (c) {
                case 'd', 'D' -> DIGIT;
                case 's', 'S' -> SPACE;
                case 'w', 'W' -> WORD;
                default -> null;
            };
            if (perl != null) {
                pos++;
                Ranges r = Ranges.of(perl);
                if (f.fold() && (c == 'w' || c == 'W')) r = r.folded();
                return Character.isUpperCase(c) ? r.negated() : r;
            }
            if (c == 'p' || c == 'P') {
                pos++;
                if (f.fold()) throw new NotRead("a Unicode class under case folding");
                if (!more()) throw new GoRefuses("invalid character class range");
                String name;
                if (peek() == '{') {
                    int start = ++pos;
                    while (more() && peek() != '}') pos++;
                    if (!more()) throw new GoRefuses("invalid character class range");
                    name = new String(cps, start, pos - start);
                    pos++;
                } else {
                    name = new String(cps, pos++, 1);
                }
                boolean neg = c == 'P';
                if (name.startsWith("^")) {
                    neg = !neg;
                    name = name.substring(1);
                }
                return Ranges.property(name, neg);
            }
            return null;
        }

        /// A single-character escape after the backslash: Go's punctuation,
        /// control, octal and hex escapes.
        private int charEscape() {
            int c = cps[pos++];
            switch (c) {
                case 'a' -> {
                    return 7;
                }
                case 'f' -> {
                    return '\f';
                }
                case 'n' -> {
                    return '\n';
                }
                case 'r' -> {
                    return '\r';
                }
                case 't' -> {
                    return '\t';
                }
                case 'v' -> {
                    return 0x0B;
                }
                case '1', '2', '3', '4', '5', '6', '7' -> {
                    // a single non-zero digit is a backreference, which RE2 does not have
                    if (!more() || peek() < '0' || peek() > '7') throw new GoRefuses("invalid escape sequence");
                    return octal(c);
                }
                case '0' -> {
                    return octal(c);
                }
                case 'x' -> {
                    if (!more()) throw new GoRefuses("invalid escape sequence");
                    if (peek() == '{') {
                        pos++;
                        int start = pos;
                        long v = 0;
                        while (more() && hex(peek()) >= 0) {
                            v = v * 16 + hex(peek());
                            if (v > MAX_RUNE) throw new GoRefuses("invalid escape sequence");
                            pos++;
                        }
                        if (pos == start || !more() || peek() != '}') throw new GoRefuses("invalid escape sequence");
                        pos++;
                        return (int) v;
                    }
                    if (pos + 2 > cps.length || hex(cps[pos]) < 0 || hex(cps[pos + 1]) < 0) {
                        throw new GoRefuses("invalid escape sequence");
                    }
                    int v = hex(cps[pos]) * 16 + hex(cps[pos + 1]);
                    pos += 2;
                    return v;
                }
                default -> {
                    if (c < 0x80 && !Character.isLetterOrDigit(c)) return c;
                    throw new GoRefuses("invalid escape sequence");
                }
            }
        }

        private int octal(int first) {
            int v = first - '0';
            for (int i = 0; i < 2 && more() && peek() >= '0' && peek() <= '7'; i++) v = v * 8 + (cps[pos++] - '0');
            return v;
        }

        private static int hex(int c) {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return c - 'a' + 10;
            if (c >= 'A' && c <= 'F') return c - 'A' + 10;
            return -1;
        }

        /// A bracketed class, after its `[`.
        private String cls(Flags f) {
            boolean neg = false;
            if (more() && peek() == '^') {
                pos++;
                neg = true;
            }
            Ranges r = Ranges.none();
            boolean first = true;
            while (true) {
                if (!more()) throw new GoRefuses("missing closing ]");
                int c = peek();
                if (c == ']' && !first) {
                    pos++;
                    break;
                }
                first = false;
                if (c == '[' && at("[:")) {
                    int end = indexOf(":]", pos + 2);
                    if (end >= 0) {
                        String name = new String(cps, pos + 2, end - pos - 2);
                        boolean n = name.startsWith("^");
                        int[] posix = POSIX.get(n ? name.substring(1) : name);
                        if (posix == null) throw new GoRefuses("invalid character class range");
                        if (f.fold()) throw new NotRead("a POSIX class under case folding");
                        pos = end + 2;
                        Ranges p = Ranges.of(posix);
                        r = r.union(n ? p.negated() : p);
                        continue;
                    }
                }
                if (c == '\\') {
                    pos++;
                    if (!more()) throw new GoRefuses("trailing backslash");
                    if (peek() == 'Q' || peek() == 'b' || peek() == 'C' || peek() == 'E') {
                        throw new GoRefuses("invalid escape sequence inside a class");
                    }
                    Ranges e = classEscape(f);
                    if (e != null) {
                        r = r.union(e);
                        continue;
                    }
                    pos--;
                }
                int lo = classChar();
                int hi = lo;
                if (more() && peek() == '-' && pos + 1 < cps.length && cps[pos + 1] != ']') {
                    pos++;
                    if (peek() == '\\' && pos + 1 < cps.length && "dDsSwWpP".indexOf(cps[pos + 1]) >= 0) {
                        throw new GoRefuses("invalid character class range");
                    }
                    hi = classChar();
                    if (hi < lo) throw new GoRefuses("invalid character class range");
                }
                Ranges one = Ranges.of(new int[] {lo, hi});
                r = r.union(f.fold() ? one.folded() : one);
            }
            if (neg) r = r.negated();
            return r.java();
        }

        private int classChar() {
            int c = cps[pos++];
            if (c != '\\') return c;
            if (!more()) throw new GoRefuses("trailing backslash");
            return charEscape();
        }

        private int indexOf(String s, int from) {
            int[] want = s.codePoints().toArray();
            for (int i = from; i + want.length <= cps.length; i++) {
                boolean ok = true;
                for (int j = 0; j < want.length && ok; j++) ok = cps[i + j] == want[j];
                if (ok) return i;
            }
            return -1;
        }

        private static String literal(int c, Flags f) {
            if (!f.fold()) return hexOf(c);
            return Ranges.of(new int[] {c, c}).folded().java();
        }
    }

    static String hexOf(int c) {
        return "\\x{" + Integer.toHexString(c) + "}";
    }

    // ── classes as code point ranges ───────────────────────────────────────

    /// A class: sorted, merged ranges, and Unicode properties (`\p{L}`), which
    /// Java reads by the same names. A property is kept as itself, not as
    /// ranges, so a class holding one cannot be negated here.
    private record Ranges(TreeMap<Integer, Integer> ranges, List<String> properties) {

        static Ranges none() {
            return new Ranges(new TreeMap<>(), List.of());
        }

        static Ranges of(int[] pairs) {
            Ranges r = none();
            for (int i = 0; i < pairs.length; i += 2) r = r.add(pairs[i], pairs[i + 1]);
            return r;
        }

        static Ranges property(String name, boolean neg) {
            String java;
            if (name.equals("Any")) {
                return neg ? none() : of(new int[] {0, MAX_RUNE});
            }
            if (name.length() <= 2 && !name.isEmpty() && Character.isUpperCase(name.charAt(0))
                    && (name.length() == 1 || Character.isLowerCase(name.charAt(1)))) {
                java = name;
            } else {
                try {
                    Character.UnicodeScript.forName(name);
                } catch (IllegalArgumentException e) {
                    throw new GoRefuses("invalid character class range");
                }
                if (!name.chars().allMatch(ch -> ch < 0x80 && (Character.isLetter(ch) || ch == '_'))) {
                    throw new GoRefuses("invalid character class range");
                }
                java = "Is" + name;
            }
            try {
                Pattern.compile("\\p{" + java + "}");
            } catch (PatternSyntaxException e) {
                throw new NotRead("a Unicode class Java does not name alike: " + name);
            }
            List<String> props = List.of((neg ? "\\P{" : "\\p{") + java + "}");
            return new Ranges(new TreeMap<>(), props);
        }

        Ranges add(int lo, int hi) {
            TreeMap<Integer, Integer> out = new TreeMap<>(ranges);
            var below = out.floorEntry(lo);
            if (below != null && below.getValue() >= lo - 1) {
                lo = below.getKey();
                hi = Math.max(hi, below.getValue());
                out.remove(below.getKey());
            }
            while (true) {
                var next = out.ceilingEntry(lo);
                if (next == null || next.getKey() > hi + 1) break;
                hi = Math.max(hi, next.getValue());
                out.remove(next.getKey());
            }
            out.put(lo, hi);
            return new Ranges(out, properties);
        }

        Ranges union(Ranges o) {
            Ranges r = this;
            for (var e : o.ranges.entrySet()) r = r.add(e.getKey(), e.getValue());
            if (o.properties.isEmpty()) return r;
            List<String> props = new ArrayList<>(r.properties);
            props.addAll(o.properties);
            return new Ranges(r.ranges, List.copyOf(props));
        }

        Ranges negated() {
            if (!properties.isEmpty()) {
                if (ranges.isEmpty() && properties.size() == 1) {
                    String p = properties.getFirst();
                    String flipped = p.startsWith("\\p") ? "\\P" + p.substring(2) : "\\p" + p.substring(2);
                    return new Ranges(new TreeMap<>(), List.of(flipped));
                }
                throw new NotRead("a negated class holding a Unicode class beside other members");
            }
            TreeMap<Integer, Integer> out = new TreeMap<>();
            int next = 0;
            for (var e : ranges.entrySet()) {
                if (e.getKey() > next) out.put(next, e.getKey() - 1);
                next = e.getValue() + 1;
            }
            if (next <= MAX_RUNE) out.put(next, MAX_RUNE);
            return new Ranges(out, List.of());
        }

        /// The class under Go's simple case folding: each member with every
        /// code point its fold orbit holds. A class too large to fold one by
        /// one is not read.
        Ranges folded() {
            if (!properties.isEmpty()) throw new NotRead("a Unicode class under case folding");
            long size = 0;
            for (var e : ranges.entrySet()) size += e.getValue() - e.getKey() + 1L;
            if (size > 4096) throw new NotRead("a class too large to fold");
            Ranges r = this;
            for (var e : ranges.entrySet()) {
                for (int c = e.getKey(); c <= e.getValue(); c++) {
                    for (int o : orbit(c)) r = r.add(o, o);
                }
            }
            return r;
        }

        String java() {
            if (ranges.isEmpty() && properties.isEmpty()) return "[^\\x{0}-\\x{10FFFF}]";
            StringBuilder b = new StringBuilder("[");
            for (var e : ranges.entrySet()) {
                b.append(hexOf(e.getKey()));
                if (!e.getValue().equals(e.getKey())) b.append('-').append(hexOf(e.getValue()));
            }
            for (String p : properties) b.append(p);
            return b.append(']').toString();
        }
    }

    /// The code points Go's `unicode.SimpleFold` cycles `c` through: `c`, its
    /// upper, lower and title case, and the others that map to them. The
    /// dotted and dotless i (U+0130, U+0131) fold to nothing else in Go,
    /// though Java maps them to `i` and `I`.
    static int[] orbit(int c) {
        if (c == 0x130 || c == 0x131) return new int[] {c};
        Set<Integer> out = new java.util.TreeSet<>();
        out.add(c);
        int key = foldKey(c);
        for (int x : FOLD.getOrDefault(key, new int[0])) out.add(x);
        Integer[] boxed = out.toArray(Integer[]::new);
        int[] r = new int[boxed.length];
        for (int i = 0; i < r.length; i++) r[i] = boxed[i];
        return r;
    }

    /// The key of `c`'s fold orbit: its upper case lowered (the Kelvin sign
    /// and `k` share `k`, the long s and `s` share `s`).
    private static int foldKey(int c) {
        return Character.toLowerCase(Character.toUpperCase(c));
    }

    /// Fold key → the code points with that key, for every code point that has a case.
    private static final Map<Integer, int[]> FOLD = buildFold();

    private static Map<Integer, int[]> buildFold() {
        Map<Integer, List<Integer>> m = new java.util.HashMap<>();
        for (int c = 0; c <= MAX_RUNE; c++) {
            if (c == 0x130 || c == 0x131) continue;
            if (c >= 0xD800 && c <= 0xDFFF) continue;
            int u = Character.toUpperCase(c);
            int l = Character.toLowerCase(c);
            if (u == c && l == c && Character.toTitleCase(c) == c) continue;
            int k = Character.toLowerCase(u);
            m.computeIfAbsent(k, x -> new ArrayList<>()).add(c);
        }
        Map<Integer, int[]> out = new java.util.HashMap<>();
        m.forEach((k, v) -> {
            Set<Integer> all = new HashSet<>(v);
            all.add(k);
            out.put(k, all.stream().mapToInt(Integer::intValue).sorted().toArray());
        });
        return Map.copyOf(out);
    }

    static {
        // ASCII_FOLD_EXTRA documents the two non-ASCII members of ASCII orbits;
        // FOLD finds them by the case mappings (U+212A lowers to k, U+017F uppers to S).
        for (var e : ASCII_FOLD_EXTRA.entrySet()) {
            for (int x : e.getValue()) {
                if (java.util.Arrays.stream(orbit(e.getKey())).noneMatch(o -> o == x)) {
                    throw new ExceptionInInitializerError("fold orbit of " + (char) (int) e.getKey() + " lacks U+" + Integer.toHexString(x));
                }
            }
        }
    }
}
