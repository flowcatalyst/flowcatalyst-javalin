package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.sdk.result.Result;

import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/// Where an offloaded payload is (Go hand-off section 3): `length` bytes at `offset` in
/// the object `key` of the payload store, kept with `codec`, whose CRC-32C (Castagnoli,
/// as [java.util.zip.CRC32C]) is `crc32c`. Its stored form, in `msg_payloads.ref`, is
///
/// ```
/// v1:<key>:<offset>:<length>:<codec>:<crc32c>
/// ```
///
/// with offset and length in canonical decimal and the checksum of the **stored**
/// (compressed) bytes as eight lower-case hex digits. The bucket and prefix of the store
/// are not in it: they are the deployment's configuration, so a bucket can be renamed or
/// copied without touching rows.
///
/// This is a storage contract between implementations sharing one database and one
/// store: [#parse] refuses anything that is not exactly what [#stored()] writes.
public record PayloadRef(String key, long offset, long length, PayloadCodec codec, int crc32c) {

    public PayloadRef {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(codec, "codec");
    }

    /// Why a stored reference is not one. A malformed reference is read as a missing
    /// payload.
    public record Malformed(String reason) {
    }

    /// The reference's stored form.
    public String stored() {
        return PayloadKeys.VERSION + ":" + key + ":" + offset + ":" + length + ":" + codec.wireName() + ":"
                + String.format(Locale.ROOT, "%08x", crc32c);
    }

    /// Reads the stored form of a reference, refusing anything that is not exactly what
    /// [#stored()] writes: a field count other than six, another version, a key outside
    /// the grammar of [PayloadKeys], an offset or length that is not canonical decimal (no
    /// sign, no leading zero but `0` itself, at most 19 digits, within a signed 64-bit
    /// integer), an empty range, a range whose end overflows, an unknown codec, or a
    /// checksum that is not eight lower-case hex digits.
    public static Result<PayloadRef, Malformed> parse(String s) {
        if (s == null) {
            return malformed("no reference");
        }
        String[] parts = s.split(":", -1);
        if (parts.length != 6) {
            return malformed(parts.length + " fields, want 6");
        }
        if (!PayloadKeys.VERSION.equals(parts[0])) {
            return malformed("version \"" + parts[0] + "\", want " + PayloadKeys.VERSION);
        }
        var keyProblem = PayloadKeys.problem(parts[1]);
        if (keyProblem.isPresent()) {
            return malformed(keyProblem.get());
        }
        long offset = canonicalDecimal(parts[2]);
        if (offset < 0) {
            return malformed("offset \"" + parts[2] + "\"");
        }
        long length = canonicalDecimal(parts[3]);
        if (length <= 0) {
            return malformed("length \"" + parts[3] + "\"");
        }
        if (offset > Long.MAX_VALUE - length) {
            return malformed("range overflows");
        }
        var codec = PayloadCodec.parse(parts[4]);
        if (codec.isEmpty()) {
            return malformed("unknown codec \"" + parts[4] + "\": zstd or none");
        }
        if (!isLowerHex8(parts[5])) {
            return malformed("checksum \"" + parts[5] + "\"");
        }
        int crc = (int) HexFormat.fromHexDigitsToLong(parts[5]);
        return Result.ok(new PayloadRef(parts[1], offset, length, codec.get(), crc));
    }

    private static Result<PayloadRef, Malformed> malformed(String reason) {
        return Result.err(new Malformed("malformed payload reference: " + reason));
    }

    /// A non-negative `long` in canonical decimal, or -1.
    private static long canonicalDecimal(String s) {
        if (s.isEmpty() || s.length() > 19 || (s.length() > 1 && s.charAt(0) == '0')) {
            return -1;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException _) {
            return -1; // 19 digits past Long.MAX_VALUE
        }
    }

    private static boolean isLowerHex8(String s) {
        if (s.length() != 8) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) {
                return false;
            }
        }
        return true;
    }
}
