package io.flowcatalyst.platform.ingestion;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/// A URL read as Go's `net/url.Parse` reads it (Go 1.27, strict colons for
/// http and https), for the checks of a definition's addresses
/// (`docs/spec/ingestion.md` §4.2, §4.3). [java.net.URI] answers differently
/// on exactly the inputs that matter here: a login in the authority, a
/// percent-escape in a host, a bracketed address with a zone, a path with
/// `..` segments. Only what the checks read is kept.
///
/// @param scheme   lower-cased; `""` for none
/// @param hasUser  the authority carried a login (`user@` or `user:pw@`)
/// @param host     the host and port as Go keeps them (unescaped, brackets kept)
/// @param path     the unescaped path
/// @param rawPath  the path as written, when it differs from Go's default escaping of [#path]; `""` otherwise
/// @param opaque   the rest of a rootless URL (`mailto:x`); `""` otherwise
/// @param fragment the unescaped fragment; `""` for none
record GoUrl(String scheme, boolean hasUser, String host, String path, String rawPath, String opaque, String fragment) {

    private static final int PATH = 1;
    private static final int PATH_SEGMENT = 2;
    private static final int HOST = 4;
    private static final int ZONE = 8;
    private static final int USER_PASSWORD = 16;
    private static final int QUERY_COMPONENT = 32;
    private static final int FRAGMENT = 64;

    /// Go's `url.Parse`; empty where Go answers an error.
    static Optional<GoUrl> parse(String raw) {
        byte[] all = raw.getBytes(StandardCharsets.UTF_8);
        int hash = indexOf(all, (byte) '#', 0);
        byte[] u = hash < 0 ? all : slice(all, 0, hash);
        byte[] frag = hash < 0 ? new byte[0] : slice(all, hash + 1, all.length);
        GoUrl url = parseNoFragment(u);
        if (url == null) return Optional.empty();
        if (frag.length == 0) return Optional.of(url);
        byte[] f = unescape(frag, FRAGMENT);
        if (f == null) return Optional.empty();
        return Optional.of(new GoUrl(url.scheme, url.hasUser, url.host, url.path, url.rawPath, url.opaque, text(f)));
    }

    /// Go's `Hostname`: the host without its port and without brackets.
    String hostname() {
        String h = host;
        int colon = h.lastIndexOf(':');
        if (colon >= 0 && validOptionalPort(h.substring(colon))) {
            h = h.substring(0, colon);
        }
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return h;
    }

    /// Go's `EscapedPath`.
    String escapedPath() {
        if (!rawPath.isEmpty()) {
            byte[] rp = rawPath.getBytes(StandardCharsets.UTF_8);
            if (validEncoded(rp, PATH)) {
                byte[] p = unescape(rp, PATH);
                if (p != null && text(p).equals(path)) return rawPath;
            }
        }
        if (path.equals("*")) return "*";
        return escape(path.getBytes(StandardCharsets.UTF_8), PATH);
    }

    private static GoUrl parseNoFragment(byte[] raw) {
        for (byte b : raw) {
            if ((b & 0xFF) < 0x20 || b == 0x7F) return null;
        }
        if (raw.length == 1 && raw[0] == '*') return new GoUrl("", false, "", "*", "", "", "");
        // getScheme
        String scheme = "";
        byte[] rest = raw;
        for (int i = 0; i < raw.length; i++) {
            int c = raw[i] & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                continue;
            }
            if ((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.') {
                if (i == 0) break;
                continue;
            }
            if (c == ':') {
                if (i == 0) return null; // missing protocol scheme
                scheme = text(slice(raw, 0, i)).toLowerCase(java.util.Locale.ROOT);
                rest = slice(raw, i + 1, raw.length);
            }
            break;
        }
        int questions = 0;
        for (byte b : rest) {
            if (b == '?') questions++;
        }
        if (rest.length > 0 && rest[rest.length - 1] == '?' && questions == 1) {
            rest = slice(rest, 0, rest.length - 1);
        } else {
            int q = indexOf(rest, (byte) '?', 0);
            if (q >= 0) rest = slice(rest, 0, q);
        }
        boolean slashed = rest.length > 0 && rest[0] == '/';
        if (!slashed) {
            if (!scheme.isEmpty()) {
                return new GoUrl(scheme, false, "", "", "", text(rest), "");
            }
            int slash = indexOf(rest, (byte) '/', 0);
            byte[] segment = slash < 0 ? rest : slice(rest, 0, slash);
            if (indexOf(segment, (byte) ':', 0) >= 0) return null;
        }
        boolean hasUser = false;
        String host = "";
        boolean doubleSlash = rest.length >= 2 && rest[0] == '/' && rest[1] == '/';
        boolean tripleSlash = rest.length >= 3 && doubleSlash && rest[2] == '/';
        if ((!scheme.isEmpty() || !tripleSlash) && doubleSlash) {
            byte[] authority = slice(rest, 2, rest.length);
            rest = new byte[0];
            int slash = indexOf(authority, (byte) '/', 0);
            if (slash >= 0) {
                rest = slice(authority, slash, authority.length);
                authority = slice(authority, 0, slash);
            }
            int at = lastIndexOf(authority, (byte) '@');
            String h = parseHost(scheme, at < 0 ? authority : slice(authority, at + 1, authority.length));
            if (h == null) return null;
            host = h;
            if (at >= 0) {
                byte[] userinfo = slice(authority, 0, at);
                if (!validUserinfo(userinfo)) return null;
                int colon = indexOf(userinfo, (byte) ':', 0);
                if (colon < 0) {
                    if (unescape(userinfo, USER_PASSWORD) == null) return null;
                } else {
                    if (unescape(slice(userinfo, 0, colon), USER_PASSWORD) == null) return null;
                    if (unescape(slice(userinfo, colon + 1, userinfo.length), USER_PASSWORD) == null) return null;
                }
                hasUser = true;
            }
        }
        byte[] path = unescape(rest, PATH);
        if (path == null) return null;
        String escaped = escape(path, PATH);
        String restText = text(rest);
        return new GoUrl(scheme, hasUser, host, text(path), restText.equals(escaped) ? "" : restText, "", "");
    }

    private static String parseHost(String scheme, byte[] host) {
        int open = lastIndexOf(host, (byte) '[');
        if (open > 0) return null; // invalid IP-literal
        if (open == 0) {
            int close = lastIndexOf(host, (byte) ']');
            if (close < 0) return null;
            byte[] colonPort = slice(host, close + 1, host.length);
            if (!validOptionalPort(text(colonPort))) return null;
            byte[] port = unescape(colonPort, HOST);
            if (port == null) return null;
            byte[] name = slice(host, 1, close);
            byte[] unescapedName;
            int zone = indexOf3(name, (byte) '%', (byte) '2', (byte) '5');
            if (zone >= 0) {
                byte[] part = unescape(slice(name, 0, zone), HOST);
                if (part == null) return null;
                byte[] zonePart = unescape(slice(name, zone, name.length), ZONE);
                if (zonePart == null) return null;
                unescapedName = concat(part, zonePart);
            } else {
                unescapedName = unescape(name, HOST);
                if (unescapedName == null) return null;
            }
            Optional<GoAddr> addr = GoAddr.parse(text(unescapedName));
            if (addr.isEmpty() || addr.get().is4()) return null;
            return "[" + text(unescapedName) + "]" + text(port);
        }
        int first = indexOf(host, (byte) ':', 0);
        if (first >= 0) {
            int last = lastIndexOf(host, (byte) ':');
            int i = first;
            // Strict colons (Go 1.26 and later, urlstrictcolons=1): only for http and https
            // must the port follow the first colon; any other scheme takes the last.
            if (last != first && !(scheme.equals("http") || scheme.equals("https"))) {
                i = last;
            }
            if (!validOptionalPort(text(slice(host, i, host.length)))) return null;
        }
        byte[] h = unescape(host, HOST);
        return h == null ? null : text(h);
    }

    private static boolean validOptionalPort(String port) {
        if (port.isEmpty()) return true;
        if (port.charAt(0) != ':') return false;
        for (int i = 1; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean validUserinfo(byte[] s) {
        String t = text(s);
        for (int i = 0; i < t.length(); ) {
            int r = t.codePointAt(i);
            i += Character.charCount(r);
            if ((r >= 'A' && r <= 'Z') || (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9')) continue;
            switch (r) {
                case '-', '.', '_', ':', '~', '!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=', '%', '@' -> {
                }
                default -> {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isHex(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static int unhex(int c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        return c - 'A' + 10;
    }

    /// Go's `unescape`; `null` where Go answers an error.
    private static byte[] unescape(byte[] s, int mode) {
        for (int i = 0; i < s.length; ) {
            int c = s[i] & 0xFF;
            if (c == '%') {
                if (i + 2 >= s.length || !isHex(s[i + 1] & 0xFF) || !isHex(s[i + 2] & 0xFF)) return null;
                boolean pct25 = s[i + 1] == '2' && s[i + 2] == '5';
                if (mode == HOST && unhex(s[i + 1] & 0xFF) < 8 && !pct25) return null;
                if (mode == ZONE) {
                    int v = unhex(s[i + 1] & 0xFF) << 4 | unhex(s[i + 2] & 0xFF);
                    if (!pct25 && v != ' ' && shouldEscape(v, HOST)) return null;
                }
                i += 3;
            } else {
                if ((mode == HOST || mode == ZONE) && c < 0x80 && shouldEscape(c, mode)) return null;
                i++;
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length);
        for (int i = 0; i < s.length; i++) {
            int c = s[i] & 0xFF;
            if (c == '%') {
                out.write(unhex(s[i + 1] & 0xFF) << 4 | unhex(s[i + 2] & 0xFF));
                i += 2;
            } else if (c == '+' && mode == QUERY_COMPONENT) {
                out.write(' ');
            } else {
                out.write(c);
            }
        }
        return out.toByteArray();
    }

    private static String escape(byte[] s, int mode) {
        StringBuilder b = new StringBuilder(s.length);
        boolean any = false;
        for (byte x : s) {
            if (shouldEscape(x & 0xFF, mode)) {
                any = true;
                break;
            }
        }
        if (!any) return text(s);
        for (byte x : s) {
            int c = x & 0xFF;
            if (c == ' ' && mode == QUERY_COMPONENT) {
                b.append('+');
            } else if (shouldEscape(c, mode)) {
                b.append('%').append("0123456789ABCDEF".charAt(c >> 4)).append("0123456789ABCDEF".charAt(c & 15));
            } else {
                b.append((char) c);
            }
        }
        return b.toString();
    }

    private static boolean validEncoded(byte[] s, int mode) {
        for (byte x : s) {
            int c = x & 0xFF;
            switch (c) {
                case '!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=', ':', '@', '[', ']', '%' -> {
                }
                default -> {
                    if (shouldEscape(c, mode)) return false;
                }
            }
        }
        return true;
    }

    /// Go's `shouldEscape` (`net/url`'s `gen_encoding_table.go`).
    private static boolean shouldEscape(int c, int mode) {
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) return false;
        if (mode == HOST || mode == ZONE) {
            switch (c) {
                case '!', '$', '&', '\'', '(', ')', '*', '+', ',', ';', '=', ':', '[', ']', '<', '>', '"' -> {
                    return false;
                }
                default -> {
                }
            }
        }
        switch (c) {
            case '-', '_', '.', '~' -> {
                return false;
            }
            case '$', '&', '+', ',', '/', ':', ';', '=', '?', '@' -> {
                switch (mode) {
                    case PATH:
                        return c == '?';
                    case PATH_SEGMENT:
                        return c == '/' || c == ';' || c == ',' || c == '?';
                    case USER_PASSWORD:
                        return c == '@' || c == '/' || c == '?' || c == ':';
                    case QUERY_COMPONENT:
                        return true;
                    case FRAGMENT:
                        return false;
                    default:
                        break;
                }
            }
            default -> {
            }
        }
        if (mode == FRAGMENT) {
            switch (c) {
                case '!', '(', ')', '*' -> {
                    return false;
                }
                default -> {
                }
            }
        }
        return true;
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private static byte[] slice(byte[] b, int from, int to) {
        return java.util.Arrays.copyOfRange(b, from, to);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static int indexOf(byte[] b, byte x, int from) {
        for (int i = from; i < b.length; i++) {
            if (b[i] == x) return i;
        }
        return -1;
    }

    private static int lastIndexOf(byte[] b, byte x) {
        for (int i = b.length - 1; i >= 0; i--) {
            if (b[i] == x) return i;
        }
        return -1;
    }

    private static int indexOf3(byte[] b, byte x, byte y, byte z) {
        for (int i = 0; i + 2 < b.length; i++) {
            if (b[i] == x && b[i + 1] == y && b[i + 2] == z) return i;
        }
        return -1;
    }
}
