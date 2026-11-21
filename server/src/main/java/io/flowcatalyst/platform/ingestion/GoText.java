package io.flowcatalyst.platform.ingestion;

/// The text rules the Go platform applies to a definition, where Java's own
/// differ (`docs/spec/ingestion.md` §3.1): what counts as white space when a
/// value is trimmed, how long a value is (Go counts UTF-8 bytes), and how a
/// value is quoted inside a message (Go's `%q`). Both platforms judge the
/// same definition the same way only if these agree, so they are written out
/// here once instead of reaching for `String.strip` or `length()`.
public final class GoText {

    private GoText() {
    }

    /// Go's `unicode.IsSpace`: the Latin-1 spaces (`\t \n \v \f \r`, space,
    /// U+0085, U+00A0) and, above Latin-1, Unicode's `White_Space` property.
    /// Not Java's [Character#isWhitespace], which leaves out U+00A0, U+2007
    /// and U+202F and counts U+001C..U+001F.
    static boolean isSpace(int cp) {
        if (cp <= 0xFF) {
            return switch (cp) {
                case '\t', '\n', 0x0B, '\f', '\r', ' ', 0x85, 0xA0 -> true;
                default -> false;
            };
        }
        return cp == 0x1680 || (cp >= 0x2000 && cp <= 0x200A) || cp == 0x2028 || cp == 0x2029
                || cp == 0x202F || cp == 0x205F || cp == 0x3000;
    }

    /// Go's `strings.TrimSpace`.
    public static String trimSpace(String s) {
        int start = 0;
        int end = s.length();
        while (start < end) {
            int cp = s.codePointAt(start);
            if (!isSpace(cp)) break;
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = s.codePointBefore(end);
            if (!isSpace(cp)) break;
            end -= Character.charCount(cp);
        }
        return s.substring(start, end);
    }

    /// Whether `s` is empty once trimmed (Go `strings.TrimSpace(s) == ""`).
    public static boolean isBlank(String s) {
        return trimSpace(s).isEmpty();
    }

    /// Go's `strings.ToLower`: each character by its simple lower-case
    /// mapping (`İ` becomes `i`), never [String#toLowerCase]'s special casing
    /// (`İ` becomes `i̇`), which would let a name past a comparison Go makes.
    public static String toLower(String s) {
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> b.appendCodePoint(Character.toLowerCase(cp)));
        return b.toString();
    }

    /// Go's `len(s)`: the length of `s` in UTF-8 bytes. A lone surrogate
    /// counts as the three bytes of U+FFFD, which is what Go reads in its place.
    static int utf8Length(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            n += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            i += Character.charCount(cp);
        }
        return n;
    }

    /// Go's `strconv.Quote` (`%q`): double quotes, `\"` and `\\`, the named
    /// escapes for control characters, `\xNN` for the other ASCII controls and
    /// four- or eight-digit Unicode escapes for any other character Go does not print.
    static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            switch (cp) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case 0x07 -> b.append("\\a");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case 0x0B -> b.append("\\v");
                default -> {
                    if (printable(cp)) {
                        b.appendCodePoint(cp);
                    } else if (cp < 0x80) {
                        b.append(String.format("\\x%02x", cp));
                    } else if (cp >= 0xD800 && cp <= 0xDFFF) {
                        b.append("\\ufffd"); // Go never holds a lone surrogate: it reads U+FFFD
                    } else if (cp < 0x10000) {
                        b.append(String.format("\\u%04x", cp));
                    } else {
                        b.append(String.format("\\U%08x", cp));
                    }
                }
            }
        }
        return b.append('"').toString();
    }

    /// Go's `strconv.IsPrint`: letters, marks, numbers, punctuation, symbols
    /// and the ASCII space.
    private static boolean printable(int cp) {
        if (cp == ' ') return true;
        return switch (Character.getType(cp)) {
            case Character.UPPERCASE_LETTER, Character.LOWERCASE_LETTER, Character.TITLECASE_LETTER,
                 Character.MODIFIER_LETTER, Character.OTHER_LETTER,
                 Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK,
                 Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER,
                 Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
                 Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
                 Character.OTHER_PUNCTUATION,
                 Character.MATH_SYMBOL, Character.CURRENCY_SYMBOL, Character.MODIFIER_SYMBOL, Character.OTHER_SYMBOL -> true;
            default -> false;
        };
    }
}
