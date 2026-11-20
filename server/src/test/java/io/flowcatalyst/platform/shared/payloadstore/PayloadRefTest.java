package io.flowcatalyst.platform.shared.payloadstore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.err;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static org.assertj.core.api.Assertions.assertThat;

/// [PayloadRef]: the stored form round-trips, and the parser refuses everything that is
/// not exactly what [PayloadRef#stored()] writes (Go hand-off section 3). Rules pinned as a
/// table: each row names the rule it breaks.
class PayloadRefTest {

    @Test
    void roundTrip() {
        var r = new PayloadRef("v1/clt_0ABCDEFGHJKMN/2026-11-20/0ABCDEFGHJKMN", 12345, 678, PayloadCodec.ZSTD, 0x0a1b2c3d);
        assertThat(r.stored()).isEqualTo("v1:v1/clt_0ABCDEFGHJKMN/2026-11-20/0ABCDEFGHJKMN:12345:678:zstd:0a1b2c3d");
        assertThat(ok(PayloadRef.parse(r.stored()))).isEqualTo(r);

        var zero = new PayloadRef("v1/_/2026-01-01/X", 0, 1, PayloadCodec.NONE, 0);
        assertThat(zero.stored()).isEqualTo("v1:v1/_/2026-01-01/X:0:1:none:00000000");
        assertThat(ok(PayloadRef.parse(zero.stored()))).isEqualTo(zero);

        // The checksum is 32 unsigned bits: the top bit set round-trips too.
        var high = new PayloadRef("k", Long.MAX_VALUE - 1, 1, PayloadCodec.ZSTD, 0xffffffff);
        assertThat(high.stored()).isEqualTo("v1:k:9223372036854775806:1:zstd:ffffffff");
        assertThat(ok(PayloadRef.parse(high.stored()))).isEqualTo(high);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', textBlock = """
            fields          | ''
            fields          | v1:k:0:1:zstd
            fields          | v1:k:0:1:zstd:00000000:x
            fields          | v1:a:b:0:1:zstd:00000000
            version         | v2:k:0:1:zstd:00000000
            version         | V1:k:0:1:zstd:00000000
            key             | v1::0:1:zstd:00000000
            key             | v1:/k:0:1:zstd:00000000
            key             | v1:k/:0:1:zstd:00000000
            key             | v1:a//b:0:1:zstd:00000000
            key             | v1:a/../b:0:1:zstd:00000000
            key             | v1:a/./b:0:1:zstd:00000000
            key             | v1:a b:0:1:zstd:00000000
            key             | v1:a\\b:0:1:zstd:00000000
            key             | v1:é:0:1:zstd:00000000
            offset          | v1:k:-1:1:zstd:00000000
            offset          | v1:k:+1:1:zstd:00000000
            offset          | v1:k:01:1:zstd:00000000
            offset          | v1:k::1:zstd:00000000
            offset          | v1:k:0x1:1:zstd:00000000
            offset          | v1:k:9223372036854775808:1:zstd:00000000
            offset          | v1:k:00000000000000000001:1:zstd:00000000
            length          | v1:k:0:0:zstd:00000000
            length          | v1:k:0:010:zstd:00000000
            length          | v1:k:0:-5:zstd:00000000
            range overflow  | v1:k:9223372036854775807:1:zstd:00000000
            codec           | v1:k:0:1:gzip:00000000
            codec           | v1:k:0:1:ZSTD:00000000
            codec           | v1:k:0:1: zstd:00000000
            crc             | v1:k:0:1:zstd:0000000
            crc             | v1:k:0:1:zstd:000000000
            crc             | v1:k:0:1:zstd:0000000A
            crc             | v1:k:0:1:zstd:0000000g
            crc             | v1:k:0:1:zstd:+0000000
            """)
    void refusesMalformed(String rule, String stored) {
        assertThat(err(PayloadRef.parse(stored)).reason()).as(rule).startsWith("malformed payload reference");
    }

    @Test
    void keyLengthIsBounded() {
        String atMax = "a".repeat(PayloadKeys.MAX_KEY_LENGTH);
        assertThat(ok(PayloadRef.parse("v1:" + atMax + ":0:1:zstd:00000000")).key()).isEqualTo(atMax);
        assertThat(err(PayloadRef.parse("v1:" + atMax + "a:0:1:zstd:00000000")).reason()).contains("key length");
        // The largest range that does not overflow.
        assertThat(ok(PayloadRef.parse("v1:k:9223372036854775806:1:zstd:00000000")).offset()).isEqualTo(Long.MAX_VALUE - 1);
    }

    @Test
    void codecNamesAreExact() {
        assertThat(PayloadCodec.parse("zstd")).contains(PayloadCodec.ZSTD);
        assertThat(PayloadCodec.parse("none")).contains(PayloadCodec.NONE);
        for (String bad : new String[] {"", "ZSTD", " zstd", "gzip", "None", null}) {
            assertThat(PayloadCodec.parse(bad)).as(String.valueOf(bad)).isEmpty();
        }
    }

    @Test
    void clientSegmentKeepsAPlainIdAndOtherwiseUnderscore() {
        assertThat(PayloadKeys.clientSegment("clt_0ABCDEFGHJKMN")).isEqualTo("clt_0ABCDEFGHJKMN");
        assertThat(PayloadKeys.clientSegment("a-b_C9")).isEqualTo("a-b_C9");
        assertThat(PayloadKeys.clientSegment("x".repeat(64))).isEqualTo("x".repeat(64));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "..", ".", "a/b", "a:b", "a b", "a.b", "é",
            "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"})
    void clientSegmentFallsBackForAnIdThatCannotBeASegment(String unsafe) {
        assertThat(PayloadKeys.clientSegment(unsafe)).isEqualTo("_");
    }

    @Test
    void clientSegmentOfNoClientIsUnderscore() {
        assertThat(PayloadKeys.clientSegment(null)).isEqualTo("_");
    }
}
