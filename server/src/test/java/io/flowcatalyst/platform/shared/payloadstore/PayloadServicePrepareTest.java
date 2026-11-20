package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.err;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.payloadOf;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.service;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.stored;
import static org.assertj.core.api.Assertions.assertThat;

/// [PayloadService#prepare] and [PayloadService#prepareInline] (Go hand-off section 9,
/// "Prepare"): what stays in the database, what is offloaded and how it is packed, and the
/// three refusals.
class PayloadServicePrepareTest {

    private static final Instant CREATED = Instant.parse("2026-10-03T08:00:00Z");

    private static PayloadItem item(String client, byte[] data) {
        return new PayloadItem(client, CREATED, data);
    }

    private static byte[] resolve(PayloadService s, PayloadRow row) {
        return ok(s.resolve(stored(row)));
    }

    /// One segment per client, keyed `v1/<client or _>/<write date UTC>/<segment id>`;
    /// small payloads stay in their rows; every row resolves to the payload it was given.
    @Test
    void oneSegmentPerClient() {
        var store = new MemoryObjectStore();
        var s = service(PayloadConfig.defaults(), store);
        var items = List.of(
                item("clt_A", payloadOf(6000, 1)),
                item("clt_B", payloadOf(7000, 2)),
                item("clt_A", payloadOf(100, 3)), // inline
                item("clt_A", payloadOf(9000, 4)),
                item(null, payloadOf(8000, 5)),
                item("bad/../id", payloadOf(8000, 6)));
        var out = s.prepare(items);
        assertThat(out).hasSize(items.size());

        Map<String, Set<String>> keysByClient = new HashMap<>();
        for (int i = 0; i < out.size(); i++) {
            PayloadRow row = ok(out.get(i));
            assertThat(row.id()).as("untyped TSID").hasSize(13);
            assertThat(row.createdAt()).as("the owner's created_at").isEqualTo(CREATED);
            assertThat(row.size()).isEqualTo(items.get(i).data().length);
            assertThat(resolve(s, row)).isEqualTo(items.get(i).data());
            if (i == 2) {
                assertThat(row.offloaded()).isFalse();
                assertThat(row.dataColumn()).isEqualTo(new String(items.get(i).data(), StandardCharsets.UTF_8));
                assertThat(row.refColumn()).isNull();
                continue;
            }
            assertThat(row.offloaded()).as("item %d", i).isTrue();
            assertThat(row.dataColumn()).as("exactly one of data and ref").isNull();
            var ref = ((PayloadRow.Content.Offloaded) row.content()).ref();
            String[] parts = ref.key().split("/");
            assertThat(parts).hasSize(4);
            assertThat(parts[0]).isEqualTo("v1");
            assertThat(parts[2]).as("the write's date, not the owner's").isEqualTo("2026-11-20");
            assertThat(parts[3]).hasSize(13);
            keysByClient.computeIfAbsent(parts[1], _ -> new HashSet<>()).add(ref.key());
        }
        assertThat(keysByClient.get("clt_A")).as("clt_A's two payloads share one segment").hasSize(1);
        assertThat(keysByClient.get("clt_B")).hasSize(1);
        assertThat(keysByClient.get("_")).as("no client and an unusable client id: under _, one segment each").hasSize(2);
        assertThat(store.keys()).as("one object per segment").hasSize(4);

        // Within clt_A's segment the payloads follow each other, with no header or padding.
        var a0 = ((PayloadRow.Content.Offloaded) ok(out.get(0)).content()).ref();
        var a3 = ((PayloadRow.Content.Offloaded) ok(out.get(3)).content()).ref();
        assertThat(a3.key()).isEqualTo(a0.key());
        assertThat(a0.offset()).isZero();
        assertThat(a3.offset()).isEqualTo(a0.offset() + a0.length());
        assertThat(store.object(a0.key())).hasSize((int) (a0.length() + a3.length()));
    }

    @Test
    void exactlyTheThresholdStaysAndOneByteMoreGoes() {
        var s = service(Payloads.withThreshold(PayloadConfig.defaults(), PayloadConfig.MIN_OFFLOAD_MIN_BYTES),
                new MemoryObjectStore());
        var out = s.prepare(List.of(item(null, payloadOf(2048, 1)), item(null, payloadOf(2049, 2))));
        assertThat(ok(out.get(0)).offloaded()).as("exactly the threshold stays in the database").isFalse();
        assertThat(ok(out.get(1)).offloaded()).as("one byte more is offloaded").isTrue();
    }

    @Test
    void noStoreKeepsEverythingUpToTheInlineMaximum() {
        var c = Payloads.withLimits(PayloadConfig.defaults(), 64 << 10, PayloadConfig.DEFAULT_MAX_BYTES);
        var s = service(c, null);
        assertThat(s.storeConfigured()).isFalse();
        assertThat(s.maxPayloadBytes()).isEqualTo(64 << 10);
        var out = s.prepare(List.of(item(null, payloadOf(64 << 10, 1)), item(null, payloadOf((64 << 10) + 1, 2)),
                item(null, new byte[0])));
        assertThat(ok(out.get(0)).offloaded()).isFalse();
        assertThat(ok(out.get(0)).size()).isEqualTo(64 << 10);
        var tooLarge = (Refusal.TooLarge) err(out.get(1));
        assertThat(tooLarge.limit()).isEqualTo(64 << 10);
        assertThat(tooLarge.retryable()).isFalse();
        assertThat(ok(out.get(2)).size()).isZero();
        assertThat(ok(out.get(2)).dataColumn()).as("an empty payload is empty data, not NULL").isEqualTo("");
    }

    /// With a store but the threshold at 0 nothing is offloaded, so the largest payload is
    /// the database's.
    @Test
    void thresholdZeroStopsOffloading() {
        var store = new MemoryObjectStore();
        var s = service(Payloads.withSwitch(Payloads.withThreshold(PayloadConfig.defaults(), 0), true), store);
        assertThat(s.maxPayloadBytes()).isEqualTo(PayloadConfig.DEFAULT_INLINE_MAX_BYTES);
        int inline = (int) PayloadConfig.DEFAULT_INLINE_MAX_BYTES;
        var out = s.prepare(List.of(item(null, payloadOf(inline, 1)), item(null, payloadOf(inline + 1, 2))));
        assertThat(ok(out.get(0)).offloaded()).isFalse();
        assertThat(err(out.get(1))).isInstanceOf(Refusal.TooLarge.class);
        assertThat(store.keys()).isEmpty();
    }

    @Test
    void tooLargeWithAStoreIsPermanentNotUnavailable() {
        var s = service(Payloads.withSwitch(PayloadConfig.defaults(), true), new MemoryObjectStore());
        assertThat(s.maxPayloadBytes()).isEqualTo(PayloadConfig.DEFAULT_MAX_BYTES);
        int max = (int) PayloadConfig.DEFAULT_MAX_BYTES;
        var out = s.prepare(List.of(item(null, payloadOf(max, 1)), item(null, payloadOf(max + 1, 2))));
        assertThat(ok(out.get(0)).offloaded()).isTrue();
        assertThat(err(out.get(1))).isInstanceOfSatisfying(Refusal.TooLarge.class,
                r -> assertThat(r.code()).isEqualTo("PAYLOAD_TOO_LARGE"));
    }

    /// When a segment cannot be written, a payload the database takes is kept in its row
    /// (counted), a larger one is refused as retryable "store unavailable", never "too
    /// large"; one write per client segment.
    @Test
    void storeFailureFallsBackWhereThePayloadFits() {
        var store = new FailingObjectStore();
        var s = service(Payloads.withLimits(PayloadConfig.defaults(), 64 << 10, 256 << 10), store);
        byte[] small = payloadOf(64 << 10, 1);
        byte[] large = payloadOf((64 << 10) + 1, 2);
        var out = s.prepare(List.of(item("clt_A", small), item("clt_A", large), item("clt_B", payloadOf(6000, 3)),
                item("clt_B", payloadOf(10, 4))));

        assertThat(ok(out.get(0)).offloaded()).isFalse();
        assertThat(ok(out.get(0)).dataColumn()).isEqualTo(new String(small, StandardCharsets.UTF_8));
        assertThat(err(out.get(1))).isInstanceOfSatisfying(Refusal.StoreUnavailable.class, r -> {
            assertThat(r.code()).isEqualTo("PAYLOAD_STORE_UNAVAILABLE");
            assertThat(r.retryable()).isTrue();
            assertThat(r.cause()).contains("connection refused");
        });
        assertThat(ok(out.get(2)).offloaded()).isFalse();
        assertThat(ok(out.get(3)).offloaded()).isFalse();
        assertThat(store.puts).as("one write per client segment").hasValue(2);
        assertThat(s.metrics().inlineFallback.sum()).as("kept in the database: small and clt_B's 6000").isEqualTo(2);
        assertThat(s.metrics().putErrors.sum()).isEqualTo(2);
        assertThat(s.metrics().put.count()).isEqualTo(2);
        assertThat(s.metrics().offloaded.sum()).isZero();
    }

    /// A reference is only returned once its object is in the store.
    @Test
    void theStoreIsWrittenBeforeAnyRowIsReturned() throws Exception {
        var store = new MemoryObjectStore();
        var s = service(PayloadConfig.defaults(), store);
        var row = ok(s.prepare(List.of(item("clt_A", payloadOf(20_000, 1)))).getFirst());
        var ref = ((PayloadRow.Content.Offloaded) row.content()).ref();
        assertThat(store.getRange(ref.key(), ref.offset(), ref.length()))
                .isInstanceOfSatisfying(ObjectStore.Range.Bytes.class, b -> assertThat(b.bytes()).hasSize((int) ref.length()));
        assertThat(s.metrics().offloaded.sum()).isEqualTo(1);
        assertThat(s.metrics().offloadedRawBytes.sum()).isEqualTo(20_000);
        assertThat(s.metrics().offloadedStoredBytes.sum()).isEqualTo(ref.length()).isLessThan(20_000);
    }

    @Test
    void codecNone() {
        var s = service(Payloads.withCodec(PayloadConfig.defaults(), PayloadCodec.NONE), new MemoryObjectStore());
        byte[] p = payloadOf(6000, 1);
        var row = ok(s.prepare(List.of(item(null, p))).getFirst());
        var ref = ((PayloadRow.Content.Offloaded) row.content()).ref();
        assertThat(ref.codec()).isEqualTo(PayloadCodec.NONE);
        assertThat(ref.length()).isEqualTo(p.length);
        assertThat(resolve(s, row)).isEqualTo(p);
    }

    /// Not text the table can hold is refused whether it would stay in the database or be
    /// offloaded, so acceptance never depends on size.
    @Test
    void refusesWhatIsNotText() {
        var store = new MemoryObjectStore();
        var s = service(PayloadConfig.defaults(), store);
        byte[] bigWithNul = payloadOf(3 * 2048 * 2, 4);
        bigWithNul[10] = 0;
        byte[] bigInvalid = payloadOf(10_000, 5);
        bigInvalid[20] = (byte) 0xff;
        var out = s.prepare(List.of(
                item(null, bigWithNul),
                item(null, bigInvalid),
                item(null, "a\0b".getBytes(StandardCharsets.UTF_8)),
                item(null, new byte[] {'a', (byte) 0xff, 'b'}),
                item(null, new byte[] {(byte) 0xc0, (byte) 0x80}), // an overlong NUL
                item(null, new byte[] {(byte) 0xed, (byte) 0xa0, (byte) 0x80}), // a UTF-16 surrogate
                item(null, "Zoë, 日本語, 😀".getBytes(StandardCharsets.UTF_8))));
        for (int i = 0; i < 6; i++) {
            assertThat(err(out.get(i))).as("item %d", i).isInstanceOfSatisfying(Refusal.NotText.class,
                    r -> assertThat(r.code()).isEqualTo("PAYLOAD_NOT_TEXT"));
        }
        assertThat(ok(out.get(6)).dataColumn()).isEqualTo("Zoë, 日本語, 😀");
        assertThat(store.keys()).as("nothing refused reaches the store").isEmpty();
    }

    /// PrepareInline (a writer inside a transaction) never writes the store: every row
    /// holds its bytes whatever the threshold, over the inline maximum is refused.
    @Test
    void prepareInlineNeverCallsTheStore() {
        var store = new FailingObjectStore();
        var c = Payloads.withLimits(Payloads.withThreshold(PayloadConfig.defaults(), 2048), 8192, 16384);
        var s = service(c, store);
        var out = s.prepareInline(List.of(
                item(null, payloadOf(100, 1)),
                item(null, payloadOf(5000, 2)), // over the threshold: still inline
                item(null, payloadOf(8192, 3)), // exactly the inline maximum
                item(null, payloadOf(8193, 4)), // over it
                item(null, new byte[] {'a', (byte) 0xff, 'b'})));
        assertThat(ok(out.get(1)).offloaded()).isFalse();
        assertThat(ok(out.get(1)).size()).isEqualTo(5000);
        assertThat(ok(out.get(1)).createdAt()).isEqualTo(CREATED);
        assertThat(ok(out.get(2)).size()).isEqualTo(8192);
        assertThat(err(out.get(3))).isInstanceOfSatisfying(Refusal.TooLarge.class,
                r -> assertThat(r.limit()).isEqualTo(8192));
        assertThat(err(out.get(4))).isInstanceOf(Refusal.NotText.class);
        assertThat(store.puts).as("the store is never written").hasValue(0);
        assertThat(out.stream().filter(r -> r instanceof Result.Ok<?, ?>).count()).isEqualTo(3);
    }
}
