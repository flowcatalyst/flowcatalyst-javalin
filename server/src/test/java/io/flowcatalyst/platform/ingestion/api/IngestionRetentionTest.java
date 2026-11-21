package io.flowcatalyst.platform.ingestion.api;

import ch.qos.logback.classic.Level;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionRetention;
import io.flowcatalyst.platform.ingestion.IngestionRetention.Pruned;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.IngestionTrace;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Env;
import io.flowcatalyst.server.EnvReader;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SFTP;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.env;
import static org.assertj.core.api.Assertions.assertThat;

/// The retention sweep (`docs/spec/ingestion.md` §15.1): Go `runtime_pg_test.go`
/// `TestPrune`, `TestPrune_BudgetIsBounded`, `TestRetentionMaxChunks`,
/// `foreign_key_cleanup_pg_test.go` `TestPrune_RemovesRowsOfIngestionsThatNoLongerExist`
/// and `trace_pg_test.go` `TestPrune_TraceLogAndWindows`, test for test; and for
/// every table a row just inside its period and one just outside it, each judged
/// by the platform's own time, never a runtime's. The sweep reaches the whole
/// database, as Go's does; each test asserts only on its own rows, and removes
/// the runtime rows it wrote.
class IngestionRetentionTest {

    private static final IngestionRetention RETENTION = new IngestionRetention(IngestionTestKit.REPO, IngestionRetention.Settings.defaults());
    /// A microsecond: what Postgres keeps, so "just inside" and "just outside" are one tick apart.
    private static final Duration TICK = Duration.of(1, ChronoUnit.MICROS);

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    private static Ingestion live(Env e, String code) {
        return e.save(code + "-" + unique(), SFTP, e.viaAccount(), true);
    }

    private static List<String> strings(String query, Object... args) {
        List<String> out = new ArrayList<>();
        try (var c = IngestionTestKit.DS.getConnection(); var ps = c.prepareStatement(query)) {
            for (int n = 0; n < args.length; n++) ps.setObject(n + 1, args[n]);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (java.sql.SQLException ex) {
            throw new RuntimeException(ex);
        }
        return out;
    }

    private static void runtimeRow(String rt, Instant seen) {
        sql("INSERT INTO ing_runtimes (runtime_id, contract_version, first_seen_at, last_seen_at) VALUES (?, 2, ?, ?)", rt, ts(seen), ts(seen));
    }

    /// Go `TestPrune`: what is past retention goes and what is not stays; each
    /// row's runtime time is the opposite of its server time, so a sweep that read
    /// the wrong column keeps the wrong one.
    @Test
    void prune() {
        Env e = env();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant old = now.minus(Duration.ofDays(40));
        Instant fresh = now.minus(Duration.ofHours(1));
        String rt = "rt-prune-" + unique();
        Ingestion ing = live(e, "prune");
        try {
            for (Instant at : List.of(old, fresh)) {
                Instant runtimeTime = at.equals(fresh) ? old : fresh;
                sql("INSERT INTO ing_exchange_metrics (ingestion_id, runtime_id, window_start, window_secs, created_at) VALUES (?, ?, ?, 60, ?)",
                        ing.id(), rt, ts(runtimeTime), ts(at));
                sql("INSERT INTO ing_failures (id, ingestion_id, runtime_id, kind, message, occurred_at, created_at) VALUES (?, ?, ?, 'SOURCE', 'x', ?, ?)",
                        "ifl_" + unique(), ing.id(), rt, ts(runtimeTime), ts(at));
            }
            // Route states: of a runtime seen lately, of one unseen for longer than a week, of one long forgotten.
            for (var r : List.of(Map.entry(rt + "-new", now), Map.entry(rt + "-old", old), Map.entry(rt + "-gone", old))) {
                sql("INSERT INTO ing_route_states (ingestion_id, runtime_id, version, status, updated_at) VALUES (?, ?, 1, 'STARTED', ?)",
                        ing.id(), r.getKey(), ts(r.getValue()));
            }
            for (Instant at : List.of(now.minus(Duration.ofHours(48)), now.minus(Duration.ofHours(1)))) {
                sql("INSERT INTO ing_test_requests (id, application_id, client_id, kind, definition, status, created_at, expires_at) "
                        + "VALUES (?, ?, ?, 'sftp', '{}', 'PENDING', ?, ?)", "itr_" + unique(), e.app().id(), e.client().id(), ts(at), ts(at));
            }
            int k = 0;
            for (Instant at : List.of(now.minus(Duration.ofDays(8)), now.minus(Duration.ofDays(1)))) {
                sql("INSERT INTO ing_job_keys (ingestion_id, external_id, job_id, created_at) VALUES (?, ?, ?, ?)", ing.id(), "k" + k++,
                        "job_" + unique(), ts(at));
            }
            // An expired lease of a running ingestion, one of an ingestion not running (a draft), and a live one.
            Ingestion running = live(e, "prune-live");
            Ingestion draft = e.save("prune-draft-" + unique(), SFTP, e.viaAccount(), false);
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, ?, ?, ?)", ing.id(), rt, ts(old), ts(now.minusSeconds(60)));
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, ?, ?, ?)", draft.id(), rt, ts(old), ts(now.minusSeconds(60)));
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, ?, ?, ?)", running.id(), rt, ts(now), ts(now.plusSeconds(60)));
            runtimeRow(rt + "-old", now.minus(Duration.ofDays(8)));
            runtimeRow(rt + "-new", now.minus(Duration.ofDays(1)));

            Pruned pruned = RETENTION.prune(now);
            assertThat(pruned.metrics()).isGreaterThanOrEqualTo(1);
            assertThat(pruned.failures()).isGreaterThanOrEqualTo(1);
            assertThat(pruned.testRequests()).isGreaterThanOrEqualTo(1);
            assertThat(pruned.jobKeys()).isGreaterThanOrEqualTo(1);
            assertThat(pruned.leases()).isGreaterThanOrEqualTo(1);
            assertThat(pruned.runtimes()).isGreaterThanOrEqualTo(1);
            assertThat(pruned.routeStates()).isGreaterThanOrEqualTo(2);

            assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE runtime_id = ?", rt)).as("the recent window stays").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE runtime_id = ? AND created_at = ?", rt, ts(fresh)))
                    .as("kept by the server's time").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_failures WHERE runtime_id = ?", rt)).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_failures WHERE runtime_id = ? AND created_at = ?", rt, ts(fresh))).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_test_requests WHERE client_id = ?", e.client().id())).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", ing.id())).as("the key from a day ago stays").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ?", draft.id()))
                    .as("the expired lease of an ingestion not running goes").isZero();
            assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ?", ing.id()))
                    .as("the expired lease of a running ingestion stays: its end is when it was last held").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ?", running.id())).as("the live lease stays").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_runtimes WHERE runtime_id = ?", rt + "-old")).isZero();
            assertThat(count("SELECT count(*) FROM ing_runtimes WHERE runtime_id = ?", rt + "-new")).isEqualTo(1);
            assertThat(strings("SELECT runtime_id FROM ing_route_states WHERE ingestion_id = ?", ing.id()))
                    .as("route states of runtimes unseen for a week, or forgotten, go").containsExactly(rt + "-new");
        } finally {
            forget(rt);
        }
    }

    private static void forget(String rtPrefix) {
        for (String t : List.of("ing_runtimes", "ing_route_states", "ing_leases", "ing_secret_fetches", "ing_exchange_metrics", "ing_failures")) {
            sql("DELETE FROM " + t + " WHERE runtime_id LIKE ?", rtPrefix + "%");
        }
    }

    /// Go `TestPrune_BudgetIsBounded`: a sweep deletes at most its budget of
    /// chunks a table, and the next sweep carries on.
    @Test
    void theBudgetIsBounded() {
        Env e = env();
        Instant now = Instant.now();
        Ingestion ing = live(e, "budget");
        sql("INSERT INTO ing_job_keys (ingestion_id, external_id, job_id, created_at) SELECT ?, 'k' || n, 'job' || n, ? "
                + "FROM generate_series(1, 10050) AS n", ing.id(), ts(now.minus(Duration.ofDays(30))));
        Pruned first = RETENTION.pruneWith(now, 1);
        assertThat(first.jobKeys()).as("one chunk").isEqualTo(IngestionRetention.CHUNK);
        assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", ing.id())).as("a budget of one chunk leaves the rest")
                .isEqualTo(50);
        RETENTION.pruneWith(now, 1);
        assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", ing.id())).as("the next sweep finishes").isZero();
        // Two chunks' worth goes in one sweep of two, and a sweep stops at a short chunk.
        sql("INSERT INTO ing_job_keys (ingestion_id, external_id, job_id, created_at) SELECT ?, 'm' || n, 'job' || n, ? "
                + "FROM generate_series(1, 20000) AS n", ing.id(), ts(now.minus(Duration.ofDays(30))));
        assertThat(RETENTION.pruneWith(now, 3).jobKeys()).isEqualTo(20_000);
        assertThat(RETENTION.pruneWith(now, 0).jobKeys()).as("no budget is one chunk").isZero();
    }

    /// Go `TestRetentionMaxChunks`: the chunk count is `FC_INGESTION_RETENTION_MAX_CHUNKS`,
    /// the default when unset, unparseable or not positive.
    @Test
    void maxChunks() {
        assertThat(IngestionRetention.Settings.fromEnv(new EnvReader(Map.of())).maxChunks()).isEqualTo(IngestionRetention.DEFAULT_MAX_CHUNKS);
        assertThat(IngestionRetention.Settings.fromEnv(new EnvReader(Map.of("FC_INGESTION_RETENTION_MAX_CHUNKS", "2000"))).maxChunks())
                .isEqualTo(2000);
        for (String bad : List.of("", "-3", "0", "many")) {
            assertThat(IngestionRetention.Settings.fromEnv(new EnvReader(Map.of("FC_INGESTION_RETENTION_MAX_CHUNKS", bad))).maxChunks())
                    .as(bad).isEqualTo(IngestionRetention.DEFAULT_MAX_CHUNKS);
        }
        assertThat(IngestionRetention.Settings.fromEnv(new EnvReader(Map.of("FC_INGESTION_TRACE_RETENTION_DAYS", "3"))).traceRetention())
                .isEqualTo(Duration.ofDays(3));
        assertThat(IngestionRetention.DEFAULT_MAX_CHUNKS).isEqualTo(500);
        assertThat(IngestionRetention.CHUNK).isEqualTo(10_000);
    }

    /// Go `TestPrune_RemovesRowsOfIngestionsThatNoLongerExist`: a runtime report
    /// that races an ingestion's delete can write a route state or secret fetch
    /// record after the delete removed the rest; with no foreign key to refuse
    /// it, the sweep removes it, even while the runtime is live.
    @Test
    void removesRowsOfIngestionsThatNoLongerExist() {
        Env e = env();
        Instant now = Instant.now();
        String rt = "rt-fkorphan-" + unique();
        runtimeRow(rt, now);
        Ingestion kept = live(e, "fk-orphan-kept");
        String missing = "ing_" + unique();
        try {
            for (String id : List.of(kept.id(), missing)) {
                sql("INSERT INTO ing_route_states (ingestion_id, runtime_id, version, status, updated_at) VALUES (?, ?, 1, 'FAILING', ?)", id, rt, ts(now));
                sql("INSERT INTO ing_secret_fetches (ingestion_id, secret_name, runtime_id, version, last_fetched_at) VALUES (?, 'sftp-password', ?, 1, ?)",
                        id, rt, ts(now));
            }
            RETENTION.prune(now);
            for (String table : List.of("ing_route_states", "ing_secret_fetches")) {
                assertThat(count("SELECT count(*) FROM " + table + " WHERE ingestion_id = ?", missing)).as("%s of an ingestion that no longer exists", table)
                        .isZero();
                assertThat(count("SELECT count(*) FROM " + table + " WHERE ingestion_id = ?", kept.id()))
                        .as("%s of a live runtime and a live ingestion stays", table).isEqualTo(1);
            }
        } finally {
            forget(rt);
        }
    }

    /// Go `TestPrune_TraceLogAndWindows`: trace records past the retention go by
    /// the time the platform stored them, never the runtime's own `at`, and the
    /// windows that ended before that; a window still inside the retention, live
    /// or ended, stays.
    @Test
    void traceLogAndWindows() {
        Env e = env();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Instant old = now.minus(Duration.ofDays(8));
        Instant fresh = now.minus(Duration.ofHours(1));
        Ingestion ing = live(e, "trace-prune");
        Ingestion gone = live(e, "trace-prune-gone");
        Ingestion recent = live(e, "trace-prune-recent");
        for (var c : List.of(Map.entry("old", List.of(fresh, old)), Map.entry("fresh", List.of(old, fresh)))) {
            IngestionTestKit.REPO.traces().insert(List.of(new IngestionTrace.LogRecord("itr_" + c.getKey() + unique(), ing.id(), 1, "itw_p", "c",
                    "rt", "poll", "info", c.getKey(), null, c.getValue().get(0), c.getValue().get(1))));
        }
        window(ing.id(), now.plusSeconds(60));
        window(gone.id(), old);
        window(recent.id(), fresh);
        Pruned pruned = RETENTION.prune(now);
        assertThat(pruned.traceLog()).isGreaterThanOrEqualTo(1);
        assertThat(pruned.traceWindows()).isGreaterThanOrEqualTo(1);
        assertThat(strings("SELECT message FROM ing_trace_log WHERE ingestion_id = ?", ing.id())).as("kept by the platform's time")
                .containsExactly("fresh");
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", gone.id())).as("an ended window past the retention goes").isZero();
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", ing.id())).as("a live window stays").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", recent.id())).as("a window that ended within the retention stays")
                .isEqualTo(1);
        // FC_INGESTION_TRACE_RETENTION_DAYS moves both: at two days, the window an hour old stays and a three-day-old one goes.
        var twoDays = new IngestionRetention(IngestionTestKit.REPO, new IngestionRetention.Settings(500, Duration.ofDays(2)));
        window(gone.id(), now.minus(Duration.ofDays(3)));
        twoDays.prune(now);
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", gone.id())).isZero();
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", recent.id())).isEqualTo(1);
    }

    private static void window(String id, Instant hardStop) {
        sql("INSERT INTO ing_trace_windows (ingestion_id, window_id, window_secs, sample_every_secs, hard_stop, enabled_at, updated_at) "
                + "VALUES (?, 'itw_p', 60, 5, ?, ?, ?) ON CONFLICT (ingestion_id) DO UPDATE SET hard_stop = EXCLUDED.hard_stop",
                id, ts(hardStop), ts(hardStop), ts(hardStop));
    }

    /// For every table a row one tick inside its period stays and one tick
    /// outside goes; the edge itself is inside (Go's `<`).
    @Test
    void eachTableKeepsWhatIsInsideItsPeriodAndDeletesWhatIsOutside() {
        Env e = env();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Ingestion ing = live(e, "edges");
        Ingestion paused = e.save("edges-paused-" + unique(), SFTP, e.viaAccount(), true);
        e.pause(paused.id());
        String rt = "rt-edges-" + unique();
        try {
            // Go's periods, written out: a test that read the constant would move with it.
            record Edge(String table, String where, String insert, Duration period) {
            }
            List<Edge> edges = List.of(
                    new Edge("ing_exchange_metrics", "window_secs = ?",
                            "INSERT INTO ing_exchange_metrics (ingestion_id, runtime_id, window_start, window_secs, created_at) SELECT '" + ing.id()
                                    + "', '" + rt + "', v.c, v.k, v.c FROM (SELECT ?::int AS k, ?::timestamptz AS c) v", Duration.ofDays(30)),
                    new Edge("ing_failures", "message = ?",
                            "INSERT INTO ing_failures (id, ingestion_id, runtime_id, kind, message, occurred_at, created_at) VALUES ('ifl_' || substr(md5(random()::text), 1, 13), '"
                                    + ing.id() + "', '" + rt + "', 'SOURCE', ?::text, now(), ?)", Duration.ofDays(30)),
                    new Edge("ing_test_requests", "kind = ?",
                            "INSERT INTO ing_test_requests (id, application_id, client_id, kind, definition, status, created_at, expires_at) VALUES "
                                    + "('itr_' || substr(md5(random()::text), 1, 13), '" + e.app().id() + "', '" + e.client().id()
                                    + "', ?::text, '{}', 'PENDING', ?, now())", Duration.ofHours(24)),
                    new Edge("ing_job_keys", "external_id = ?",
                            "INSERT INTO ing_job_keys (ingestion_id, external_id, job_id, created_at) VALUES ('" + ing.id() + "', ?::text, 'job_x', ?)",
                            Duration.ofDays(7)),
                    new Edge("ing_trace_log", "message = ?",
                            "INSERT INTO ing_trace_log (id, ingestion_id, version, window_id, capture_id, runtime_id, kind, level, message, at, created_at) "
                                    + "VALUES ('itr_' || md5(random()::text), '" + ing.id() + "', 1, 'w', 'c', 'rt', 'poll', 'info', ?::text, now(), ?)",
                            Duration.ofDays(7)));
            for (Edge edge : edges) {
                String tag = "edge-" + unique();
                Instant cutoff = now.minus(edge.period());
                for (var row : List.of(Map.entry("in", cutoff.plus(TICK)), Map.entry("at", cutoff), Map.entry("out", cutoff.minus(TICK)))) {
                    Object key = edge.table().equals("ing_exchange_metrics") ? Integer.valueOf(Math.abs((tag + row.getKey()).hashCode() % 1_000_000))
                            : tag + row.getKey();
                    sql(edge.insert(), key, ts(row.getValue()));
                }
                RETENTION.prune(now);
                for (var want : List.of(Map.entry("in", 1L), Map.entry("at", 1L), Map.entry("out", 0L))) {
                    Object key = edge.table().equals("ing_exchange_metrics") ? Integer.valueOf(Math.abs((tag + want.getKey()).hashCode() % 1_000_000))
                            : tag + want.getKey();
                    assertThat(count("SELECT count(*) FROM " + edge.table() + " WHERE " + edge.where(), key))
                            .as("%s: the row %s its period", edge.table(), want.getKey()).isEqualTo(want.getValue());
                }
            }

            // A trace window by its hard stop.
            Instant cutoff = now.minus(Duration.ofDays(7));
            Ingestion wIn = live(e, "w-in");
            Ingestion wOut = live(e, "w-out");
            window(wIn.id(), cutoff);
            window(wOut.id(), cutoff.minus(TICK));
            RETENTION.prune(now);
            assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", wIn.id())).as("a window that ended at the edge").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", wOut.id())).isZero();

            // A lease by its expiry, of an ingestion not running (paused): expired a tick ago goes, ending now stays.
            Ingestion paused2 = e.save("edges-paused2-" + unique(), SFTP, e.viaAccount(), true);
            e.pause(paused2.id());
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, ?, ?, ?)", paused.id(), rt, ts(now), ts(now));
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, ?, ?, ?)", paused2.id(), rt, ts(now),
                    ts(now.minus(TICK)));
            RETENTION.prune(now);
            assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ?", paused.id())).as("a lease ending now").isEqualTo(1);
            assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ?", paused2.id())).as("a lease that ended a tick ago").isZero();

            // A runtime by when it was last seen, and with it its route states and secret fetches.
            Instant unseen = now.minus(Duration.ofDays(7));
            runtimeRow(rt + "-in", unseen);
            runtimeRow(rt + "-out", unseen.minus(TICK));
            for (String r : List.of(rt + "-in", rt + "-out")) {
                sql("INSERT INTO ing_route_states (ingestion_id, runtime_id, version, status, updated_at) VALUES (?, ?, 1, 'STARTED', ?)", ing.id(), r, ts(now));
                sql("INSERT INTO ing_secret_fetches (ingestion_id, secret_name, runtime_id, version, last_fetched_at) VALUES (?, 'sftp-password', ?, 1, ?)",
                        ing.id(), r, ts(now));
            }
            RETENTION.prune(now);
            for (String table : List.of("ing_runtimes", "ing_route_states", "ing_secret_fetches")) {
                assertThat(count("SELECT count(*) FROM " + table + " WHERE runtime_id = ?", rt + "-in")).as("%s of a runtime seen at the edge", table)
                        .isEqualTo(1);
                assertThat(count("SELECT count(*) FROM " + table + " WHERE runtime_id = ?", rt + "-out")).as("%s of a runtime unseen a tick longer", table)
                        .isZero();
            }
        } finally {
            forget(rt);
        }
    }

    /// The loop's body: one sweep as of the clock, an INFO line naming the counts
    /// when anything went, nothing when nothing did, and a failure logged, not thrown.
    @Test
    void aSweepIsLogged() {
        Env e = env();
        Instant now = Instant.now();
        Ingestion ing = live(e, "logged");
        sql("INSERT INTO ing_job_keys (ingestion_id, external_id, job_id, created_at) VALUES (?, 'old', 'job_old', ?)", ing.id(),
                ts(now.minus(Duration.ofDays(8))));
        var clock = new IngestionTestKit.SettableClock(now);
        RETENTION.prune(now); // whatever else the database held
        sql("INSERT INTO ing_job_keys (ingestion_id, external_id, job_id, created_at) VALUES (?, 'old2', 'job_old2', ?)", ing.id(),
                ts(now.minus(Duration.ofDays(8))));
        var events = IngestionRuntimeSecretsApiTest.logs(() -> io.flowcatalyst.platform.ingestion.IngestionHousekeeping.sweep(RETENTION, clock));
        var lines = events.stream().filter(ev -> ev.getFormattedMessage().equals("ingestion retention sweep")).toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.getFirst().getLevel()).isEqualTo(Level.INFO);
        assertThat(IngestionRuntimeSecretsApiTest.kv(lines.getFirst())).containsEntry("job_keys", 1L).containsKeys("metrics", "failures",
                "test_requests", "leases", "route_states", "secret_fetches", "runtimes", "trace_log", "trace_windows");
        events = IngestionRuntimeSecretsApiTest.logs(() -> io.flowcatalyst.platform.ingestion.IngestionHousekeeping.sweep(RETENTION, clock));
        assertThat(events.stream().filter(ev -> ev.getFormattedMessage().startsWith("ingestion retention sweep"))).as("nothing went: no line").isEmpty();
    }
}
