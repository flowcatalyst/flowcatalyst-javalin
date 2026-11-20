package io.flowcatalyst.platform.shared.payloadstore;

import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import io.flowcatalyst.platform.shared.Failures;
import io.flowcatalyst.sdk.result.Result;

import java.util.Arrays;
import java.util.Optional;

/// How an offloaded payload's bytes are kept in its segment (Go hand-off
/// `docs/java-handoff-2026-11-20-payload-table.md` section 4.3). A closed set; each
/// reference records its own, so changing `FC_PAYLOAD_CODEC` leaves stored payloads
/// readable.
///
/// The wire spelling ([#wireName()]) is lower case and exact; [#parse] refuses anything
/// else, case and surrounding space included, because a reference that does not read
/// back exactly as written is malformed.
public enum PayloadCodec {

    /// Each payload compressed on its own as one standard zstd frame. Written with the
    /// pure-Java codec of aircompressor at its default level (3); the level is not part
    /// of the contract, any conforming frame is valid.
    ZSTD("zstd"),
    /// The payload's bytes as sent.
    NONE("none");

    private final String wireName;

    PayloadCodec(String wireName) {
        this.wireName = wireName;
    }

    /// The codec's name in a reference and in `FC_PAYLOAD_CODEC`.
    public String wireName() {
        return wireName;
    }

    /// The codec named exactly `s`, or empty.
    public static Optional<PayloadCodec> parse(String s) {
        if (s == null) {
            return Optional.empty();
        }
        return Arrays.stream(values()).filter(c -> c.wireName.equals(s)).findFirst();
    }

    /// `payload` as this codec stores it: one zstd frame, or the bytes themselves.
    byte[] encode(byte[] payload) {
        return switch (this) {
            case ZSTD -> {
                var compressor = new ZstdJavaCompressor();
                byte[] out = new byte[compressor.maxCompressedLength(payload.length)];
                int n = compressor.compress(payload, 0, payload.length, out, 0, out.length);
                yield Arrays.copyOf(out, n);
            }
            case NONE -> payload.clone();
        };
    }

    /// Why stored bytes did not decode to the payload their row records. The reason
    /// names the failure only, never payload bytes.
    public record Undecodable(String reason) {
    }

    /// `stored`, which this codec produced, decoded into exactly `size` bytes. The
    /// decoder never produces more than `size` bytes, whatever a frame claims: its output
    /// buffer is exactly `size` long and a frame that would run past it is refused, so a
    /// corrupt or forged object cannot make it allocate without limit. A frame that
    /// decodes to fewer bytes is refused too.
    Result<byte[], Undecodable> decode(byte[] stored, int size) {
        if (size < 0) {
            return Result.err(new Undecodable("negative size " + size));
        }
        return switch (this) {
            case ZSTD -> {
                byte[] out = new byte[size];
                int n;
                try {
                    n = new ZstdJavaDecompressor().decompress(stored, 0, stored.length, out, 0, out.length);
                } catch (RuntimeException e) {
                    // MalformedInputException for a damaged frame or one that decodes past
                    // `size`; any other runtime failure of the decoder on foreign bytes is
                    // the same verdict.
                    yield Result.err(new Undecodable("zstd: " + Failures.describe(e)));
                }
                if (n != size) {
                    yield Result.err(new Undecodable(
                            "decoded size does not match the stored size: " + n + " bytes, want " + size));
                }
                yield Result.ok(out);
            }
            case NONE -> stored.length == size
                    ? Result.ok(stored.clone())
                    : Result.err(new Undecodable(
                            "decoded size does not match the stored size: " + stored.length + " bytes, want " + size));
        };
    }
}
