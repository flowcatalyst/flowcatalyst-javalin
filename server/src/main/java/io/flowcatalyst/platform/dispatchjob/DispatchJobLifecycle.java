package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.db.generated.tables.MsgDispatchJobs;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository.ClaimRow;
import io.flowcatalyst.platform.dispatchjob.jfr.DispatchTransitionRefusedEvent;
import io.flowcatalyst.platform.dispatchjob.processing.ProcessingTransitions;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadItem;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.sdk.usecase.jdbc.Persist;
import io.prometheus.metrics.model.registry.MultiCollector;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.Labels;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;

/// The ONE owner of `msg_dispatch_jobs.status` (lifecycle spec, step 1 of 3).
/// Every insert into the table and every write of its `status` column lives in
/// this file; fan-out, API ingest, the delivery callback, the scheduler, the
/// reaper, the settled hook and the operator actions all call it.
/// [DispatchJobRepository] keeps the reads. `DispatchJobLifecycleEnforcementTest`
/// fails the build when any other production file writes the table.
///
/// ## Two primitives
///
/// Exactly two private primitives decide a job's status with respect to
/// `PENDING`, and each issues ONE guarded `UPDATE ... RETURNING` on `msg_dispatch_jobs`
/// and touches no other table (dispatch step 4: the queue table is retired):
///
/// - [#enterPending] — the single place a job becomes, or is refreshed as,
///   `PENDING` (retry, deferral, hold, settled-return, reaper sweep, operator
///   requeue).
/// - [#leavePending] — the single place a job stops being `PENDING` (scheduler
///   mark-`QUEUED`, callback claim-for-delivery, a terminal outcome that may
///   find the job `PENDING`).
///
/// The one transition on neither side of `PENDING`, the stale-claim takeover
/// (`PROCESSING` to `PROCESSING`), goes through [#passThrough], the same statement with a
/// check that it never touches `PENDING`.
///
/// The public operations are thin, named wrappers that pick the [Transition]
/// (which names the statuses it may move FROM), the [Selector] and the extra
/// columns. Creation (`PENDING` by insert) has no selector and is the INSERT
/// statements at the bottom of this class — the one place a row is born.
///
/// ## The scheduler's claim
///
/// The scheduler READS `PENDING` jobs ([DispatchJobRepository#claimPending]); a
/// claimed job stays `PENDING` and is kept out of the next claim by the
/// scheduler's in-memory in-flight set. Nothing is marked or restored; a process
/// that dies leaves its unpublished jobs `PENDING`, which is all recovery needs.
/// [#markQueued] moves published jobs to `QUEUED`.
///
/// ## Rules
///
/// 1. Every transition names its FROM statuses in the SQL `WHERE`
///    ([Transition#from]); the table of [Transition] constants IS the
///    lifecycle. A callback outcome moves a job only from a LIVE status, so a
///    late callback never overwrites or resurrects a settled job. Operator
///    requeue is the one transition allowed from any status; operator
///    cancel/complete move from `FAILED` (and its legacy alias `ERROR`) only.
/// 2. A transition that matches no row is not an error: it is counted
///    (`fc_dispatch_job_transition_refused_total{transition}`), logged at
///    debug, and emitted as a JFR event.
/// 3. Every transition stamps `updated_at`.
/// 4. No generic "save the entity" path writes status.
///
/// ## Statement text
///
/// Hot-path statements are plain JDBC: a constant text keeps one
/// server-prepared statement per connection (see the note in
/// [DispatchJobRepository]). There are no partial indexes on the dispatch path
/// any more, so nothing depends on a literal being provable against an index
/// predicate; the transitions' status guards are still literals in the text (a
/// `Transition` names them; for a statement that pins its rows by primary key
/// the guard is written `status || '' = '...'` so it cannot be an index
/// condition, see [Transition#guardSql(boolean)]), every other value is bound. The statements are
/// assembled from fixed fragments in this file — never from request input.
///
/// The `executor` of the primitives is either a pooled connection (the
/// instance methods; the pool this lifecycle was built over — the routed data
/// source, or the scheduler's own pool) or a caller's open transaction (the
/// `Connection` overloads, the unit-of-work writers).
public final class DispatchJobLifecycle implements ProcessingTransitions {

    private static final Logger LOG = LoggerFactory.getLogger(DispatchJobLifecycle.class);

    private static final MsgDispatchJobs T = MSG_DISPATCH_JOBS;

    /// The columns every primitive returns. `updated_at` is the new row version.
    static final String RETURNING = "j.id, j.created_at, j.message_group, j.sequence, j.scheduled_for, "
            + "j.subscription_id, j.dispatch_pool_id, j.client_id, j.mode, j.queue, j.updated_at";

    /// A job a primitive changed, as the [#RETURNING] columns read.
    public record Moved(String id, Instant createdAt, String messageGroup, int sequence, Instant scheduledFor,
                        String subscriptionId, String dispatchPoolId, String clientId, String mode, String queue,
                        Instant updatedAt) {
    }

    /// Status sets, in a holder of their own so the [Transition] constants can read
    /// them without initialising this class from inside its own static initialiser.
    private static final class Statuses {
        /// PENDING, QUEUED, PROCESSING, plus the legacy alias IN_PROGRESS of PROCESSING.
        static final List<String> LIVE = List.of("PENDING", "QUEUED", "PROCESSING", "IN_PROGRESS");
        /// FAILED, plus the legacy alias ERROR.
        static final List<String> FAILED_HEADS = List.of("FAILED", "ERROR");
    }

    /// Every status transition of the table, with the statuses it may move a
    /// job FROM (`null` = any) and the status it ends in. This is the
    /// lifecycle in one place; `DispatchJobLifecycleTest` pins every
    /// (transition, from-status) pair.
    public enum Transition {
        /// Birth by insert (no from-status; never touches an existing row).
        CREATE(null, "PENDING"),
        /// Scheduler: the broker accepted the job. Optimistic on the claimed version as well.
        MARK_QUEUED(List.of("PENDING"), "QUEUED"),
        /// Callback: one delivery claim. Not before `scheduled_for`.
        CLAIM_FOR_DELIVERY(List.of("PENDING", "QUEUED"), "PROCESSING"),
        /// Callback: takes over a delivery claim whose attempt never finished (its process died, or
        /// its outcome was never written), only once the claim is older than the caller's cutoff
        /// (the lease). Restamps the claim time. Neither side is `PENDING`.
        RECLAIM_STALE_DELIVERY(List.of("PROCESSING"), "PROCESSING"),
        /// Callback outcome: delivered.
        COMPLETE(Statuses.LIVE, "COMPLETED"),
        /// Callback outcome: retries exhausted / credentials refused.
        FAIL(Statuses.LIVE, "FAILED"),
        /// Callback outcome before anything was sent: the payload is gone (`PAYLOAD_MISSING`,
        /// payload-store spec). Stamps `completed_at` and `last_error`; no attempt counted.
        FAIL_UNDELIVERED(Statuses.LIVE, "FAILED"),
        /// Callback outcome: retryable failure, budget remains.
        SCHEDULE_RETRY(Statuses.LIVE, "PENDING"),
        /// Callback outcome: cooperative deferral, or the delivery-time hold-back revert.
        RESCHEDULE(Statuses.LIVE, "PENDING"),
        /// Settled endpoint: the router acked the head; return siblings to PENDING.
        SETTLE_ACKED(List.of("QUEUED", "PROCESSING"), "PENDING"),
        /// Reaper: siblings stranded behind a failed head.
        SWEEP_STRANDED(List.of("QUEUED", "PROCESSING"), "PENDING"),
        /// Scheduler: a job the broker accepted that nothing has moved for the stale threshold.
        STALE_QUEUED(List.of("QUEUED"), "PENDING"),
        /// Scheduler: a delivery claim with no outcome recorded that nothing has touched for the
        /// stale-`PROCESSING` threshold (75 minutes, far past any claim's lease); records
        /// [#STALE_PROCESSING_REASON]. Go `TStaleProcessing`; owner ruling 2026-11-22. The legacy
        /// `IN_PROGRESS` is not swept, as in Go.
        STALE_PROCESSING(List.of("PROCESSING"), "PENDING"),
        /// Operator resend: from any status.
        REQUEUE(null, "PENDING"),
        /// Operator ignore: a failed job becomes cancelled.
        CANCEL(Statuses.FAILED_HEADS, "CANCELLED"),
        /// Operator "handled out of band": a failed job becomes completed.
        OPERATOR_COMPLETE(Statuses.FAILED_HEADS, "COMPLETED");

        private final List<String> from;
        private final String to;

        Transition(List<String> from, String to) {
            this.from = from;
            this.to = to;
        }

        /// The statuses this transition may move a job from; empty = any status.
        public List<String> from() {
            return from == null ? List.of() : from;
        }

        public boolean fromAnyStatus() {
            return from == null;
        }

        /// The status a job ends in.
        public String to() {
            return to;
        }

        boolean allows(String status) {
            return from == null || from.contains(status);
        }

        /// ` AND j.status = 'X'` / ` AND j.status IN ('X', 'Y')`; empty for any status.
        String guardSql() {
            return guardSql(false);
        }

        /// The status guard. `opaque` writes `j.status || '' = 'X'` (and `|| '' IN (...)`): the planner cannot use
        /// it as an index condition. For a statement that already PINS its rows by primary key: a sargable guard
        /// lets the planner walk the status index instead, and when the statistics say the status is absent (the
        /// active partition analysed while no job was PENDING, then a burst) it believes that costs one row and
        /// reads every PENDING job (6.1 s for mark-QUEUED at 200,000 PENDING). Statements that SELECT BY status
        /// (the stale sweep, the reaper) keep the plain sargable form.
        String guardSql(boolean opaque) {
            if (from == null) return "";
            String col = opaque ? "j.status || ''" : "j.status";
            if (from.size() == 1) return " AND " + col + " = '" + from.get(0) + "'";
            var sb = new StringBuilder(" AND " + col + " IN (");
            for (int i = 0; i < from.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append('\'').append(from.get(i)).append('\'');
            }
            return sb.append(')').toString();
        }
    }

    // ── Process-global refusal counters ────────────────────────────────────

    private static final Map<Transition, LongAdder> REFUSED = new EnumMap<>(Transition.class);

    static {
        for (Transition t : Transition.values()) REFUSED.put(t, new LongAdder());
    }

    /// Transitions refused (matched no row) since the process started.
    public static long refused(Transition t) {
        return REFUSED.get(t).sum();
    }

    /// `fc_dispatch_job_transition_refused_total{transition}`: a late callback
    /// meeting a settled job, a claim that lost its race, a stale
    /// mark-`QUEUED`. Process-global like every Prometheus counter.
    public static MultiCollector collector() {
        return () -> {
            var b = CounterSnapshot.builder().name("fc_dispatch_job_transition_refused_total")
                    .help("Dispatch job status transitions that matched no row (job in a status the transition may not leave, or already moved on).");
            for (Transition t : Transition.values()) {
                b.dataPoint(CounterSnapshot.CounterDataPointSnapshot.builder()
                        .labels(Labels.of("transition", t.name().toLowerCase(java.util.Locale.ROOT)))
                        .value(REFUSED.get(t).sum()).build());
            }
            return MetricSnapshots.builder().metricSnapshot(b.build()).build();
        };
    }

    // ── Construction ───────────────────────────────────────────────────────

    private final DataSource dataSource;
    /// Prepares the payloads of the jobs created directly ([#prepare]); its switch
    /// ([PayloadService#tableWrites]) decides their shape. [PayloadService#none] (switch
    /// off) for a lifecycle that creates no jobs or was built without the platform's.
    private final PayloadService payloads;

    /// `dataSource`: whatever pool the caller owns — the routed source, a
    /// background pool, or the scheduler's own pool. Jobs it creates are of the legacy
    /// shape ([PayloadService#none]).
    public DispatchJobLifecycle(DataSource dataSource) {
        this(dataSource, PayloadService.none());
    }

    /// A lifecycle whose created jobs follow `payloads`' switch.
    public DispatchJobLifecycle(DataSource dataSource, PayloadService payloads) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.payloads = Objects.requireNonNull(payloads, "payloads");
    }

    /// The payload service the jobs it creates follow: the ingest routes read their
    /// request caps and the largest payload from it.
    public PayloadService payloads() {
        return payloads;
    }

    // ── Executor and selector ──────────────────────────────────────────────

    private interface SqlWork<R> {
        R run(Connection conn) throws SQLException;
    }

    /// Where a statement runs: a pooled connection, or the caller's open transaction.
    private interface Exec {
        <R> R with(SqlWork<R> work) throws SQLException;
    }

    private Exec pool() {
        return new Exec() {
            @Override
            public <R> R with(SqlWork<R> work) throws SQLException {
                try (Connection c = dataSource.getConnection()) {
                    return work.run(c);
                }
            }
        };
    }

    private static Exec on(Connection tx) {
        return new Exec() {
            @Override
            public <R> R with(SqlWork<R> work) throws SQLException {
                return work.run(tx);
            }
        };
    }

    /// Which rows a primitive acts on. Fixed SQL fragments plus bound values:
    /// one job by `(id, created_at)`, a list of ids, or a predicate sweep.
    /// `with` is a leading CTE definition without the `WITH` keyword
    /// (`name AS (…)`), placed before the primitive's own `moved` CTE.
    /// Parameter order in the statement is `withParams`, `updated_at`, the
    /// changes' params, `fromParams`, `whereParams`, then the queue delete's.
    private record Selector(String with, List<Object> withParams, String from, List<Object> fromParams,
                            String where, List<Object> whereParams, String id, Instant createdAt, int requested,
                            boolean opaqueStatus) {

        /// A selector whose status guard may be sargable (a sweep that selects by status).
        Selector(String with, List<Object> withParams, String from, List<Object> fromParams,
                 String where, List<Object> whereParams, String id, Instant createdAt, int requested) {
            this(with, withParams, from, fromParams, where, whereParams, id, createdAt, requested, false);
        }

        static Selector one(String id, Instant createdAt) {
            return new Selector(null, List.of(), null, List.of(), "j.id = ? AND j.created_at = ?",
                    List.of(id, utc(createdAt)), id, createdAt, 1, true);
        }

        static Selector ids(List<String> ids) {
            return new Selector(null, List.of(), null, List.of(), "j.id = ANY(?)",
                    List.of((Object) ids.toArray(String[]::new)), null, null, ids.size(), true);
        }

        Selector and(String condition) {
            return new Selector(with, withParams, from, fromParams, where + " AND " + condition, whereParams,
                    id, createdAt, requested, opaqueStatus);
        }

        /// [#and(String)] with one bound value for the condition's one `?`, bound after the
        /// selector's own values.
        Selector and(String condition, Object param) {
            var params = new ArrayList<Object>(whereParams);
            params.add(param);
            return new Selector(with, withParams, from, fromParams, where + " AND " + condition,
                    java.util.Collections.unmodifiableList(params), id, createdAt, requested, opaqueStatus);
        }
    }

    /// Extra columns a transition writes besides `status` and `updated_at`:
    /// a fixed `SET` fragment and its bound values.
    private record Changes(String sql, List<Object> params) {
        static final Changes NONE = new Changes("", List.of());

        static Changes of(String sql, Object... params) {
            return new Changes(sql, java.util.Arrays.asList(params));
        }
    }

    // ── The two primitives ─────────────────────────────────────────────────

    /// The single place a job becomes (or is refreshed as) `PENDING`: one guarded UPDATE.
    private static List<Moved> enterPending(Exec ex, Transition t, Selector sel, Changes changes, Instant updatedAt) {
        return transition(ex, t, "PENDING", sel, changes, updatedAt);
    }

    /// The single place a job stops being `PENDING`: one guarded UPDATE.
    private static List<Moved> leavePending(Exec ex, Transition t, String to, Selector sel, Changes changes,
                                            Instant updatedAt) {
        return transition(ex, t, to, sel, changes, updatedAt);
    }

    /// A transition that neither enters nor leaves `PENDING` (the stale-claim takeover,
    /// `PROCESSING` to `PROCESSING`): the same one guarded UPDATE. Refuses a transition that
    /// involves `PENDING`, which belongs to the two primitives above.
    private static List<Moved> passThrough(Exec ex, Transition t, Selector sel, Changes changes, Instant updatedAt) {
        if (t.fromAnyStatus() || t.from().contains("PENDING") || "PENDING".equals(t.to())) {
            throw new IllegalArgumentException("passThrough used for " + t + ", which involves PENDING");
        }
        return transition(ex, t, t.to(), sel, changes, updatedAt);
    }

    /// One statement on `msg_dispatch_jobs` and nothing else:
    ///
    ///     [WITH <selector CTE>] UPDATE msg_dispatch_jobs j SET status = <literal>, updated_at = …
    ///      WHERE <selector> AND status <from> RETURNING <columns>
    ///
    /// `updatedAt == null` stamps the database clock.
    private static List<Moved> transition(Exec ex, Transition t, String to, Selector sel,
                                          Changes changes, Instant updatedAt) {
        var sql = new StringBuilder(512);
        var params = new ArrayList<Object>();
        if (sel.with() != null) {
            sql.append("WITH ").append(sel.with()).append(' ');
            params.addAll(sel.withParams());
        }
        sql.append("UPDATE msg_dispatch_jobs j SET status = '").append(to).append("', updated_at = ");
        if (updatedAt == null) {
            sql.append("now()");
        } else {
            sql.append('?');
            params.add(updatedAt);
        }
        if (!changes.sql().isEmpty()) {
            sql.append(", ").append(changes.sql());
            params.addAll(changes.params());
        }
        if (sel.from() != null) {
            sql.append(" FROM ").append(sel.from());
            params.addAll(sel.fromParams());
        }
        sql.append(" WHERE ").append(sel.where());
        params.addAll(sel.whereParams());
        sql.append(t.guardSql(sel.opaqueStatus())).append(" RETURNING ").append(RETURNING);
        try {
            return ex.with(conn -> {
                List<Moved> moved = new ArrayList<>();
                try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                    bind(conn, ps, params);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) moved.add(moved(rs));
                    }
                }
                if (moved.size() < sel.requested() && sel.requested() != Integer.MAX_VALUE) {
                    refusedRows(conn, t, sel, sel.requested() - moved.size());
                }
                return moved;
            });
        } catch (SQLException e) {
            throw new DataAccessException("dispatch job " + t.name().toLowerCase(java.util.Locale.ROOT) + " failed", e);
        }
    }

    private static void bind(Connection conn, PreparedStatement ps, List<Object> params) throws SQLException {
        int i = 1;
        for (Object p : params) {
            switch (p) {
                case String[] a -> ps.setArray(i, conn.createArrayOf("text", a));
                case Instant ts -> ps.setObject(i, utc(ts));
                case null -> ps.setObject(i, null);
                default -> ps.setObject(i, p);
            }
            i++;
        }
    }

    private static Moved moved(ResultSet rs) throws SQLException {
        return new Moved(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant(), rs.getString(3),
                rs.getInt(4), instant(rs.getObject(5, OffsetDateTime.class)), rs.getString(6), rs.getString(7),
                rs.getString(8), rs.getString(9), rs.getString(10), rs.getObject(11, OffsetDateTime.class).toInstant());
    }

    /// A transition matched fewer rows than it was asked for: count it, log it
    /// (with the status found when it is one job and debug is on), emit JFR.
    private static void refusedRows(Connection conn, Transition t, Selector sel, int n) {
        REFUSED.get(t).add(n);
        String found = null;
        if (sel.id() != null && LOG.isDebugEnabled()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status FROM msg_dispatch_jobs WHERE id = ? AND created_at = ?")) {
                ps.setString(1, sel.id());
                ps.setObject(2, utc(sel.createdAt()));
                try (ResultSet rs = ps.executeQuery()) {
                    found = rs.next() ? rs.getString(1) : "(no such job)";
                }
            } catch (SQLException ignored) {
                // best effort: only for the log line
            }
        }
        LOG.atDebug().setMessage("dispatch job transition refused")
                .addKeyValue("transition", t.name())
                .addKeyValue("job_id", sel.id())
                .addKeyValue("status_found", found)
                .addKeyValue("refused", n)
                .log();
        var event = new DispatchTransitionRefusedEvent();
        if (event.shouldCommit()) {
            event.transition = t.name();
            event.jobId = sel.id();
            event.refused = n;
            event.commit();
        }
    }

    // ── Scheduler ──────────────────────────────────────────────────────────

    /// Marks jobs the broker accepted `QUEUED`, in bulk, on a pooled
    /// connection with no transaction. Bounded by the batch's own `created_at`
    /// span so the `created_at`-partitioned table prunes to the partitions the
    /// rows span.
    ///
    /// **Optimistic on the version the claim read** (`status = 'PENDING' AND
    /// updated_at = claimed updated_at`). The claim holds no lock, so the
    /// router can deliver a job and the callback can move it on before this
    /// statement runs — and not only forward: it can reschedule it back to
    /// `PENDING` (a retry, a deferral, a `BLOCK_ON_ERROR` hold). A status guard
    /// alone would then mark a job `QUEUED` whose message is already gone, and
    /// nothing recovers `QUEUED`. Every transition here stamps `updated_at`,
    /// so the version differs after any of them.
    ///
    /// @param published rows exactly as [#claimPending] returned them
    /// @return the rows actually updated — fewer than `published.size()` when
    ///         some had already moved on
    public int markQueued(List<ClaimRow> published) {
        if (published.isEmpty()) return 0;
        String[] ids = new String[published.size()];
        String[] createdAts = new String[published.size()];
        String[] versions = new String[published.size()];
        for (int i = 0; i < ids.length; i++) {
            ClaimRow c = published.get(i);
            ids[i] = c.id();
            createdAts[i] = c.createdAt().toString();
            versions[i] = c.updatedAt().toString();
        }
        // The access path is the primary key for every (id, created_at) pair, whatever the statistics say: a
        // LATERAL sub-select (OFFSET 0 keeps the planner from flattening it into a join it might run as a scan)
        // looks each pair up by (id, created_at) ALONE — a status test inside it lets the planner walk the
        // status index instead — and the version and the status are checked on what it returns; the UPDATE joins
        // the few matches back by the same key. The status guard of the UPDATE itself is opaque (see Transition).
        //
        // The VERSION is checked again in the UPDATE's own WHERE, on the row being updated. The lateral reads the
        // row in the statement's snapshot; under READ COMMITTED an UPDATE that waits on a row lock held by a
        // concurrent re-enter (the callback rescheduling, retrying or deferring the job back to PENDING at a NEW
        // updated_at) re-evaluates ONLY its own WHERE on the new row version, so a check made only in the lateral
        // would mark the new version QUEUED with no message published for it. It is a correlated sub-query on the
        // claimed version, not a join clause: as a join clause the planner hash-joined it over a seq scan of the
        // job table (up to 3.5 s at 200,000 PENDING).
        var sel = new Selector(PK_CLAIMED_CTE, List.of(ids, createdAts, versions), "pk", List.of(),
                "j.id = pk.id AND j.created_at = pk.created_at AND j.updated_at = "
                        + "(SELECT k.v FROM pk k WHERE k.id = j.id AND k.created_at = j.created_at LIMIT 1)",
                List.of(), null, null, ids.length, true);
        return leavePending(pool(), Transition.MARK_QUEUED, "QUEUED", sel, Changes.NONE, Instant.now()).size();
    }

    private static final String PK_CLAIMED_CTE = "pk AS (SELECT p.id, p.created_at, c.v::timestamptz AS v"
            + " FROM unnest(?::text[], ?::text[], ?::text[]) AS c(id, created_at, v)"
            + " CROSS JOIN LATERAL (SELECT id, created_at, updated_at, status FROM msg_dispatch_jobs"
            + " WHERE id = c.id AND created_at = c.created_at::timestamptz OFFSET 0) p"
            + " WHERE p.updated_at = c.v::timestamptz AND p.status = 'PENDING')";

    // ── Housekeeping ───────────────────────────────────────────────────────

    /// A stale-`QUEUED` sweep: every job still `QUEUED` whose `updated_at` is before `cutoff` goes back to
    /// `PENDING` (a message lost after the broker accepted it, or a status update that never came). The
    /// duplicate this can cause is dropped by the router or skipped by the delivery callback. Unbounded,
    /// like the Go implementation's; the status prefix of `idx_dispatch_jobs_status_group` finds the rows.
    ///
    /// @return the jobs returned to `PENDING`
    public int recoverStaleQueued(Instant cutoff) {
        var sel = new Selector(null, List.of(), null, List.of(), "j.updated_at < ?", List.of(cutoff), null, null,
                Integer.MAX_VALUE);
        return enterPending(pool(), Transition.STALE_QUEUED, sel, Changes.NONE, null).size();
    }

    /// Recorded in `last_error` on a `PROCESSING` job the stale sweep returns to `PENDING`, so an
    /// operator can tell why it was dispatched again (Go `dispatchjob.StaleProcessingReason`, its
    /// words).
    public static final String STALE_PROCESSING_REASON =
            "stale recovery: PROCESSING with no outcome recorded; returned to PENDING";

    /// The stale-`PROCESSING` sweep (Go `RecoverStaleProcessing`; owner ruling 2026-11-22: "yes to
    /// ... 75 minute sweep"): every job still `PROCESSING` whose `updated_at` is before `cutoff` goes
    /// back to `PENDING` with `last_error` = [#STALE_PROCESSING_REASON]; nothing else is written
    /// (`attempt_count`, `scheduled_for` and the claim's `last_attempt_at` stay as they are, Go's
    /// `staleProcessingChanges`), and `updated_at` is stamped by the database clock.
    ///
    /// It is for a job no copy of its message will ever come back for (the message dead-lettered,
    /// or acked away), which the stale-claim takeover ([#reclaimStaleDelivery]) cannot reach. The
    /// two cannot both take one job: a claim and a takeover stamp `updated_at`, so a job they touch
    /// is not stale, and the takeover's guard is `PROCESSING`, which a swept job no longer is. Two
    /// sweeps racing on a row: the second waits on the first's row lock and re-evaluates its `WHERE`
    /// on the new version (`PENDING`), so it matches nothing. At-least-once: the dead attempt may
    /// have reached the subscriber. Unbounded, like the stale-`QUEUED` sweep and Go's; the status
    /// prefix of `idx_dispatch_jobs_status_group` finds the rows.
    ///
    /// @return the jobs returned to `PENDING`
    public int recoverStaleProcessing(Instant cutoff) {
        var sel = new Selector(null, List.of(), null, List.of(), "j.updated_at < ?", List.of(cutoff), null, null,
                Integer.MAX_VALUE);
        return enterPending(pool(), Transition.STALE_PROCESSING, sel,
                Changes.of("last_error = ?::text", STALE_PROCESSING_REASON), null).size();
    }

    // ── Delivery callback (ProcessingTransitions) ──────────────────────────

    /// Atomically claims a job for one delivery: `PENDING`/`QUEUED` →
    /// `PROCESSING`, so the answer to "did I win this delivery?" is whether a
    /// row changed. A positive status list: an unrecognised stored value is
    /// un-claimable rather than deliverable.
    ///
    /// **Not before it is due**: a row whose `scheduled_for` is still in the
    /// future is not claimable either. The scheduler publishes a batch before
    /// marking it `QUEUED` (and holds no lock meanwhile), so a failed mark after
    /// the publish leaves the row `PENDING` with a copy at the broker; if the
    /// first copy's attempt then fails and schedules a retry, a stale copy
    /// would otherwise claim the `PENDING` row at once and make the retry
    /// early, skipping its backoff. Refusing it cannot strand the job: the next
    /// poller tick publishes it again once due.
    ///
    /// @return `true` when this call won the claim (exactly one row updated)
    @Override
    public boolean claimForDelivery(String id, Instant createdAt) {
        Instant now = Instant.now();
        var sel = Selector.one(id, createdAt).and("(j.scheduled_for IS NULL OR j.scheduled_for <= now())");
        return !leavePending(pool(), Transition.CLAIM_FOR_DELIVERY, "PROCESSING", sel,
                Changes.of("last_attempt_at = ?", now), now).isEmpty();
    }

    /// Takes over a delivery claim whose attempt never finished (the process that held it died,
    /// or its outcome could not be written): `PROCESSING` → `PROCESSING`, only when the claim was
    /// made before `claimedBefore` (`COALESCE(last_attempt_at, updated_at) < claimedBefore`), and
    /// stamps a fresh claim time (`last_attempt_at = updated_at = now`). The caller passes now
    /// minus the claim's lease.
    ///
    /// **Compare-and-set on the claim time.** Two callers past the lease race on one row: the
    /// second waits on the first's row lock and then re-evaluates this `WHERE` on the row the
    /// first wrote, whose claim time is now later than its cutoff, so it matches nothing. Exactly
    /// one wins. This holds while the stamp is not earlier than the losers' cutoffs, that is while
    /// the callers' clocks agree to within the lease.
    ///
    /// @return `true` when this call took the claim over (exactly one row updated); `false` when
    ///         the job is not `PROCESSING`, its claim is still inside the cutoff, or another caller
    ///         took it over first (counted as a refusal)
    @Override
    public boolean reclaimStaleDelivery(String id, Instant createdAt, Instant claimedBefore) {
        Objects.requireNonNull(claimedBefore, "claimedBefore");
        Instant now = Instant.now();
        var sel = Selector.one(id, createdAt).and("COALESCE(j.last_attempt_at, j.updated_at) < ?", claimedBefore);
        return !passThrough(pool(), Transition.RECLAIM_STALE_DELIVERY, sel,
                Changes.of("last_attempt_at = ?", now), now).isEmpty();
    }

    /// Delivery succeeded: a live job → `COMPLETED`, stamps `completed_at` / `duration_millis`.
    @Override
    public void markCompleted(String id, Instant createdAt, Instant completedAt, Long durationMillis) {
        leavePending(pool(), Transition.COMPLETE, "COMPLETED", Selector.one(id, createdAt),
                Changes.of("completed_at = ?, duration_millis = ?", completedAt, durationMillis), Instant.now());
    }

    /// Retries exhausted (or credentials refused): a live job → `FAILED`, records `lastError`.
    @Override
    public void markFailed(String id, Instant createdAt, String lastError) {
        leavePending(pool(), Transition.FAIL, "FAILED", Selector.one(id, createdAt),
                Changes.of("last_error = ?", lastError), Instant.now());
    }

    /// A terminal failure found before anything was sent (payload-store spec, "Delivery":
    /// the job's payload is gone, so retrying cannot bring it back): a live job →
    /// `FAILED`, stamping `completed_at` and `last_error = reason`. Unlike [#markFailed]
    /// it is not the end of a run of attempts: `attempt_count`, `last_attempt_at`,
    /// `scheduled_for` and `duration_millis` are left as they are. Like any `FAILED` job it
    /// holds a `BLOCK_ON_ERROR` group ([DispatchJobRepository#HOLDING_STATUSES_SQL]) until an
    /// operator requeues or cancels it.
    ///
    /// @return whether the job moved (`false`: it was not live any more; counted as a refusal)
    @Override
    public boolean failUndelivered(String id, Instant createdAt, String reason) {
        Instant now = Instant.now();
        return !leavePending(pool(), Transition.FAIL_UNDELIVERED, "FAILED", Selector.one(id, createdAt),
                Changes.of("completed_at = ?, last_error = ?", now, reason), now).isEmpty();
    }

    /// Retryable failure, budget remains: a live job → `PENDING` at `scheduledFor`,
    /// bumps `attempt_count` and records `lastError` — unlike [#reschedule], this
    /// DOES spend retry budget.
    @Override
    public void scheduleRetry(String id, Instant createdAt, Instant scheduledFor, int attemptCount, String lastError) {
        enterPending(pool(), Transition.SCHEDULE_RETRY, Selector.one(id, createdAt),
                Changes.of("scheduled_for = ?, attempt_count = ?, last_error = ?", scheduledFor, attemptCount, lastError),
                Instant.now());
    }

    /// Cooperative deferral, or the delivery-time hold-back revert: a live job
    /// → `PENDING` at `scheduledFor`. **No** `attempt_count` bump — back-pressure
    /// or hold-back, not a failure.
    @Override
    public void reschedule(String id, Instant createdAt, Instant scheduledFor) {
        enterPending(pool(), Transition.RESCHEDULE, Selector.one(id, createdAt),
                Changes.of("scheduled_for = ?", scheduledFor), Instant.now());
    }

    // ── Settled hook and reaper ────────────────────────────────────────────

    /// The settled endpoint's idempotent batch reset: every id in
    /// `QUEUED`/`PROCESSING` flips to `PENDING` with `scheduled_for` cleared
    /// and `last_error = reason`; a row already advanced past those two
    /// statuses (settled, or the reaper beat this call to it) is left
    /// untouched — the from-status guard is the whole idempotency contract.
    /// Stamps `updated_at` (database clock). Returns the ids actually changed.
    public List<String> settleAcked(List<String> ids, String reason) {
        if (ids.isEmpty()) return List.of();
        return enterPending(pool(), Transition.SETTLE_ACKED, Selector.ids(ids),
                Changes.of("scheduled_for = NULL, last_error = ?::text", reason), null)
                .stream().map(Moved::id).toList();
    }

    /// The reaper's backstop sweep: every `BLOCK_ON_ERROR` row in
    /// `QUEUED`/`PROCESSING` whose `message_group` has an earlier
    /// `FAILED`/legacy-`ERROR` head — positional over `(sequence, created_at,
    /// id)`, so a sibling positioned BEFORE the head is never touched — is
    /// reset to `PENDING`. A `QUEUED` sibling is reset regardless of age; a
    /// `PROCESSING` sibling only once `updated_at` is older than
    /// `processingLiveBefore`. `NEXT_ON_ERROR`/`IMMEDIATE` rows are never
    /// matched. Idempotent. The holder predicate is built from
    /// [DispatchJobRepository#HOLDING_STATUSES_SQL], the same fragment the
    /// claim-time gate is built from, so the two cannot drift. Returns the ids reset.
    public List<String> sweepStrandedSiblings(Instant processingLiveBefore, String reason) {
        // The PROCESSING age is checked again on the row being updated: the CTE read it in the statement's snapshot,
        // and an UPDATE that waits on a row lock re-evaluates only its own WHERE on the new row version (a delivery
        // claim that just refreshed updated_at must not be swept as stale). Same class as mark-QUEUED's version check.
        var sel = new Selector(SWEEP_STRANDED_CTE, List.of(processingLiveBefore), "stranded st", List.of(),
                "j.id = st.id AND j.created_at = st.created_at AND (j.status <> 'PROCESSING' OR j.updated_at < ?::timestamptz)",
                List.of(processingLiveBefore), null, null, Integer.MAX_VALUE);
        return enterPending(pool(), Transition.SWEEP_STRANDED, sel,
                Changes.of("scheduled_for = NULL, last_error = ?::text", reason), null)
                .stream().map(Moved::id).toList();
    }

    private static final String SWEEP_STRANDED_CTE = """
            stranded AS (
                SELECT s.id, s.created_at
                  FROM msg_dispatch_jobs s
                  JOIN msg_dispatch_jobs h
                    ON h.message_group = s.message_group
                   AND h.status IN (%s)
                   AND (h.sequence, h.created_at, h.id) < (s.sequence, s.created_at, s.id)
                 WHERE s.mode = 'BLOCK_ON_ERROR'
                   AND s.message_group IS NOT NULL
                   AND s.status IN ('QUEUED', 'PROCESSING')
                   AND (s.status <> 'PROCESSING' OR s.updated_at < ?::timestamptz)
            )""".formatted(DispatchJobRepository.HOLDING_STATUSES_SQL);

    // ── Operator actions (inside the unit of work's transaction) ───────────

    /// A [Persist] for the operator's resend: the job returns to `PENDING`
    /// with a full retry budget — `attempt_count = 0`, `last_error`,
    /// `scheduled_for`, `completed_at` and `duration_millis` cleared — from
    /// ANY status, in the unit of work's transaction beside its event and
    /// audit rows. Writes nothing but those columns and `updated_at`.
    public static Persist<DispatchJob> requeueWriter() {
        return new TxWriter("requeue") {
            @Override
            void write(DispatchJob j, Connection conn) {
                requeue(conn, j.id(), j.createdAt());
            }
        };
    }

    /// A [Persist] for the operator's ignore: `FAILED` (or legacy `ERROR`) →
    /// `CANCELLED`, stamping `completed_at`. A job that is not `FAILED` any
    /// more fails the write and rolls the unit of work back — the check the
    /// operation made in memory now holds in the SQL.
    public static Persist<DispatchJob> cancelWriter() {
        return new TxWriter("cancel") {
            @Override
            void write(DispatchJob j, Connection conn) {
                settleFailed(conn, Transition.CANCEL, j.id(), j.createdAt());
            }
        };
    }

    /// A [Persist] for the operator's "handled out of band": `FAILED` (or
    /// legacy `ERROR`) → `COMPLETED`; same shape as [#cancelWriter].
    public static Persist<DispatchJob> completeWriter() {
        return new TxWriter("complete") {
            @Override
            void write(DispatchJob j, Connection conn) {
                settleFailed(conn, Transition.OPERATOR_COMPLETE, j.id(), j.createdAt());
            }
        };
    }

    private abstract static class TxWriter implements Persist<DispatchJob> {
        private final String what;

        TxWriter(String what) {
            this.what = what;
        }

        abstract void write(DispatchJob j, Connection conn);

        @Override
        public void persist(DispatchJob j, DbTx tx) {
            write(j, tx.connection());
        }

        @Override
        public void delete(DispatchJob j, DbTx tx) {
            throw new UnsupportedOperationException("dispatch jobs are not deleted (" + what + " writer)");
        }
    }

    /// Operator requeue on the caller's transaction. Returns whether a row changed.
    static boolean requeue(Connection tx, String id, Instant createdAt) {
        return !enterPending(on(tx), Transition.REQUEUE, Selector.one(id, createdAt),
                Changes.of("attempt_count = 0, last_error = NULL, scheduled_for = NULL, completed_at = NULL, duration_millis = NULL"),
                Instant.now()).isEmpty();
    }

    /// `FAILED`/`ERROR` → `CANCELLED` or `COMPLETED` on the caller's
    /// transaction. Not a primitive call: neither side is `PENDING`.
    private static void settleFailed(Connection tx, Transition t, String id, Instant createdAt) {
        Instant now = Instant.now();
        String sql = "UPDATE msg_dispatch_jobs j SET status = '" + t.to() + "', completed_at = ?, updated_at = ?"
                + " WHERE j.id = ? AND j.created_at = ?" + t.guardSql(true) + " RETURNING " + RETURNING;
        try (PreparedStatement ps = tx.prepareStatement(sql)) {
            ps.setObject(1, utc(now));
            ps.setObject(2, utc(now));
            ps.setString(3, id);
            ps.setObject(4, utc(createdAt));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return;
            }
        } catch (SQLException e) {
            throw new DataAccessException("dispatch job " + t.name().toLowerCase(java.util.Locale.ROOT) + " failed", e);
        }
        refusedRows(tx, t, Selector.one(id, createdAt), 1);
        throw new IllegalStateException("dispatch job " + id + " is not FAILED; " + t.name() + " refused");
    }

    // ── Operator payload edit (inside the unit of work's transaction) ──────

    /// The stored statuses an operator may rewrite a job's payload in: the statement's
    /// guard, the stored-value form of [DispatchJobStatus#payloadEditable] (`ERROR` is the
    /// legacy alias of `FAILED`). Not a [Transition]: the edit writes no status.
    static final List<String> PAYLOAD_EDITABLE = List.of("PENDING", "FAILED", "ERROR");

    /// ` AND j.status || '' IN ('PENDING', 'FAILED', 'ERROR')`: the opaque form, as for every
    /// statement that pins its row by primary key ([Transition#guardSql(boolean)]).
    private static final String PAYLOAD_EDITABLE_GUARD = " AND j.status || '' IN ("
            + String.join(", ", PAYLOAD_EDITABLE.stream().map(s -> "'" + s + "'").toList()) + ")";

    /// Moves `updated_at` past its stored value whatever the clocks say: the scheduler's
    /// mark-`QUEUED` is optimistic on the version its claim read ([#markQueued]), so a claim
    /// that read the job before the edit, and published its message, is refused and the
    /// job is claimed again.
    private static final String EDIT_UPDATED_AT = "updated_at = GREATEST(?, j.updated_at + interval '1 microsecond')";

    /// The edit of the legacy shape: the payload column written and `payload_id` cleared,
    /// because a reader prefers `payload_id` and a job of the new shape would otherwise
    /// keep reading its old payload row. The row it pointed at stays (the event and the
    /// other jobs of the event may share it).
    private static final String EDIT_PAYLOAD_COLUMN_SQL = "UPDATE msg_dispatch_jobs j SET payload = ?, payload_id = NULL, "
            + "payload_content_type = ?, " + EDIT_UPDATED_AT
            + " WHERE j.id = ? AND j.created_at = ?" + PAYLOAD_EDITABLE_GUARD;

    /// The edit of the new shape: the job pointed at a payload row of its own (`id`,
    /// `data`, `ref`, `size`, the 6th to 9th values) under its own `created_at`, its payload
    /// column NULL, and the row inserted by the same statement only when the guarded
    /// update matched (a refused edit inserts no row). The event and the other jobs that
    /// shared the job's previous row keep it, and that row stays.
    private static final String EDIT_PAYLOAD_ROW_SQL = "WITH edited AS (UPDATE msg_dispatch_jobs j SET payload = NULL, "
            + "payload_id = ?, payload_content_type = ?, " + EDIT_UPDATED_AT
            + " WHERE j.id = ? AND j.created_at = ?" + PAYLOAD_EDITABLE_GUARD + " RETURNING j.created_at), "
            + "p AS (INSERT INTO msg_payloads (id, created_at, data, ref, size) "
            + "SELECT ?::varchar, edited.created_at, ?::text, ?::text, ?::integer FROM edited) "
            + "SELECT count(*)::int FROM edited";

    /// Where an edited payload is written (payload-store spec, "Writers"), decided by
    /// [#prepareEdit] before the transaction.
    public sealed interface PayloadEdit {

        /// The payload column ([DispatchJob#payload] of the edited job), `payload_id` NULL:
        /// `FC_PAYLOAD_TABLE_WRITES` is off.
        record Column() implements PayloadEdit {
            public static final Column INSTANCE = new Column();
        }

        /// A payload row of the job's own, prepared (and, when offloaded, already written to
        /// the payload store) under the job's `created_at` and client.
        record Row(PayloadRow row) implements PayloadEdit {
            public Row {
                Objects.requireNonNull(row, "row");
            }
        }
    }

    /// Prepares the payload of `edited` (a job [DispatchJob#editPayload] returned) for
    /// [#editPayloadWriter]. Call it before the transaction, never inside one: with the
    /// switch on and a store configured it writes the store.
    ///
    ///   - Switch off ([PayloadService#tableWrites]): the column; nothing refused, the store
    ///     never called.
    ///   - Switch on: a payload row of the job's own under its `created_at` and client
    ///     ([PayloadService#prepare]), or the reason it was refused.
    public static Result<PayloadEdit, Refusal> prepareEdit(PayloadService payloads, DispatchJob edited) {
        Objects.requireNonNull(edited.payload(), "edited payload");
        if (!payloads.tableWrites()) {
            return Result.ok(PayloadEdit.Column.INSTANCE);
        }
        var item = new PayloadItem(edited.clientId(), edited.createdAt(), edited.payload().getBytes(StandardCharsets.UTF_8));
        return payloads.prepare(List.of(item)).getFirst().<PayloadEdit>map(PayloadEdit.Row::new);
    }

    /// A [Persist] for the operator's payload edit: writes the edited job's payload where
    /// `where` says and its content type, in the unit of work's transaction beside its
    /// event and audit rows, and moves `updated_at`. Status, attempts, schedule and
    /// `last_error` are not written. The status guard is in the statement: a job that left
    /// the editable statuses since the operation read it (the scheduler marked it
    /// `QUEUED`) matches no row, and the write throws [StatusChangedException], which rolls
    /// the unit of work back.
    public static Persist<DispatchJob> editPayloadWriter(PayloadEdit where) {
        Objects.requireNonNull(where, "where");
        return new TxWriter("edit payload") {
            @Override
            void write(DispatchJob j, Connection conn) {
                editPayload(conn, j, where);
            }
        };
    }

    private static void editPayload(Connection tx, DispatchJob j, PayloadEdit where) {
        Instant now = Instant.now();
        int matched;
        try {
            matched = switch (where) {
                case PayloadEdit.Column _ -> {
                    try (PreparedStatement ps = tx.prepareStatement(EDIT_PAYLOAD_COLUMN_SQL)) {
                        bindAll(ps, java.util.Arrays.asList(j.payload(), j.payloadContentType(), utc(now), j.id(),
                                utc(j.createdAt())));
                        yield ps.executeUpdate();
                    }
                }
                case PayloadEdit.Row(PayloadRow row) -> {
                    try (PreparedStatement ps = tx.prepareStatement(EDIT_PAYLOAD_ROW_SQL)) {
                        bindAll(ps, java.util.Arrays.asList(row.id(), j.payloadContentType(), utc(now), j.id(),
                                utc(j.createdAt()), row.id(), row.dataColumn(), row.refColumn(), row.size()));
                        try (ResultSet rs = ps.executeQuery()) {
                            yield rs.next() ? rs.getInt(1) : 0;
                        }
                    }
                }
            };
        } catch (SQLException e) {
            throw new DataAccessException("dispatch job payload edit failed", e);
        }
        if (matched != 1) {
            LOG.atDebug().setMessage("dispatch job payload edit refused")
                    .addKeyValue("job_id", j.id())
                    .log();
            throw new StatusChangedException(j.id());
        }
    }

    /// The payload edit's guarded statement matched no row: the job left the editable
    /// statuses between the operation's read and its write. Thrown from the unit of work's
    /// writer (the only way a [Persist] reports), so the transaction rolls back with no
    /// event and no audit row; the route answers it 409 `STATUS_CHANGED`
    /// (`DispatchJobApi`).
    public static final class StatusChangedException extends RuntimeException {
        public StatusChangedException(String jobId) {
            super("dispatch job " + jobId + " left the editable statuses before the payload edit was written");
        }
    }

    // ── Creation ───────────────────────────────────────────────────────────

    /// A job to create and where its payload is written (payload-store spec, "Writers").
    public record NewJob(DispatchJob job, Payload payload) {
        public NewJob {
            Objects.requireNonNull(job, "job");
            Objects.requireNonNull(payload, "payload");
        }

        /// The legacy shape: the payload in the job's own column ([DispatchJob#payload],
        /// none when it has none).
        public static NewJob inColumn(DispatchJob job) {
            return new NewJob(job, Payload.Column.INSTANCE);
        }

        /// Where the payload of a new job goes.
        public sealed interface Payload {

            /// `msg_dispatch_jobs.payload`, `payload_id` NULL.
            record Column() implements Payload {
                public static final Column INSTANCE = new Column();
            }

            /// The new shape: `row` is inserted with the job, in the same statement and
            /// under the job's own `created_at`; the job gets its `payload_id` and a NULL
            /// payload column.
            record Row(PayloadRow row) implements Payload {
                public Row {
                    Objects.requireNonNull(row, "row");
                }
            }
        }
    }

    /// The payloads of jobs about to be created, prepared by the payload service: one
    /// result per job, in order. Call it before [#insertKeyed], never with a transaction
    /// open: with the switch on and a store configured it writes the store.
    ///
    ///   - Switch off ([PayloadService#tableWrites]): every job keeps the legacy shape,
    ///     nothing is refused and the store is never called.
    ///   - Switch on: a job with a payload gets a payload row of its own under its
    ///     `created_at` and client ([PayloadService#prepare]), or the reason it was
    ///     refused; a job with no payload keeps the legacy shape (neither a payload nor a
    ///     payload row).
    public List<Result<NewJob, Refusal>> prepare(List<DispatchJob> jobs) {
        var out = new ArrayList<Result<NewJob, Refusal>>(jobs.size());
        if (!payloads.tableWrites()) {
            for (DispatchJob j : jobs) out.add(Result.ok(NewJob.inColumn(j)));
            return out;
        }
        var items = new ArrayList<PayloadItem>();
        for (DispatchJob j : jobs) {
            if (j.payload() != null) {
                items.add(new PayloadItem(j.clientId(), j.createdAt(), j.payload().getBytes(StandardCharsets.UTF_8)));
            }
        }
        List<Result<PayloadRow, Refusal>> prepared = items.isEmpty() ? List.of() : payloads.prepare(items);
        int next = 0;
        for (DispatchJob j : jobs) {
            if (j.payload() == null) {
                out.add(Result.ok(NewJob.inColumn(j)));
                continue;
            }
            out.add(switch (prepared.get(next++)) {
                case Result.Ok<PayloadRow, Refusal>(PayloadRow row) -> Result.ok(new NewJob(j, new NewJob.Payload.Row(row)));
                case Result.Err<PayloadRow, Refusal>(Refusal why) -> Result.err(why);
            });
        }
        return out;
    }

    /// [#prepare] for a caller that answers no job on its own: a refusal is an
    /// [IllegalStateException] before anything is written.
    private List<NewJob> prepareAll(List<DispatchJob> jobs) {
        var prepared = prepare(jobs);
        var out = new ArrayList<NewJob>(jobs.size());
        for (int i = 0; i < prepared.size(); i++) {
            switch (prepared.get(i)) {
                case Result.Ok<NewJob, Refusal>(NewJob j) -> out.add(j);
                case Result.Err<NewJob, Refusal>(Refusal why) -> throw new IllegalStateException(
                        "dispatch job " + jobs.get(i).id() + ": " + why.code() + ": " + why.message());
            }
        }
        return out;
    }

    /// One batch insert of server-minted jobs, always `PENDING`:
    /// `ON CONFLICT (id, created_at) DO NOTHING` — the table is partitioned on
    /// `created_at`, so the conflict target names both halves of the primary
    /// key. That target does **not** stop a second row with an existing `id`
    /// and a later `created_at`: a caller-supplied id goes through
    /// [#insertNew] instead. One JDBC batch, one round trip; empty input is a no-op.
    /// The payloads are prepared first ([#prepare]); a refusal throws before anything is
    /// written.
    public void insertBatch(List<DispatchJob> jobs) {
        if (jobs.isEmpty()) return;
        List<NewJob> prepared = prepareAll(jobs);
        try (Connection conn = dataSource.getConnection()) {
            insertJobs(conn, prepared);
        } catch (SQLException e) {
            throw new DataAccessException("dispatch job insert failed", e);
        }
    }

    /// Inserts jobs whose payloads [#prepare] prepared on the caller's transaction
    /// `tx` (Go `Lifecycle.In(tx).CreateBatch`): the ingestion runtime's jobs call
    /// makes its jobs in the transaction that holds the ingestion's lease and its
    /// job keys, so a rollback leaves neither a job nor a payload row. A job of
    /// the new shape is inserted with its payload row in one statement. Empty
    /// input is a no-op.
    public void insertPrepared(io.flowcatalyst.sdk.usecase.jdbc.DbTx tx, List<NewJob> jobs) {
        if (jobs.isEmpty()) return;
        try {
            insertJobs(tx.connection(), jobs);
        } catch (SQLException e) {
            throw new DataAccessException("dispatch job insert failed", e);
        }
    }

    /// Why [#insertNew] wrote nothing.
    public sealed interface InsertRefusal {
        /// These caller-supplied ids already name a job.
        record IdsTaken(List<String> ids) implements InsertRefusal {
            public IdsTaken {
                ids = List.copyOf(ids);
            }
        }
    }

    /// The advisory-lock class [#insertNew] serialises supplied ids under
    /// (`pg_advisory_xact_lock(int, int)`'s first key; the second is the
    /// id's `hashtext`).
    static final int SUPPLIED_ID_LOCK_CLASS = 0x646A6964; // "djid"

    /// `POST /api/dispatch-jobs/batch` with caller-supplied ids
    /// (`docs/spec/security-fixes-2026-09-24.md` S3.3): refuses the whole
    /// batch when any of `suppliedIds` already names a job, so an id can
    /// never name two rows — [DispatchJobRepository#findById] reads it with
    /// `fetchOptional`, and a second row would make the first job unreadable
    /// for ever. The primary key is `(id, created_at)` (the table is
    /// partitioned on `created_at`), so the database cannot enforce this
    /// itself; instead, in one transaction, each supplied id's advisory lock
    /// is taken (two concurrent requests supplying the same new id serialise
    /// here), the ids are looked up across every partition, and only then is
    /// the batch inserted. `suppliedIds` must already be free of duplicates
    /// within the batch (the caller refuses those itself).
    public Result<Integer, InsertRefusal> insertNew(List<DispatchJob> jobs, List<String> suppliedIds) {
        return insertNewPrepared(prepareAll(jobs), suppliedIds);
    }

    /// [#insertNew] of jobs whose payloads are prepared.
    private Result<Integer, InsertRefusal> insertNewPrepared(List<NewJob> jobs, List<String> suppliedIds) {
        if (jobs.isEmpty()) return Result.ok(0);
        if (suppliedIds.isEmpty()) {
            try (Connection conn = dataSource.getConnection()) {
                insertJobs(conn, jobs);
            } catch (SQLException e) {
                throw new DataAccessException("dispatch job insert failed", e);
            }
            return Result.ok(jobs.size());
        }
        String[] ids = suppliedIds.stream().distinct().sorted().toArray(String[]::new);
        return DSL.using(dataSource, SQLDialect.POSTGRES).transactionResult(cfg -> {
            DSLContext tx = DSL.using(cfg);
            // Locks in hash order: two batches sharing several ids take them in the same order.
            tx.fetch("SELECT pg_advisory_xact_lock(?, k) FROM (SELECT DISTINCT hashtext(x) AS k FROM unnest(?::text[]) AS x) s ORDER BY k",
                    SUPPLIED_ID_LOCK_CLASS, ids);
            List<String> taken = tx.selectDistinct(T.ID).from(T).where(T.ID.in(ids)).orderBy(T.ID).fetch(T.ID);
            if (!taken.isEmpty()) {
                return Result.<Integer, InsertRefusal>err(new InsertRefusal.IdsTaken(taken));
            }
            tx.connection(conn -> insertJobs(conn, jobs));
            return Result.<Integer, InsertRefusal>ok(jobs.size());
        });
    }

    // ── Idempotency keys (msg_dispatch_job_keys, V35) ──────────────────────

    /// How long an idempotency key keeps answering the job it made. A caller's
    /// retry comes within minutes or hours, not weeks.
    public static final java.time.Duration JOB_KEYS_RETENTION = java.time.Duration.ofDays(7);

    /// Bounds one retention `DELETE`.
    private static final int KEY_PRUNE_CHUNK = 10_000;

    /// At most this many chunks per [#pruneJobKeys] call, so one pass cannot run unbounded.
    private static final int KEY_PRUNE_MAX_CHUNKS = 100;

    /// Claims every keyed item's key in one statement, in key order (so two
    /// batches sharing keys wait on each other rather than deadlock, and the
    /// earlier of two items of one batch with the same key is the one that
    /// lands), returning the ids of the jobs whose claim won.
    private static final String CLAIM_KEYS_SQL = """
            INSERT INTO msg_dispatch_job_keys (application_code, client_id, idempotency_key, job_id)
            SELECT t.a, t.c, t.k, t.j
              FROM unnest(?::text[], ?::text[], ?::text[], ?::text[], ?::int[]) AS t(a, c, k, j, n)
             ORDER BY t.a, t.c, t.k, t.n
            ON CONFLICT (application_code, client_id, idempotency_key) DO NOTHING
            RETURNING job_id""";

    /// The job holding each keyed item's key: the item's position among the keyed items, and the holder.
    private static final String FIND_KEY_HOLDERS_SQL = """
            SELECT t.n, k.job_id
              FROM unnest(?::text[], ?::text[], ?::text[], ?::int[]) AS t(a, c, k, n)
              JOIN msg_dispatch_job_keys k
                ON k.application_code = t.a AND k.client_id = t.c AND k.idempotency_key = t.k""";

    /// [#insertNew] honouring each job's `idempotencyKey` (Go `InsertBatchKeyed`): returns, in the
    /// order of `jobs`, the id each one resolved to — its own when it was created, or the id of the
    /// job that already holds its key (an earlier request's, or an earlier item's of this batch), in
    /// which case it was not created.
    ///
    /// The key's scope is the job's application (the first segment of its `code`) and its client
    /// (`''` for none): two tenants of one application using one key never answer each other's jobs.
    /// Keys and jobs are written in ONE transaction, so if creating the jobs fails no key is kept
    /// and a retry is never told about a job that was never made. A job that is not created (its key
    /// is held) takes no part in the supplied-id check: a retry that sends the same `id` and key
    /// answers the first job rather than `DUPLICATE_ID`.
    public Result<List<String>, InsertRefusal> insertNewKeyed(List<DispatchJob> jobs, List<String> suppliedIds) {
        return insertKeyed(prepareAll(jobs), suppliedIds);
    }

    /// [#insertNewKeyed] of jobs whose payloads [#prepare] prepared (the caller answered
    /// the refused ones itself). A job of the new shape is inserted with its payload row
    /// in one statement ([#INSERT_JOB_WITH_PAYLOAD_SQL]); a job that is not created
    /// because its key is held, or whose row a conflict drops, leaves no payload row (a
    /// segment [#prepare] wrote for it is then referenced by no row and expires with the
    /// store).
    public Result<List<String>, InsertRefusal> insertKeyed(List<NewJob> prepared, List<String> suppliedIds) {
        List<DispatchJob> jobs = prepared.stream().map(NewJob::job).toList();
        List<String> out = new ArrayList<>(jobs.size());
        List<Integer> keyed = new ArrayList<>();
        for (int i = 0; i < jobs.size(); i++) {
            out.add(jobs.get(i).id());
            if (jobs.get(i).idempotencyKey() != null) keyed.add(i);
        }
        if (keyed.isEmpty()) return insertNewPrepared(prepared, suppliedIds).map(n -> out);
        String[] lockIds = suppliedIds.stream().distinct().sorted().toArray(String[]::new);
        java.util.Set<String> supplied = java.util.Set.copyOf(suppliedIds);
        try {
            DSL.using(dataSource, SQLDialect.POSTGRES).transaction(cfg -> {
                DSLContext tx = DSL.using(cfg);
                if (lockIds.length > 0) {
                    tx.fetch("SELECT pg_advisory_xact_lock(?, k) FROM (SELECT DISTINCT hashtext(x) AS k FROM unnest(?::text[]) AS x) s ORDER BY k",
                            SUPPLIED_ID_LOCK_CLASS, lockIds);
                }
                List<NewJob> create = new ArrayList<>(jobs.size());
                tx.connection(conn -> {
                    java.util.Set<String> won = claimKeys(conn, jobs, keyed, out);
                    for (int i = 0; i < jobs.size(); i++) {
                        if (jobs.get(i).idempotencyKey() == null || won.contains(jobs.get(i).id())) {
                            create.add(prepared.get(i));
                        }
                    }
                });
                String[] checkIds = create.stream().map(j -> j.job().id()).filter(supplied::contains)
                        .distinct().sorted().toArray(String[]::new);
                if (checkIds.length > 0) {
                    List<String> taken = tx.selectDistinct(T.ID).from(T).where(T.ID.in(checkIds)).orderBy(T.ID).fetch(T.ID);
                    if (!taken.isEmpty()) throw new IdsTakenException(taken);
                }
                if (!create.isEmpty()) tx.connection(conn -> insertJobs(conn, create));
            });
        } catch (IdsTakenException e) {
            return Result.err(new InsertRefusal.IdsTaken(e.ids)); // thrown inside the transaction: the key claims rolled back
        }
        return Result.ok(out);
    }

    /// Thrown inside [#insertNewKeyed]'s transaction so the key claims roll back with the refusal.
    private static final class IdsTakenException extends RuntimeException {
        final List<String> ids;

        IdsTakenException(List<String> ids) {
            super("dispatch job ids already exist", null, false, false);
            this.ids = ids;
        }
    }

    /// Claims the keyed items' keys; rewrites `out[i]` of each to the holder's id, and returns the ids of the jobs that won theirs.
    private static java.util.Set<String> claimKeys(Connection conn, List<DispatchJob> jobs, List<Integer> keyed,
                                                    List<String> out) throws SQLException {
        int n = keyed.size();
        String[] apps = new String[n];
        String[] clients = new String[n];
        String[] keys = new String[n];
        String[] jobIds = new String[n];
        Integer[] ords = new Integer[n];
        for (int p = 0; p < n; p++) {
            DispatchJob j = jobs.get(keyed.get(p));
            int colon = j.code().indexOf(':');
            apps[p] = colon < 0 ? j.code() : j.code().substring(0, colon);
            clients[p] = j.clientId() == null ? "" : j.clientId();
            keys[p] = j.idempotencyKey();
            jobIds[p] = j.id();
            ords[p] = p;
        }
        java.util.Set<String> won = new java.util.HashSet<>();
        try (PreparedStatement ps = conn.prepareStatement(CLAIM_KEYS_SQL)) {
            ps.setArray(1, conn.createArrayOf("text", apps));
            ps.setArray(2, conn.createArrayOf("text", clients));
            ps.setArray(3, conn.createArrayOf("text", keys));
            ps.setArray(4, conn.createArrayOf("text", jobIds));
            ps.setArray(5, conn.createArrayOf("int4", ords));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) won.add(rs.getString(1));
            }
        }
        int found = 0;
        try (PreparedStatement ps = conn.prepareStatement(FIND_KEY_HOLDERS_SQL)) {
            ps.setArray(1, conn.createArrayOf("text", apps));
            ps.setArray(2, conn.createArrayOf("text", clients));
            ps.setArray(3, conn.createArrayOf("text", keys));
            ps.setArray(4, conn.createArrayOf("int4", ords));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.set(keyed.get(rs.getInt(1)), rs.getString(2));
                    found++;
                }
            }
        }
        if (found != n) {
            throw new SQLException("find idempotency keys: " + found + " holders for " + n + " keys");
        }
        return won;
    }

    /// Deletes the idempotency keys created before `cutoff`, a bounded chunk at a time; returns how many went.
    public int pruneJobKeys(Instant cutoff) {
        int total = 0;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "DELETE FROM msg_dispatch_job_keys WHERE ctid = ANY(ARRAY("
                             + "SELECT ctid FROM msg_dispatch_job_keys WHERE created_at < ? LIMIT ?))")) {
            for (int chunk = 0; chunk < KEY_PRUNE_MAX_CHUNKS; chunk++) {
                ps.setObject(1, utc(cutoff));
                ps.setInt(2, KEY_PRUNE_CHUNK);
                int n = ps.executeUpdate();
                total += n;
                if (n < KEY_PRUNE_CHUNK) break;
            }
        } catch (SQLException e) {
            throw new DataAccessException("dispatch job key prune failed", e);
        }
        return total;
    }

    /// One job fan-out raised for one (event, subscription) match. `createdAt` is the
    /// event's.
    public record FanOutJob(String id, String code, String source, String subject, String eventId,
                            String correlationId, String clientId, String messageGroup, Payload payload,
                            String targetUrl, boolean dataOnly, String serviceAccountId, String subscriptionId,
                            String dispatchPoolId, int sequence, int timeoutSeconds, int maxRetries, String mode,
                            String idempotencyKey, String queue, String descriptor, String metadataJson,
                            Instant createdAt) {

        public FanOutJob {
            Objects.requireNonNull(payload, "payload");
        }

        /// What the job's payload is, decided by the shape of the event that raised it
        /// (payload-store spec, "Writers"), never by the writers' switch.
        public sealed interface Payload {

            /// A legacy event's job: the event's data as text in the job's payload column
            /// (the literal `null` when the event has none); `payload_id` NULL.
            record Column(String text) implements Payload {
                public Column {
                    Objects.requireNonNull(text, "text");
                }
            }

            /// The job of an event of the new shape: the event's own payload row, shared by
            /// every job it raises and read under the event's `created_at` (which the job
            /// takes); the payload column NULL. No payload row is written for the job.
            record Shared(String payloadId) implements Payload {
                public Shared {
                    Objects.requireNonNull(payloadId, "payloadId");
                }
            }
        }

        /// `msg_dispatch_jobs.payload`.
        String payloadColumn() {
            return switch (payload) {
                case Payload.Column(String text) -> text;
                case Payload.Shared _ -> null;
            };
        }

        /// `msg_dispatch_jobs.payload_id`.
        String payloadIdColumn() {
            return switch (payload) {
                case Payload.Column _ -> null;
                case Payload.Shared(String payloadId) -> payloadId;
            };
        }
    }

    /// Fan-out's multi-row insert, always `PENDING`, on the caller's open
    /// transaction (the claim of the events and these jobs commit together):
    /// one statement, `ON CONFLICT (id, created_at) DO NOTHING`. Empty input is a no-op.
    public static void insertFanOut(Connection tx, List<FanOutJob> jobs) {
        if (jobs.isEmpty()) return;
        var sql = new StringBuilder(256 + jobs.size() * 64);
        sql.append("INSERT INTO msg_dispatch_jobs (").append(FAN_OUT_COLUMNS).append(") VALUES ");
        for (int i = 0; i < jobs.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append(FAN_OUT_VALUES);
        }
        sql.append(" ON CONFLICT (id, created_at) DO NOTHING");
        try (PreparedStatement ps = tx.prepareStatement(sql.toString())) {
            int i = 1;
            for (FanOutJob j : jobs) {
                OffsetDateTime createdAt = utc(j.createdAt());
                Object[] values = {j.id(), j.code(), j.source(), j.subject(), j.eventId(), j.correlationId(),
                        j.clientId(), j.messageGroup(), j.payloadColumn(), j.payloadIdColumn(), j.targetUrl(),
                        j.dataOnly(), j.serviceAccountId(), j.subscriptionId(), j.dispatchPoolId(), j.sequence(),
                        j.timeoutSeconds(), j.maxRetries(), j.mode(), j.idempotencyKey(), j.queue(), j.descriptor(),
                        j.metadataJson(), createdAt, createdAt};
                for (Object v : values) ps.setObject(i++, v);
            }
            ps.execute();
        } catch (SQLException e) {
            throw new DataAccessException("dispatch job fan-out insert failed", e);
        }
    }

    /// The fan-out insert's columns, in order; `protocol` and `status` are
    /// literals in [#FAN_OUT_VALUES]. Born `PENDING`, always.
    private static final String FAN_OUT_COLUMNS = "id, code, source, subject, event_id, correlation_id, client_id, "
            + "message_group, payload, payload_id, target_url, data_only, service_account_id, subscription_id, "
            + "dispatch_pool_id, sequence, timeout_seconds, max_retries, mode, protocol, status, idempotency_key, queue, "
            + "descriptor, metadata, created_at, updated_at";

    /// One fan-out row: 25 bound values (`metadata` cast to `jsonb`) and the two literals.
    private static final String FAN_OUT_VALUES = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
            + "'HTTP_WEBHOOK', 'PENDING', ?, ?, ?, ?::jsonb, ?, ?)";

    /// The single-job insert's columns, in order; `status` is the literal `'PENDING'`.
    private static final String JOB_COLUMNS = "id, external_id, source, kind, code, subject, event_id, correlation_id, "
            + "metadata, target_url, protocol, payload, payload_content_type, data_only, service_account_id, client_id, "
            + "subscription_id, mode, dispatch_pool_id, message_group, sequence, timeout_seconds, schema_id, status, "
            + "max_retries, retry_strategy, scheduled_for, expires_at, attempt_count, last_attempt_at, completed_at, "
            + "duration_millis, last_error, idempotency_key, descriptor, queue, connection_id, created_at, updated_at";

    /// 38 bound values and the `status` literal, in [#JOB_COLUMNS] order, without the
    /// parentheses.
    private static final String JOB_BINDS = "?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
            + "'PENDING', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?";

    /// The create statement of one job of the legacy shape.
    private static final String INSERT_JOB_SQL = "INSERT INTO msg_dispatch_jobs (" + JOB_COLUMNS
            + ") VALUES (" + JOB_BINDS + ") ON CONFLICT (id, created_at) DO NOTHING";

    /// The create statement of one job of the new shape and its payload row: the job with
    /// a NULL payload and its `payload_id` (the 39th value), and the payload row (`id`,
    /// `data`, `ref`, `size`, the 40th to 43rd) under the inserted job's own `created_at`,
    /// inserted only when the job row was (a row the conflict drops returns nothing from
    /// `j`, so nothing is selected).
    private static final String INSERT_JOB_WITH_PAYLOAD_SQL = "WITH j AS (INSERT INTO msg_dispatch_jobs ("
            + JOB_COLUMNS + ", payload_id) VALUES (" + JOB_BINDS + ", ?) ON CONFLICT (id, created_at) DO NOTHING "
            + "RETURNING created_at) "
            + "INSERT INTO msg_payloads (id, created_at, data, ref, size) "
            + "SELECT ?::varchar, j.created_at, ?::text, ?::text, ?::integer FROM j";

    /// A job of the new shape and its payload row, as [#insertJobs] writes them.
    private record JobWithRow(DispatchJob job, PayloadRow row) {
    }

    /// One JDBC batch per shape ([#INSERT_JOB_SQL], [#INSERT_JOB_WITH_PAYLOAD_SQL]), on the
    /// caller's connection and transaction, if any.
    private static void insertJobs(Connection conn, List<NewJob> jobs) throws SQLException {
        var legacy = new ArrayList<DispatchJob>();
        var withRow = new ArrayList<JobWithRow>();
        for (NewJob n : jobs) {
            switch (n.payload()) {
                case NewJob.Payload.Column _ -> legacy.add(n.job());
                case NewJob.Payload.Row(PayloadRow row) -> withRow.add(new JobWithRow(n.job(), row));
            }
        }
        if (!legacy.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(INSERT_JOB_SQL)) {
                for (DispatchJob j : legacy) {
                    bindAll(ps, jobValues(j, j.payload()));
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
        if (!withRow.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement(INSERT_JOB_WITH_PAYLOAD_SQL)) {
                for (JobWithRow n : withRow) {
                    var values = new ArrayList<>(jobValues(n.job(), null));
                    values.add(n.row().id());
                    values.add(n.row().id());
                    values.add(n.row().dataColumn());
                    values.add(n.row().refColumn());
                    values.add(n.row().size());
                    bindAll(ps, values);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
        }
    }

    /// The 38 values of [#JOB_COLUMNS] for `j`, its payload column `payloadColumn`.
    private static List<Object> jobValues(DispatchJob j, String payloadColumn) {
        return java.util.Arrays.asList(j.id(), j.externalId(), j.source(), j.kind().name(), j.code(), j.subject(),
                j.eventId(), j.correlationId(), Json.write(j.metadata()), j.targetUrl(), j.protocol().name(),
                payloadColumn, j.payloadContentType(), j.dataOnly(), j.serviceAccountId(), j.clientId(),
                j.subscriptionId(), j.mode().name(), j.dispatchPoolId(), j.messageGroup(), j.sequence(),
                j.timeoutSeconds(), j.schemaId(), j.maxRetries(), j.retryStrategy().wire(),
                utc(j.scheduledFor()), utc(j.expiresAt()), j.attemptCount(), utc(j.lastAttemptAt()),
                utc(j.completedAt()), j.durationMillis(), j.lastError(), j.idempotencyKey(), j.descriptor(),
                j.queue(), j.connectionId(), utc(j.createdAt()), utc(j.updatedAt()));
    }

    private static void bindAll(PreparedStatement ps, List<Object> values) throws SQLException {
        int i = 1;
        for (Object v : values) ps.setObject(i++, v);
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    private static OffsetDateTime utc(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
