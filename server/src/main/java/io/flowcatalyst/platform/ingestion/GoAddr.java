package io.flowcatalyst.platform.ingestion;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/// An IP address read and classified exactly as Go's `net/netip` does, for
/// the source address guard (`docs/spec/ingestion.md` §4.3). Never
/// [java.net.InetAddress]: that resolves names, reads `127.1` and octal or
/// hexadecimal forms as addresses, and formats IPv6 uncompressed. Here an
/// IPv4 address is exactly four decimal fields with no leading zero, an IPv6
/// one is netip's grammar (one `::`, an embedded IPv4 tail, a non-empty
/// `%zone`), and anything else is not an address.
///
/// @param bytes the sixteen bytes of the address (an IPv4 address in its
///              mapped form `::ffff:a.b.c.d`)
/// @param is4   an IPv4 address (netip's `z4`), not an IPv6 one
/// @param zone  an IPv6 zone, `""` for none
record GoAddr(byte[] bytes, boolean is4, String zone) {

    GoAddr {
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(zone, "zone");
        if (bytes.length != 16) throw new IllegalArgumentException("16 bytes");
        bytes = bytes.clone();
    }

    /// netip's `ParseAddr`: the first `.`, `:` or `%` decides the grammar.
    static Optional<GoAddr> parse(String s) {
        for (int i = 0; i < s.length(); i++) {
            switch (s.charAt(i)) {
                case '.' -> {
                    return parse4(s);
                }
                case ':' -> {
                    return parse6(s);
                }
                case '%' -> {
                    return Optional.empty();
                }
                default -> {
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<GoAddr> parse4(String s) {
        byte[] four = new byte[4];
        if (!fields4(s, 0, s.length(), four)) return Optional.empty();
        return Optional.of(from4(four));
    }

    /// netip's `parseIPv4Fields`: four decimal fields of at most 255, no
    /// leading zero, nothing else.
    private static boolean fields4(String s, int off, int end, byte[] out) {
        int val = 0;
        int pos = 0;
        int digits = 0;
        for (int i = off; i < end; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                if (digits == 1 && val == 0) return false;
                val = val * 10 + (c - '0');
                digits++;
                if (val > 255) return false;
            } else if (c == '.') {
                if (i == off || i == end - 1 || s.charAt(i - 1) == '.') return false;
                if (pos == 3) return false;
                out[pos++] = (byte) val;
                val = 0;
                digits = 0;
            } else {
                return false;
            }
        }
        if (pos < 3) return false;
        out[3] = (byte) val;
        return true;
    }

    /// netip's `parseIPv6`.
    private static Optional<GoAddr> parse6(String in) {
        String s = in;
        String zone = "";
        int pct = s.indexOf('%');
        if (pct >= 0) {
            zone = s.substring(pct + 1);
            s = s.substring(0, pct);
            if (zone.isEmpty()) return Optional.empty();
        }
        byte[] ip = new byte[16];
        int ellipsis = -1;
        int p = 0;
        if (s.length() >= 2 && s.charAt(0) == ':' && s.charAt(1) == ':') {
            ellipsis = 0;
            p = 2;
            if (p == s.length()) return Optional.of(new GoAddr(ip, false, zone));
        }
        int i = 0;
        while (i < 16) {
            int off = 0;
            int acc = 0;
            for (; p + off < s.length(); off++) {
                char c = s.charAt(p + off);
                int d;
                if (c >= '0' && c <= '9') d = c - '0';
                else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
                else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
                else break;
                acc = (acc << 4) + d;
                if (off > 3) return Optional.empty();
                if (acc > 0xFFFF) return Optional.empty();
            }
            if (off == 0) return Optional.empty();
            if (p + off < s.length() && s.charAt(p + off) == '.') {
                if (ellipsis < 0 && i != 12) return Optional.empty();
                if (i + 4 > 16) return Optional.empty();
                byte[] four = new byte[4];
                if (!fields4(s, p, s.length(), four)) return Optional.empty();
                System.arraycopy(four, 0, ip, i, 4);
                p = s.length();
                i += 4;
                break;
            }
            ip[i] = (byte) (acc >> 8);
            ip[i + 1] = (byte) acc;
            i += 2;
            p += off;
            if (p == s.length()) break;
            if (s.charAt(p) != ':') return Optional.empty();
            if (p + 1 == s.length()) return Optional.empty();
            p++;
            if (s.charAt(p) == ':') {
                if (ellipsis >= 0) return Optional.empty();
                ellipsis = i;
                p++;
                if (p == s.length()) break;
            }
        }
        if (p != s.length()) return Optional.empty();
        if (i < 16) {
            if (ellipsis < 0) return Optional.empty();
            int n = 16 - i;
            for (int j = i - 1; j >= ellipsis; j--) {
                ip[j + n] = ip[j];
            }
            Arrays.fill(ip, ellipsis, ellipsis + n, (byte) 0);
        } else if (ellipsis >= 0) {
            return Optional.empty();
        }
        return Optional.of(new GoAddr(ip, false, zone));
    }

    private static GoAddr from4(byte[] four) {
        byte[] b = new byte[16];
        b[10] = (byte) 0xFF;
        b[11] = (byte) 0xFF;
        System.arraycopy(four, 0, b, 12, 4);
        return new GoAddr(b, true, "");
    }

    private int u8(int i) {
        return bytes[i] & 0xFF;
    }

    private int u16(int group) {
        return (u8(2 * group) << 8) | u8(2 * group + 1);
    }

    /// An IPv6 address in `::ffff:0:0/96` (netip's `Is4In6`).
    boolean is4In6() {
        if (is4) return false;
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) return false;
        }
        return u8(10) == 0xFF && u8(11) == 0xFF;
    }

    /// netip's `Unmap`: an IPv4-mapped IPv6 address as the IPv4 address (its zone dropped).
    GoAddr unmap() {
        return is4In6() ? new GoAddr(bytes, true, "") : this;
    }

    /// The address without its zone.
    GoAddr withoutZone() {
        return zone.isEmpty() ? this : new GoAddr(bytes, is4, "");
    }

    /// netip's `IsUnspecified`: `0.0.0.0` or `::` with no zone (`::%eth0` is not).
    boolean isUnspecified() {
        if (!zone.isEmpty()) return false;
        int from = is4 ? 12 : 0;
        if (!is4 && is4In6()) return false;
        for (int i = from; i < 16; i++) {
            if (bytes[i] != 0) return false;
        }
        return true;
    }

    boolean isLoopback() {
        GoAddr a = unmap();
        if (a.is4) return a.u8(12) == 127;
        for (int i = 0; i < 15; i++) {
            if (a.bytes[i] != 0) return false;
        }
        return a.u8(15) == 1;
    }

    boolean isMulticast() {
        GoAddr a = unmap();
        if (a.is4) return (a.u8(12) & 0xF0) == 0xE0;
        return a.u8(0) == 0xFF;
    }

    /// `ff01::/16`; netguard asks for it beside [#isMulticast], which covers it.
    boolean isInterfaceLocalMulticast() {
        return !is4 && !is4In6() && u16(0) == 0xFF01;
    }

    boolean isLinkLocalUnicast() {
        GoAddr a = unmap();
        if (a.is4) return a.u8(12) == 169 && a.u8(13) == 254;
        return (a.u16(0) & 0xFFC0) == 0xFE80;
    }

    boolean isPrivate() {
        GoAddr a = unmap();
        if (a.is4) {
            int o0 = a.u8(12);
            int o1 = a.u8(13);
            return o0 == 10 || (o0 == 172 && (o1 & 0xF0) == 16) || (o0 == 192 && o1 == 168);
        }
        return (a.u8(0) & 0xFE) == 0xFC;
    }

    /// netip's `IsGlobalUnicast`: not the IPv4 broadcast, not unspecified,
    /// loopback, multicast or link-local unicast. Private addresses are global.
    boolean isGlobalUnicast() {
        GoAddr a = unmap();
        if (a.is4) {
            int o0 = a.u8(12), o1 = a.u8(13), o2 = a.u8(14), o3 = a.u8(15);
            if ((o0 | o1 | o2 | o3) == 0) return false;
            if (o0 == 255 && o1 == 255 && o2 == 255 && o3 == 255) return false;
        } else if (a.isUnspecified()) {
            return false;
        }
        return !a.isLoopback() && !a.isMulticast() && !a.isLinkLocalUnicast();
    }

    /// In `100.64.0.0/10` (carrier-grade NAT).
    boolean isCgnat() {
        GoAddr a = unmap();
        return a.is4 && a.u8(12) == 100 && (a.u8(13) & 0xC0) == 64;
    }

    /// netip's `String`: dotted IPv4; `::ffff:a.b.c.d` for a mapped address;
    /// otherwise RFC 5952 (lower-case hex, the first longest run of two or more
    /// zero groups as `::`), then `%zone`.
    @Override
    public String toString() {
        if (is4) {
            return u8(12) + "." + u8(13) + "." + u8(14) + "." + u8(15);
        }
        StringBuilder b = new StringBuilder();
        if (is4In6()) {
            b.append("::ffff:").append(u8(12)).append('.').append(u8(13)).append('.').append(u8(14)).append('.').append(u8(15));
        } else {
            int zeroStart = -1;
            int zeroEnd = -1;
            for (int i = 0; i < 8; i++) {
                int j = i;
                while (j < 8 && u16(j) == 0) j++;
                if (j - i >= 2 && j - i > zeroEnd - zeroStart) {
                    zeroStart = i;
                    zeroEnd = j;
                }
            }
            for (int i = 0; i < 8; i++) {
                if (i == zeroStart) {
                    b.append("::");
                    i = zeroEnd;
                    if (i >= 8) break;
                } else if (i > 0) {
                    b.append(':');
                }
                b.append(Integer.toHexString(u16(i)));
            }
        }
        if (!zone.isEmpty()) b.append('%').append(zone);
        return b.toString();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof GoAddr(byte[] b, boolean four, String z) && Arrays.equals(bytes, b) && is4 == four && zone.equals(z);
    }

    @Override
    public int hashCode() {
        return Objects.hash(Arrays.hashCode(bytes), is4, zone);
    }
}
