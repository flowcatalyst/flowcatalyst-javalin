package io.flowcatalyst.platform.ingestion;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/// The ingestion feature's two background loops (`docs/spec/ingestion.md`
/// §15.3; Go `RunRetention`, `RunUnheldGauge`), started by the server only
/// in platform mode with `FC_INGESTION_ENABLED` on, and stopped before the pool
/// closes. One virtual thread each, interruption as the stop signal, as the
/// purger runs:
///
/// - **retention**: [IngestionRetention#prune] once after [IngestionRetention#DEFAULT_DELAY]
///   and then every [IngestionRetention#DEFAULT_INTERVAL]; an INFO line with the counts
///   when anything went, a WARN line when a sweep fails (the next one runs anyway);
/// - **unheld**: [IngestionUnheld#count] now and then every [IngestionUnheld#INTERVAL],
///   setting `fc_ingestion_unheld`; a failed count leaves the last value and is logged.
///
/// Neither is leader-gated (Go's posture): the deletes are bounded and
/// idempotent, so a second instance's sweep deletes what the first left, and
/// the count is a read every instance makes alike.
public final class IngestionHousekeeping implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionHousekeeping.class);

    private final Thread retention;
    private final Thread unheld;

    private IngestionHousekeeping(Thread retention, Thread unheld) {
        this.retention = retention;
        this.unheld = unheld;
    }

    /// Both loops over `pool`, with the configured lease and settings, by the system clock.
    public static IngestionHousekeeping start(DataSource pool, Duration lease, IngestionRetention.Settings settings) {
        IngestionRepository repo = new IngestionRepository(pool);
        return start(new IngestionRetention(repo, settings), new IngestionUnheld(repo, new ConfigEntries(pool, repo)), lease,
                Clock.systemUTC(), IngestionRetention.DEFAULT_DELAY, IngestionRetention.DEFAULT_INTERVAL, IngestionUnheld.INTERVAL);
    }

    static IngestionHousekeeping start(IngestionRetention retention, IngestionUnheld unheld, Duration lease, Clock clock,
                                       Duration delay, Duration interval, Duration unheldInterval) {
        Objects.requireNonNull(retention, "retention");
        Objects.requireNonNull(unheld, "unheld");
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(clock, "clock");
        Thread r = Thread.ofVirtual().name("ingestion-retention").start(() -> {
            if (!sleep(delay)) return;
            do {
                sweep(retention, clock);
            } while (sleep(interval));
        });
        Thread u = Thread.ofVirtual().name("ingestion-unheld").start(() -> {
            do {
                try {
                    unheld.count(lease);
                } catch (RuntimeException e) {
                    LOG.atWarn().setMessage("ingestion unheld count failed").setCause(e).log();
                }
            } while (sleep(unheldInterval));
        });
        return new IngestionHousekeeping(r, u);
    }

    /// One retention sweep as of the clock's now, logged (Go `RunRetention`'s body).
    public static IngestionRetention.Pruned sweep(IngestionRetention retention, Clock clock) {
        try {
            IngestionRetention.Pruned p = retention.prune(clock.instant());
            if (!p.isEmpty()) {
                LOG.atInfo().setMessage("ingestion retention sweep").addKeyValue("metrics", p.metrics())
                        .addKeyValue("failures", p.failures()).addKeyValue("test_requests", p.testRequests())
                        .addKeyValue("job_keys", p.jobKeys()).addKeyValue("leases", p.leases())
                        .addKeyValue("route_states", p.routeStates()).addKeyValue("secret_fetches", p.secretFetches())
                        .addKeyValue("runtimes", p.runtimes()).addKeyValue("trace_log", p.traceLog())
                        .addKeyValue("trace_windows", p.traceWindows()).log();
            }
            return p;
        } catch (RuntimeException e) {
            LOG.atWarn().setMessage("ingestion retention sweep failed").setCause(e).log();
            return null;
        }
    }

    private static boolean sleep(Duration d) {
        try {
            Thread.sleep(d);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void close() {
        retention.interrupt();
        unheld.interrupt();
        try {
            retention.join();
            unheld.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
