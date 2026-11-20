package io.flowcatalyst.platform.event;

import io.flowcatalyst.db.generated.tables.records.MsgEventsRecord;
import io.flowcatalyst.db.generated.tables.records.MsgPayloadsRecord;
import io.flowcatalyst.platform.event.EventRepository.Incoming;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures.Store;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;
import static io.flowcatalyst.platform.event.EventFixture.DB;
import static io.flowcatalyst.platform.event.EventFixture.DS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The ingest write of events in both shapes (payload-store spec, "Writers"; Go
/// `event/payload_write_pg_test.go`). With the writers' switch on, an event's data is the
/// bytes as sent, in a `msg_payloads` row written in the same statement as the event (its
/// `data` NULL), and inserted only when the event row was; with it off, the legacy JSONB
/// column and nothing else.
class EventPayloadWriteTest {

    /// Data JSONB would have changed: keys out of order, a repeated key, spacing and an
    /// integer no double holds.
    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2, \"n\": 123456789012345678901234567890}";

    private static final AtomicLong MICROS = new AtomicLong();

    private final String type = EventFixture.type(EventFixture.application("pwrite") + Tsid.generate().toLowerCase(),
            "orders", "order", "made");

    /// An instant no other row of the shared database has, so a count by `created_at` is
    /// this test's.
    private static Instant unique() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(3600)
                .plus(MICROS.incrementAndGet() * 7 + System.nanoTime() % 1000, ChronoUnit.MICROS);
    }

    private Event event(String clientId, Instant createdAt, String dedup) {
        JsonNode parsed = Json.MAPPER.readTree("{\"parsed\":true}");
        return new Event(Tsid.generate(), "1.0", type, "test://write", null, createdAt, parsed, List.of(), dedup,
                clientId, null, null, null, createdAt, null);
    }

    private static Incoming incoming(Event e, String data) {
        return new Incoming(e, data.getBytes(StandardCharsets.UTF_8));
    }

    private static MsgEventsRecord eventRow(String id) {
        return DB.fetchOne(MSG_EVENTS, MSG_EVENTS.ID.eq(id));
    }

    private static MsgPayloadsRecord payloadRow(String id) {
        return DB.fetchOne(MSG_PAYLOADS, MSG_PAYLOADS.ID.eq(id));
    }

    private static int payloadRowsAt(Instant createdAt) {
        return DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.CREATED_AT.eq(createdAt.atOffset(ZoneOffset.UTC)));
    }

    private static String bigJson(int bytes, String seed) {
        return PayloadFixtures.oddJson(bytes, seed);
    }

    // ── switch on ───────────────────────────────────────────────────────

    @Test
    void theDataIsTheBytesSentInAPayloadRowUnderTheEventsCreatedAtAndTheEventsDataIsNull() {
        var repo = new EventRepository(DS, PayloadFixtures.writes(true, Store.NONE).service());
        Event e = event("cli_pw", unique(), Tsid.generate());

        var results = repo.ingest(List.of(incoming(e, ODD)));

        assertThat(results).singleElement().isInstanceOf(Result.Ok.class);
        MsgEventsRecord row = eventRow(e.id());
        assertThat(row.getData()).as("msg_events.data is NULL in the new shape").isNull();
        assertThat(row.getPayloadId()).isNotNull();
        MsgPayloadsRecord p = payloadRow(row.getPayloadId());
        assertThat(p.getData()).as("the producer's bytes, not the parsed tree").isEqualTo(ODD);
        assertThat(p.getRef()).isNull();
        assertThat(p.getSize()).isEqualTo(ODD.getBytes(StandardCharsets.UTF_8).length);
        assertThat(p.getCreatedAt()).as("the owner's created_at").isEqualTo(row.getCreatedAt());
        // The read of one event returns them (compacted, nothing else changed).
        Event read = repo.findRawById(e.id()).orElseThrow();
        assertThat(Json.write(read.data())).isEqualTo(RawJson.compact(ODD));
    }

    @Test
    void aConflictDroppedEventLeavesNoPayloadRow() {
        var repo = new EventRepository(DS, PayloadFixtures.writes(true, Store.NONE).service());
        Instant at = unique();
        String dedup = "dedup-" + Tsid.generate();
        Event first = event(null, at, dedup);
        Event repeat = event(null, at, dedup);

        String repeatMarker = "repeat-" + Tsid.generate();
        assertThat(repo.ingest(List.of(incoming(first, "{\"n\":1}")))).singleElement().isInstanceOf(Result.Ok.class);
        var again = repo.ingest(List.of(incoming(repeat, "{\"m\":\"" + repeatMarker + "\"}")));

        assertThat(again).as("a dropped conflict is not a refusal").singleElement().isInstanceOf(Result.Ok.class);
        assertThat(DB.fetchCount(MSG_EVENTS, MSG_EVENTS.DEDUPLICATION_ID.eq(dedup))).isEqualTo(1);
        assertThat(eventRow(repeat.id())).isNull();
        assertThat(DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.DATA.contains(repeatMarker)))
                .as("the dropped event's payload row was never inserted").isZero();
        assertThat(payloadRowsAt(at)).as("only the first event's payload row").isEqualTo(1);
        assertThat(payloadRow(eventRow(first.id()).getPayloadId()).getData()).isEqualTo("{\"n\":1}");
    }

    @Test
    void aRefusedEventIsNotWrittenAndTheOthersAre() {
        var repo = new EventRepository(DS, PayloadFixtures.writes(true, Store.NONE, 0, 64, 64).service());
        Instant at = unique();
        Event ok1 = event(null, at, Tsid.generate());
        Event tooLarge = event(null, at, Tsid.generate());
        Event notText = event(null, at, Tsid.generate());
        Event ok2 = event(null, at, Tsid.generate());
        byte[] overlongNul = {'{', '"', 'k', '"', ':', '"', (byte) 0xC0, (byte) 0x80, '"', '}'};

        var results = repo.ingest(List.of(incoming(ok1, "{\"a\":1}"), incoming(tooLarge, bigJson(100, "big")),
                new Incoming(notText, overlongNul), incoming(ok2, "{\"b\":2}")));

        assertThat(results.get(0)).isInstanceOf(Result.Ok.class);
        assertThat(results.get(1)).isEqualTo(Result.err(new Refusal.TooLarge(100, 64)));
        assertThat(results.get(2)).isInstanceOfSatisfying(Result.Err.class,
                err -> assertThat(err.error()).isInstanceOf(Refusal.NotText.class));
        assertThat(results.get(3)).isInstanceOf(Result.Ok.class);
        assertThat(eventRow(ok1.id())).isNotNull();
        assertThat(eventRow(ok2.id())).isNotNull();
        assertThat(eventRow(tooLarge.id())).isNull();
        assertThat(eventRow(notText.id())).isNull();
        assertThat(payloadRowsAt(at)).isEqualTo(2);
    }

    @Test
    void anOffloadedPayloadIsAReferenceAndEachClientsPayloadsShareOneSegment() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, 2048, PayloadFixtures.OFFLOAD_MIN_BYTES * 4L, 5_000_000);
        var repo = new EventRepository(DS, writes.service());
        Instant at = unique();
        Event a1 = event("cli_a", at, Tsid.generate());
        Event b1 = event("cli_b", at, Tsid.generate());
        Event a2 = event("cli_a", at, Tsid.generate());
        Event small = event("cli_a", at, Tsid.generate());
        String bigA1 = bigJson(3000, "a1");
        String bigB1 = bigJson(3000, "b1");
        String bigA2 = bigJson(4000, "a2");

        repo.ingest(List.of(incoming(a1, bigA1), incoming(b1, bigB1), incoming(a2, bigA2), incoming(small, "{}")));

        assertThat(writes.puts()).as("one segment per client of the batch").isEqualTo(2);
        MsgPayloadsRecord pa1 = payloadRow(eventRow(a1.id()).getPayloadId());
        MsgPayloadsRecord pa2 = payloadRow(eventRow(a2.id()).getPayloadId());
        MsgPayloadsRecord pb1 = payloadRow(eventRow(b1.id()).getPayloadId());
        assertThat(pa1.getData()).isNull();
        assertThat(pa1.getRef()).startsWith("v1:v1/cli_a/");
        assertThat(pa1.getRef().split(":")[1]).as("a1 and a2 share one segment").isEqualTo(pa2.getRef().split(":")[1]);
        assertThat(pb1.getRef()).startsWith("v1:v1/cli_b/");
        assertThat(pa2.getSize()).isEqualTo(bigA2.length());
        assertThat(payloadRow(eventRow(small.id()).getPayloadId()).getData()).as("under the threshold: in the row")
                .isEqualTo("{}");
        // The read of one event resolves the reference.
        Event read = repo.findRawById(a2.id()).orElseThrow();
        assertThat(Json.write(read.data())).isEqualTo(RawJson.compact(bigA2));
    }

    @Test
    void aStoreThatCannotBeWrittenKeepsWhatFitsInTheDatabaseAndRefusesTheRest() {
        var writes = PayloadFixtures.writes(true, Store.FAILING, 2048, 8192, 65_536);
        var repo = new EventRepository(DS, writes.service());
        Instant at = unique();
        Event fits = event(null, at, Tsid.generate());
        Event tooBig = event(null, at, Tsid.generate());
        Event small = event(null, at, Tsid.generate());
        String fitsData = bigJson(4000, "fits");

        var results = repo.ingest(List.of(incoming(fits, fitsData), incoming(tooBig, bigJson(10_000, "big")),
                incoming(small, "{\"s\":1}")));

        assertThat(writes.puts()).as("the store was tried once").isEqualTo(1);
        assertThat(results.get(0)).isInstanceOf(Result.Ok.class);
        assertThat(results.get(1)).isInstanceOfSatisfying(Result.Err.class, err -> {
            assertThat(err.error()).isInstanceOf(Refusal.StoreUnavailable.class);
            assertThat(((Refusal) err.error()).retryable()).isTrue();
        });
        assertThat(results.get(2)).isInstanceOf(Result.Ok.class);
        assertThat(payloadRow(eventRow(fits.id()).getPayloadId()).getData()).as("kept in the database instead")
                .isEqualTo(fitsData);
        assertThat(eventRow(tooBig.id())).isNull();
        assertThat(payloadRowsAt(at)).isEqualTo(2);
    }

    @Test
    void insertBatchOfEventsBuiltInMemoryStoresTheMappersTextAndThrowsOnARefusal() {
        var repo = new EventRepository(DS, PayloadFixtures.writes(true, Store.NONE, 0, 64, 64).service());
        Event e = event(null, unique(), Tsid.generate());
        repo.insertBatch(List.of(e));
        assertThat(payloadRow(eventRow(e.id()).getPayloadId()).getData()).isEqualTo("{\"parsed\":true}");

        JsonNode large = Json.MAPPER.readTree("{\"k\":\"" + "x".repeat(100) + "\"}");
        Event tooLarge = new Event(Tsid.generate(), "1.0", type, "test://write", null, unique(), large, List.of(),
                Tsid.generate(), null, null, null, null, unique(), null);
        assertThatThrownBy(() -> repo.insertBatch(List.of(tooLarge))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PAYLOAD_TOO_LARGE");
    }

    // ── switch off ──────────────────────────────────────────────────────

    @Test
    void withTheSwitchOffTheDataIsTheLegacyColumnAndNothingElseIsWrittenOrRefused() {
        var writes = PayloadFixtures.writes(false, Store.MEMORY, 2048, 8192, 65_536);
        var repo = new EventRepository(DS, writes.service());
        Instant at = unique();
        Event big = event("cli_off", at, Tsid.generate());

        // Larger than the inline maximum, and the bytes are not even used: nothing new is enforced.
        var results = repo.ingest(List.of(incoming(big, bigJson(10_000, "off"))));

        assertThat(results).singleElement().isInstanceOf(Result.Ok.class);
        MsgEventsRecord row = eventRow(big.id());
        assertThat(row.getPayloadId()).isNull();
        assertThat(row.getData().data()).as("the parsed tree, as JSONB").isEqualTo("{\"parsed\": true}");
        assertThat(payloadRowsAt(at)).isZero();
        assertThat(writes.puts()).as("the store is never called").isZero();
    }
}
