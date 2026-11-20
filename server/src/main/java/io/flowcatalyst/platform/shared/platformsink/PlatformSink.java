package io.flowcatalyst.platform.shared.platformsink;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.DomainEvent;
import io.flowcatalyst.sdk.usecase.EventConventions;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.sdk.usecase.jdbc.Sink;
import io.flowcatalyst.sdk.usecase.jdbc.SinkSupport;
import io.flowcatalyst.platform.shared.payloadstore.PayloadItem;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.sdk.result.Result;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/// The platform's own [Sink]: where a consumer app's unit of work writes to
/// `outbox_messages` for eventual forwarding, the platform writes domain
/// events and audit logs *directly* to `msg_events` and `aud_logs`. The
/// platform IS the platform — there is no outbox to hop through.
///
/// Row shapes match the Go `platformsink` byte-for-byte where it matters:
///
///   - `msg_events`: `deduplication_id = type + "-" + eventId`,
///     `context_data = [{key: principalId, value}, {key: aggregateType, value}]`,
///     `created_at = now()`, `client_id = NULL`. Plain `INSERT` — the table is
///     partitioned by `created_at` and the dedup index is composite, so a
///     duplicate surfaces as a transaction failure rather than `ON CONFLICT`.
///     The data is the event's `data()` as the mapper writes it, `{}` when it has none.
///     With the writers' switch on ([PayloadService#tableWrites], payload-store spec
///     "Writers") the data is a `msg_payloads` row instead, always holding the bytes
///     ([PayloadService#prepareInline]: the store is never called inside the use case's
///     transaction), inserted with the event in one statement ([#INSERT_EVENT_WITH_PAYLOAD])
///     under the event's `created_at`, the event's `data` NULL and its `payload_id` the
///     row's. Data over the inline maximum, or not text, fails the write and with it the
///     use case (`EVENT_WRITE`); a rolled-back transaction leaves neither row.
///   - `aud_logs`: `id = aud_{tsid}`, `entity_type` / `entity_id` derived from
///     the event subject, `operation` = the command's simple class name,
///     `operation_json` = the command as JSON, `performed_at` = event time.
public final class PlatformSink implements Sink {

    private static final String INSERT_EVENT = """
            INSERT INTO msg_events
                (id, spec_version, type, source, subject,
                 time, data, correlation_id, causation_id,
                 deduplication_id, message_group, client_id,
                 context_data, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?::jsonb, ?)
            """;

    /// The payload row (`id`, `created_at`, `data`, `size`; the platform's events have no
    /// client and are never offloaded, so `ref` is NULL) and the event, its `data` NULL and
    /// its `payload_id` the row's, in one statement on the use case's transaction.
    private static final String INSERT_EVENT_WITH_PAYLOAD = """
            WITH p AS (
                INSERT INTO msg_payloads (id, created_at, data, ref, size)
                VALUES (?, ?, ?, NULL, ?)
            )
            INSERT INTO msg_events
                (id, spec_version, type, source, subject,
                 time, data, correlation_id, causation_id,
                 deduplication_id, message_group, client_id,
                 context_data, created_at, payload_id)
            VALUES (?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
            """;

    private static final String INSERT_AUDIT = """
            INSERT INTO aud_logs
                (id, entity_type, entity_id, operation,
                 operation_json, principal_id, application_id,
                 client_id, performed_at)
            VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
            """;

    private final ObjectMapper mapper;
    /// Decides the shape of the events written ([PayloadService#tableWrites]); only its
    /// [PayloadService#prepareInline] is used, which never calls the store.
    private final PayloadService payloads;

    /// A sink that writes the legacy shape ([PayloadService#none]).
    public PlatformSink(ObjectMapper mapper) {
        this(mapper, PayloadService.none());
    }

    public PlatformSink(ObjectMapper mapper, PayloadService payloads) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.payloads = Objects.requireNonNull(payloads, "payloads");
    }

    @Override
    public void writeEvent(DbTx tx, DomainEvent event) throws SQLException {
        String data = dataJson(event);
        String contextData = toJson(SinkSupport.contextData(event));
        String dedupId = event.eventType() + "-" + event.eventId();
        if (payloads.tableWrites()) {
            writeEventWithPayload(tx, event, data, contextData, dedupId);
            return;
        }

        try (PreparedStatement ps = tx.connection().prepareStatement(INSERT_EVENT)) {
            ps.setString(1, event.eventId());
            ps.setString(2, event.specVersion());
            ps.setString(3, event.eventType());
            ps.setString(4, event.source());
            ps.setString(5, event.subject());
            ps.setObject(6, utc(SinkSupport.eventTime(event)));
            ps.setString(7, data);
            ps.setString(8, SinkSupport.nullIfEmpty(event.correlationId()));
            ps.setString(9, SinkSupport.nullIfEmpty(event.causationId()));
            ps.setString(10, dedupId);
            ps.setString(11, SinkSupport.nullIfEmpty(event.messageGroup()));
            ps.setNull(12, Types.VARCHAR); // client_id
            ps.setString(13, contextData);
            ps.setObject(14, utc(Instant.now()));
            ps.executeUpdate();
        }
    }

    /// The new shape: the event's payload row and the event in one statement
    /// ([#INSERT_EVENT_WITH_PAYLOAD]). A refused payload is an [SQLException], which fails
    /// the use case's transaction.
    private void writeEventWithPayload(DbTx tx, DomainEvent event, String data, String contextData, String dedupId)
            throws SQLException {
        OffsetDateTime createdAt = utc(Instant.now());
        PayloadRow row = switch (payloads.prepareInline(List.of(
                new PayloadItem(null, createdAt.toInstant(), data.getBytes(StandardCharsets.UTF_8)))).getFirst()) {
            case Result.Ok<PayloadRow, Refusal>(PayloadRow r) -> r;
            case Result.Err<PayloadRow, Refusal>(Refusal why) -> throw new SQLException(
                    "event " + event.eventId() + ": " + why.code() + ": " + why.message());
        };
        try (PreparedStatement ps = tx.connection().prepareStatement(INSERT_EVENT_WITH_PAYLOAD)) {
            ps.setString(1, row.id());
            ps.setObject(2, createdAt);
            ps.setString(3, row.dataColumn());
            ps.setInt(4, row.size());
            ps.setString(5, event.eventId());
            ps.setString(6, event.specVersion());
            ps.setString(7, event.eventType());
            ps.setString(8, event.source());
            ps.setString(9, event.subject());
            ps.setObject(10, utc(SinkSupport.eventTime(event)));
            ps.setString(11, SinkSupport.nullIfEmpty(event.correlationId()));
            ps.setString(12, SinkSupport.nullIfEmpty(event.causationId()));
            ps.setString(13, dedupId);
            ps.setString(14, SinkSupport.nullIfEmpty(event.messageGroup()));
            ps.setNull(15, Types.VARCHAR); // client_id
            ps.setString(16, contextData);
            ps.setObject(17, createdAt);
            ps.setString(18, row.id());
            ps.executeUpdate();
        }
    }

    @Override
    public void writeAudit(DbTx tx, DomainEvent event, Object command) throws SQLException {
        // docs/spec/audit-redaction.md: the command document is redacted before it is
        // written anywhere — the name rule plus, for a command implementing AuditMasked,
        // its declared masked fields (SinkSupport is shared with OutboxSink).
        String commandJson = toJson(SinkSupport.redactedCommandJson(mapper, command));
        try (PreparedStatement ps = tx.connection().prepareStatement(INSERT_AUDIT)) {
            ps.setString(1, EntityType.AUDIT_LOG.generate());
            ps.setString(2, EventConventions.extractAggregateType(event.subject()));
            ps.setString(3, EventConventions.extractEntityId(event.subject()));
            ps.setString(4, SinkSupport.commandName(command));
            ps.setString(5, commandJson);
            // The actor always comes from the metadata directly, never from
            // event.principalId(): metadata().principalId() is the single
            // source of truth for who acted, and DomainEventContractTest
            // enforces that no DomainEvent record may declare a "principalId"
            // component that would shadow DomainEvent#principalId()'s default
            // and silently substitute the event's subject for its actor.
            ps.setString(6, SinkSupport.nullIfEmpty(event.metadata().principalId()));
            ps.setNull(7, Types.VARCHAR); // application_id
            ps.setNull(8, Types.VARCHAR); // client_id
            ps.setObject(9, utc(SinkSupport.eventTime(event)));
            ps.executeUpdate();
        }
    }

    private String dataJson(DomainEvent event) {
        Object data = event.data();
        if (data == null) return "{}";
        String json = toJson(data);
        return json.isEmpty() || "null".equals(json) ? "{}" : json;
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("could not serialise event/audit payload", e);
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
