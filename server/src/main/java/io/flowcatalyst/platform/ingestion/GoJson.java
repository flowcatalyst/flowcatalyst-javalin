package io.flowcatalyst.platform.ingestion;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/// Writes a JSON tree byte for byte as Go's `encoding/json` writes the same
/// value (`docs/spec/ingestion.md` §3.2): compact, object members in the
/// tree's own order (the codec builds them in Go's struct order and sorts
/// map keys), strings escaped as Go escapes them (`<`, `>` and `&` as Unicode
/// escapes, U+2028 and U+2029 always, `\b \f \n \r \t`
/// by name, other controls as Unicode escapes), and a floating-point number in
/// Go's shortest form (`1`, `0.5`, `1e+21`, `1e-7`), never Java's `1.0`.
///
/// Why it matters: a version's digest is the database's own hash of the
/// stored `jsonb`, and `jsonb` keeps a number's scale (`1.0` is not `1`).
/// A definition this port writes must hash as the same definition Go wrote,
/// or a save would not find the version it repeats.
final class GoJson {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private GoJson() {
    }

    static String write(JsonNode node) {
        StringBuilder b = new StringBuilder();
        write(node, b);
        return b.toString();
    }

    private static void write(JsonNode node, StringBuilder b) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            b.append("null");
        } else if (node.isObject()) {
            b.append('{');
            boolean first = true;
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                if (!first) b.append(',');
                first = false;
                string(e.getKey(), b);
                b.append(':');
                write(e.getValue(), b);
            }
            b.append('}');
        } else if (node.isArray()) {
            b.append('[');
            boolean first = true;
            for (JsonNode child : node) {
                if (!first) b.append(',');
                first = false;
                write(child, b);
            }
            b.append(']');
        } else if (node.isString()) {
            string(node.asString(), b);
        } else if (node.isBoolean()) {
            b.append(node.booleanValue());
        } else if (node.isIntegralNumber()) {
            b.append(node.bigIntegerValue());
        } else if (node.isNumber()) {
            b.append(formatFloat(node.doubleValue()));
        } else {
            throw new IllegalArgumentException("not a JSON value: " + node.getNodeType());
        }
    }

    /// A string as Go's `encoding/json` writes it (HTML-safe escaping on). A
    /// lone surrogate, which Go cannot hold, is written as Go writes invalid
    /// UTF-8: `�`.
    static void string(String s, StringBuilder b) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\', '"' -> b.append('\\').append(c);
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '<', '>', '&' -> unicodeEscape(c, b);
                case ' ', ' ' -> unicodeEscape(c, b);
                default -> {
                    if (c < 0x20) {
                        unicodeEscape(c, b);
                    } else if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                        b.append(c).append(s.charAt(++i));
                    } else if (Character.isSurrogate(c)) {
                        b.append("\\ufffd");
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        b.append('"');
    }

    private static void unicodeEscape(char c, StringBuilder b) {
        b.append("\\u").append(HEX[(c >> 12) & 0xF]).append(HEX[(c >> 8) & 0xF]).append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
    }

    /// The shortest decimal that reads back as `f`, the one nearest `f` where
    /// several are as short: what Go's `strconv` writes with precision -1.
    /// Not [Double#toString], which writes at least two digits and so picks
    /// `4.9E-324` where one digit, `5e-324`, reads back as the same double.
    static BigDecimal shortest(double f) {
        BigDecimal exact = new BigDecimal(f);
        for (int digits = 1; digits <= 17; digits++) {
            BigDecimal candidate = exact.round(new java.math.MathContext(digits, java.math.RoundingMode.HALF_EVEN));
            if (candidate.doubleValue() == f) return candidate.stripTrailingZeros();
        }
        return exact.stripTrailingZeros();
    }

    /// A float64 as Go's `encoding/json` writes it: the shortest decimal that
    /// reads back as the same double, in plain notation unless its magnitude is
    /// below 1e-6 or at least 1e21, then `d.ddde±N` with no padding of the
    /// exponent. Negative zero is `-0`.
    static String formatFloat(double f) {
        if (Double.isNaN(f) || Double.isInfinite(f)) {
            throw new IllegalArgumentException("json: unsupported value: " + f);
        }
        if (f == 0) {
            return (Double.doubleToRawLongBits(f) < 0) ? "-0" : "0";
        }
        BigDecimal shortest = shortest(f);
        double abs = Math.abs(f);
        if (abs >= 1e-6 && abs < 1e21) {
            return shortest.toPlainString();
        }
        String digits = shortest.unscaledValue().abs().toString();
        int exponent = digits.length() - 1 - shortest.scale();
        StringBuilder b = new StringBuilder();
        if (f < 0) b.append('-');
        b.append(digits.charAt(0));
        if (digits.length() > 1) b.append('.').append(digits, 1, digits.length());
        b.append('e').append(exponent < 0 ? '-' : '+');
        int e = Math.abs(exponent);
        // strconv pads the exponent to two digits; encoding/json then strips the
        // padding of a negative one ("e-07" -> "e-7") but never of a positive one,
        // which here is always at least 21.
        b.append(exponent < 0 || e >= 10 ? Integer.toString(e) : "0" + e);
        return b.toString();
    }
    /// Go's `json.Compact` with HTML escaping, what `encoding/json` does to a
    /// `json.RawMessage` it writes: white space outside strings removed, and
    /// inside them `<`, `>`, `&`, U+2028 and U+2029 written as Unicode escapes;
    /// every other byte as it was. `raw` is valid JSON.
    static String compact(String raw) {
        StringBuilder b = new StringBuilder(raw.length());
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                    b.append(c);
                } else if (c == '\\') {
                    escaped = true;
                    b.append(c);
                } else if (c == '"') {
                    inString = false;
                    b.append(c);
                } else if (c == '<' || c == '>' || c == '&' || c == '\u2028' || c == '\u2029') {
                    unicodeEscape(c, b);
                } else {
                    b.append(c);
                }
            } else if (c == '"') {
                inString = true;
                b.append(c);
            } else if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                b.append(c);
            }
        }
        return b.toString();
    }

    /// One member of an object as written: its key (unescaped) and its value's text.
    record Member(String key, String raw) {
    }

    /// The members of the JSON object `text` in document order, as
    /// `encoding/json` reads one into a `map[string]json.RawMessage`: each
    /// value's text as written. `null` when `text` is not an object. `text` is
    /// valid JSON (a `jsonb` column's text).
    static List<Member> members(String text) {
        int i = skipSpace(text, 0);
        if (i >= text.length() || text.charAt(i) != '{') return null;
        List<Member> out = new ArrayList<>();
        i = skipSpace(text, i + 1);
        if (i < text.length() && text.charAt(i) == '}') return out;
        while (i < text.length()) {
            int keyEnd = skipString(text, i);
            String key = unquote(text.substring(i, keyEnd));
            i = skipSpace(text, keyEnd);
            i = skipSpace(text, i + 1); // the ':'
            int valueEnd = skipValue(text, i);
            out.add(new Member(key, text.substring(i, valueEnd)));
            i = skipSpace(text, valueEnd);
            if (i >= text.length() || text.charAt(i) == '}') break;
            i = skipSpace(text, i + 1); // the ','
        }
        return out;
    }

    /// The items of the JSON array `text`, each as written; `null` when `text`
    /// is not an array. `text` is valid JSON.
    static List<String> elements(String text) {
        int i = skipSpace(text, 0);
        if (i >= text.length() || text.charAt(i) != '[') return null;
        List<String> out = new ArrayList<>();
        i = skipSpace(text, i + 1);
        if (i < text.length() && text.charAt(i) == ']') return out;
        while (i < text.length()) {
            int end = skipValue(text, i);
            out.add(text.substring(i, end));
            i = skipSpace(text, end);
            if (i >= text.length() || text.charAt(i) == ']') break;
            i = skipSpace(text, i + 1); // the ','
        }
        return out;
    }

    private static int skipSpace(String t, int i) {
        while (i < t.length() && (t.charAt(i) == ' ' || t.charAt(i) == '\t' || t.charAt(i) == '\n' || t.charAt(i) == '\r')) i++;
        return i;
    }

    /// The index just past the string starting at `i`.
    private static int skipString(String t, int i) {
        for (int j = i + 1; j < t.length(); j++) {
            char c = t.charAt(j);
            if (c == '\\') j++;
            else if (c == '"') return j + 1;
        }
        return t.length();
    }

    /// The index just past the value starting at `i`.
    private static int skipValue(String t, int i) {
        char c = t.charAt(i);
        if (c == '"') return skipString(t, i);
        if (c == '{' || c == '[') {
            int depth = 0;
            for (int j = i; j < t.length(); j++) {
                char d = t.charAt(j);
                if (d == '"') {
                    j = skipString(t, j) - 1;
                } else if (d == '{' || d == '[') {
                    depth++;
                } else if (d == '}' || d == ']') {
                    if (--depth == 0) return j + 1;
                }
            }
            return t.length();
        }
        int j = i;
        while (j < t.length() && ",}] \t\n\r".indexOf(t.charAt(j)) < 0) j++;
        return j;
    }

    /// A JSON string's text (with its quotes) as Go decodes it; a lone surrogate escape is U+FFFD.
    private static String unquote(String q) {
        StringBuilder b = new StringBuilder(q.length());
        for (int i = 1; i < q.length() - 1; i++) {
            char c = q.charAt(i);
            if (c != '\\') {
                b.append(c);
                continue;
            }
            char e = q.charAt(++i);
            switch (e) {
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                case 'u' -> {
                    char u = (char) Integer.parseInt(q.substring(i + 1, i + 5), 16);
                    i += 4;
                    if (Character.isHighSurrogate(u) && i + 6 < q.length() && q.charAt(i + 1) == '\\' && q.charAt(i + 2) == 'u') {
                        char low = (char) Integer.parseInt(q.substring(i + 3, i + 7), 16);
                        if (Character.isLowSurrogate(low)) {
                            b.append(u).append(low);
                            i += 6;
                            continue;
                        }
                    }
                    b.append(Character.isSurrogate(u) ? '\ufffd' : u);
                }
                default -> b.append(e); // \" \\ \/
            }
        }
        return b.toString();
    }
}
