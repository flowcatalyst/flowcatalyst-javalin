package io.flowcatalyst.platform.shared.platformsink;

import io.flowcatalyst.db.generated.tables.records.MsgEventsRecord;
import io.flowcatalyst.db.generated.tables.records.MsgPayloadsRecord;
import io.flowcatalyst.platform.event.EventFixture;
import io.flowcatalyst.platform.event.EventFixture.Payload;
import io.flowcatalyst.platform.event.EventFixture.Seeded;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures.Store;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.EventMetadata;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;
import static io.flowcatalyst.platform.event.EventFixture.DB;
import static io.flowcatalyst.platform.event.EventFixture.DS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The platform's own events with the writers' switch on (payload-store spec, "Writers";
/// Go `platformsink/payload_pg_test.go`): the event and its payload row are written in the
/// use case's transaction, the row always holding the bytes (the store is never called
/// inside a transaction), so they commit and roll back together; data over the inline
/// maximum fails the use case.
class PlatformSinkPayloadTest {

    private final String type = EventFixture.type(EventFixture.application("psink") + Tsid.generate().toLowerCase(),
            "admin", "thing", "made");

    private Seeded event(Object data) {
        var metadata = new EventMetadata(Tsid.generate(), EventMetadata.SPEC_VERSION, "platform:admin", type,
                "platform.thing.1", Instant.now(), null, null, "prn_test", UUID.randomUUID().toString(), null);
        return new Seeded(metadata, data);
    }

    private static MsgEventsRecord eventRow(String id) {
        return DB.fetchOne(MSG_EVENTS, MSG_EVENTS.ID.eq(id));
    }

    private static MsgPayloadsRecord payloadRow(String id) {
        return DB.fetchOne(MSG_PAYLOADS, MSG_PAYLOADS.ID.eq(id));
    }

    @Test
    void theEventAndItsPayloadRowAreWrittenTogetherHoldingTheBytesWithoutCallingTheStore() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, 2048, 1 << 20, 5_000_000);
        var uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER, writes.service()));
        // Larger than the threshold: the platform's own events are still kept in the database.
        var data = new Payload("x".repeat(4000), 7);

        String id = uow.emitEvent(event(data), data).eventId();

        MsgEventsRecord row = eventRow(id);
        assertThat(row.getData()).as("msg_events.data is NULL in the new shape").isNull();
        assertThat(row.getClientId()).isNull();
        MsgPayloadsRecord p = payloadRow(row.getPayloadId());
        assertThat(p.getData()).isEqualTo(Json.write(data));
        assertThat(p.getRef()).isNull();
        assertThat(p.getSize()).isEqualTo(Json.write(data).length());
        assertThat(p.getCreatedAt()).as("the event's created_at").isEqualTo(row.getCreatedAt());
        assertThat(writes.puts()).as("never the store inside a transaction").isZero();
    }

    @Test
    void anEventWithNoDataStoresTheEmptyObjectAsItAlwaysHas() {
        var uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER, PayloadFixtures.writes(true, Store.NONE).service()));
        String id = uow.emitEvent(event(null), "cmd").eventId();
        assertThat(payloadRow(eventRow(id).getPayloadId()).getData()).isEqualTo("{}");
    }

    @Test
    void aRolledBackTransactionLeavesNeitherRow() {
        var uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER, PayloadFixtures.writes(true, Store.NONE).service()));
        String marker = "rollback-" + Tsid.generate();
        var seeded = event(new Payload(marker, 1));

        assertThatThrownBy(() -> uow.inTransaction(tx -> {
            tx.emitEvent(seeded, "cmd");
            assertThat(DB.fetchCount(MSG_EVENTS, MSG_EVENTS.ID.eq(seeded.eventId())))
                    .as("not visible outside the transaction").isZero();
            throw new IllegalStateException("the use case fails after its event");
        })).hasMessage("the use case fails after its event");

        assertThat(eventRow(seeded.eventId())).isNull();
        assertThat(DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.DATA.contains(marker))).isZero();
    }

    @Test
    void dataOverTheInlineMaximumFailsTheUseCaseAndWritesNothing() {
        var uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER,
                PayloadFixtures.writes(true, Store.MEMORY, 2048, 4096, 5_000_000).service()));
        var seeded = event(new Payload("y".repeat(5000), 2));

        assertThatThrownBy(() -> uow.emitEvent(seeded, "cmd"))
                .isInstanceOfSatisfying(UseCaseException.class, e -> {
                    assertThat(e.code()).isEqualTo("EVENT_WRITE");
                    assertThat(e.getCause()).hasMessageContaining("PAYLOAD_TOO_LARGE");
                });
        assertThat(eventRow(seeded.eventId())).isNull();
    }

    @Test
    void withTheSwitchOffTheLegacyShapeIsWritten() {
        var uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER, PayloadFixtures.writes(false, Store.NONE).service()));
        var data = new Payload("legacy", 3);
        String id = uow.emitEvent(event(data), data).eventId();
        MsgEventsRecord row = eventRow(id);
        assertThat(row.getPayloadId()).isNull();
        assertThat(Json.MAPPER.readTree(row.getData().data())).isEqualTo(Json.MAPPER.readTree(Json.write(data)));
    }
}
