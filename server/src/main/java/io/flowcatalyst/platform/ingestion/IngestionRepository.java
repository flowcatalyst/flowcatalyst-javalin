package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.db.generated.tables.IngIngestions;
import io.flowcatalyst.db.generated.tables.IngVersions;
import io.flowcatalyst.db.generated.tables.records.IngIngestionsRecord;
import io.flowcatalyst.db.generated.tables.records.IngVersionsRecord;
import io.flowcatalyst.platform.shared.CorruptRowException;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.platform.shared.database.VisibilitySql;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.sdk.usecase.jdbc.Persist;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.postgresql.util.PSQLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.APP_APPLICATIONS;
import static io.flowcatalyst.db.generated.Tables.ING_INGESTIONS;
import static io.flowcatalyst.db.generated.Tables.ING_LEASES;
import static io.flowcatalyst.db.generated.Tables.ING_ROUTE_STATES;
import static io.flowcatalyst.db.generated.Tables.ING_SECRET_FETCHES;
import static io.flowcatalyst.db.generated.Tables.ING_TRACE_LOG;
import static io.flowcatalyst.db.generated.Tables.ING_TRACE_WINDOWS;
import static io.flowcatalyst.db.generated.Tables.ING_VERSIONS;
import static io.flowcatalyst.db.generated.Tables.TNT_CLIENTS;

/// `ing_ingestions` and `ing_versions` via jOOQ (`docs/spec/ingestion.md` §5.3):
/// the [Ingestion] store. Reads go through the pool; writes only on the unit
/// of work's transaction ([Persist]).
///
/// A definition is stored as Go writes it ([Definition#toJsonText]), and read
/// strictly: a row that does not read as a definition (edited by hand, or
/// holding a field this build does not know) fails loudly as a corrupt row,
/// never as some other definition (X-06).
///
/// A version's digest is computed by the database from the `jsonb` text of
/// its definition, at insert and at lookup, with the expression Go 093
/// backfilled with: one canonical form, shared with the Go platform. That
/// expression is the one plain-SQL fragment here.
public final class IngestionRepository implements Persist<Ingestion> {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionRepository.class);
    private static final IngIngestions I = ING_INGESTIONS;
    private static final IngVersions V = ING_VERSIONS;
    private static final String CODE_CONSTRAINT = "uq_ing_ingestions_code";

    private final DSLContext dsl;
    private final IngestionTraceRepository traces;

    public IngestionRepository(DataSource dataSource) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
        this.traces = new IngestionTraceRepository(dsl);
    }

    /// The ingestions' trace windows and records, over the same pool.
    public IngestionTraceRepository traces() {
        return traces;
    }

    /// The pool this repository reads through (the unheld count and the retention sweep read it too).
    DSLContext dsl() {
        return dsl;
    }

    // ── Reads ──────────────────────────────────────────────────────────────

    /// The ingestion's secret fetch rows, by secret name, then newest first
    /// (Go `ListSecretFetches`). The runtime API writes them.
    public List<SecretFetch> listSecretFetches(String ingestionId) {
        var F = ING_SECRET_FETCHES;
        return dsl.selectFrom(F).where(F.INGESTION_ID.eq(ingestionId))
                .orderBy(F.SECRET_NAME, F.LAST_FETCHED_AT.desc(), F.RUNTIME_ID)
                .fetch(r -> new SecretFetch(r.getIngestionId(), r.getSecretName(), r.getRuntimeId(), r.getVersion(),
                        r.getPrincipalId(), r.getLastFetchedAt().toInstant(), r.getFetchCount()));
    }

    /// Notes a successful fetch of the secret `name` of the ingestion by the
    /// runtime, by the database's clock (Go `RecordSecretFetch`): the row of
    /// (ingestion, name, runtime) is created, or its time, version and principal
    /// replaced and its count raised. Never the value.
    ///
    /// @param principalId the runtime's service account; `null` or `""` when unknown
    public void recordSecretFetch(String ingestionId, String name, String runtimeId, int version, String principalId) {
        var F = ING_SECRET_FETCHES;
        String principal = principalId == null || principalId.isEmpty() ? null : principalId;
        dsl.insertInto(F)
                .set(F.INGESTION_ID, ingestionId).set(F.SECRET_NAME, name).set(F.RUNTIME_ID, runtimeId).set(F.VERSION, version)
                .set(F.PRINCIPAL_ID, principal).set(F.LAST_FETCHED_AT, DSL.currentOffsetDateTime()).set(F.FETCH_COUNT, 1L)
                .onConflict(F.INGESTION_ID, F.SECRET_NAME, F.RUNTIME_ID).doUpdate()
                .set(F.VERSION, DSL.excluded(F.VERSION)).set(F.PRINCIPAL_ID, DSL.excluded(F.PRINCIPAL_ID))
                .set(F.LAST_FETCHED_AT, DSL.excluded(F.LAST_FETCHED_AT)).set(F.FETCH_COUNT, F.FETCH_COUNT.plus(1L))
                .execute();
    }

    /// Queues a "test connection" request (Go `QueueTest`): see [IngestionTestRequest].
    ///
    /// @param ingestionId the saved ingestion tested; `null` for a definition not saved yet
    /// @param def         the effective definition to try
    /// @param requestedBy the principal who asked; `null` for none
    public IngestionTestRequest queueTest(io.flowcatalyst.sdk.usecase.jdbc.DbTx tx, String ingestionId, String applicationId,
                                          String clientId, Definition def, String requestedBy, Instant now) {
        return IngestionTestRequest.queue(DSL.using(tx.connection(), SQLDialect.POSTGRES), ingestionId, applicationId, clientId,
                def, requestedBy, now);
    }

    /// A test request by id (Go `FindTest`); empty when there is none.
    ///
    /// @throws io.flowcatalyst.platform.shared.CorruptRowException a row that does not read
    public Optional<IngestionTestRequest> findTest(String id) {
        return IngestionTestRequest.find(dsl, id);
    }

    public Optional<Ingestion> findById(String id) {
        return findOne(I.ID.eq(id));
    }

    /// By the unique (application, client, code).
    public Optional<Ingestion> findByCode(String applicationId, String clientId, String code) {
        return findOne(I.APPLICATION_ID.eq(applicationId).and(I.CLIENT_ID.eq(clientId)).and(I.CODE.eq(code)));
    }

    /// The ingestions a set owns, by client and code.
    public List<Ingestion> listManagedBy(String setId) {
        return List.copyOf(dsl.selectFrom(I).where(I.MANAGED_BY.eq(setId)).orderBy(I.CLIENT_ID, I.CODE).fetch()
                .map(IngestionRepository::toEntity));
    }

    /// How many ingestions an application owns, across all clients (an
    /// integration application that owns any may not stop being one).
    public int countByApplication(String applicationId) {
        return dsl.fetchCount(I, I.APPLICATION_ID.eq(applicationId));
    }

    private Optional<Ingestion> findOne(Condition where) {
        return dsl.selectFrom(I).where(where).fetchOptional().map(IngestionRepository::toEntity);
    }

    /// Whether a list shows `ACTIVE` or `PAUSED` ingestions.
    public enum Status {
        ACTIVE, PAUSED;

        /// The `status` filter as the API takes it.
        ///
        /// @throws UseCaseException validation `INGESTION_FILTER_INVALID`
        public static Status parseWire(String s) {
            return switch (s) {
                case "ACTIVE" -> ACTIVE;
                case "PAUSED" -> PAUSED;
                case null, default -> throw UseCaseException.validation("INGESTION_FILTER_INVALID", "status must be ACTIVE or PAUSED");
            };
        }
    }

    /// Which applications' ingestions a caller reaches.
    public sealed interface Applications {

        /// Every application's.
        record All() implements Applications {
        }

        /// Only these applications' (an application-scoped service account); an
        /// empty list reaches none.
        record Only(List<String> applicationIds) implements Applications {
            public Only {
                applicationIds = List.copyOf(applicationIds);
            }
        }
    }

    /// What [#list] returns. `null` is no filter for a column; the two reach
    /// components are required (whose view the list is, never a default).
    ///
    /// @param applicationCode the owning application's code
    /// @param clientId        the client's id
    /// @param q               matches the code or the name, ignoring case, literally (`%` and `_` are not wildcards)
    /// @param status          active or paused
    /// @param kind            a source kind; a custom source matches by its type too
    /// @param clients         the clients the caller reaches
    /// @param applications    the applications the caller reaches
    /// @param after           the [Page#next] of the previous page; `null` starts at the beginning
    /// @param limit           the page size: 50 when 0 or less, at most 200
    public record ListFilter(String applicationCode, String clientId, String q, Status status, String kind,
                             Visibility clients, Applications applications, String after, int limit) {
        public ListFilter {
            Objects.requireNonNull(clients, "clients");
            Objects.requireNonNull(applications, "applications");
        }

        /// No column filter, reaching everything.
        public static ListFilter everything() {
            return new ListFilter(null, null, null, null, null, Visibility.Everything.INSTANCE, new Applications.All(), null, 0);
        }
    }

    /// An ingestion with its application's code and its client's identifier, for display.
    public record ListItem(Ingestion ingestion, String applicationCode, String clientIdentifier) {
    }

    /// One page of a list.
    ///
    /// @param next the cursor of the next page; `null` on the last
    public record Page(List<ListItem> items, String next) {
        public Page {
            items = List.copyOf(items);
        }
    }

    /// Ingestions matching `f`, oldest id first, a page at a time.
    public Page list(ListFilter f) {
        List<Condition> where = new ArrayList<>();
        if (f.applicationCode() != null) where.add(APP_APPLICATIONS.CODE.eq(f.applicationCode()));
        if (f.clientId() != null) where.add(I.CLIENT_ID.eq(f.clientId()));
        if (f.q() != null && !GoText.isBlank(f.q())) {
            String like = "%" + escapeLike(GoText.trimSpace(f.q())) + "%";
            where.add(I.CODE.likeIgnoreCase(like, '\\').or(I.NAME.likeIgnoreCase(like, '\\')));
        }
        if (f.status() != null) {
            where.add(switch (f.status()) {
                case ACTIVE -> I.ACTIVE.isTrue();
                case PAUSED -> I.ACTIVE.isFalse();
            });
        }
        if (f.kind() != null) {
            Field<String> kind = DSL.jsonbGetAttributeAsText(I.SOURCE, "kind");
            Field<String> type = DSL.jsonbGetAttributeAsText(I.SOURCE, "type");
            where.add(kind.eq(f.kind()).or(kind.eq(BuiltInKind.CUSTOM.wire()).and(type.eq(f.kind()))));
        }
        where.add(VisibilitySql.toCondition(f.clients(), I.CLIENT_ID));
        switch (f.applications()) {
            case Applications.All _ -> {
            }
            case Applications.Only only -> where.add(I.APPLICATION_ID.in(only.applicationIds()));
        }
        if (f.after() != null) where.add(I.ID.gt(f.after()));
        int limit = f.limit() <= 0 ? 50 : Math.min(f.limit(), 200);

        var rows = dsl.select(I.asterisk(), APP_APPLICATIONS.CODE, TNT_CLIENTS.IDENTIFIER)
                .from(I)
                .join(APP_APPLICATIONS).on(APP_APPLICATIONS.ID.eq(I.APPLICATION_ID))
                .join(TNT_CLIENTS).on(TNT_CLIENTS.ID.eq(I.CLIENT_ID))
                .where(where)
                .orderBy(I.ID)
                .limit(limit + 1)
                .fetch();
        List<ListItem> items = new ArrayList<>();
        String next = null;
        for (int n = 0; n < rows.size(); n++) {
            if (n == limit) {
                next = items.getLast().ingestion().id();
                break;
            }
            Record r = rows.get(n);
            items.add(new ListItem(toEntity(r.into(I)), r.get(APP_APPLICATIONS.CODE), r.get(TNT_CLIENTS.IDENTIFIER)));
        }
        return new Page(items, next);
    }

    /// The ingestions runtimes run (Go `liveIngestions`), read through `t`, the
    /// poll's transaction: active, with a live version, of a client that is
    /// active (a suspended or deactivated client's ingestions run nowhere),
    /// confined to the caller's reach, in id order. A row that does not read
    /// is left out (logged by the reader): one bad row must not stop every
    /// runtime.
    public List<ListItem> liveIngestions(DSLContext t, Visibility clients, Applications applications) {
        return liveIngestions(t, clients, applications, null);
    }

    /// [#liveIngestions(DSLContext, Visibility, Applications)] of these ids only
    /// (`null`: every one; Go's `ids` argument, which the unheld count passes).
    public List<ListItem> liveIngestions(DSLContext t, Visibility clients, Applications applications, java.util.Collection<String> ids) {
        List<Condition> where = new ArrayList<>();
        if (ids != null) where.add(I.ID.in(ids));
        where.add(I.ACTIVE.isTrue().and(I.VERSION.gt(0)));
        where.add(TNT_CLIENTS.STATUS.eq("ACTIVE"));
        where.add(VisibilitySql.toCondition(clients, I.CLIENT_ID));
        switch (applications) {
            case Applications.All _ -> {
            }
            case Applications.Only only -> where.add(I.APPLICATION_ID.in(only.applicationIds()));
        }
        var rows = t.select(I.asterisk(), APP_APPLICATIONS.CODE, TNT_CLIENTS.IDENTIFIER)
                .from(I)
                .join(APP_APPLICATIONS).on(APP_APPLICATIONS.ID.eq(I.APPLICATION_ID))
                .join(TNT_CLIENTS).on(TNT_CLIENTS.ID.eq(I.CLIENT_ID))
                .where(where)
                .orderBy(I.ID)
                .fetch();
        List<ListItem> out = new ArrayList<>(rows.size());
        for (Record r : rows) {
            try {
                out.add(new ListItem(toEntity(r.into(I)), r.get(APP_APPLICATIONS.CODE), r.get(TNT_CLIENTS.IDENTIFIER)));
            } catch (CorruptIngestionException e) {
                // logged by the reader; the other ingestions are listed
            }
        }
        return out;
    }

    /// The ingestions with these ids that read (Go `IngestionFindByIDs` with
    /// `rowToIngestion`'s skip), through `t`: a report names them, and one
    /// row that does not read must not lose the rest of the report.
    public List<Ingestion> findReadableByIds(DSLContext t, java.util.Collection<String> ids) {
        if (ids.isEmpty()) return List.of();
        List<Ingestion> out = new ArrayList<>();
        for (IngIngestionsRecord row : t.selectFrom(I).where(I.ID.in(ids)).fetch()) {
            try {
                out.add(toEntity(row));
            } catch (CorruptIngestionException e) {
                // logged by the reader
            }
        }
        return out;
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /// One saved version; empty when the ingestion has not saved it.
    public Optional<IngestionVersion> findVersion(String ingestionId, int number) {
        return dsl.selectFrom(V).where(V.INGESTION_ID.eq(ingestionId).and(V.VERSION.eq(number))).fetchOptional()
                .map(IngestionRepository::toVersion);
    }

    /// The newest saved version of the ingestion whose definition says what
    /// `def` says: the same digest of the canonical form, and the same `jsonb`,
    /// so a hash collision cannot match. A save that matches one reuses it
    /// instead of saving a duplicate.
    public Optional<IngestionVersion> findVersionByDefinition(String ingestionId, Definition def) {
        String json = def.toJsonText();
        return dsl.selectFrom(V)
                .where(V.INGESTION_ID.eq(ingestionId)
                        .and(V.DEFINITION_DIGEST.eq(digestOf(json)))
                        .and(V.DEFINITION.eq(JSONB.jsonb(json))))
                .orderBy(V.VERSION.desc())
                .limit(1)
                .fetchOptional()
                .map(IngestionRepository::toVersion);
    }

    /// Every saved version, newest first.
    public List<IngestionVersion> listVersions(String ingestionId) {
        return List.copyOf(dsl.selectFrom(V).where(V.INGESTION_ID.eq(ingestionId)).orderBy(V.VERSION.desc()).fetch()
                .map(IngestionRepository::toVersion));
    }

    /// The database's digest of a definition's text: the sha256 (hex) of its
    /// `jsonb` text (keys sorted, duplicates dropped, no insignificant white
    /// space, numbers normalised), Go 093's expression.
    private static Field<String> digestOf(String json) {
        return DSL.field("encode(sha256(convert_to(({0}::jsonb)::text, 'UTF8')), 'hex')", SQLDataType.VARCHAR(64), DSL.val(json));
    }

    // ── Writes (inside the unit of work's transaction only) ────────────────

    /// Inserts a new ingestion, or updates one that was read, and writes the
    /// versions saved since. An update is guarded on the live pointer and the
    /// latest number the read saw: if either has moved it is a conflict
    /// (`INGESTION_VERSION_CONFLICT`), not a lost update, and nothing is written.
    ///
    /// @throws UseCaseException conflict `INGESTION_CODE_EXISTS` (another ingestion has the
    ///                          application, client and code) or `INGESTION_VERSION_CONFLICT`
    @Override
    public void persist(Ingestion i, DbTx tx) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        Definition d = i.definition();
        JSONB source = JSONB.jsonb(GoJson.write(DefinitionCodec.encodeNullable(d.source())));
        JSONB split = JSONB.jsonb(GoJson.write(DefinitionCodec.encodeNullable(d.split())));
        JSONB target = JSONB.jsonb(GoJson.write(DefinitionCodec.encode(d.target())));
        switch (i.origin()) {
            case Ingestion.Origin.New _ -> {
                try {
                    t.insertInto(I)
                            .set(I.ID, i.id())
                            .set(I.APPLICATION_ID, i.applicationId())
                            .set(I.CLIENT_ID, i.clientId())
                            .set(I.CODE, i.code())
                            .set(I.NAME, d.name())
                            .set(I.ACTIVE, i.active())
                            .set(I.VERSION, i.version())
                            .set(I.LATEST_VERSION, i.latestVersion())
                            .set(I.SOURCE, source)
                            .set(I.SPLIT, split)
                            .set(I.TARGET, target)
                            .set(I.KEEP_FAILED_PAYLOADS, d.keepFailedPayloads())
                            .set(I.MANAGED_BY, i.managedBy())
                            .set(I.CREATED_AT, utc(i.createdAt()))
                            .set(I.UPDATED_AT, utc(i.updatedAt()))
                            .execute();
                } catch (DataAccessException e) {
                    if (violates(e, CODE_CONSTRAINT)) {
                        throw UseCaseException.conflict("INGESTION_CODE_EXISTS",
                                "an ingestion with code " + GoText.quote(i.code()) + " already exists for this application and client");
                    }
                    throw e;
                }
            }
            case Ingestion.Origin.Read read -> {
                int n = t.update(I)
                        .set(I.NAME, d.name())
                        .set(I.ACTIVE, i.active())
                        .set(I.VERSION, i.version())
                        .set(I.LATEST_VERSION, i.latestVersion())
                        .set(I.SOURCE, source)
                        .set(I.SPLIT, split)
                        .set(I.TARGET, target)
                        .set(I.KEEP_FAILED_PAYLOADS, d.keepFailedPayloads())
                        .set(I.MANAGED_BY, i.managedBy())
                        .set(I.UPDATED_AT, utc(i.updatedAt()))
                        .where(I.ID.eq(i.id())
                                .and(I.VERSION.eq(read.version()))
                                .and(I.LATEST_VERSION.eq(read.latestVersion())))
                        .execute();
                if (n == 0) {
                    throw UseCaseException.conflict("INGESTION_VERSION_CONFLICT",
                            "the ingestion was changed since it was read; read it again and retry");
                }
            }
        }
        for (IngestionVersion v : i.pending()) {
            String json = v.definition().toJsonText();
            t.insertInto(V)
                    .set(V.ID, v.id())
                    .set(V.INGESTION_ID, v.ingestionId())
                    .set(V.VERSION, v.number())
                    .set(V.DEFINITION, JSONB.jsonb(json))
                    .set(V.DEFINITION_DIGEST, digestOf(json))
                    .set(V.NOTE, v.note())
                    .set(V.APPLIED_FROM, v.appliedFrom())
                    .set(V.CREATED_BY, v.createdBy())
                    .set(V.CREATED_AT, utc(v.createdAt()))
                    .execute();
        }
    }

    /// Removes the ingestion; its versions and state go with it (`ON DELETE
    /// CASCADE`). The rows that carry no foreign key are deleted here, in the
    /// same transaction: the runtime-written lease, route states and secret
    /// fetch records (V47), and the trace window and records (V45). Failure,
    /// metric and job-key rows are left for retention.
    @Override
    public void delete(Ingestion i, DbTx tx) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        t.deleteFrom(I).where(I.ID.eq(i.id())).execute();
        t.deleteFrom(ING_LEASES).where(ING_LEASES.INGESTION_ID.eq(i.id())).execute();
        t.deleteFrom(ING_ROUTE_STATES).where(ING_ROUTE_STATES.INGESTION_ID.eq(i.id())).execute();
        t.deleteFrom(ING_SECRET_FETCHES).where(ING_SECRET_FETCHES.INGESTION_ID.eq(i.id())).execute();
        t.deleteFrom(ING_TRACE_WINDOWS).where(ING_TRACE_WINDOWS.INGESTION_ID.eq(i.id())).execute();
        t.deleteFrom(ING_TRACE_LOG).where(ING_TRACE_LOG.INGESTION_ID.eq(i.id())).execute();
    }

    private static boolean violates(DataAccessException e, String constraint) {
        for (Throwable c = e; c != null; c = c.getCause()) {
            if (c instanceof PSQLException p && "23505".equals(p.getSQLState()) && p.getServerErrorMessage() != null
                    && constraint.equals(p.getServerErrorMessage().getConstraint())) {
                return true;
            }
            if (c.getCause() == c) break;
        }
        return false;
    }

    // ── Row ↔ entity ───────────────────────────────────────────────────────

    /// A stored row that does not read as an ingestion or a version.
    public static final class CorruptIngestionException extends CorruptRowException {
        CorruptIngestionException(String entity, String rowId, String why) {
            super(entity + " " + rowId + " does not parse: " + why, entity, rowId, null);
        }
    }

    private static Ingestion toEntity(IngIngestionsRecord row) {
        Definition def = new Definition(row.getName(), row.getKeepFailedPayloads(),
                column(row, "source", row.getSource(), DefinitionCodec::source),
                column(row, "split", row.getSplit(), DefinitionCodec::split),
                column(row, "target", row.getTarget(), DefinitionCodec::target));
        return new Ingestion(row.getId(), row.getApplicationId(), row.getClientId(), row.getCode(), row.getActive(),
                row.getVersion(), row.getLatestVersion(), def, row.getManagedBy(),
                row.getCreatedAt().toInstant(), row.getUpdatedAt().toInstant(),
                new Ingestion.Origin.Read(row.getVersion(), row.getLatestVersion()), List.of());
    }

    private static <T> T column(IngIngestionsRecord row, String name, JSONB value, java.util.function.Function<JsonNode, T> read) {
        try {
            return read.apply(Json.MAPPER.readTree(value.data()));
        } catch (DefinitionCodec.Failure | JacksonException e) {
            LOG.atError().setMessage("ingestion row does not parse").addKeyValue("id", row.getId())
                    .addKeyValue("column", name).addKeyValue("error", e.getMessage()).log();
            throw new CorruptIngestionException("ingestion", row.getId(), name + ": " + e.getMessage());
        }
    }

    private static IngestionVersion toVersion(IngVersionsRecord row) {
        Definition def;
        try {
            def = switch (Definition.fromJson(Json.MAPPER.readTree(row.getDefinition().data()))) {
                case Result.Ok<Definition, Definition.ParseError>(Definition d) -> d;
                case Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) ->
                        throw new CorruptIngestionException("ingestion version", row.getId(), why.message());
            };
        } catch (JacksonException e) {
            throw new CorruptIngestionException("ingestion version", row.getId(), e.getMessage());
        }
        return new IngestionVersion(row.getId(), row.getIngestionId(), row.getVersion(), def, row.getDefinitionDigest(),
                row.getNote(), row.getAppliedFrom(), row.getCreatedBy(), row.getCreatedAt().toInstant());
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
