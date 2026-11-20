package io.flowcatalyst.platform.ingest;

import io.flowcatalyst.platform.shared.json.Json;
import tools.jackson.core.JacksonException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/// The bytes of a member of a JSON request body exactly as the producer sent them
/// (payload-store spec, "Writers"): what the payload table stores for an event's data. A
/// parsed tree would lose the spacing, the spelling of numbers and a repeated key, so the
/// writers take the member's bytes from the body itself.
///
/// The body has already been parsed into the request's record by the platform mapper, so
/// it is known to be JSON; this only finds where a member's value starts and ends. It
/// reads the bytes as they arrived and never decodes them: a multi-byte UTF-8 sequence
/// (or an invalid one, which the payload service then refuses as not text) is never one
/// of the ASCII bytes that delimit JSON. A member named twice is read as the mapper reads
/// it: the last one wins.
public final class RawJsonMembers {

    private RawJsonMembers() {
    }

    /// The bytes of the value of `name` in the body's top-level object; `null` when the
    /// body is not an object or has no such member.
    ///
    /// @throws IllegalArgumentException when the body is not JSON
    public static byte[] member(byte[] body, String name) {
        var s = new Scanner(body);
        s.skipBomAndSpace();
        Span span = s.objectMember(name);
        return span == null ? null : span.bytes(body);
    }

    /// For each element of the array that is the value of `array` in the body's top-level
    /// object, in order: the bytes of its member `name`, or `null` when the element is not
    /// an object or has no such member. Empty when the body has no such array.
    ///
    /// @throws IllegalArgumentException when the body is not JSON
    public static List<byte[]> eachMember(byte[] body, String array, String name) {
        var s = new Scanner(body);
        s.skipBomAndSpace();
        Span items = s.objectMember(array);
        var out = new ArrayList<byte[]>();
        if (items == null || body[items.start()] != '[') {
            return out;
        }
        var a = new Scanner(body, items.start());
        a.expect('[');
        a.skipSpace();
        if (a.peek() == ']') {
            return out;
        }
        while (true) {
            a.skipSpace();
            if (a.peek() == '{') {
                Span member = a.objectMember(name);
                out.add(member == null ? null : member.bytes(body));
            } else {
                a.skipValue();
                out.add(null);
            }
            a.skipSpace();
            byte next = a.next();
            if (next == ']') {
                return out;
            }
            if (next != ',') {
                throw a.malformed();
            }
        }
    }

    /// The value at `[start, end)` of the body.
    private record Span(int start, int end) {
        byte[] bytes(byte[] body) {
            return Arrays.copyOfRange(body, start, end);
        }
    }

    /// A cursor over the body's bytes.
    private static final class Scanner {
        private final byte[] b;
        private int i;

        Scanner(byte[] b) {
            this(b, 0);
        }

        Scanner(byte[] b, int start) {
            this.b = b;
            this.i = start;
        }

        IllegalArgumentException malformed() {
            return new IllegalArgumentException("request body is not JSON at byte " + i);
        }

        byte peek() {
            if (i >= b.length) {
                throw malformed();
            }
            return b[i];
        }

        byte next() {
            byte c = peek();
            i++;
            return c;
        }

        void expect(char c) {
            if (next() != c) {
                i--;
                throw malformed();
            }
        }

        void skipBomAndSpace() {
            if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) {
                i = 3;
            }
            skipSpace();
        }

        /// JSON's insignificant whitespace (RFC 8259 section 2).
        void skipSpace() {
            while (i < b.length && (b[i] == ' ' || b[i] == '\t' || b[i] == '\n' || b[i] == '\r')) {
                i++;
            }
        }

        /// At an object: the span of the value of its last member named `name`, or
        /// `null`; leaves the cursor after the object. At any other value: skips it and
        /// answers `null`.
        Span objectMember(String name) {
            if (peek() != '{') {
                skipValue();
                return null;
            }
            i++;
            Span found = null;
            skipSpace();
            if (peek() == '}') {
                i++;
                return null;
            }
            while (true) {
                skipSpace();
                int keyStart = i;
                skipString();
                String key = key(keyStart, i);
                skipSpace();
                expect(':');
                skipSpace();
                int valueStart = i;
                skipValue();
                if (key.equals(name)) {
                    found = new Span(valueStart, i);
                }
                skipSpace();
                byte next = next();
                if (next == '}') {
                    return found;
                }
                if (next != ',') {
                    i--;
                    throw malformed();
                }
            }
        }

        /// The member name of the string at `[start, end)`, quotes included: its bytes as
        /// UTF-8, or, when it holds an escape, the string the mapper reads.
        private String key(int start, int end) {
            boolean escaped = false;
            for (int k = start + 1; k < end - 1; k++) {
                if (b[k] == '\\') {
                    escaped = true;
                    break;
                }
            }
            if (!escaped) {
                return new String(b, start + 1, end - start - 2, StandardCharsets.UTF_8);
            }
            try {
                return Json.MAPPER.readValue(new String(b, start, end - start, StandardCharsets.UTF_8), String.class);
            } catch (JacksonException e) {
                throw new IllegalArgumentException("request body has a malformed member name at byte " + start, e);
            }
        }

        void skipString() {
            expect('"');
            while (true) {
                byte c = next();
                if (c == '\\') {
                    next();
                } else if (c == '"') {
                    return;
                }
            }
        }

        /// Skips one value: a string, an object or array (to its matching close), or a
        /// number or literal (to the next delimiter).
        void skipValue() {
            byte c = peek();
            if (c == '"') {
                skipString();
                return;
            }
            if (c == '{' || c == '[') {
                int depth = 0;
                while (true) {
                    byte d = peek();
                    if (d == '"') {
                        skipString();
                        continue;
                    }
                    i++;
                    if (d == '{' || d == '[') {
                        depth++;
                    } else if (d == '}' || d == ']') {
                        depth--;
                        if (depth == 0) {
                            return;
                        }
                    }
                }
            }
            int start = i;
            while (i < b.length) {
                byte d = b[i];
                if (d == ',' || d == '}' || d == ']' || d == ' ' || d == '\t' || d == '\n' || d == '\r') {
                    break;
                }
                i++;
            }
            if (i == start) {
                throw malformed();
            }
        }
    }
}
