package io.flowcatalyst.platform.event;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import io.flowcatalyst.db.generated.tables.MsgEvents;
import io.flowcatalyst.db.generated.tables.MsgEventsRead;
import io.flowcatalyst.db.generated.tables.records.MsgEventsReadRecord;
import io.flowcatalyst.db.generated.tables.records.MsgEventsRecord;
import io.flowcatalyst.platform.event.Event.ContextEntry;
import io.flowcatalyst.platform.event.Event.DataState;
import io.flowcatalyst.platform.event.Event.Projection;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.platform.shared.database.VisibilitySql;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.JoinedPayload;
import io.flowcatalyst.platform.shared.payloadstore.PayloadJoin;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;
import io.flowcatalyst.sdk.result.Result;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.OrderField;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.Select;
import org.jooq.Table;
import org.jooq.exception.TooManyRowsException;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS_READ;

/// `msg_events` (write side) + `msg_events_read` (read side) via jOOQ —
/// reads only (spec §9): the rows are written by the unit-of-work sink and
/// projected by the stream processor, never here. Every lockfile route reads
/// the projected table; [#findRecentRaw] is the one read over the write-side
/// table (spec §6). Pure CRUD — no domain decisions live here.
///
/// ## Both shapes of the data (payload-store spec, "Readers")
///
/// A row whose `payload_id` is `NULL` (the legacy shape) has its data in its own `data`
/// column. A row with one has it in the `msg_payloads` row `(payload_id, the row's own
/// created_at)`, and its own column is not used. Every read selects its rows first, with
/// its own filters, order and limit, and then joins each to its payload row by primary key
/// ([PayloadJoin]). A list never calls the payload store: data held in the database is
/// returned, offloaded data is left out ([DataState.LeftOut]). A read of one event
/// ([#findById], [#findRawById]) resolves it through the payload service, and when that
/// fails returns the event without it ([DataState.Unavailable]), logged at error.
/// `asText()`/`isTextual()` are deprecated in Jackson 3 for `stringValue()`/
/// `isString()`, which are NOT equivalent (throws on non-string, `null` not
/// `""` for JSON `null`) — kept deliberately, suppressed rather than migrated.
@SuppressWarnings("deprecation")
public final class EventRepository {

    private static final MsgEventsRead R = MSG_EVENTS_READ;
    private static final MsgEvents W = MSG_EVENTS;

    /// Filtered and raw reads: `limit <= 0` or `> MAX` falls back to the default (spec §7).
    static final int LIST_MAX_LIMIT = 1000;
    static final int LIST_DEFAULT_LIMIT = 100;
    /// Facet read: same guard family (spec §7).
    static final int FACET_MAX_LIMIT = 1000;
    static final int FACET_DEFAULT_LIMIT = 200;

    private static final Logger LOG = LoggerFactory.getLogger(EventRepository.class);

    /// Reads: jOOQ acquires and releases a pooled connection per query.
    private final DSLContext dsl;
    /// Resolves the offloaded data of the reads of one event; [PayloadService#none] when
    /// the repository was built without the platform's.
    private final PayloadService payloads;

    /// A repository with no payload store: legacy rows and rows whose data is held in the
    /// database read in full; offloaded data reads as unavailable.
    public EventRepository(DataSource dataSource) {
        this(dataSource, PayloadService.none());
    }

    public EventRepository(DataSource dataSource, PayloadService payloads) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
        this.payloads = Objects.requireNonNull(payloads, "payloads");
    }

    /// Filters for [#findWithFilters] (spec §3); `null` = no filter on that
    /// column, and an empty list is no filter either. `since` / `until` are
    /// inclusive bounds on `created_at` — the partition key. `visibility` is
    /// not a filter but whose view this is (spec §8) and is required — a
    /// caller states it, it never defaults open.
    public record ListFilter(String type, String source, String subject, String clientId, String correlationId,
                             Instant since, Instant until,
                             List<String> types, List<String> clientIds, List<String> applications,
                             List<String> subdomains, List<String> aggregates,
                             Visibility visibility) {
        public ListFilter {
            types = types == null ? List.of() : List.copyOf(types);
            clientIds = clientIds == null ? List.of() : List.copyOf(clientIds);
            applications = applications == null ? List.of() : List.copyOf(applications);
            subdomains = subdomains == null ? List.of() : List.copyOf(subdomains);
            aggregates = aggregates == null ? List.of() : List.copyOf(aggregates);
            Objects.requireNonNull(visibility, "visibility");
        }

        /// No filters, every row — the anchor's unfiltered view.
        public static ListFilter none() {
            return new ListFilter(null, null, null, null, null, null, null, null, null, null, null, null, Visibility.Everything.INSTANCE);
        }
    }

    /// The closed set of `msg_events_read` columns a facet may be taken over (spec §4).
    public enum Facet {
        TYPE(R.TYPE),
        SOURCE(R.SOURCE),
        SUBJECT(R.SUBJECT),
        CLIENT_ID(R.CLIENT_ID),
        CORRELATION_ID(R.CORRELATION_ID),
        APPLICATION(R.APPLICATION),
        SUBDOMAIN(R.SUBDOMAIN),
        AGGREGATE(R.AGGREGATE);

        private final Field<String> column;

        Facet(Field<String> column) {
            this.column = column;
        }
    }

    // ── Reads (msg_events_read) ────────────────────────────────────────────

    /// One projected row by id (spec §5) — `context` is empty, the projection present. A
    /// read of one event: offloaded data is resolved.
    public Optional<Event> findById(String id) {
        return one(readRows(dsl.selectFrom(R).where(R.ID.eq(id)), List.of()), id).map(this::resolve);
    }

    /// An event's `context_data` from the write-side `msg_events` (the
    /// projection has no context column): empty when the row has none or is
    /// no longer there (pruned partitions). The detail view fills it in after
    /// reading the projection (bug 22).
    public List<ContextEntry> contextById(String id) {
        return dsl.select(W.CONTEXT_DATA).from(W).where(W.ID.eq(id)).limit(1).fetchOptional(W.CONTEXT_DATA)
                .map(raw -> contextEntries(fromJsonb(raw, "msg_events.context_data")))
                .orElse(List.of());
    }

    /// Projected rows matching every filter and the visibility, newest first
    /// (`created_at DESC`), `offset` rows in, at most `limit` rows.
    public List<Event> findWithFilters(ListFilter f, int limit, int offset) {
        Condition where = DSL.noCondition();
        if (f.type() != null) where = where.and(R.TYPE.eq(f.type()));
        if (!f.types().isEmpty()) where = where.and(R.TYPE.in(f.types()));
        if (f.source() != null) where = where.and(R.SOURCE.eq(f.source()));
        if (f.subject() != null) where = where.and(R.SUBJECT.eq(f.subject()));
        if (f.clientId() != null) where = where.and(R.CLIENT_ID.eq(f.clientId()));
        if (!f.clientIds().isEmpty()) where = where.and(R.CLIENT_ID.in(f.clientIds()));
        where = where.and(VisibilitySql.toCondition(f.visibility(), R.CLIENT_ID)); // spec §8
        if (!f.applications().isEmpty()) where = where.and(R.APPLICATION.in(f.applications()));
        if (!f.subdomains().isEmpty()) where = where.and(R.SUBDOMAIN.in(f.subdomains()));
        if (!f.aggregates().isEmpty()) where = where.and(R.AGGREGATE.in(f.aggregates()));
        if (f.correlationId() != null) where = where.and(R.CORRELATION_ID.eq(f.correlationId()));
        if (f.since() != null) where = where.and(R.CREATED_AT.ge(f.since().atOffset(ZoneOffset.UTC)));
        if (f.until() != null) where = where.and(R.CREATED_AT.le(f.until().atOffset(ZoneOffset.UTC)));
        return readRows(dsl.selectFrom(R)
                        .where(where)
                        .orderBy(R.CREATED_AT.desc())
                        .limit(guard(limit, LIST_MAX_LIMIT, LIST_DEFAULT_LIMIT))
                        .offset(Math.max(offset, 0)),
                List.of(page -> page.field(R.CREATED_AT).desc()))
                .stream().map(Read::event).toList();
    }

    /// The distinct non-null values of one facet column, ascending, at most
    /// `limit`, of the rows `visibility` may see — the list's tenant scope
    /// (bug 18: a client user saw every tenant's values).
    public List<String> distinctValues(Facet facet, int limit, Visibility visibility) {
        return dsl.selectDistinct(facet.column).from(R)
                .where(facet.column.isNotNull())
                .and(VisibilitySql.toCondition(Objects.requireNonNull(visibility, "visibility"), R.CLIENT_ID))
                .orderBy(facet.column.asc())
                .limit(guard(limit, FACET_MAX_LIMIT, FACET_DEFAULT_LIMIT))
                .fetch(facet.column);
    }

    // ── Reads (msg_events) ─────────────────────────────────────────────────

    /// The most recent `limit` write-side rows, newest first, with their
    /// `context_data` and no projection (spec §6). A list: offloaded data is left out.
    public List<Event> findRecentRaw(int limit) {
        return writeRows(dsl.selectFrom(W)
                        .orderBy(W.CREATED_AT.desc())
                        .limit(guard(limit, LIST_MAX_LIMIT, LIST_DEFAULT_LIMIT)),
                List.of(page -> page.field(W.CREATED_AT).desc()))
                .stream().map(Read::event).toList();
    }

    /// One write-side row by id, with its `context_data` and no projection —
    /// the detail counterpart of [#findRecentRaw] (`GET /bff/debug/events/{id}`).
    /// Unlike [#findById] (the projected, `msg_events_read` lookup) this is
    /// NOT client-scoped: the debug list this mirrors already hands every raw
    /// row to any holder of `event:view-raw`, so scoping only the detail would
    /// be inconsistent without adding any real protection. A read of one event: offloaded
    /// data is resolved.
    public Optional<Event> findRawById(String id) {
        return one(writeRows(dsl.selectFrom(W).where(W.ID.eq(id)), List.of()), id).map(this::resolve);
    }

    /// The one row a by-id read found, as `fetchOptional` answered before the join: more
    /// than one is an error.
    private static Optional<Read> one(List<Read> rows, String id) {
        if (rows.size() > 1) throw new TooManyRowsException("event " + id + ": more than one row");
        return rows.stream().findFirst();
    }

    // ── The payload join and resolution ────────────────────────────────────

    /// One event as a read selected it, and the payload row still to be read from the
    /// payload store when a read of one event returns it: `unread` is set only for an event
    /// of the new shape whose payload row did not hold the data (offloaded, or the row is
    /// gone), `null` otherwise.
    private record Read(Event event, JoinedPayload unread) {
    }

    /// The rows `page` selects from `msg_events_read`, each joined to its payload row,
    /// ordered by `order` over the page (none for a read of one row).
    private List<Read> readRows(Select<MsgEventsReadRecord> page,
                                List<Function<Table<MsgEventsReadRecord>, OrderField<?>>> order) {
        Table<MsgEventsReadRecord> e = page.asTable("e");
        PayloadJoin join = PayloadJoin.on(e.field(R.PAYLOAD_ID), e.field(R.CREATED_AT));
        return dsl.select(e.fields()).select(join.fields())
                .from(e).leftJoin(join.table()).on(DSL.trueCondition())
                .orderBy(order.stream().map(o -> o.apply(e)).toList())
                .fetch(r -> toEntity(r.into(e), join, r));
    }

    /// [#readRows] over `msg_events`.
    private List<Read> writeRows(Select<MsgEventsRecord> page,
                                 List<Function<Table<MsgEventsRecord>, OrderField<?>>> order) {
        Table<MsgEventsRecord> e = page.asTable("e");
        PayloadJoin join = PayloadJoin.on(e.field(W.PAYLOAD_ID), e.field(W.CREATED_AT));
        return dsl.select(e.fields()).select(join.fields())
                .from(e).leftJoin(join.table()).on(DSL.trueCondition())
                .orderBy(order.stream().map(o -> o.apply(e)).toList())
                .fetch(r -> toEntity(r.into(e), join, r));
    }

    /// A read of one event: its offloaded data read from the payload store (through the
    /// cache). When that fails the event is returned without data, marked
    /// [DataState.Unavailable] and logged at error (never the data). Nothing is called for
    /// any other event.
    private Event resolve(Read read) {
        JoinedPayload p = read.unread();
        if (p == null) return read.event();
        return switch (payloads.resolve(p.stored())) {
            case Result.Ok<byte[], ReadFailure>(byte[] bytes) -> read.event().withData(
                    RawJson.of(new String(bytes, StandardCharsets.UTF_8), "msg_payloads payload " + p.id()),
                    new DataState.Present(p.size()));
            case Result.Err<byte[], ReadFailure>(ReadFailure why) -> {
                LOG.atError().setMessage("event data unavailable")
                        .addKeyValue("event_id", read.event().id())
                        .addKeyValue("payload_id", p.id())
                        .addKeyValue("reason", why.message())
                        .log();
                yield read.event().withData(null, new DataState.Unavailable(p.size()));
            }
        };
    }

    /// The data of a selected row and what to say about it: the legacy column, or the
    /// joined payload row of an event of the new shape (whose own column is not used).
    /// `unread` as in [Read].
    private record Data(JsonNode node, DataState state, JoinedPayload unread) {
    }

    /// A legacy row's data: the column parsed, its size the stored text's length in bytes.
    private static Data legacyData(String text, String column) {
        JsonNode node = fromJsonText(text, column);
        if (node == null || node.isNull()) return new Data(null, new DataState.Absent(), null);
        return new Data(node, new DataState.Present(text.getBytes(StandardCharsets.UTF_8).length), null);
    }

    /// A new-shape row's data: held in the database, returned as the producer sent it
    /// (compacted, see [RawJson]); offloaded, left out for a list and kept for
    /// [#resolve]; no payload row, absent for a list and missing for a read of one.
    private static Data payloadData(JoinedPayload p) {
        var held = p.data();
        if (held.isPresent()) {
            return new Data(RawJson.of(held.get(), "msg_payloads payload " + p.id()), new DataState.Present(p.size()),
                    null);
        }
        DataState state = p.offloaded() ? new DataState.LeftOut(p.size()) : new DataState.Absent();
        return new Data(null, state, p);
    }

    /// Out-of-range limits are corrected, not rejected (spec §7): none (≤ 0)
    /// is the default, one above the cap is clamped to it (bug 21; it fell
    /// back to the default).
    private static int guard(int limit, int max, int fallback) {
        return limit <= 0 ? fallback : Math.min(limit, max);
    }

    // ── Writes (infra ingest — no unit of work, sdk-ingest spec §1/§3) ──────

    /// One batch insert for `POST /api/events`(`/batch`): bare
    /// `ON CONFLICT DO NOTHING` (spec §3.1) — the conflict target is the
    /// unique index on `(deduplication_id, created_at)`, so a repeated
    /// `deduplicationId` silently drops that row without aborting the rest.
    /// One JDBC batch, one round trip; empty input is a no-op.
    public void insertBatch(List<Event> events) {
        if (events.isEmpty()) return;
        var queries = events.stream().map(this::insertQuery).toList();
        dsl.batch(queries).execute();
    }

    private org.jooq.Insert<MsgEventsRecord> insertQuery(Event e) {
        return dsl.insertInto(W)
                .set(W.ID, e.id())
                .set(W.SPEC_VERSION, e.specVersion())
                .set(W.TYPE, e.type())
                .set(W.SOURCE, e.source())
                .set(W.SUBJECT, e.subject())
                .set(W.TIME, e.time().atOffset(ZoneOffset.UTC))
                .set(W.DATA, JSONB.jsonb(Json.write(e.data())))
                .set(W.CORRELATION_ID, e.correlationId())
                .set(W.CAUSATION_ID, e.causationId())
                .set(W.DEDUPLICATION_ID, e.deduplicationId())
                .set(W.MESSAGE_GROUP, e.messageGroup())
                .set(W.CLIENT_ID, e.clientId())
                .set(W.CONTEXT_DATA, JSONB.jsonb(Json.write(e.context())))
                .set(W.CREATED_AT, e.createdAt().atOffset(ZoneOffset.UTC))
                .onConflictDoNothing();
    }

    // ── Row ↔ entity ───────────────────────────────────────────────────────

    private static Read toEntity(MsgEventsReadRecord row, PayloadJoin join, Record joined) {
        Data data = join.read(joined, row.getPayloadId()).map(EventRepository::payloadData)
                .orElseGet(() -> legacyData(row.getData(), "msg_events_read.data"));
        return new Read(new Event(
                row.getId(),
                row.getSpecVersion(),
                row.getType(),
                row.getSource(),
                row.getSubject(),
                row.getTime().toInstant(),
                data.node(),
                List.of(),
                row.getDeduplicationId(),
                row.getClientId(),
                row.getMessageGroup(),
                row.getCorrelationId(),
                row.getCausationId(),
                row.getCreatedAt().toInstant(),
                new Projection(row.getApplication(), row.getSubdomain(), row.getAggregate(), row.getProjectedAt().toInstant()),
                data.state()), data.unread());
    }

    private static Read toEntity(MsgEventsRecord row, PayloadJoin join, Record joined) {
        Data data = join.read(joined, row.getPayloadId()).map(EventRepository::payloadData)
                .orElseGet(() -> legacyData(row.getData() == null ? null : row.getData().data(), "msg_events.data"));
        return new Read(new Event(
                row.getId(),
                row.getSpecVersion(),
                row.getType(),
                row.getSource(),
                row.getSubject(),
                row.getTime().toInstant(),
                data.node(),
                contextEntries(fromJsonb(row.getContextData(), "msg_events.context_data")),
                row.getDeduplicationId(),
                row.getClientId(),
                row.getMessageGroup(),
                row.getCorrelationId(),
                row.getCausationId(),
                row.getCreatedAt().toInstant(),
                null,
                data.state()), data.unread());
    }

    /// `context_data` → entries; anything but an array of `{key, value}` objects reads as empty (spec §6).
    private static List<ContextEntry> contextEntries(JsonNode node) {
        if (node == null || !node.isArray()) return List.of();
        var out = new ArrayList<ContextEntry>(node.size());
        for (JsonNode e : node) {
            if (e.hasNonNull("key") && e.hasNonNull("value")) out.add(new ContextEntry(e.get("key").asText(), e.get("value").asText()));
        }
        return out;
    }

    private static JsonNode fromJsonb(JSONB jsonb, String column) {
        return jsonb == null ? null : fromJsonText(jsonb.data(), column);
    }

    /// A `NULL`/empty column is absent; text that is not JSON is a data
    /// fault surfaced as a failure (spec §9), never silently read as absent.
    private static JsonNode fromJsonText(String text, String column) {
        if (text == null || text.isBlank()) return null;
        try {
            return Json.MAPPER.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalStateException(column + " is not valid JSON", e);
        }
    }
}
