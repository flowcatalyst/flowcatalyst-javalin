package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.db.generated.tables.IngTraceLog;
import io.flowcatalyst.db.generated.tables.IngTraceWindows;
import io.flowcatalyst.db.generated.tables.records.IngTraceWindowsRecord;
import io.flowcatalyst.platform.ingestion.IngestionTrace.Filter;
import io.flowcatalyst.platform.ingestion.IngestionTrace.LogRecord;
import io.flowcatalyst.platform.ingestion.IngestionTrace.Window;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.ING_TRACE_LOG;
import static io.flowcatalyst.db.generated.Tables.ING_TRACE_WINDOWS;

/// `ing_trace_windows` and `ing_trace_log` (`docs/spec/ingestion.md` §14.2; Go
/// `repository_trace.go`): an ingestion's trace window and the records the
/// runtimes ship. Reads and the record insert go through the pool; the window
/// writes run on the operation's transaction. Neither table has a foreign key
/// (Go migration 088's convention): deleting an ingestion removes its window and
/// records ([IngestionRepository#delete]), and retention the rest.
public final class IngestionTraceRepository {

    private static final IngTraceWindows W = ING_TRACE_WINDOWS;
    private static final IngTraceLog L = ING_TRACE_LOG;

    private final DSLContext dsl;

    IngestionTraceRepository(DSLContext dsl) {
        this.dsl = Objects.requireNonNull(dsl, "dsl");
    }

    /// The ingestion's window; empty when tracing was never switched on (Go `GetTraceWindow`).
    public Optional<Window> window(String ingestionId) {
        return dsl.selectFrom(W).where(W.INGESTION_ID.eq(ingestionId)).fetchOptional().map(IngestionTraceRepository::toWindow);
    }

    /// The windows of these ingestions, by ingestion id (Go `ListTraceWindows`:
    /// the trace ingest's accept check, one query per batch).
    public List<Window> windows(Collection<String> ingestionIds) {
        if (ingestionIds.isEmpty()) return List.of();
        return dsl.selectFrom(W).where(W.INGESTION_ID.in(ingestionIds)).orderBy(W.INGESTION_ID)
                .fetch(IngestionTraceRepository::toWindow);
    }

    /// Of these ingestions, the windows open at `now` (Go `ListLiveTraceWindows`):
    /// what a poll answer lists as `traces`.
    public List<Window> liveWindows(Collection<String> ingestionIds, Instant now) {
        if (ingestionIds.isEmpty()) return List.of();
        return dsl.selectFrom(W).where(W.INGESTION_ID.in(ingestionIds).and(W.HARD_STOP.gt(utc(now)))).orderBy(W.INGESTION_ID)
                .fetch(IngestionTraceRepository::toWindow);
    }

    /// Opens `w`, replacing the ingestion's earlier window (Go `UpsertTraceWindowTx`).
    public void upsertWindow(DbTx tx, Window w) {
        DSL.using(tx.connection(), SQLDialect.POSTGRES).insertInto(W)
                .set(W.INGESTION_ID, w.ingestionId()).set(W.WINDOW_ID, w.windowId()).set(W.WINDOW_SECS, w.windowSecs())
                .set(W.SAMPLE_EVERY_SECS, w.sampleEverySecs()).set(W.HARD_STOP, utc(w.hardStop())).set(W.ENABLED_BY, w.enabledBy())
                .set(W.ENABLED_AT, utc(w.enabledAt())).set(W.UPDATED_AT, utc(w.updatedAt()))
                .onConflict(W.INGESTION_ID).doUpdate()
                .set(W.WINDOW_ID, DSL.excluded(W.WINDOW_ID)).set(W.WINDOW_SECS, DSL.excluded(W.WINDOW_SECS))
                .set(W.SAMPLE_EVERY_SECS, DSL.excluded(W.SAMPLE_EVERY_SECS)).set(W.HARD_STOP, DSL.excluded(W.HARD_STOP))
                .set(W.ENABLED_BY, DSL.excluded(W.ENABLED_BY)).set(W.ENABLED_AT, DSL.excluded(W.ENABLED_AT))
                .set(W.UPDATED_AT, DSL.excluded(W.UPDATED_AT))
                .execute();
    }

    /// A window as switching it off left it, and whether it was open before.
    public record Ended(Window window, boolean wasLive) {
    }

    /// Closes the ingestion's window at `at` if it is open then (Go
    /// `EndTraceWindowTx`): its hard stop becomes `at` (the row stays), so
    /// records captured just before the switch-off and still queued in a runtime
    /// are accepted within the slack. A window not open at `at` is left as it is.
    /// The row is locked first, so two switch-offs at once decide one at a time.
    /// Empty when the ingestion was never traced.
    public Optional<Ended> endWindow(DbTx tx, String ingestionId, Instant at) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        Optional<IngTraceWindowsRecord> before = t.selectFrom(W).where(W.INGESTION_ID.eq(ingestionId)).forUpdate().fetchOptional();
        if (before.isEmpty()) return Optional.empty();
        boolean wasLive = before.get().getHardStop().toInstant().isAfter(at);
        if (!wasLive) return Optional.of(new Ended(toWindow(before.get()), false));
        IngTraceWindowsRecord after = t.update(W).set(W.HARD_STOP, utc(at)).set(W.UPDATED_AT, utc(at))
                .where(W.INGESTION_ID.eq(ingestionId)).returning().fetchOne();
        return Optional.of(new Ended(toWindow(after), true));
    }

    /// Appends `records` in one statement (Go `InsertTraceRecords`). The caller
    /// has applied every limit and assigned the ids; a record whose id is
    /// already stored is skipped, so a batch the runtime retries is not stored twice.
    public void insert(List<LogRecord> records) {
        insert(dsl, records);
    }

    /// [#insert(List)] on the caller's transaction.
    public void insert(DbTx tx, List<LogRecord> records) {
        insert(DSL.using(tx.connection(), SQLDialect.POSTGRES), records);
    }

    private static void insert(DSLContext t, List<LogRecord> records) {
        if (records.isEmpty()) return;
        var insert = t.insertInto(L, L.ID, L.INGESTION_ID, L.VERSION, L.WINDOW_ID, L.CAPTURE_ID, L.RUNTIME_ID, L.KIND, L.LEVEL,
                L.MESSAGE, L.DATA, L.AT, L.CREATED_AT);
        for (LogRecord r : records) {
            insert = insert.values(r.id(), r.ingestionId(), r.version(), r.windowId(), r.captureId(), r.runtimeId(), r.kind(),
                    r.level(), r.message(), r.data() == null ? null : JSONB.jsonb(r.data()), utc(r.at()), utc(r.createdAt()));
        }
        insert.onConflict(L.ID).doNothing().execute();
    }

    /// The ingestion's records newest first, keyset-paged on (`at`, `id`) (Go
    /// `QueryTraceLog`): at most `f.limit()` rows; ask for one more than the page
    /// to learn whether another page exists.
    public List<LogRecord> query(Filter f) {
        List<Condition> where = new ArrayList<>();
        where.add(L.INGESTION_ID.eq(f.ingestionId()));
        if (f.kind() != null && !f.kind().isEmpty()) where.add(L.KIND.eq(f.kind()));
        if (f.runtimeId() != null && !f.runtimeId().isEmpty()) where.add(L.RUNTIME_ID.eq(f.runtimeId()));
        if (f.captureId() != null && !f.captureId().isEmpty()) where.add(L.CAPTURE_ID.eq(f.captureId()));
        if (f.since() != null) where.add(L.AT.ge(utc(f.since())));
        if (f.until() != null) where.add(L.AT.le(utc(f.until())));
        if (f.after() != null) where.add(DSL.row(L.AT, L.ID).lt(utc(f.after().at()), f.after().id()));
        int limit = f.limit() <= 0 ? IngestionTrace.DEFAULT_LOG_LIMIT : f.limit();
        return dsl.select(L.ID, L.INGESTION_ID, L.VERSION, L.WINDOW_ID, L.CAPTURE_ID, L.RUNTIME_ID, L.KIND, L.LEVEL, L.MESSAGE,
                        L.DATA, L.AT, L.CREATED_AT)
                .from(L).where(where).orderBy(L.AT.desc(), L.ID.desc()).limit(limit)
                .fetch(IngestionTraceRepository::toRecord);
    }

    /// How many records the ingestion has (Go `CountTraceLog`; tests and diagnostics).
    public long count(String ingestionId) {
        return dsl.fetchCount(L, L.INGESTION_ID.eq(ingestionId));
    }

    private static LogRecord toRecord(Record r) {
        JSONB data = r.get(L.DATA);
        return new LogRecord(r.get(L.ID), r.get(L.INGESTION_ID), r.get(L.VERSION), r.get(L.WINDOW_ID), r.get(L.CAPTURE_ID),
                r.get(L.RUNTIME_ID), r.get(L.KIND), r.get(L.LEVEL), r.get(L.MESSAGE), data == null ? null : data.data(),
                r.get(L.AT).toInstant(), r.get(L.CREATED_AT).toInstant());
    }

    private static Window toWindow(IngTraceWindowsRecord r) {
        return new Window(r.getIngestionId(), r.getWindowId(), r.getWindowSecs(), r.getSampleEverySecs(), r.getHardStop().toInstant(),
                r.getEnabledBy(), r.getEnabledAt().toInstant(), r.getUpdatedAt().toInstant());
    }

    private static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }
}
