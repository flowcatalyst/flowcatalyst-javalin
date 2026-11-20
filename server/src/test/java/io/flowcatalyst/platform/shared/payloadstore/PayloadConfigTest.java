package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.server.EnvReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static io.flowcatalyst.platform.shared.payloadstore.PayloadConfig.DEFAULT_INLINE_MAX_BYTES;
import static io.flowcatalyst.platform.shared.payloadstore.PayloadConfig.DEFAULT_INGEST_BATCH_MAX_BYTES;
import static io.flowcatalyst.platform.shared.payloadstore.PayloadConfig.DEFAULT_MAX_BYTES;
import static io.flowcatalyst.platform.shared.payloadstore.PayloadConfig.PAYLOAD_REQUEST_OVERHEAD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [PayloadConfig] (Go hand-off section 5): the variables, their defaults, the rules that
/// stop the server, and the one definition of the largest payload every limit reads.
class PayloadConfigTest {

    private static PayloadConfig fromEnv(Map<String, String> env) {
        return PayloadConfig.fromEnv(new EnvReader(env));
    }

    @Test
    void defaults() {
        var d = fromEnv(Map.of());
        assertThat(d).isEqualTo(PayloadConfig.defaults());
        assertThat(d.store()).isEmpty();
        assertThat(d.offloadMinBytes()).isEqualTo(5120);
        assertThat(d.inlineMaxBytes()).isEqualTo(1_048_576);
        assertThat(d.maxBytes()).isEqualTo(5_000_000);
        assertThat(d.codec()).isEqualTo(PayloadCodec.ZSTD);
        assertThat(d.cacheBytes()).isEqualTo(67_108_864);
        assertThat(d.tableWrites()).isFalse();
        assertThat(d.ingestBatchMaxBytes()).isEqualTo(16_777_216);
    }

    @Test
    void everyVariableIsRead() {
        var c = fromEnv(Map.of(
                "FC_PAYLOAD_STORE", "  file:///var/fc/payloads  ",
                "FC_PAYLOAD_OFFLOAD_MIN_BYTES", "4096",
                "FC_PAYLOAD_INLINE_MAX_BYTES", "524288",
                "FC_PAYLOAD_MAX_BYTES", "2000000",
                "FC_PAYLOAD_CODEC", " none ",
                "FC_PAYLOAD_CACHE_BYTES", "0",
                "FC_PAYLOAD_TABLE_WRITES", "ON",
                "FC_INGEST_BATCH_MAX_BYTES", "4000000"));
        assertThat(c).isEqualTo(new PayloadConfig("file:///var/fc/payloads", 4096, 524_288, 2_000_000,
                PayloadCodec.NONE, 0, true, 4_000_000));
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            // not a whole number: stops the server, never the default
            "FC_PAYLOAD_OFFLOAD_MIN_BYTES, 5k",
            "FC_PAYLOAD_INLINE_MAX_BYTES,  1.5",
            "FC_PAYLOAD_MAX_BYTES,         abc",
            "FC_PAYLOAD_CACHE_BYTES,       64MiB",
            "FC_INGEST_BATCH_MAX_BYTES,    0x10",
            // out of range
            "FC_PAYLOAD_INLINE_MAX_BYTES,  0",
            "FC_PAYLOAD_INLINE_MAX_BYTES,  -1",
            "FC_PAYLOAD_INLINE_MAX_BYTES,  2147483648",
            "FC_PAYLOAD_MAX_BYTES,         0",
            "FC_PAYLOAD_MAX_BYTES,         2147483648",
            "FC_PAYLOAD_OFFLOAD_MIN_BYTES, -1",
            "FC_PAYLOAD_OFFLOAD_MIN_BYTES, 1",
            "FC_PAYLOAD_OFFLOAD_MIN_BYTES, 2047",
            "FC_PAYLOAD_CACHE_BYTES,       -1",
            "FC_INGEST_BATCH_MAX_BYTES,    0",
            "FC_INGEST_BATCH_MAX_BYTES,    2097151",
            // not a codec, not a boolean
            "FC_PAYLOAD_CODEC,             ZSTD",
            "FC_PAYLOAD_CODEC,             gzip",
            "FC_PAYLOAD_TABLE_WRITES,      maybe",
            "FC_PAYLOAD_TABLE_WRITES,      2",
    })
    void aBadValueStopsTheServer(String name, String value) {
        assertThatThrownBy(() -> fromEnv(Map.of(name, value)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(name);
    }

    @ParameterizedTest(name = "{0}={1}")
    @CsvSource({
            "FC_PAYLOAD_OFFLOAD_MIN_BYTES, 0",
            "FC_PAYLOAD_OFFLOAD_MIN_BYTES, 2048",
            "FC_PAYLOAD_TABLE_WRITES,      yes",
            "FC_PAYLOAD_TABLE_WRITES,      Off",
            "FC_PAYLOAD_TABLE_WRITES,      1",
            "FC_PAYLOAD_CACHE_BYTES,       0",
            "FC_INGEST_BATCH_MAX_BYTES,    2097152",
    })
    void anAcceptedValue(String name, String value) {
        assertThat(fromEnv(Map.of(name, value))).isNotNull();
    }

    /// The rules that apply only with a store, and the batch cap computed with the actual
    /// switch, store and threshold.
    @Test
    void combinationsWithAStore() {
        var s3 = Map.of("FC_PAYLOAD_STORE", "s3://bucket/prefix");
        assertThat(fromEnv(s3).problems(true)).isEmpty();

        assertThatThrownBy(() -> fromEnv(with(s3, "FC_PAYLOAD_OFFLOAD_MIN_BYTES", "1048576")))
                .hasMessageContaining("must be less than FC_PAYLOAD_INLINE_MAX_BYTES");
        assertThat(fromEnv(with(s3, "FC_PAYLOAD_OFFLOAD_MIN_BYTES", "1048575")).offloadMinBytes()).isEqualTo(1_048_575);
        assertThatThrownBy(() -> fromEnv(with(s3, "FC_PAYLOAD_MAX_BYTES", "1048575")))
                .hasMessageContaining("is less than FC_PAYLOAD_INLINE_MAX_BYTES");
        assertThat(fromEnv(with(s3, "FC_PAYLOAD_MAX_BYTES", "1048576")).maxBytes()).isEqualTo(1_048_576);
        // Without a store the same values are accepted: the maximum is then ignored.
        assertThat(fromEnv(Map.of("FC_PAYLOAD_MAX_BYTES", "1048575")).maxBytes()).isEqualTo(1_048_575);

        // Switch on with a store: the largest payload is 5 MB, so the batch cap must be 10 MB.
        var on = with(s3, "FC_PAYLOAD_TABLE_WRITES", "true");
        assertThat(fromEnv(with(on, "FC_INGEST_BATCH_MAX_BYTES", String.valueOf(2 * DEFAULT_MAX_BYTES)))).isNotNull();
        assertThatThrownBy(() -> fromEnv(with(on, "FC_INGEST_BATCH_MAX_BYTES", String.valueOf(2 * DEFAULT_MAX_BYTES - 1))))
                .hasMessageContaining("FC_INGEST_BATCH_MAX_BYTES");
        // The same cap with the switch off is fine: the largest is then the inline maximum.
        assertThat(fromEnv(with(s3, "FC_INGEST_BATCH_MAX_BYTES", String.valueOf(2 * DEFAULT_MAX_BYTES - 1)))).isNotNull();
        // No store: an inline maximum of 10 MiB needs a batch cap of 20 MiB.
        assertThatThrownBy(() -> fromEnv(Map.of("FC_PAYLOAD_INLINE_MAX_BYTES", String.valueOf(10 << 20))))
                .hasMessageContaining("FC_INGEST_BATCH_MAX_BYTES");
    }

    /// The largest payload ([PayloadConfig#largestPayload]) is the offloading maximum only
    /// with the switch on, a store and a threshold that is not 0.
    @ParameterizedTest(name = "store={0} threshold={1} switch={2} -> {3}")
    @CsvSource({
            "false, 5120, false, 1048576",
            "false, 5120, true,  1048576",
            "true,  5120, false, 1048576",
            "true,  0,    false, 1048576",
            "true,  0,    true,  1048576",
            "true,  5120, true,  5000000",
    })
    void largestPayloadFollowsTheSwitch(boolean hasStore, long threshold, boolean on, long want) {
        var c = Payloads.withSwitch(Payloads.withThreshold(PayloadConfig.defaults(), threshold), on);
        assertThat(c.largestPayload(hasStore)).isEqualTo(want);

        var s = Payloads.service(c, hasStore ? new MemoryObjectStore() : null);
        assertThat(s.maxPayloadBytes()).isEqualTo(want);
        assertThat(s.payloadRequestMaxBytes()).isEqualTo(2 * want + PAYLOAD_REQUEST_OVERHEAD);
        assertThat(s.batchRequestMaxBytes()).isEqualTo(DEFAULT_INGEST_BATCH_MAX_BYTES);
        assertThat(s.checkSize(want)).isEmpty();
        assertThat(s.checkSize(want + 1)).hasValueSatisfying(r -> {
            assertThat(r.code()).isEqualTo("PAYLOAD_TOO_LARGE");
            assertThat(r.limit()).isEqualTo(want);
        });
    }

    @Test
    void defaultRequestCaps() {
        var s = Payloads.service(PayloadConfig.defaults(), null);
        assertThat(s.payloadRequestMaxBytes()).isEqualTo(2_162_688);
        var offloading = Payloads.service(Payloads.withSwitch(PayloadConfig.defaults(), true), new MemoryObjectStore());
        assertThat(offloading.payloadRequestMaxBytes()).isEqualTo(10_065_536);
        assertThat(DEFAULT_INLINE_MAX_BYTES).isEqualTo(1 << 20);
    }

    /// The service refuses a configuration invalid for the store it is given, so the
    /// server does not start; and an unusable store URL stops it too.
    @Test
    void theServiceRefusesWhatTheRulesRefuse() {
        var batchTooSmall = new PayloadConfig("", 5120, DEFAULT_INLINE_MAX_BYTES, DEFAULT_MAX_BYTES, PayloadCodec.ZSTD,
                0, true, 8L << 20);
        assertThatThrownBy(() -> Payloads.service(batchTooSmall, new MemoryObjectStore()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("FC_INGEST_BATCH_MAX_BYTES");
        assertThat(Payloads.service(Payloads.withSwitch(batchTooSmall, false), new MemoryObjectStore()).maxPayloadBytes())
                .isEqualTo(DEFAULT_INLINE_MAX_BYTES);

        for (String bad : new String[] {"ftp://x", "file://relative/dir", "file://", "s3://", "s3:///prefix",
                "http://x", "/abs/path", "gs://b/p"}) {
            var c = new PayloadConfig(bad, 5120, DEFAULT_INLINE_MAX_BYTES, DEFAULT_MAX_BYTES, PayloadCodec.ZSTD, 0, false,
                    DEFAULT_INGEST_BATCH_MAX_BYTES);
            assertThatThrownBy(() -> PayloadService.open(c, Payloads.CLOCK)).as(bad)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("FC_PAYLOAD_STORE");
        }
        assertThat(PayloadService.open(PayloadConfig.defaults(), Payloads.CLOCK).storeConfigured()).isFalse();
    }

    private static Map<String, String> with(Map<String, String> base, String k, String v) {
        var m = new java.util.HashMap<>(base);
        m.put(k, v);
        return m;
    }
}
