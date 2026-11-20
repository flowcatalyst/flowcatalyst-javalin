package io.flowcatalyst.platform.shared.payloadstore;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.err;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.payloadOf;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.service;
import static org.assertj.core.api.Assertions.assertThat;

/// [PayloadService#resolve] (Go hand-off section 4.4): the order of the checks and the
/// three distinct failures. A wrong range must never reach a subscriber.
class PayloadServiceResolveTest {

    private static final Instant CREATED = Instant.parse("2026-10-03T08:00:00Z");

    private static PayloadRow offloadOne(PayloadService s, byte[] payload) {
        var row = ok(s.prepare(List.of(new PayloadItem("clt_A", CREATED, payload))).getFirst());
        assertThat(row.offloaded()).isTrue();
        return row;
    }

    private static PayloadRef ref(PayloadRow row) {
        return ((PayloadRow.Content.Offloaded) row.content()).ref();
    }

    private static PayloadConfig noCache() {
        return Payloads.withCache(PayloadConfig.defaults(), 0);
    }

    @Test
    void inlineAndAbsent() {
        var s = service(PayloadConfig.defaults(), null);
        assertThat(new String(ok(s.resolve(new StoredPayload.Inline("p", "{\"a\":1}"))), StandardCharsets.UTF_8))
                .isEqualTo("{\"a\":1}");
        assertThat(err(s.resolve(StoredPayload.of("p", null, null, 7)))).isInstanceOf(ReadFailure.Missing.class);
        assertThat(err(s.resolve(StoredPayload.of("p", null, null, null)))).isInstanceOf(ReadFailure.Missing.class);
        assertThat(s.metrics().missing.sum()).isEqualTo(2);
    }

    @Test
    void checksumMismatchIsMissingNotUnavailable() {
        var store = new MemoryObjectStore();
        var s = service(noCache(), store);
        var row = offloadOne(s, payloadOf(9000, 1));
        byte[] obj = store.object(ref(row).key());
        obj[(int) ref(row).offset() + 1] ^= (byte) 0xff;
        store.overwrite(ref(row).key(), obj);

        var why = err(s.resolve(Payloads.stored(row)));
        assertThat(why).isInstanceOfSatisfying(ReadFailure.Missing.class,
                m -> assertThat(m.reason()).isEqualTo("checksum mismatch"));
        assertThat(s.metrics().missing.sum()).isEqualTo(1);
    }

    @Test
    void sizeMismatchIsMissing() {
        var s = service(noCache(), new MemoryObjectStore());
        var row = offloadOne(s, payloadOf(9000, 1));
        for (int size : new int[] {8999, 9001}) {
            assertThat(err(s.resolve(new StoredPayload.Offloaded(row.id(), row.refColumn(), size)))).as("size %d", size)
                    .isInstanceOf(ReadFailure.Missing.class);
        }
        var none = service(Payloads.withCodec(noCache(), PayloadCodec.NONE), new MemoryObjectStore());
        var plain = offloadOne(none, payloadOf(9000, 2));
        assertThat(err(none.resolve(new StoredPayload.Offloaded(plain.id(), plain.refColumn(), 8999))))
                .isInstanceOf(ReadFailure.Missing.class);
    }

    @Test
    void aWrongRangeIsMissing() {
        var s = service(noCache(), new MemoryObjectStore());
        var row = offloadOne(s, payloadOf(9000, 1));
        var r = ref(row);
        for (var bad : Map.of(
                "past the end", new PayloadRef(r.key(), r.offset() + (1 << 20), r.length(), r.codec(), r.crc32c()),
                "runs past the end", new PayloadRef(r.key(), r.offset(), r.length() + 10, r.codec(), r.crc32c()),
                "shifted by one", new PayloadRef(r.key(), r.offset() + 1, r.length() - 1, r.codec(), r.crc32c())).entrySet()) {
            assertThat(err(s.resolve(new StoredPayload.Offloaded(row.id(), bad.getValue().stored(), row.size()))))
                    .as(bad.getKey()).isInstanceOf(ReadFailure.Missing.class);
        }
    }

    @Test
    void anObjectGoneIsMissing() {
        var store = new MemoryObjectStore();
        var s = service(noCache(), store);
        var row = offloadOne(s, payloadOf(9000, 1));
        store.delete(ref(row).key());
        assertThat(err(s.resolve(Payloads.stored(row)))).isInstanceOfSatisfying(ReadFailure.Missing.class,
                m -> assertThat(m.key()).isEqualTo(ref(row).key()));
    }

    @Test
    void aMalformedReferenceIsMissing() {
        var s = service(PayloadConfig.defaults(), new MemoryObjectStore());
        assertThat(err(s.resolve(new StoredPayload.Offloaded("p", "v1:not:a:ref", 10))))
                .isInstanceOf(ReadFailure.Missing.class);
    }

    @Test
    void aStoreFailureIsUnavailableAndRetryable() {
        var failing = new FailingObjectStore();
        var s = service(PayloadConfig.defaults(), failing);
        String ref = new PayloadRef("v1/_/2026-11-20/K", 0, 10, PayloadCodec.ZSTD, 0).stored();
        assertThat(err(s.resolve(new StoredPayload.Offloaded("p", ref, 10))))
                .isInstanceOfSatisfying(ReadFailure.StoreUnavailable.class, u -> assertThat(u.cause()).contains("timeout"));
        assertThat(s.metrics().getErrors.sum()).isEqualTo(1);
        assertThat(s.metrics().missing.sum()).isZero();
    }

    @Test
    void aReferenceWithNoStoreIsNotConfigured() {
        var s = service(PayloadConfig.defaults(), null);
        String ref = new PayloadRef("v1/_/2026-11-20/K", 0, 10, PayloadCodec.ZSTD, 0).stored();
        assertThat(err(s.resolve(new StoredPayload.Offloaded("p", ref, 10)))).isInstanceOf(ReadFailure.StoreNotConfigured.class);
    }

    /// The jobs of one event, and a retry, share one store read: the second resolve does
    /// not touch the store, and what the caller does to its copy does not reach the cache.
    @Test
    void theCacheServesTheSecondRead() {
        var store = new MemoryObjectStore();
        var s = service(PayloadConfig.defaults(), store);
        byte[] payload = payloadOf(9000, 1);
        var row = offloadOne(s, payload);

        byte[] first = ok(s.resolve(Payloads.stored(row)));
        assertThat(first).isEqualTo(payload);
        first[0] = 'X';
        int readsBefore = store.gets.get();

        store.delete(ref(row).key());
        assertThat(ok(s.resolve(Payloads.stored(row)))).as("from the cache, unchanged by the caller's edit").isEqualTo(payload);
        assertThat(store.gets.get()).isEqualTo(readsBefore);
        assertThat(s.metrics().cacheHits.sum()).isEqualTo(1);
        assertThat(s.metrics().get.count()).isEqualTo(1);
    }

    @Test
    void inlinePayloadsAreNotCached() {
        var s = service(PayloadConfig.defaults(), new MemoryObjectStore());
        ok(s.resolve(new StoredPayload.Inline("p", "{}")));
        assertThat(s.cache().size()).isZero();
    }
}
