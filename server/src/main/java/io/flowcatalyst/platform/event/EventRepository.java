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
import io.flowcatalyst.platform.shared.payloadstore.PayloadItem;
import io.flowcatalyst.platform.shared.payloadstore.PayloadJoin;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.sdk.result.Result;
import org.jooq.CommonTableExpression;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertSetMoreStep;
import org.jooq.JSONB;
import org.jooq.OrderField;
import org.jooq.Query;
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
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;

/// `msg_events` (write side) + `msg_events_read` (read side) via jOOQ (spec §9):
/// the platform's own events are written by the unit-of-work sink and projected by
/// the stream processor; this class writes only the ingested events ([#ingest]). Every lockfile route reads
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

    /// The payload service the writes follow ([PayloadService#tableWrites]) and the reads of
    /// one event resolve through.
    public PayloadService payloads() {
        return payloads;
    }

    /// One event to ingest and its data as the producer sent it, byte for byte: what the
    /// payload table stores for it (payload-store spec, "Writers"). The legacy shape
    /// ignores the bytes and stores [Event#data] as JSONB, as it always has.
    ///
    /// @param data the data's bytes as received (copied in)
    public record Incoming(Event event, byte[] data) {
        public Incoming {
            Objects.requireNonNull(event, "event");
            data = Objects.requireNonNull(data, "data").clone();
        }

        /// An event whose data exists only as the parsed tree (one built in memory): the
        /// data as the platform mapper writes it, the text the legacy column stores for it
        /// (`null` for an event with no data).
        public static Incoming of(Event event) {
            return new Incoming(event, Json.write(event.data()).getBytes(StandardCharsets.UTF_8));
        }

        /// Never the data.
        @Override
        public String toString() {
            return "Incoming[event=" + event.id() + ", " + data.length + " bytes]";
        }
    }

    /// The ingest write for `POST /api/events`(`/batch`) and a function's events: one
    /// result per event, in order, `Ok` with the event when it was written or dropped as a
    /// conflict, `Err` with the reason the payload service refused its data. Bare
    /// `ON CONFLICT DO NOTHING` (spec §3.1): the conflict target is the unique index on
    /// `(deduplication_id, created_at)` (or the primary key), so a repeat silently drops
    /// that row without aborting the rest. There is no duplicate query before the insert.
    /// One JDBC batch, one round trip; empty input is a no-op.
    ///
    /// The shape follows the writers' switch ([PayloadService#tableWrites]):
    ///
    ///   - off: `msg_events.data` holds the data as JSONB, exactly as before; the bytes are
    ///     not used, nothing is refused and the store is never called.
    ///   - on: the bytes of every event are prepared first ([PayloadService#prepare]: the
    ///     store, when one is configured, is written here, before the insert and with no
    ///     transaction open). An event the service refuses is not written. Each other event
    ///     is written with `payload_id` and a NULL `data`, together with its payload row in
    ///     one statement ([#insertWithPayload]) that inserts the payload row only when the
    ///     event row was inserted, so a dropped conflict leaves no payload row.
    public List<Result<Event, Refusal>> ingest(List<Incoming> events) {
        if (events.isEmpty()) return List.of();
        var out = new ArrayList<Result<Event, Refusal>>(events.size());
        var queries = new ArrayList<Query>(events.size());
        if (!payloads.tableWrites()) {
            for (Incoming in : events) {
                queries.add(insertQuery(in.event()));
                out.add(Result.ok(in.event()));
            }
            dsl.batch(queries).execute();
            return out;
        }
        List<PayloadItem> items = events.stream()
                .map(in -> new PayloadItem(in.event().clientId(), in.event().createdAt(), in.data))
                .toList();
        List<Result<PayloadRow, Refusal>> prepared = payloads.prepare(items);
        for (int i = 0; i < events.size(); i++) {
            Event e = events.get(i).event();
            switch (prepared.get(i)) {
                case Result.Ok<PayloadRow, Refusal>(PayloadRow row) -> {
                    queries.add(insertWithPayload(e, row));
                    out.add(Result.ok(e));
                }
                case Result.Err<PayloadRow, Refusal>(Refusal why) -> out.add(Result.err(why));
            }
        }
        if (!queries.isEmpty()) dsl.batch(queries).execute();
        return out;
    }

    /// The deduplication ids of `deduplicationIds` that a stored `msg_events` row
    /// already carries (Go `dropDuplicates`' lookup). [#ingest] makes no such
    /// lookup (its bare `ON CONFLICT` catches only a repeat with the same
    /// `created_at`); a writer that must store an event once per id whatever
    /// its `created_at` (the ingestion runtime's events) drops these first.
    public java.util.Set<String> storedDeduplicationIds(java.util.Collection<String> deduplicationIds) {
        if (deduplicationIds.isEmpty()) return java.util.Set.of();
        return java.util.Set.copyOf(dsl.selectDistinct(W.DEDUPLICATION_ID).from(W)
                .where(W.DEDUPLICATION_ID.in(deduplicationIds)).fetch(W.DEDUPLICATION_ID));
    }

    /// Each of `deduplicationIds` that a stored `msg_events` row carries, mapped to
    /// the id of the earliest such row (Go `IDsByDeduplicationID`): a caller that
    /// must answer, after [#ingest], which event each of a batch's items is (its
    /// own, or one an earlier request stored). One query; an id with no row is absent.
    public java.util.Map<String, String> idsByDeduplicationId(java.util.Collection<String> deduplicationIds) {
        if (deduplicationIds.isEmpty()) return java.util.Map.of();
        var out = new java.util.HashMap<String, String>();
        dsl.select(W.DEDUPLICATION_ID, W.ID).distinctOn(W.DEDUPLICATION_ID).from(W)
                .where(W.DEDUPLICATION_ID.in(deduplicationIds))
                .orderBy(W.DEDUPLICATION_ID, W.CREATED_AT.asc())
                .fetch().forEach(r -> out.put(r.value1(), r.value2()));
        return out;
    }

    /// [#ingest] for events built in memory ([Incoming#of]), by a caller that answers no
    /// item on its own. A refusal of the payload service (switch on) is an
    /// [IllegalStateException] after the other events were written.
    public void insertBatch(List<Event> events) {
        var results = ingest(events.stream().map(Incoming::of).toList());
        for (int i = 0; i < results.size(); i++) {
            if (results.get(i) instanceof Result.Err<Event, Refusal>(Refusal why)) {
                throw new IllegalStateException("event " + events.get(i).id() + ": " + why.code() + ": " + why.message());
            }
        }
    }

    /// The legacy shape: the data in `msg_events.data`, as JSONB.
    private org.jooq.Insert<MsgEventsRecord> insertQuery(Event e) {
        return eventRow(e)
                .set(W.DATA, JSONB.jsonb(Json.write(e.data())))
                .onConflictDoNothing();
    }

    /// An event of the new shape and its payload row, in one statement:
    ///
    /// ```sql
    /// WITH e AS (INSERT INTO msg_events (..., payload_id) VALUES (..., <row id>)
    ///            ON CONFLICT DO NOTHING RETURNING created_at)
    /// INSERT INTO msg_payloads (id, created_at, data, ref, size)
    /// SELECT <row id>, e.created_at, <data>, <ref>, <size> FROM e
    /// ```
    ///
    /// `msg_events.data` is NULL. The payload row takes the inserted event's own
    /// `created_at`, and is inserted only when the event row was: a conflict the bare
    /// `ON CONFLICT DO NOTHING` drops returns no row from `e`, so nothing is selected.
    private Query insertWithPayload(Event e, PayloadRow p) {
        CommonTableExpression<MsgEventsRecord> inserted = DSL.name("e").as(eventRow(e)
                .set(W.PAYLOAD_ID, p.id())
                .onConflictDoNothing()
                .returning(W.CREATED_AT));
        return dsl.with(inserted)
                .insertInto(MSG_PAYLOADS, MSG_PAYLOADS.ID, MSG_PAYLOADS.CREATED_AT, MSG_PAYLOADS.DATA,
                        MSG_PAYLOADS.REF, MSG_PAYLOADS.SIZE)
                .select(DSL.select(DSL.val(p.id()), inserted.field(W.CREATED_AT),
                                DSL.val(p.dataColumn(), String.class), DSL.val(p.refColumn(), String.class),
                                DSL.val(p.size()))
                        .from(inserted));
    }

    /// Every column of an ingested event but the data, which the two shapes write apart.
    private InsertSetMoreStep<MsgEventsRecord> eventRow(Event e) {
        return dsl.insertInto(W)
                .set(W.ID, e.id())
                .set(W.SPEC_VERSION, e.specVersion())
                .set(W.TYPE, e.type())
                .set(W.SOURCE, e.source())
                .set(W.SUBJECT, e.subject())
                .set(W.TIME, e.time().atOffset(ZoneOffset.UTC))
                .set(W.CORRELATION_ID, e.correlationId())
                .set(W.CAUSATION_ID, e.causationId())
                .set(W.DEDUPLICATION_ID, e.deduplicationId())
                .set(W.MESSAGE_GROUP, e.messageGroup())
                .set(W.CLIENT_ID, e.clientId())
                .set(W.CONTEXT_DATA, JSONB.jsonb(Json.write(e.context())))
                .set(W.CREATED_AT, e.createdAt().atOffset(ZoneOffset.UTC));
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
