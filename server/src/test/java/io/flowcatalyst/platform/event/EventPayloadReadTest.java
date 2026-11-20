package io.flowcatalyst.platform.event;

import io.flowcatalyst.platform.event.Event.DataState;
import io.flowcatalyst.platform.event.EventRepository.ListFilter;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.jooq.JSONB;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS_READ;
import static io.flowcatalyst.platform.event.EventFixture.DB;
import static io.flowcatalyst.platform.event.EventFixture.DS;
import static org.assertj.core.api.Assertions.assertThat;

/// The readers of an event's data accept both shapes (payload-store spec, "Readers"; Go
/// `event/payload_read_pg_test.go`): a legacy row has its data in its own column, a row
/// with a `payload_id` in its `msg_payloads` row. These tests write the rows of either shape
/// themselves, so the readers are pinned apart from the writers (`EventPayloadWriteTest`,
/// behind `FC_PAYLOAD_TABLE_WRITES`) and over rows another implementation wrote. A list never calls
/// the payload store (counted); a read of one event resolves offloaded data and, when it
/// cannot, returns the event without it.
class EventPayloadReadTest {

    /// Newer than anything another test writes in the shared database, so the debug list's
    /// newest-first page holds these rows.
    private static final Instant CREATED = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MICROS);

    /// Data JSONB would have changed: keys out of order, a repeated key and spacing.
    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2}";
    private static final String ODD_COMPACT = "{\"z\":1,\"a\":[3,1],\"z\":2}";

    private final String type = EventFixture.type(EventFixture.application("pread") + Tsid.generate().toLowerCase(),
            "orders", "order", "made");

    /// Writes one event as both tables hold it: `legacy` as its data (the legacy shape), or
    /// no data and `payloadId` (the new shape).
    private String put(String legacy, String payloadId) {
        String id = Tsid.generate();
        DB.insertInto(MSG_EVENTS)
                .set(MSG_EVENTS.ID, id).set(MSG_EVENTS.SPEC_VERSION, "1.0").set(MSG_EVENTS.TYPE, type)
                .set(MSG_EVENTS.SOURCE, "test://payload").set(MSG_EVENTS.TIME, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS.DATA, legacy == null ? null : JSONB.jsonb(legacy))
                .set(MSG_EVENTS.DEDUPLICATION_ID, id).set(MSG_EVENTS.CREATED_AT, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS.PAYLOAD_ID, payloadId)
                .execute();
        String[] seg = type.split(":");
        DB.insertInto(MSG_EVENTS_READ)
                .set(MSG_EVENTS_READ.ID, id).set(MSG_EVENTS_READ.SPEC_VERSION, "1.0").set(MSG_EVENTS_READ.TYPE, type)
                .set(MSG_EVENTS_READ.SOURCE, "test://payload").set(MSG_EVENTS_READ.TIME, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS_READ.DATA, legacy)
                .set(MSG_EVENTS_READ.DEDUPLICATION_ID, id)
                .set(MSG_EVENTS_READ.APPLICATION, seg[0]).set(MSG_EVENTS_READ.SUBDOMAIN, seg[1])
                .set(MSG_EVENTS_READ.AGGREGATE, seg[2])
                .set(MSG_EVENTS_READ.CREATED_AT, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS_READ.PROJECTED_AT, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS_READ.PAYLOAD_ID, payloadId)
                .execute();
        return id;
    }

    /// The payload row `service` prepares for `data` under the events' `created_at`, inserted.
    private static PayloadRow payloadRow(PayloadService service, String data) {
        PayloadRow row = PayloadFixtures.prepare(service, null, CREATED, data);
        PayloadFixtures.insert(DB, row);
        return row;
    }

    private List<Event> list(EventRepository repo) {
        return repo.findWithFilters(new ListFilter(null, null, null, null, null, null, null,
                List.of(type), null, null, null, null, Visibility.Everything.INSTANCE), 100, 0);
    }

    private static Event byId(List<Event> rows, String id) {
        return rows.stream().filter(e -> e.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("row " + id + " not listed"));
    }

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    void aLegacyRowReadsAsBeforeWithItsStoredLength() {
        var memory = PayloadFixtures.memory();
        var repo = new EventRepository(DS, memory.service());
        String legacy = "{\"b\":1,\"a\":2}";
        String id = put(legacy, null);
        // The read table holds the projection's text, the write table JSONB's rendering.
        String rawText = DB.select(MSG_EVENTS.DATA).from(MSG_EVENTS).where(MSG_EVENTS.ID.eq(id)).fetchOne(MSG_EVENTS.DATA).data();

        Event one = repo.findById(id).orElseThrow();
        assertThat(Json.write(one.data())).isEqualTo("{\"b\":1,\"a\":2}");
        assertThat(one.dataState()).isEqualTo(new DataState.Present(bytes(legacy)));
        assertThat(byId(list(repo), id).dataState()).isEqualTo(new DataState.Present(bytes(legacy)));

        Event raw = repo.findRawById(id).orElseThrow();
        assertThat(raw.dataState()).as("the JSONB text's length, %s", rawText).isEqualTo(new DataState.Present(bytes(rawText)));
        assertThat(byId(repo.findRecentRaw(1000), id).dataState()).isEqualTo(new DataState.Present(bytes(rawText)));
        assertThat(memory.reads()).isZero();
    }

    @Test
    void aLegacyRowWithNoDataHasNoSize() {
        var repo = new EventRepository(DS);
        String id = put(null, null);
        assertThat(repo.findById(id).orElseThrow().dataState()).isEqualTo(new DataState.Absent());
        assertThat(repo.findRawById(id).orElseThrow().data()).isNull();
    }

    @Test
    void theNewShapeHeldInTheDatabaseIsTheProducersBytesCompacted() {
        var memory = PayloadFixtures.memory();
        var repo = new EventRepository(DS, memory.service());
        PayloadRow row = payloadRow(memory.service(), ODD);
        assertThat(row.offloaded()).isFalse();
        // The event's own columns hold something else: a reader of the new shape must not use them.
        String id = put(null, row.id());

        for (Event e : List.of(repo.findById(id).orElseThrow(), repo.findRawById(id).orElseThrow(),
                byId(list(repo), id), byId(repo.findRecentRaw(1000), id))) {
            assertThat(Json.write(e.data())).as("order, the repeated key and the values as sent").isEqualTo(ODD_COMPACT);
            assertThat(e.dataState()).isEqualTo(new DataState.Present(bytes(ODD)));
        }
        assertThat(memory.reads()).isZero();
    }

    @Test
    void theNewShapeIgnoresTheEventsOwnColumn() {
        var memory = PayloadFixtures.memory();
        var repo = new EventRepository(DS, memory.service());
        PayloadRow row = payloadRow(memory.service(), ODD);
        String id = put("{\"stale\":true}", row.id());
        assertThat(Json.write(repo.findById(id).orElseThrow().data())).isEqualTo(ODD_COMPACT);
        assertThat(Json.write(repo.findRawById(id).orElseThrow().data())).isEqualTo(ODD_COMPACT);
    }

    @Test
    void anOffloadedPayloadIsLeftOutOfListsWithoutAStoreCallAndResolvedForOne() {
        var memory = PayloadFixtures.memory();
        var repo = new EventRepository(DS, memory.service());
        String big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "off");
        PayloadRow row = payloadRow(memory.service(), big);
        assertThat(row.offloaded()).isTrue();
        String id = put(null, row.id());

        Event listed = byId(list(repo), id);
        Event recent = byId(repo.findRecentRaw(1000), id);
        for (Event e : List.of(listed, recent)) {
            assertThat(e.data()).isNull();
            assertThat(e.dataState()).isEqualTo(new DataState.LeftOut(bytes(big)));
        }
        assertThat(memory.reads()).as("a list never reads the payload store").isZero();

        Event one = repo.findById(id).orElseThrow();
        assertThat(Json.write(one.data())).isEqualTo(RawJson.compact(big));
        assertThat(one.dataState()).isEqualTo(new DataState.Present(bytes(big)));
        assertThat(memory.reads()).as("a read of one event resolves it").isEqualTo(1);
        Event raw = repo.findRawById(id).orElseThrow();
        assertThat(Json.write(raw.data())).isEqualTo(RawJson.compact(big));
        assertThat(memory.reads()).isEqualTo(2);
    }

    @Test
    void aStoreThatFailsLeavesTheEventWithoutItsData() {
        var memory = PayloadFixtures.memory();
        var failing = PayloadFixtures.failing();
        var repo = new EventRepository(DS, failing.service());
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "fail");
        String id = put(null, payloadRow(memory.service(), big).id());

        assertThat(byId(list(repo), id).dataState()).isEqualTo(new DataState.LeftOut(bytes(big)));
        assertThat(failing.reads()).isZero();
        for (Event e : List.of(repo.findById(id).orElseThrow(), repo.findRawById(id).orElseThrow())) {
            assertThat(e.data()).isNull();
            assertThat(e.dataState()).isEqualTo(new DataState.Unavailable(bytes(big)));
        }
        assertThat(failing.reads()).isEqualTo(2);
    }

    @Test
    void aPayloadWhoseObjectIsGoneIsUnavailable() {
        var memory = PayloadFixtures.memory();
        var repo = new EventRepository(DS, memory.service());
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "gone");
        PayloadRow row = payloadRow(memory.service(), big);
        memory.deleteObjectOf(row);
        String id = put(null, row.id());
        assertThat(repo.findById(id).orElseThrow().dataState()).isEqualTo(new DataState.Unavailable(bytes(big)));
    }

    @Test
    void aPayloadIdWithNoRowIsAbsentInAListAndUnavailableForOne() {
        var memory = PayloadFixtures.memory();
        var repo = new EventRepository(DS, memory.service());
        String id = put(null, Tsid.generate());
        Event listed = byId(list(repo), id);
        assertThat(listed.data()).isNull();
        assertThat(listed.dataState()).isEqualTo(new DataState.Absent());
        assertThat(repo.findById(id).orElseThrow().dataState()).isEqualTo(new DataState.Unavailable(0));
        assertThat(repo.findRawById(id).orElseThrow().dataState()).isEqualTo(new DataState.Unavailable(0));
    }

    @Test
    void aRepositoryWithoutTheServiceReadsWhatTheDatabaseHolds() {
        var memory = PayloadFixtures.memory();
        var repo = new EventRepository(DS);
        String held = put(null, payloadRow(memory.service(), ODD).id());
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "none");
        String offloaded = put(null, payloadRow(memory.service(), big).id());

        assertThat(Json.write(repo.findById(held).orElseThrow().data())).isEqualTo(ODD_COMPACT);
        Event e = repo.findById(offloaded).orElseThrow();
        assertThat(e.data()).isNull();
        assertThat(e.dataState()).as("an offloaded payload with no store configured").isEqualTo(new DataState.Unavailable(bytes(big)));
    }
}
