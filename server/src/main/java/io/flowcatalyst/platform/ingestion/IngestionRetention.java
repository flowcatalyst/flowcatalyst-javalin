package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.server.EnvReader;
import org.jooq.DSLContext;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

/// How long the runtime API's records are kept, and the sweep that removes
/// the rest (`docs/spec/ingestion.md` §15.1; Go `retention.go`,
/// `docs/ingestion-design.md` section 3). Every row is judged by the time the
/// platform wrote it (`created_at`, a runtime's `last_seen_at`, a window's hard
/// stop), never by a time a runtime supplied. The statements are Go's, in plain
/// SQL (the chunked deletes go by `ctid`, which jOOQ does not name), so a Go and
/// a Java platform on one database prune alike.
public final class IngestionRetention {

    /// Exchange metrics and failures: the high-volume tables.
    public static final Duration METRICS_RETENTION = Duration.ofDays(30);
    public static final Duration FAILURES_RETENTION = Duration.ofDays(30);
    public static final Duration TEST_REQUEST_RETENTION = Duration.ofHours(24);
    /// How long a record's external id keeps answering the job it made (Go `JobKeysRetention`):
    /// a runtime redelivers within minutes or hours, not weeks.
    public static final Duration JOB_KEYS_RETENTION = Duration.ofDays(7);
    /// A runtime not seen for this long is forgotten, with its route states and secret fetch records.
    public static final Duration RUNTIME_UNSEEN_FOR = Duration.ofDays(7);
    /// The first sweep's delay after startup, and the sweeps' interval (hourly rather than daily:
    /// expired leases and test requests are small but are not worth keeping for a day).
    public static final Duration DEFAULT_DELAY = Duration.ofMinutes(2);
    public static final Duration DEFAULT_INTERVAL = Duration.ofHours(1);

    /// The per-sweep budget of each high-volume table: up to `maxChunks` deletes of
    /// [#CHUNK] rows (Go `retentionChunk`, `DefaultRetentionMaxChunks`: 5 million rows
    /// a table an hour, steady state for about 1,400 records a second).
    public static final int CHUNK = 10_000;
    public static final int DEFAULT_MAX_CHUNKS = 500;

    private final DSLContext dsl;
    private final Settings settings;

    /// The sweep's settings, read once at startup.
    ///
    /// @param maxChunks      `FC_INGESTION_RETENTION_MAX_CHUNKS`: the chunks of one table one sweep deletes
    ///                       at most; 500 when unset, unparseable or not positive
    /// @param traceRetention `FC_INGESTION_TRACE_RETENTION_DAYS` ([IngestionTrace.Settings#retention])
    public record Settings(int maxChunks, Duration traceRetention) {
        public Settings {
            Objects.requireNonNull(traceRetention, "traceRetention");
            if (maxChunks <= 0 || !traceRetention.isPositive()) throw new IllegalArgumentException("retention settings are positive");
        }

        public static Settings defaults() {
            return new Settings(DEFAULT_MAX_CHUNKS, IngestionTrace.Settings.defaults().retention());
        }

        /// Go `RetentionMaxChunks` and `TraceRetention`.
        public static Settings fromEnv(EnvReader env) {
            long n = env.longValue("FC_INGESTION_RETENTION_MAX_CHUNKS", DEFAULT_MAX_CHUNKS);
            int chunks = n > 0 && n <= Integer.MAX_VALUE ? (int) n : DEFAULT_MAX_CHUNKS;
            return new Settings(chunks, IngestionTrace.Settings.fromEnv(env).retention());
        }
    }

    /// The rows one sweep deleted, by table.
    public record Pruned(long metrics, long failures, long testRequests, long jobKeys, long leases, long routeStates,
                         long secretFetches, long runtimes, long traceLog, long traceWindows) {

        /// Nothing was deleted.
        public boolean isEmpty() {
            return metrics + failures + testRequests + jobKeys + leases + routeStates + secretFetches + runtimes + traceLog
                    + traceWindows == 0;
        }
    }

    public IngestionRetention(IngestionRepository repo, Settings settings) {
        this.dsl = Objects.requireNonNull(repo, "repo").dsl();
        this.settings = Objects.requireNonNull(settings, "settings");
    }

    /// The records past retention as of `now`, deleted with the configured budget (Go `Prune`).
    public Pruned prune(Instant now) {
        return pruneWith(now, settings.maxChunks());
    }

    /// Deletes what is past retention as of `now` (Go `PruneWith`): exchange
    /// metrics and failures after 30 days, test requests after a day, job keys
    /// after a week, trace records after `FC_INGESTION_TRACE_RETENTION_DAYS`
    /// with the windows that ended before that, the expired leases of
    /// ingestions not running, the route states and secret fetch records of
    /// runtimes unseen for 7 days or of ingestions that no longer exist, and
    /// the rows of runtimes unseen for 7 days. The high-volume tables go in
    /// chunks of [#CHUNK], at most `maxChunks` of them a table. Every delete is
    /// bounded and idempotent, so concurrent sweeps on several instances are
    /// safe (Go's posture: no lock, no leader). Each statement commits on its own.
    public Pruned pruneWith(Instant at, int maxChunks) {
        // Postgres keeps microseconds; pgx truncates a time to them, and so does this.
        Instant now = at.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        long metrics = chunked("""
                DELETE FROM ing_exchange_metrics WHERE ctid = ANY(ARRAY(
                    SELECT ctid FROM ing_exchange_metrics WHERE created_at < ?::timestamptz LIMIT ?))""", now.minus(METRICS_RETENTION), maxChunks);
        long failures = chunked("""
                DELETE FROM ing_failures WHERE id IN (
                    SELECT id FROM ing_failures WHERE created_at < ?::timestamptz LIMIT ?)""", now.minus(FAILURES_RETENTION), maxChunks);
        long tests = chunked("""
                DELETE FROM ing_test_requests WHERE id IN (
                    SELECT id FROM ing_test_requests WHERE created_at < ?::timestamptz LIMIT ?)""", now.minus(TEST_REQUEST_RETENTION), maxChunks);
        long jobKeys = chunked("""
                DELETE FROM ing_job_keys WHERE ctid = ANY(ARRAY(
                    SELECT ctid FROM ing_job_keys WHERE created_at < ?::timestamptz LIMIT ?))""", now.minus(JOB_KEYS_RETENTION), maxChunks);
        // Trace records by created_at, never the runtime's `at`; a window row is kept
        // for as long as its records could be, then goes (one row per ingestion, so
        // this only tidies ingestions nobody traces any more).
        long traceLog = chunked("""
                DELETE FROM ing_trace_log WHERE id IN (
                    SELECT id FROM ing_trace_log WHERE created_at < ?::timestamptz LIMIT ?)""", now.minus(settings.traceRetention()), maxChunks);
        long traceWindows = dsl.execute("DELETE FROM ing_trace_windows WHERE hard_stop < ?::timestamptz", utc(now.minus(settings.traceRetention())));
        // An expired lease of a live ingestion stays: its end is when the ingestion was
        // last held, which the unheld notice and gauge read. There is at most one per
        // ingestion, and deleting the ingestion deletes it.
        long leases = dsl.execute("""
                DELETE FROM ing_leases l WHERE l.expires_at < ?::timestamptz AND NOT EXISTS (
                    SELECT 1 FROM ing_ingestions i WHERE i.id = l.ingestion_id AND i.active AND i.version > 0)""", utc(now));
        // A runtime id is often a pod's name, new on every restart, so the route states of
        // runtimes long gone would otherwise pile up and read as running. The rows of an
        // ingestion that no longer exists go too: they carry no foreign key, and a runtime
        // report racing the ingestion's delete can write one after the delete removed the rest.
        OffsetDateTime unseen = utc(now.minus(RUNTIME_UNSEEN_FOR));
        long routeStates = dsl.execute("""
                DELETE FROM ing_route_states rs WHERE NOT EXISTS (
                    SELECT 1 FROM ing_runtimes rt WHERE rt.runtime_id = rs.runtime_id AND rt.last_seen_at >= ?::timestamptz)
                    OR NOT EXISTS (SELECT 1 FROM ing_ingestions i WHERE i.id = rs.ingestion_id)""", unseen);
        // The same for the record of which runtime last fetched which secret.
        long secretFetches = dsl.execute("""
                DELETE FROM ing_secret_fetches sf WHERE NOT EXISTS (
                    SELECT 1 FROM ing_runtimes rt WHERE rt.runtime_id = sf.runtime_id AND rt.last_seen_at >= ?::timestamptz)
                    OR NOT EXISTS (SELECT 1 FROM ing_ingestions i WHERE i.id = sf.ingestion_id)""", unseen);
        long runtimes = dsl.execute("DELETE FROM ing_runtimes WHERE last_seen_at < ?::timestamptz", unseen);
        return new Pruned(metrics, failures, tests, jobKeys, leases, routeStates, secretFetches, runtimes, traceLog, traceWindows);
    }

    /// A delete that takes the cutoff and its chunk size, run until a chunk comes
    /// back short, at most `maxChunks` times (Go `deleteChunked`).
    private long chunked(String sql, Instant before, int maxChunks) {
        long total = 0;
        for (int k = 0; k < Math.max(maxChunks, 1); k++) {
            int n = dsl.execute(sql, utc(before), CHUNK);
            total += n;
            if (n < CHUNK) break;
        }
        return total;
    }

    private static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }
}
