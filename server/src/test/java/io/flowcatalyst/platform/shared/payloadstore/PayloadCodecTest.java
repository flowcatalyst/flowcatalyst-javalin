package io.flowcatalyst.platform.shared.payloadstore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.err;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static org.assertj.core.api.Assertions.assertThat;

/// [PayloadCodec]: each codec round-trips, zstd writes a standard frame that compresses,
/// and decoding is bounded by the size the row records (Go hand-off section 4.4 step 8).
class PayloadCodecTest {

    private static byte[] document() {
        return "{\"order\":\"SO-1001\",\"lines\":[{\"sku\":\"A\",\"qty\":3}]}".repeat(200).getBytes(StandardCharsets.UTF_8);
    }

    @ParameterizedTest
    @EnumSource(PayloadCodec.class)
    void roundTrip(PayloadCodec codec) {
        byte[] payload = document();
        byte[] stored = codec.encode(payload);
        assertThat(ok(codec.decode(stored, payload.length))).isEqualTo(payload);
        switch (codec) {
            case ZSTD -> {
                assertThat(stored.length).as("compresses").isLessThan(payload.length);
                assertThat(stored).as("a zstd frame starts with its magic number")
                        .startsWith((byte) 0x28, (byte) 0xb5, (byte) 0x2f, (byte) 0xfd);
            }
            case NONE -> assertThat(stored).isEqualTo(payload);
        }
    }

    @Test
    void emptyPayloadRoundTrips() {
        for (PayloadCodec codec : PayloadCodec.values()) {
            assertThat(ok(codec.decode(codec.encode(new byte[0]), 0))).as(codec.name()).isEmpty();
        }
    }

    @Test
    void zstdDecodeOfOneByteLessOrMoreThanTheFrameHoldsIsRefused() {
        byte[] payload = "x".repeat(10_000).getBytes(StandardCharsets.UTF_8);
        byte[] stored = PayloadCodec.ZSTD.encode(payload);
        assertThat(err(PayloadCodec.ZSTD.decode(stored, payload.length - 1)).reason()).as("one byte less").isNotBlank();
        assertThat(err(PayloadCodec.ZSTD.decode(stored, payload.length + 1)).reason()).as("one byte more")
                .contains("decoded size does not match");
    }

    /// A frame that does not state its size (a streamed one, which a corrupt or forged
    /// object could be) is stopped by the output bound alone: 16 MiB of RLE blocks must not
    /// be decoded into a 1000-byte payload.
    @Test
    void zstdDecodeIsBoundedEvenWhenTheFrameStatesNoSize() {
        byte[] frame = rleFrame(128);
        assertThat(frame.length).as("a tiny frame claiming 16 MiB").isLessThan(1_000);
        var why = err(PayloadCodec.ZSTD.decode(frame, 1000));
        assertThat(why.reason()).startsWith("zstd:");
        // Sanity: the same frame is a valid one, decoding to exactly 16 MiB when allowed.
        assertThat(ok(PayloadCodec.ZSTD.decode(frame, 16 << 20))).hasSize(16 << 20);
    }

    @Test
    void notAZstdFrameIsRefused() {
        assertThat(err(PayloadCodec.ZSTD.decode("not zstd".getBytes(StandardCharsets.UTF_8), 8)).reason()).startsWith("zstd:");
    }

    @Test
    void noneRequiresTheLengthToBeTheSize() {
        assertThat(err(PayloadCodec.NONE.decode("abc".getBytes(StandardCharsets.UTF_8), 4)).reason())
                .contains("decoded size does not match");
        assertThat(err(PayloadCodec.NONE.decode("abc".getBytes(StandardCharsets.UTF_8), 2)).reason())
                .contains("decoded size does not match");
    }

    /// A zstd frame with no content size and no checksum (frame header byte 0, window
    /// descriptor 2 MiB) holding `blocks` RLE blocks of 128 KiB of zeros each: what a
    /// streaming encoder could write, built by hand so the test needs no second encoder.
    static byte[] rleFrame(int blocks) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] {(byte) 0x28, (byte) 0xb5, (byte) 0x2f, (byte) 0xfd});
        out.write(0x00); // frame header descriptor: no size, not single segment, no checksum
        out.write(0x58); // window descriptor: exponent 11, so 2^(10+11) = 2 MiB
        int blockSize = 128 * 1024;
        for (int i = 0; i < blocks; i++) {
            int last = i == blocks - 1 ? 1 : 0;
            int header = (blockSize << 3) | (1 << 1) | last; // block type 1 = RLE
            out.write(header & 0xff);
            out.write((header >> 8) & 0xff);
            out.write((header >> 16) & 0xff);
            out.write(0x00); // the repeated byte
        }
        return out.toByteArray();
    }
}
