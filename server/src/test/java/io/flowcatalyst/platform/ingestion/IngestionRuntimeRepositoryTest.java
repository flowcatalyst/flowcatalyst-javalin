package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.FailureReport;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.PollRequest;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.PollResult;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.Refusal;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.ReleaseRequest;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.Report;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.ReportSummary;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.RouteReport;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.RouteStatus;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.StateValue;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.WindowReport;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.SOURCE_CASES;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.sqsDef;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.CONFIGS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.DS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.FAILURES;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.REPO;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.UOW;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.find;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.save;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// The runtime side of the repository (`docs/spec/ingestion.md` §12): polls,
/// leases, fair share, placement, state, release and reports. Go
/// `runtime_pg_test.go`, `fairshare_pg_test.go`, `hardening_pg_test.go`,
/// `robustness_pg_test.go` and the poll tests of `config_pg_test.go`, test
/// for test (but the test requests, 5b, and pruning and unheld, slice 7).
/// Beyond Go: every lease state against every lease operation as a table, the
/// concurrent cases with real transactions (an expired lease taken by one of
/// many, a renewal that lost, a report racing a takeover, one runtime id from
/// two processes at once), the kinds and requirements a poll stores, and the
/// activity a report leaves.
///
/// Every poll is confined to the test's own client, as Go's are, and every
/// test polls on a day of its own: the runtime table is global and fair share
/// counts the runtimes seen within a lease. What runtimes wrote is removed
/// after each test.
class IngestionRuntimeRepositoryTest {

    private static final IngestionRuntimeRepository RT = new IngestionRuntimeRepository(DS, REPO, CONFIGS);
    private static final Duration LEASE = Duration.ofMinutes(3);
    private static final Instant T_BASE = Instant.parse("2030-01-01T12:00:00Z");
    private static final AtomicInteger DAYS = new AtomicInteger();
    private static final AuthContext RUNTIME = new AuthContext("prn_runtime000001", Scope.ANCHOR, null, List.of(), List.of(),
            List.of(), true, List.of());
    private static final String SFTP_VALUE = "{\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
            + "\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}";

    @AfterEach
    void forgetTheRuntimes() {
        for (String table : List.of("ing_runtimes", "ing_leases", "ing_route_states", "ing_kind_requirements", "ing_state",
                "ing_exchange_metrics", "ing_failures")) {
            sql("DELETE FROM " + table);
        }
    }

    // ── the environment ────────────────────────────────────────────────────

    private record Env(Application app, Client client, Instant t0) {
    }

    private static Env env() {
        return new Env(IngestionTestKit.integration("rt"), IngestionTestKit.client("Rt"),
                T_BASE.plus(Duration.ofDays(DAYS.incrementAndGet())));
    }

    private static Ingestion live(Env e, String code, Definition def) {
        Ingestion i = Ingestion.create(e.app().id(), e.client().id(), code, def, true, null, null, e.t0().minusSeconds(3600));
        save(i);
        return find(i.id());
    }

    private static Ingestion draft(Env e, String code, Definition def) {
        Ingestion i = Ingestion.create(e.app().id(), e.client().id(), code, def, false, null, null, e.t0().minusSeconds(3600));
        save(i);
        return find(i.id());
    }

    private static void pause(Ingestion i) {
        save(find(i.id()).pause(Instant.now()));
    }

    private static void resume(Ingestion i) {
        save(find(i.id()).resume(Instant.now()));
    }

    /// Go's `sourceCases[3]`.
    private static Definition sftp() {
        var c = SOURCE_CASES.get(3);
        Definition d = c.definition();
        assertThat(d.source()).isInstanceOf(Source.Sftp.class);
        return d;
    }

    private static Definition http() {
        Definition d = SOURCE_CASES.get(0).definition();
        assertThat(d.source()).isInstanceOf(Source.Http.class);
        return d;
    }

    private static Definition custom(String kind) {
        return parse(definition("{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"settings\":{}}", NONE));
    }

    private static Definition refDef(String source) {
        return parse(definition(source, NONE));
    }

    private static List<String> polledAll(Env e, int n) {
        List<String> ids = new ArrayList<>();
        for (int k = 0; k < n; k++) ids.add(live(e, "fair-" + k, sftp()).id());
        return ids;
    }

    private static PollRequest request(Env e, String runtime, Instant now, List<String> builtin, List<RuntimeKind> kinds) {
        return new PollRequest(runtime, IngestionRuntime.CONTRACT_VERSION, kinds, builtin, null,
                new IngestionReach.ListReach(new Visibility.Tenants(List.of(e.client().id())), new IngestionRepository.Applications.All()),
                AsOf.at(now), LEASE, null, IngestionRuntime.DEFAULT_UNHEALTHY_COOLDOWN, IngestionRuntime.DEFAULT_RECENT_WINDOW);
    }

    private static PollRequest withInstance(PollRequest r, String instance) {
        return new PollRequest(r.runtimeId(), r.contractVersion(), r.kinds(), r.builtinKinds(), r.url(), r.reach(), r.asOf(),
                r.lease(), instance, r.unhealthyCooldown(), r.recentWindow());
    }

    private static PollRequest withCooldown(PollRequest r, Duration cooldown) {
        return new PollRequest(r.runtimeId(), r.contractVersion(), r.kinds(), r.builtinKinds(), r.url(), r.reach(), r.asOf(),
                r.lease(), r.instanceId(), cooldown, r.recentWindow());
    }

    private static Result<PollResult, Refusal> tryPoll(PollRequest r) {
        return UOW.inTransaction(t -> RT.poll(t.dbTx(), r));
    }

    private static PollResult poll(PollRequest r) {
        return switch (tryPoll(r)) {
            case Result.Ok<PollResult, Refusal>(PollResult ok) -> ok;
            case Result.Err<PollResult, Refusal>(Refusal why) -> fail("refused: %s", why);
        };
    }

    private static PollResult poll(Env e, String runtime, Instant now, RuntimeKind... kinds) {
        return poll(request(e, runtime, now, null, List.of(kinds)));
    }

    private static List<String> pollAs(Env e, String runtime, Instant now, List<String> builtin, RuntimeKind... kinds) {
        return given(poll(request(e, runtime, now, builtin, List.of(kinds))));
    }

    private static List<String> given(PollResult res) {
        return res.ingestions().stream().map(item -> item.ingestion().id()).toList();
    }

    private static Result<Integer, Refusal> tryRelease(ReleaseRequest r) {
        return UOW.inTransaction(t -> RT.release(t.dbTx(), r));
    }

    private static int release(ReleaseRequest r) {
        return switch (tryRelease(r)) {
            case Result.Ok<Integer, Refusal>(Integer n) -> n;
            case Result.Err<Integer, Refusal>(Refusal why) -> fail("refused: %s", why);
        };
    }

    private static ReportSummary report(Report r) {
        return UOW.inTransaction(t -> RT.record(t.dbTx(), r));
    }

    private static Report report(String runtime, Instant now, List<RouteReport> routes, List<WindowReport> metrics,
                                 List<FailureReport> failures) {
        return new Report(runtime, routes, metrics, failures, RUNTIME, AsOf.at(now));
    }

    private static Result<StateValue.Stored, Refusal> putState(String ingestionId, String runtime, String key, String value, Instant now) {
        return UOW.inTransaction(t -> RT.putState(t.dbTx(), ingestionId, runtime, key, value, AsOf.at(now)));
    }

    private static String refusalCode(Result<?, Refusal> r) {
        return switch (r) {
            case Result.Ok<?, Refusal> ok -> "ok";
            case Result.Err<?, Refusal>(Refusal why) -> why.code();
        };
    }

    private static Instant leaseEnd(String ingestionId) {
        return instant("SELECT expires_at FROM ing_leases WHERE ingestion_id = ?", ingestionId);
    }

    private static Instant instant(String query, Object... args) {
        try (Connection c = DS.getConnection(); PreparedStatement ps = c.prepareStatement(query)) {
            for (int n = 0; n < args.length; n++) ps.setObject(n + 1, args[n]);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Timestamp ts = rs.getTimestamp(1);
                return ts == null ? null : ts.toInstant();
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static String text(String query, Object... args) {
        try (Connection c = DS.getConnection(); PreparedStatement ps = c.prepareStatement(query)) {
            for (int n = 0; n < args.length; n++) ps.setObject(n + 1, args[n]);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static Timestamp ts(Instant at) {
        return Timestamp.from(at);
    }

    /// A runtime recorded as last polling at `at`, carrying the v2 baseline.
    private static void seen(String runtime, Instant at) {
        sql("INSERT INTO ing_runtimes (runtime_id, contract_version, first_seen_at, last_seen_at) VALUES (?, 2, ?, ?) "
                + "ON CONFLICT (runtime_id) DO UPDATE SET last_seen_at = EXCLUDED.last_seen_at", runtime, ts(at), ts(at));
    }

    private static void routeState(String ingestionId, String runtime, String status, Instant at) {
        sql("INSERT INTO ing_route_states (ingestion_id, runtime_id, version, status, updated_at) VALUES (?, ?, 1, ?, ?) "
                + "ON CONFLICT (ingestion_id, runtime_id) DO UPDATE SET status = EXCLUDED.status, updated_at = EXCLUDED.updated_at",
                ingestionId, runtime, status, ts(at));
    }

    private static List<String> intersect(List<String> a, List<String> b) {
        return a.stream().filter(b::contains).toList();
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    // ── runtime_pg_test.go ─────────────────────────────────────────────────

    /// A shared source (queue, endpoint) goes to every runtime; a paused
    /// ingestion and one with no live version go to none.
    @Test
    void sharedGoesToEveryRuntime() {
        Env e = env();
        Ingestion sqs = live(e, "shared", sqsDef("Shared", "q-shared"));
        Ingestion paused = live(e, "paused", sqsDef("Paused", "q-paused"));
        pause(paused);
        draft(e, "draft", sqsDef("Draft", "q-draft"));

        String a = "rt-a-" + unique(), b = "rt-b-" + unique();
        assertThat(given(poll(e, a, e.t0()))).containsExactly(sqs.id());
        assertThat(given(poll(e, b, e.t0()))).containsExactly(sqs.id());

        var got = poll(e, a, e.t0()).ingestions().getFirst();
        assertThat(got.applicationCode()).isEqualTo(e.app().code());
        assertThat(got.clientIdentifier()).isEqualTo(e.client().identifier());
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ?", sqs.id())).as("a shared source has no lease").isZero();
    }

    /// Runtimes polling together for the same polled sources: each source goes
    /// to exactly one of them.
    @Test
    void leaseRaceExactlyOneWins() throws Exception {
        Env e = env();
        List<String> ids = new ArrayList<>();
        for (int n = 0; n < 10; n++) ids.add(live(e, "race-" + (char) ('a' + n), sftp()).id());
        List<String> runtimes = List.of("rt-1-" + unique(), "rt-2-" + unique(), "rt-3-" + unique(), "rt-4-" + unique());
        List<PollResult> results = concurrently(runtimes.stream().<Callable<PollResult>>map(rt -> () -> poll(request(e, rt, e.t0(), null, List.of()))).toList());
        Map<String, Integer> holders = new HashMap<>();
        for (PollResult res : results) {
            for (String id : given(res)) holders.merge(id, 1, Integer::sum);
        }
        for (String id : ids) assertThat(holders.get(id)).as("ingestion %s must be held by exactly one runtime", id).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ANY(?)", (Object) ids.toArray(String[]::new)))
                .isEqualTo(ids.size());
    }

    /// The holder renews by polling; another runtime gets the source only once
    /// the lease has run out.
    @Test
    void renewalAndExpiryHandover() {
        Env e = env();
        Ingestion i = live(e, "handover", sftp());
        String a = "rt-a-" + unique(), b = "rt-b-" + unique();
        Instant t0 = e.t0();
        assertThat(given(poll(e, a, t0))).as("a takes the lease").containsExactly(i.id());
        assertThat(given(poll(e, b, t0.plus(Duration.ofMinutes(1))))).as("b waits while a holds it").isEmpty();
        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(2))))).as("a renews (lease now ends at +5m)").containsExactly(i.id());
        assertThat(given(poll(e, b, t0.plus(Duration.ofMinutes(4))))).as("without the renewal it would have gone to b by now").isEmpty();
        assertThat(given(poll(e, b, t0.plus(Duration.ofMinutes(6))))).as("a stopped renewing: b takes it after +5m").containsExactly(i.id());
        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(7))))).as("a does not get it back while b holds it").isEmpty();
    }

    /// A runtime that stops getting an ingestion marks its lease released;
    /// nobody else takes it before it expires.
    @Test
    void releasedWhenNoLongerRunnable() {
        Env e = env();
        Ingestion i = live(e, "released", sftp());
        String a = "rt-a-" + unique(), b = "rt-b-" + unique();
        assertThat(given(poll(e, a, e.t0()))).containsExactly(i.id());
        pause(i);
        assertThat(given(poll(e, a, e.t0().plus(Duration.ofMinutes(1))))).isEmpty();
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND runtime_id = ? AND released", i.id(), a)).isEqualTo(1);
        resume(i);
        assertThat(given(poll(e, b, e.t0().plus(Duration.ofMinutes(2))))).as("a released lease is not handed over before it expires").isEmpty();
        assertThat(given(poll(e, b, e.t0().plus(Duration.ofMinutes(4))))).containsExactly(i.id());
    }

    /// A runtime never gets an ingestion whose kind it does not carry, and the
    /// kinds it names decide what it carries.
    @Test
    void kindCapabilityFiltering() {
        Env e = env();
        String kind = "mix" + unique();
        Ingestion custom = live(e, "custom", custom(kind));
        Ingestion sftp = live(e, "plain", sftp());
        Ingestion sqs = live(e, "queue", sqsDef("Queue", "q-kind"));
        var kinds = new IngestionRuntimeKinds(DS);

        String plain = "rt-plain-" + unique(), ext = "rt-ext-" + unique(), limited = "rt-limited-" + unique();
        assertThat(given(poll(e, plain, e.t0()))).as("no extension: the built-ins, not the custom kind")
                .containsExactlyInAnyOrder(sftp.id(), sqs.id());
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ?", custom.id())).as("a lease is never taken for a kind nobody carries").isZero();
        assertThat(kinds.anyLiveRuntimeCarries().test(kind)).as("no runtime carries this kind yet").isFalse();

        // The extension runtime takes the custom kind and the shared queue; sftp is still held by plain.
        assertThat(given(poll(e, ext, e.t0(), RuntimeKind.named(kind)))).containsExactlyInAnyOrder(custom.id(), sqs.id());
        assertThat(kinds.anyLiveRuntimeCarries().test(kind)).isTrue();

        // A runtime that names built-in kinds carries exactly those.
        assertThat(given(poll(e, limited, e.t0(), RuntimeKind.named("sqs")))).containsExactly(sqs.id());
    }

    /// "No runtime carries this kind" asks the configured lease: a runtime that
    /// polled four minutes ago is live under a five-minute lease and gone under
    /// the default three.
    @Test
    void anyLiveRuntimeCarriesUsesTheConfiguredLease() {
        Env e = env();
        String kind = "lease" + unique();
        poll(e, "rt-lease-" + unique(), Instant.now().minus(Duration.ofMinutes(4)), RuntimeKind.named(kind));
        record Case(String name, IngestionRuntimeKinds kinds, boolean carry) {
        }
        for (Case c : List.of(new Case("default lease", new IngestionRuntimeKinds(DS), false),
                new Case("five-minute lease", new IngestionRuntimeKinds(DS, Duration.ofMinutes(5), Clock.systemUTC()), true))) {
            assertThat(c.kinds().anyLiveRuntimeCarries().test(kind)).as("anyLiveRuntimeCarries, %s", c.name()).isEqualTo(c.carry());
            assertThat(c.kinds().liveKinds().stream().anyMatch(k -> k.kind().equals(kind))).as("liveKinds, %s", c.name()).isEqualTo(c.carry());
        }
    }

    /// Polled-source state belongs to the lease holder: another runtime cannot
    /// write or read it, nor can a holder whose lease has run out; the value
    /// stays for the next holder.
    @Test
    void stateFencing() {
        Env e = env();
        Ingestion i = live(e, "state", sftp());
        String a = "rt-a-" + unique(), b = "rt-b-" + unique();
        Instant t0 = e.t0();
        assertThat(given(poll(e, a, t0))).containsExactly(i.id());
        Instant m1 = t0.plus(Duration.ofMinutes(1));
        assertThat(refusalCode(putState(i.id(), a, "watermark", "2030-01-01T00:00:00Z", m1))).isEqualTo("ok");
        assertThat(refusalCode(putState(i.id(), a, "watermark", "2030-01-02T00:00:00Z", m1))).as("a write replaces").isEqualTo("ok");
        assertThat(RT.getState(i.id(), a, "watermark", AsOf.at(m1))).isEqualTo(Result.ok(new StateValue.Stored("2030-01-02T00:00:00Z")));
        assertThat(RT.getState(i.id(), a, "other", AsOf.at(m1))).isEqualTo(Result.ok(new StateValue.Absent()));

        assertThat(refusalCode(putState(i.id(), b, "watermark", "stolen", m1))).isEqualTo("LEASE_NOT_HELD");
        assertThat(refusalCode(RT.getState(i.id(), b, "watermark", AsOf.at(m1)))).isEqualTo("LEASE_NOT_HELD");
        assertThat(refusalCode(putState(i.id(), a, "watermark", "late", t0.plus(Duration.ofMinutes(4))))).as("an expired lease holds nothing")
                .isEqualTo("LEASE_NOT_HELD");

        Instant m4 = t0.plus(Duration.ofMinutes(4));
        assertThat(given(poll(e, b, m4))).containsExactly(i.id());
        assertThat(RT.getState(i.id(), b, "watermark", AsOf.at(m4))).as("the value survives the ingestion moving to another runtime")
                .isEqualTo(Result.ok(new StateValue.Stored("2030-01-02T00:00:00Z")));
        var refused = RT.getState(i.id(), a, "watermark", AsOf.at(m4));
        assertThat(refused).isEqualTo(Result.err(new Refusal.LeaseNotHeld(a, i.id())));
        assertThat(new Refusal.LeaseNotHeld(a, i.id()).message()).isEqualTo("runtime " + a + " does not hold the lease of ingestion " + i.id());
    }

    /// A window re-sent replaces the counts: the same window twice is one row
    /// with the second counts; another runtime's window is its own row.
    @Test
    void reportWindowIsIdempotent() {
        Env e = env();
        Ingestion i = live(e, "metrics", sqsDef("Metrics", "q-metrics"));
        String a = "rt-a-" + unique(), b = "rt-b-" + unique();
        Instant from = e.t0().minus(Duration.ofMinutes(1));
        java.util.function.LongFunction<List<WindowReport>> win = completed ->
                List.of(new WindowReport(i.id(), from, e.t0(), completed, 1, completed * 2, completed * 2, 0, null));
        report(report(a, e.t0(), List.of(), win.apply(10), List.of()));
        report(report(a, e.t0().plusSeconds(1), List.of(), win.apply(10), List.of()));
        report(report(a, e.t0().plusSeconds(2), List.of(), win.apply(12), List.of()));
        report(report(b, e.t0(), List.of(), win.apply(5), List.of()));

        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ?", i.id(), a)).isEqualTo(1);
        assertThat(count("SELECT sum(completed) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ?", i.id(), a))
                .as("the later send replaced the counts, nothing was added").isEqualTo(12);
        assertThat(count("SELECT sum(records) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ?", i.id(), a)).isEqualTo(24);
        assertThat(count("SELECT max(window_secs) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ?", i.id(), a)).isEqualTo(60);
        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ?", i.id(), b)).isEqualTo(1);
        assertThat(instant("SELECT created_at FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ?", i.id(), a))
                .as("created_at is when the platform first wrote the window").isEqualTo(e.t0());
    }

    /// A report about a polled source the runtime does not hold is ignored;
    /// shared sources have no lease and are recorded.
    @Test
    void reportLeaseRule() {
        Env e = env();
        Ingestion polled = live(e, "polled", sftp());
        Ingestion shared = live(e, "shared", sqsDef("Shared", "q-report"));
        String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
        assertThat(given(poll(e, holder, e.t0(), RuntimeKind.named("sftp")))).containsExactly(polled.id());

        java.util.function.Function<String, Report> about = rt -> report(rt, e.t0().plusSeconds(1),
                List.of(new RouteReport(polled.id(), 1, RouteStatus.STARTED, null),
                        new RouteReport(shared.id(), 1, RouteStatus.FAILING, "login refused"),
                        new RouteReport("ing_missing000", 1, RouteStatus.STARTED, null)),
                List.of(),
                List.of(new FailureReport(polled.id(), 1, e.t0(), "SOURCE", IngestionFailure.Category.PAYLOAD, "boom", null, null)));
        assertThat(report(about.apply(other))).as("only the shared route is recorded").isEqualTo(new ReportSummary(1, 3));
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", polled.id())).isZero();
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ?", polled.id())).isZero();
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ? AND runtime_id = ? AND status = 'FAILING'",
                shared.id(), other)).isEqualTo(1);

        assertThat(report(about.apply(holder))).isEqualTo(new ReportSummary(3, 1));
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ? AND runtime_id = ?", polled.id(), holder)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ? AND runtime_id = ?", polled.id(), holder)).isEqualTo(1);
    }

    /// A failure carries the start of a payload only when the ingestion keeps
    /// failed payloads.
    @Test
    void reportFailureExcerptRule() {
        Env e = env();
        Definition plainDef = sqsDef("Plain", "q-plain");
        Definition s = sqsDef("Keep", "q-keep");
        Definition keepDef = new Definition(s.name(), true, s.source(), s.split(), s.target());
        Ingestion plain = live(e, "plain", plainDef);
        Ingestion keep = live(e, "keep", keepDef);
        java.util.function.Function<String, FailureReport> fail = id ->
                new FailureReport(id, 1, e.t0(), "REJECTED", IngestionFailure.Category.PAYLOAD, "not json", 3L, "id,name\n1,Ann");
        report(report("rt-" + unique(), e.t0(), List.of(), List.of(), List.of(fail.apply(plain.id()), fail.apply(keep.id()))));

        var page = FAILURES.list(plain.id(), new IngestionFailureRepository.Filter(false, null, null, 10));
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().excerpt()).as("no payload kept without the client's agreement").isNull();
        assertThat(page.items().getFirst().afterRecords()).isEqualTo(3);
        assertThat(page.items().getFirst().kind()).isEqualTo("REJECTED");

        page = FAILURES.list(keep.id(), new IngestionFailureRepository.Filter(false, null, null, 10));
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().excerpt()).isEqualTo("id,name\n1,Ann");
    }

    // ── fairshare_pg_test.go ───────────────────────────────────────────────

    @Test
    void fairShareAloneTakesEverything() {
        Env e = env();
        List<String> ids = polledAll(e, 5);
        assertThat(given(poll(e, "fair-solo-" + unique(), e.t0()))).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void fairShareSecondRuntimeTakesHalfAfterTheFirstReleases() {
        Env e = env();
        Instant tf = e.t0();
        List<String> ids = polledAll(e, 6);
        String a = "fair-a-" + unique(), b = "fair-b-" + unique();
        // a is alone: holds all six.
        assertThat(given(poll(e, a, tf))).hasSize(6);
        // b arrives. It cannot take a lease that a still holds, so it gets nothing yet.
        Instant now = tf.plus(Duration.ofMinutes(1));
        assertThat(given(poll(e, b, now))).as("a lease is never handed over directly").isEmpty();
        // a's next poll: two runtimes are live, share is 3: it keeps three and releases three.
        assertThat(given(poll(e, a, now.plusSeconds(1)))).hasSize(3);
        // The three it released are still leased until they expire, so b gets nothing yet.
        assertThat(given(poll(e, b, now.plusSeconds(2)))).isEmpty();
        // Once they have expired, both poll again: a renews its three, b claims the three.
        Instant later = tf.plus(LEASE).plusSeconds(10);
        List<String> ha = given(poll(e, a, later));
        List<String> hb = given(poll(e, b, later.plusSeconds(2)));
        assertThat(ha).hasSize(3);
        assertThat(hb).hasSize(3);
        assertThat(concat(ha, hb)).as("together they hold every ingestion, none twice").containsExactlyInAnyOrderElementsOf(ids);
        assertThat(intersect(ha, hb)).isEmpty();
    }

    @Test
    void fairShareConvergesForThreeRuntimes() {
        Env e = env();
        List<String> ids = polledAll(e, 7); // share ceil(7/3) = 3
        List<String> runtimes = List.of("fair-x-" + unique(), "fair-y-" + unique(), "fair-z-" + unique());
        Map<String, List<String>> held = new HashMap<>();
        Instant now = e.t0();
        for (int round = 0; round < 8; round++) {
            for (String r : runtimes) {
                held.put(r, given(poll(e, r, now)));
                now = now.plusSeconds(20);
            }
            now = now.plus(Duration.ofMinutes(1));
        }
        List<String> all = new ArrayList<>();
        for (String r : runtimes) {
            assertThat(held.get(r)).as("%s is within its share", r).hasSizeLessThanOrEqualTo(3);
            all.addAll(held.get(r));
        }
        assertThat(all).as("every ingestion is held by exactly one runtime").containsExactlyInAnyOrderElementsOf(ids);
    }

    /// A survivor that keeps polling takes a dead runtime's share once its
    /// leases expire: it is continuously live, so the return cap never slows
    /// the failover.
    @Test
    void fairShareADeadRuntimeLosesItsShareToTheSurvivor() {
        Env e = env();
        polledAll(e, 4);
        String p = "fair-p-" + unique(), q = "fair-q-" + unique();
        Instant now = e.t0();
        List<String> held = List.of();
        for (int n = 0; n < 5; n++) {
            poll(e, p, now);
            held = given(poll(e, q, now.plusSeconds(1)));
            now = now.plus(Duration.ofMinutes(1));
        }
        assertThat(held).as("converged").hasSize(2);
        for (int n = 0; n < 3; n++) {
            assertThat(given(poll(e, p, now))).hasSize(2);
            now = now.plus(Duration.ofMinutes(1));
        }
        assertThat(given(poll(e, p, now))).hasSize(4);
    }

    @Test
    void fairShareSharedKindsAreNotShared() {
        Env e = env();
        String id = live(e, "fair-http", http()).id();
        for (String r : List.of("fair-h1-" + unique(), "fair-h2-" + unique(), "fair-h3-" + unique())) {
            assertThat(given(poll(e, r, e.t0()))).as("an HTTP source runs on every runtime").contains(id);
        }
    }

    // ── hardening_pg_test.go ───────────────────────────────────────────────

    /// The fair share is per kind: a mixed fleet where one runtime alone
    /// carries a kind takes all of that kind.
    @Test
    void fairSharePerKindInAMixedFleet() {
        Env e = env();
        Instant tf = e.t0();
        String kind = "mix" + unique();
        List<String> files = new ArrayList<>(), feeds = new ArrayList<>();
        for (int n = 0; n < 2; n++) files.add(live(e, "file-" + n, sftp()).id());
        for (int n = 0; n < 6; n++) feeds.add(live(e, "feed-" + n, custom(kind)).id());
        RuntimeKind mix = RuntimeKind.named(kind);
        String sftpOnly = "fair-sftp-" + unique(), mixOnly = "fair-mix-" + unique(), both = "fair-both-" + unique();

        pollAs(e, sftpOnly, tf, List.of("sftp"));
        List<String> c = pollAs(e, mixOnly, tf.plusSeconds(1), List.of(), mix);
        List<String> a = pollAs(e, sftpOnly, tf.plusSeconds(2), List.of("sftp"));
        assertThat(a).containsExactlyInAnyOrderElementsOf(files);
        assertThat(c).as("the only runtime that carries the kind runs all of it").containsExactlyInAnyOrderElementsOf(feeds);

        Map<String, List<String>> held = new HashMap<>();
        Instant now = tf.plus(Duration.ofMinutes(1));
        for (int n = 0; n < 10; n++) {
            held.put(sftpOnly, pollAs(e, sftpOnly, now, List.of("sftp")));
            held.put(mixOnly, pollAs(e, mixOnly, now.plusSeconds(1), List.of(), mix));
            held.put(both, pollAs(e, both, now.plusSeconds(2), null, mix));
            now = now.plus(Duration.ofMinutes(1));
        }
        List<String> all = new ArrayList<>();
        held.values().forEach(all::addAll);
        assertThat(all).as("every ingestion held by exactly one runtime").containsExactlyInAnyOrderElementsOf(concat(files, feeds));
        assertThat(held.get(sftpOnly)).as("sftp over two carriers").hasSize(1);
        assertThat(held.get(mixOnly)).as("mix over two carriers").hasSize(3);
        assertThat(held.get(both)).as("one sftp and three mix").hasSize(4);
        assertThat(intersect(held.get(sftpOnly), feeds)).as("a runtime never holds a kind it does not carry").isEmpty();
    }

    @Test
    void builtinKindsDecideWhatIsListed() {
        Env e = env();
        Ingestion files = live(e, "files", sftp());
        Ingestion queue = live(e, "queue", sqsDef("Queue", "q-builtin"));
        assertThat(pollAs(e, "rt-sqs-" + unique(), e.t0(), List.of("sqs"))).containsExactly(queue.id());
        assertThat(pollAs(e, "rt-none-" + unique(), e.t0(), List.of())).as("an extension-only runtime runs no built-in kind").isEmpty();
        assertThat(pollAs(e, "rt-all-" + unique(), e.t0(), null)).as("undeclared: the v2 baseline")
                .containsExactlyInAnyOrder(files.id(), queue.id());
    }

    /// Concurrent polls of runtimes that each hold leases and claim others take
    /// the lease section one at a time: none fails, and no ingestion is held twice.
    @Test
    void concurrentPollsDoNotDeadlock() throws Exception {
        Env e = env();
        List<String> ids = new ArrayList<>();
        for (int n = 0; n < 16; n++) ids.add(live(e, String.format("dl-%02d", n), sftp()).id());
        List<String> runtimes = List.of("dl-a-" + unique(), "dl-b-" + unique(), "dl-c-" + unique(), "dl-d-" + unique(), "dl-e-" + unique());
        Instant now = e.t0();
        List<PollResult> last = List.of();
        for (int round = 0; round < 8; round++) {
            Instant at = now;
            List<Callable<PollResult>> polls = new ArrayList<>();
            for (int n = 0; n < runtimes.size(); n++) {
                String rt = runtimes.get(n);
                Instant mine = at.plusMillis(n);
                polls.add(() -> poll(request(e, rt, mine, null, List.of())));
            }
            last = concurrently(polls);
            // Half a lease, then past it: renewals, releases and claims of expired leases all interleave.
            now = round % 2 == 0 ? now.plus(LEASE.dividedBy(2)) : now.plus(LEASE).plusSeconds(1);
        }
        Map<String, Integer> holders = new HashMap<>();
        for (PollResult r : last) {
            for (String id : given(r)) holders.merge(id, 1, Integer::sum);
        }
        holders.forEach((id, n) -> assertThat(n).as("ingestion %s held once", id).isEqualTo(1));
        assertThat(holders.size()).isLessThanOrEqualTo(ids.size());
    }

    /// The deadlock the lease lock removes, set up on purpose: two live
    /// runtimes each hold one lease and have room for more; each renews its own
    /// and then tries the other's in id order.
    @Test
    void renewThenClaimDoesNotDeadlock() throws Exception {
        for (int attempt = 0; attempt < 12; attempt++) {
            Env e = env();
            Instant now = e.t0();
            List<String> ids = new ArrayList<>();
            for (int n = 0; n < 4; n++) ids.add(live(e, "x-" + n, sftp()).id());
            String a = "dlx-a-" + unique(), b = "dlx-b-" + unique();
            seen(a, now.minusSeconds(10));
            seen(b, now.minusSeconds(10));
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, ?, ?, ?)",
                    ids.get(0), b, ts(now.minusSeconds(60)), ts(now.plusSeconds(120)));
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, ?, ?, ?)",
                    ids.get(1), a, ts(now.minusSeconds(60)), ts(now.plusSeconds(120)));
            concurrently(List.<Callable<PollResult>>of(() -> poll(request(e, a, now, null, List.of())),
                    () -> poll(request(e, b, now, null, List.of()))));
            forgetTheRuntimes();
        }
    }

    /// A poll with no time of its own is timed by the database's clock: the
    /// lease it takes ends a lease after the database's now.
    @Test
    void pollDatabaseClock() {
        Env e = env();
        Ingestion i = live(e, "db-clock", sftp());
        PollRequest r = request(e, "rt-clock-" + unique(), e.t0(), null, List.of());
        r = new PollRequest(r.runtimeId(), r.contractVersion(), r.kinds(), r.builtinKinds(), r.url(), r.reach(), AsOf.database(),
                r.lease(), null, r.unhealthyCooldown(), r.recentWindow());
        PollResult res = poll(r);
        assertThat(given(res)).contains(i.id());
        assertThat(Duration.between(res.asOf(), Instant.now()).abs()).as("answered as of the database's now").isLessThan(Duration.ofMinutes(1));
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? "
                + "AND expires_at BETWEEN now() + interval '170 seconds' AND now() + interval '190 seconds'", i.id())).isEqualTo(1);
        // State and the lease checks read the same clock.
        String rt = r.runtimeId();
        assertThat(refusalCode(UOW.inTransaction(t -> RT.putState(t.dbTx(), i.id(), rt, "watermark", "1", AsOf.database())))).isEqualTo("ok");
        assertThat(RT.getState(i.id(), rt, "watermark", AsOf.database())).isEqualTo(Result.ok(new StateValue.Stored("1")));
    }

    /// A suspended or deactivated client's ingestions are listed to no runtime.
    @Test
    void inactiveClientIsNotListed() {
        Env e = env();
        Ingestion queue = live(e, "queue", sqsDef("Queue", "q-status"));
        assertThat(pollAs(e, "rt-st-" + unique(), e.t0(), null)).contains(queue.id());
        for (Client c : List.of(e.client().suspend("test"), e.client().deactivate(null))) {
            IngestionTestKit.tx(t -> IngestionTestKit.CLIENTS.persist(c, t));
            assertThat(pollAs(e, "rt-st-" + unique(), e.t0(), null)).as(c.status().name()).isEmpty();
        }
    }

    /// The permission a runtime declared for its kind is kept: it still
    /// applies once no runtime that reports the kind is live.
    @Test
    void requiredPermissionRememberedWhenNoRuntimeIsLive() {
        Env e = env();
        String kind = "guarded" + unique();
        String need = "platform:ingestion:ingestion:guarded";
        pollAs(e, "rt-guard-" + unique(), Instant.now().minus(Duration.ofHours(1)), null, new RuntimeKind(kind, "", need, null));
        var kinds = new IngestionRuntimeKinds(DS);
        assertThat(kinds.liveKinds()).as("the runtime is not live").noneMatch(k -> k.kind().equals(kind));
        assertThat(kinds.requiredPermission(kind)).as("the last report still decides").isEqualTo(need);
        assertThat(kinds.requiredPermission("never-reported-" + unique())).isEmpty();
    }

    /// A report is stored whatever bytes the runtime passes through: NUL
    /// characters are dropped rather than failing the whole report. A failure's
    /// category is stored, and a time from the future is recorded as now.
    @Test
    void reportNulCategoryAndClamp() {
        Env e = env();
        Definition s = sqsDef("Keep", "q-nul");
        Ingestion i = live(e, "nul", new Definition(s.name(), true, s.source(), s.split(), s.target()));
        String rt = "rt-nul-" + unique();
        Instant future = e.t0().plus(Duration.ofHours(48));
        report(report(rt, e.t0(),
                List.of(new RouteReport(i.id(), 1, RouteStatus.FAILING, "bad\0byte")),
                List.of(new WindowReport(i.id(), future, future.plus(Duration.ofMinutes(1)), 1, 0, 0, 0, 0, null)),
                List.of(new FailureReport(i.id(), 1, future, "REJECTED", IngestionFailure.Category.PAYLOAD, "nul\0here", null, "a\0b"),
                        new FailureReport(i.id(), 1, e.t0(), "NOT_DISPATCHED", IngestionFailure.Category.REJECTED, "target refused", null, null))));
        var page = FAILURES.list(i.id(), new IngestionFailureRepository.Filter(false, null, null, 10));
        assertThat(page.items()).hasSize(2);
        Map<String, IngestionFailure> byKind = new HashMap<>();
        page.items().forEach(f -> byKind.put(f.kind(), f));
        IngestionFailure payload = byKind.get("REJECTED");
        assertThat(payload.message()).isEqualTo("nulhere");
        assertThat(payload.excerpt()).isEqualTo("ab");
        assertThat(payload.category()).as("absent is payload").isEqualTo(IngestionFailure.Category.PAYLOAD);
        assertThat(payload.occurredAt()).as("a future time is recorded as now").isEqualTo(e.t0());
        assertThat(byKind.get("NOT_DISPATCHED").category()).isEqualTo(IngestionFailure.Category.REJECTED);
        assertThat(byKind.get("NOT_DISPATCHED").notice()).isTrue();
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ? AND error = 'badbyte'", i.id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND window_start = ? AND created_at = ?",
                i.id(), ts(e.t0()), ts(e.t0()))).as("a window from the future starts now").isEqualTo(1);
        var notices = FAILURES.noticesOf(List.of(i.id()));
        assertThat(notices.get(i.id())).isEqualTo(new IngestionFailureRepository.Notices(1, "target refused", e.t0()));
    }

    /// Failures filter by category and by being undismissed; a dismissal is
    /// stored once.
    @Test
    void failuresFilterAndDismiss() {
        Env e = env();
        Ingestion i = live(e, "dismiss", sqsDef("Dismiss", "q-dismiss"));
        report(report("rt-dis-" + unique(), e.t0(), List.of(), List.of(), List.of(
                new FailureReport(i.id(), 1, e.t0(), "SOURCE", IngestionFailure.Category.PAYLOAD, "timeout", null, null),
                new FailureReport(i.id(), 1, e.t0(), "NOT_DISPATCHED", IngestionFailure.Category.REJECTED, "refused", null, null))));
        var rejected = FAILURES.list(i.id(), new IngestionFailureRepository.Filter(true, IngestionFailure.Category.REJECTED, null, 0));
        assertThat(rejected.items()).hasSize(1);
        IngestionFailure f = rejected.items().getFirst().dismiss("prn_dismisser0001", e.t0());
        IngestionTestKit.tx(t -> FAILURES.persist(f, t));
        try {
            IngestionTestKit.tx(t -> FAILURES.persist(f, t));
            fail("dismissed twice");
        } catch (UseCaseException ex) {
            assertThat(ex.code()).as("dismissed once").isEqualTo("INGESTION_FAILURE_DISMISSED");
        }
        var open = FAILURES.list(i.id(), new IngestionFailureRepository.Filter(true, null, null, 0));
        assertThat(open.items()).hasSize(1);
        assertThat(open.items().getFirst().kind()).isEqualTo("SOURCE");
        var got = FAILURES.find(i.id(), f.id()).orElseThrow();
        assertThat(got.dismissedAt()).isNotNull();
        assertThat(got.dismissedBy()).isEqualTo("prn_dismisser0001");
        assertThat(FAILURES.noticesOf(List.of(i.id()))).as("a dismissed notice no longer shows").isEmpty();
        assertThat(FAILURES.find(i.id(), io.flowcatalyst.platform.shared.tsid.EntityType.INGESTION_FAILURE.generate())).isEmpty();
    }

    // ── robustness_pg_test.go: the instance guard ──────────────────────────

    /// Two processes with one runtime id: while the first is live the second is
    /// refused, and the refusal changes nothing (not last_seen_at, not a lease).
    /// Once the first has gone quiet for a lease, the second takes over.
    @Test
    void instanceGuardSecondProcessIsRefusedWhileTheFirstIsLive() {
        Env e = env();
        Instant t0 = e.t0();
        Ingestion i = live(e, "guarded", sftp());
        String rt = "rt-guard-" + unique();
        assertThat(given(poll(withInstance(request(e, rt, t0, null, List.of()), "instance-one")))).containsExactly(i.id());

        var refused = tryPoll(withInstance(request(e, rt, t0.plus(Duration.ofMinutes(1)), null, List.of()), "instance-two"));
        assertThat(refused).isEqualTo(Result.err(new Refusal.RuntimeIdInUse(rt)));
        assertThat(new Refusal.RuntimeIdInUse(rt).message()).isEqualTo("runtime id " + rt + " is in use by another live process");
        assertThat(text("SELECT instance_id FROM ing_runtimes WHERE runtime_id = ?", rt)).as("the refused instance is not stored").isEqualTo("instance-one");
        assertThat(instant("SELECT last_seen_at FROM ing_runtimes WHERE runtime_id = ?", rt))
                .as("a refused poll does not count as the runtime being seen").isEqualTo(t0);
        assertThat(leaseEnd(i.id())).as("a refused poll renews nothing").isEqualTo(t0.plus(LEASE));

        assertThat(given(poll(withInstance(request(e, rt, t0.plus(Duration.ofMinutes(1)), null, List.of()), "instance-one"))))
                .as("the first keeps polling as before").containsExactly(i.id());
        assertThat(given(poll(withInstance(request(e, rt, t0.plus(Duration.ofMinutes(1)).plus(LEASE), null, List.of()), "instance-two"))))
                .as("silent for a lease: the second is accepted and runs it").containsExactly(i.id());
        assertThat(text("SELECT instance_id FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo("instance-two");
    }

    /// A poll without an instance is not checked and stores none; a goodbye
    /// frees the id at once for a successor.
    @Test
    void instanceGuardNoInstanceAndGoodbye() {
        Env e = env();
        Instant t0 = e.t0();
        String rt = "rt-guard-" + unique();
        poll(withInstance(request(e, rt, t0, null, List.of()), "instance-one"));
        poll(request(e, rt, t0.plusSeconds(1), null, List.of()));
        assertThat(text("SELECT instance_id FROM ing_runtimes WHERE runtime_id = ?", rt)).as("and stores none").isNull();
        poll(withInstance(request(e, rt, t0.plusSeconds(2), null, List.of()), "instance-two"));

        release(new ReleaseRequest(rt, "instance-two", List.of(), true, AsOf.at(t0.plusSeconds(3))));
        assertThat(instant("SELECT left_at FROM ing_runtimes WHERE runtime_id = ?", rt)).isNotNull();
        assertThat(refusalCode(tryPoll(withInstance(request(e, rt, t0.plusSeconds(4), null, List.of()), "instance-three"))))
                .as("a runtime that said goodbye no longer holds its id").isEqualTo("ok");
        assertThat(instant("SELECT left_at FROM ing_runtimes WHERE runtime_id = ?", rt)).as("a poll clears left_at").isNull();
    }

    // ── robustness_pg_test.go: release ─────────────────────────────────────

    @Test
    void releaseHandsTheLeaseOverAtOnce() {
        Env e = env();
        Instant t0 = e.t0();
        List<String> ids = polledAll(e, 2);
        String a = "rt-rel-a-" + unique(), b = "rt-rel-b-" + unique();
        assertThat(given(poll(e, a, t0))).hasSize(2);
        assertThat(given(poll(e, b, t0.plusSeconds(1)))).isEmpty();
        List<String> kept = given(poll(e, a, t0.plusSeconds(2))); // share 1: one kept, one released
        assertThat(kept).hasSize(1);
        String surplus = ids.get(0).equals(kept.getFirst()) ? ids.get(1) : ids.get(0);
        assertThat(given(poll(e, b, t0.plusSeconds(3)))).as("a released lease is not handed over before it expires").isEmpty();

        Instant at = t0.plusSeconds(4);
        assertThat(release(new ReleaseRequest(b, null, List.of(surplus), false, AsOf.at(at)))).as("b does not hold it: ignored").isZero();
        assertThat(release(new ReleaseRequest(a, null, List.of(surplus, "ing_notheldbyany"), false, AsOf.at(at)))).isEqualTo(1);
        assertThat(leaseEnd(surplus)).as("the lease ends now").isEqualTo(at);
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND released", surplus)).isEqualTo(1);
        assertThat(leaseEnd(kept.getFirst())).as("the lease a keeps is untouched").isAfter(at);

        assertThat(given(poll(e, b, at.plusSeconds(1)))).as("b takes it at its next poll").containsExactly(surplus);

        Instant later = at.plus(Duration.ofHours(1));
        release(new ReleaseRequest(b, null, List.of(surplus), false, AsOf.at(later)));
        assertThat(leaseEnd(surplus)).as("released after it expired: the end does not move later").isBefore(later);
    }

    @Test
    void releaseImposterIsRefused() {
        Env e = env();
        Instant t0 = e.t0();
        Ingestion i = live(e, "rel-imposter", sftp());
        String rt = "rt-rel-" + unique();
        poll(withInstance(request(e, rt, t0, null, List.of()), "instance-one"));
        var refused = tryRelease(new ReleaseRequest(rt, "instance-imposter", List.of(i.id()), true, AsOf.at(t0.plusSeconds(1))));
        assertThat(refusalCode(refused)).isEqualTo("RUNTIME_ID_IN_USE");
        assertThat(leaseEnd(i.id())).as("the lease is untouched").isEqualTo(t0.plus(LEASE));
        assertThat(instant("SELECT left_at FROM ing_runtimes WHERE runtime_id = ?", rt)).as("no goodbye recorded").isNull();
        assertThat(release(new ReleaseRequest(rt, "instance-one", List.of(i.id()), false, AsOf.at(t0.plusSeconds(2))))).isEqualTo(1);
    }

    @Test
    void releaseGoodbyeLeavesTheFairShare() {
        Env e = env();
        List<String> ids = polledAll(e, 2);
        String a = "rt-bye-a-" + unique(), b = "rt-bye-b-" + unique();
        Instant now = e.t0();
        Map<String, List<String>> held = new HashMap<>();
        for (int n = 0; n < 5; n++) { // converge: one each
            held.put(a, given(poll(e, a, now)));
            held.put(b, given(poll(e, b, now.plusSeconds(1))));
            now = now.plus(Duration.ofMinutes(1));
        }
        assertThat(held.get(a)).hasSize(1);
        assertThat(held.get(b)).hasSize(1);
        release(new ReleaseRequest(a, null, held.get(a), true, AsOf.at(now)));
        assertThat(given(poll(e, b, now.plusSeconds(1)))).as("a has left: b's share is both, and a's lease has ended")
                .containsExactlyInAnyOrderElementsOf(ids);
    }

    // ── robustness_pg_test.go: health-aware placement ──────────────────────

    @Test
    void placementFailedMovesToAHealthyRuntime() {
        Env e = env();
        Instant t0 = e.t0();
        Ingestion i = live(e, "sick", sftp());
        String a = "rt-sick-a-" + unique(), b = "rt-sick-b-" + unique();
        assertThat(given(poll(e, a, t0))).containsExactly(i.id());
        assertThat(given(poll(e, b, t0.plusSeconds(1)))).isEmpty();
        var sum = report(report(a, t0.plusSeconds(10), List.of(new RouteReport(i.id(), 1, RouteStatus.FAILED, "login refused")),
                List.of(), List.of()));
        assertThat(sum.accepted()).isEqualTo(1);

        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(1))))).as("a stops running what it fails while b has not").isEmpty();
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND runtime_id = ? AND released", i.id(), a))
                .as("its lease is released like any surplus").isEqualTo(1);
        assertThat(given(poll(e, b, t0.plus(Duration.ofMinutes(1)).plusSeconds(1)))).as("never handed over before the lease ends").isEmpty();
        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(2))))).isEmpty();
        assertThat(given(poll(e, b, t0.plus(LEASE).plusSeconds(1)))).as("b takes it once the lease has run out").containsExactly(i.id());
    }

    @Test
    void placementAFullHealthyRuntimeRescuesAndRebalances() {
        Env e = env();
        Instant t0 = e.t0();
        // y first, so x has the higher id: b's renewals, in id order, would reach
        // its own y before the rescued x unless the rescued one goes first.
        Ingestion y = live(e, "rescue-y", sftp());
        Ingestion x = live(e, "rescue-x", sftp());
        assertThat(y.id()).isLessThan(x.id());
        String a = "rt-rescue-a-" + unique(), b = "rt-rescue-b-" + unique();
        seen(a, t0.minusSeconds(1)); // two live runtimes: a share of one each
        assertThat(given(poll(e, b, t0))).containsExactly(y.id());
        assertThat(given(poll(e, a, t0.plusSeconds(1)))).containsExactly(x.id());
        routeState(x.id(), a, "FAILED", t0.plusSeconds(10));

        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(1))))).as("a avoids x").isEmpty();
        assertThat(given(poll(e, b, t0.plus(Duration.ofMinutes(1)).plusSeconds(1)))).as("x's lease has not ended").containsExactly(y.id());
        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(2))))).isEmpty();
        assertThat(given(poll(e, b, t0.plus(LEASE).plusSeconds(1)))).as("b is at its share yet takes x, which a avoids")
                .containsExactlyInAnyOrder(x.id(), y.id());
        assertThat(given(poll(e, b, t0.plus(LEASE).plus(Duration.ofMinutes(1))))).as("b keeps the rescued x and sheds y")
                .containsExactly(x.id());
        assertThat(given(poll(e, a, t0.plus(LEASE).plus(Duration.ofMinutes(1)).plusSeconds(1)))).as("y's lease has not ended").isEmpty();
        assertThat(given(poll(e, b, t0.plus(LEASE.multipliedBy(2)).plusSeconds(30)))).as("b keeps polling (a live peer)").containsExactly(x.id());
        assertThat(given(poll(e, a, t0.plus(LEASE.multipliedBy(2)).plus(Duration.ofMinutes(1))))).as("a takes y: one each again")
                .containsExactly(y.id());
    }

    @Test
    void placementFailedEverywhereStays() {
        Env e = env();
        Instant t0 = e.t0();
        Ingestion i = live(e, "broken", sftp());
        String a = "rt-broken-a-" + unique(), b = "rt-broken-b-" + unique();
        assertThat(given(poll(e, a, t0))).containsExactly(i.id());
        assertThat(given(poll(e, b, t0.plusSeconds(1)))).isEmpty();
        routeState(i.id(), b, "FAILING", t0.plusSeconds(5)); // b failed it when it held it
        routeState(i.id(), a, "FAILED", t0.plusSeconds(10));
        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(1))))).as("every live carrier fails it: it stays on a").containsExactly(i.id());
    }

    @Test
    void placementCooldownAndStarted() {
        Env e = env();
        Instant t0 = e.t0();
        Ingestion i = live(e, "cooldown", sftp());
        String a = "rt-cool-a-" + unique(), b = "rt-cool-b-" + unique();
        Duration cool = Duration.ofMinutes(2);
        java.util.function.Function<Instant, List<String>> pollA = at -> given(poll(withCooldown(request(e, a, at, null, List.of()), cool)));
        assertThat(pollA.apply(t0)).containsExactly(i.id());
        assertThat(given(poll(e, b, t0.plusSeconds(1)))).isEmpty();

        routeState(i.id(), a, "STARTED", t0.plusSeconds(10));
        assertThat(pollA.apply(t0.plusSeconds(30))).as("a STARTED route is not avoided").containsExactly(i.id());

        routeState(i.id(), a, "FAILING", t0.plusSeconds(40));
        assertThat(pollA.apply(t0.plus(Duration.ofMinutes(1)))).as("FAILING within the cooldown: avoided").isEmpty();
        assertThat(given(poll(e, b, t0.plus(Duration.ofMinutes(1)).plusSeconds(1)))).isEmpty();
        assertThat(pollA.apply(t0.plusSeconds(40).plus(cool).plusSeconds(1))).as("after the cooldown a is eligible again").containsExactly(i.id());
    }

    /// Another runtime's failure older than the cooldown does not count: the
    /// runtime that failed it recently avoids it while a live peer has not
    /// failed it within the cooldown.
    @Test
    void placementAnOldFailureElsewhereDoesNotCount() {
        Env e = env();
        Instant t0 = e.t0();
        Ingestion i = live(e, "old-failure", sftp());
        String a = "rt-old-a-" + unique(), b = "rt-old-b-" + unique();
        assertThat(given(poll(e, a, t0))).containsExactly(i.id());
        seen(b, t0.plusSeconds(30));
        routeState(i.id(), b, "FAILED", t0.minus(Duration.ofMinutes(20))); // past the 10-minute cooldown
        routeState(i.id(), a, "FAILED", t0.plusSeconds(10));
        assertThat(given(poll(e, a, t0.plus(Duration.ofMinutes(1))))).as("b's failure is too old to count: a avoids it").isEmpty();
    }

    /// A released lease that has not expired is not among those a runtime
    /// renews (Go `IngestionLeasesHeldBy`): returning after a gap, it takes it
    /// back as a new claim, under its cap.
    @Test
    void returnCapAReleasedLeaseIsClaimedNotRenewed() {
        Env e = env();
        Instant t = e.t0();
        List<String> ids = polledAll(e, 6);
        String a = "rt-cap-a-" + unique(), b = "rt-cap-b-" + unique();
        // a left ten seconds ago (it returns after a gap); b is live; four more were seen recently.
        sql("INSERT INTO ing_runtimes (runtime_id, contract_version, first_seen_at, last_seen_at, left_at) VALUES (?, 2, ?, ?, ?)",
                a, ts(t.minusSeconds(30)), ts(t.minusSeconds(30)), ts(t.minusSeconds(10)));
        seen(b, t.minusSeconds(10));
        for (int n = 0; n < 4; n++) seen("rt-cap-recent-" + n + "-" + unique(), t.minus(Duration.ofMinutes(5)));
        lease(ids.get(0), a, t.minusSeconds(60), t.plusSeconds(120), false);
        lease(ids.get(1), a, t.minusSeconds(60), t.plusSeconds(120), true);
        lease(ids.get(2), a, t.minusSeconds(60), t.plusSeconds(120), true);
        for (int n = 3; n < 6; n++) lease(ids.get(n), b, t.minusSeconds(60), t.plusSeconds(120), false);
        // Share ceil(6/2) = 3; cap ceil(6/6) = 1: one renewal and one claim.
        assertThat(given(poll(e, a, t))).containsExactly(ids.get(0), ids.get(1));
    }

    // ── robustness_pg_test.go: the cap on a runtime returning after a gap ──

    @Test
    void returnCapAfterAnOutageTheFirstPollerTakesItsShare() {
        Env e = env();
        List<String> ids = polledAll(e, 9);
        List<String> runtimes = List.of("rt-out-a-" + unique(), "rt-out-b-" + unique(), "rt-out-c-" + unique());
        Instant now = e.t0();
        Map<String, List<String>> held = new HashMap<>();
        for (int round = 0; round < 6; round++) { // polling every minute: three each
            for (int n = 0; n < runtimes.size(); n++) held.put(runtimes.get(n), given(poll(e, runtimes.get(n), now.plusSeconds(n))));
            now = now.plus(Duration.ofMinutes(1));
        }
        for (String rt : runtimes) assertThat(held.get(rt)).as("converged").hasSize(3);

        // The platform is unreachable for five minutes; every lease runs out.
        now = now.plus(Duration.ofMinutes(5));
        List<String> first = given(poll(e, runtimes.get(0), now));
        assertThat(first).as("the first back claims a third, not all nine").hasSize(3);
        List<String> all = new ArrayList<>(first);
        for (int n = 1; n < runtimes.size(); n++) {
            List<String> got = given(poll(e, runtimes.get(n), now.plusSeconds(n)));
            assertThat(got).hasSize(3);
            all.addAll(got);
        }
        assertThat(all).as("every ingestion held, none twice").containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void returnCapASurvivorIsNeverCapped() {
        Env e = env();
        List<String> ids = polledAll(e, 6);
        String p = "rt-surv-p-" + unique(), q = "rt-surv-q-" + unique(), r = "rt-surv-r-" + unique();
        Instant now = e.t0();
        Map<String, List<String>> held = new HashMap<>();
        for (int round = 0; round < 5; round++) {
            List<String> rts = List.of(p, q, r);
            for (int n = 0; n < 3; n++) held.put(rts.get(n), given(poll(e, rts.get(n), now.plusSeconds(n))));
            now = now.plus(Duration.ofMinutes(1));
        }
        for (String rt : List.of(p, q, r)) assertThat(held.get(rt)).as("converged").hasSize(2);
        for (int n = 0; n < 3; n++) {
            assertThat(given(poll(e, p, now))).hasSize(2);
            now = now.plus(Duration.ofMinutes(1));
        }
        assertThat(given(poll(e, p, now))).as("all six at once: two renewed, four claimed").containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void returnCapANewFleetTakesEverything() {
        Env e = env();
        List<String> ids = polledAll(e, 4);
        seen("rt-gone-" + unique(), e.t0().minus(Duration.ofMinutes(11)));
        assertThat(given(poll(e, "rt-new-" + unique(), e.t0()))).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void returnCapRenewalsAreNotCapped() {
        Env e = env();
        Instant t0 = e.t0();
        polledAll(e, 6);
        String a = "rt-renew-" + unique();
        assertThat(given(poll(e, a, t0))).as("alone").hasSize(6);
        seen("rt-recent-1-" + unique(), t0.minus(Duration.ofMinutes(4)));
        seen("rt-recent-2-" + unique(), t0.minus(Duration.ofMinutes(4)));
        release(new ReleaseRequest(a, null, List.of(), true, AsOf.at(t0.plusSeconds(1))));
        assertThat(given(poll(e, a, t0.plusSeconds(2)))).as("its six leases are renewed, not capped").hasSize(6);
    }

    // ── config_pg_test.go: the poll and the config entry ───────────────────

    @Test
    void pollListsAnIngestionOnlyWhileItsEntryIsUsable() {
        Env e = env();
        Ingestion inline = live(e, "inline", sftp());
        Ingestion missing = live(e, "missing", refDef("{\"kind\":\"sftp\",\"config\":\"missing-key\"}"));
        Ingestion invalid = live(e, "invalid", refDef("{\"kind\":\"sftp\",\"config\":\"invalid-key\"}"));
        Ingestion set = live(e, "set", refDef("{\"kind\":\"sftp\",\"config\":\"set-key\"}"));
        Ingestion own = live(e, "own-code", refDef("{\"kind\":\"sqs\",\"config\":true}"));
        IngestionTestKit.entry(e.app().code(), e.client().id(), "invalid-key", "{\"host\":\"sftp.example.com\",\"port\":0}");
        IngestionTestKit.entry(e.app().code(), e.client().id(), "set-key", SFTP_VALUE);
        IngestionTestKit.entry(e.app().code(), e.client().id(), "own-code", "{\"region\":\"eu-west-1\",\"queue\":\"q\"}");

        String rt = "cfg-rt-1-" + unique();
        PollResult res = poll(e, rt, e.t0());
        assertThat(given(res)).as("a missing or invalid entry is not listed").containsExactlyInAnyOrder(inline.id(), set.id(), own.id());
        Map<String, Ingestion> byId = new HashMap<>();
        res.ingestions().forEach(item -> byId.put(item.ingestion().id(), item.ingestion()));
        assertThat(byId.get(set.id()).definition().source()).as("the runtime is given the effective source").isInstanceOf(Source.Sftp.class);
        assertThat(((Source.Sftp) byId.get(set.id()).definition().source()).host()).isEqualTo("sftp.example.com");
        assertThat(byId.get(set.id()).definition().target().targetUrl()).isEqualTo("https://hooks.example.com/orders");
        assertThat(byId.get(own.id()).definition().source()).as("config: true reads the entry named by the ingestion's code")
                .isInstanceOf(Source.Sqs.class);
        res.ingestions().forEach(item -> assertThat(item.ingestion().definition().source())
                .as("a runtime never sees a reference: %s", item.ingestion().code()).isNotInstanceOf(Source.Configured.class));

        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ANY(?)", (Object) new String[]{missing.id(), invalid.id()}))
                .as("and takes no lease").isZero();
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ANY(?)", (Object) new String[]{inline.id(), set.id()})).isEqualTo(2);
        assertThat(find(set.id()).definition().source()).as("the stored definition is still the reference").isInstanceOf(Source.Configured.class);

        IngestionTestKit.entry(e.app().code(), e.client().id(), "missing-key", SFTP_VALUE);
        IngestionTestKit.entry(e.app().code(), e.client().id(), "invalid-key", SFTP_VALUE);
        assertThat(given(poll(e, rt, e.t0().plus(Duration.ofMinutes(1)))))
                .as("it starts by itself once the entry is valid")
                .containsExactlyInAnyOrder(inline.id(), missing.id(), invalid.id(), set.id(), own.id());
    }

    @Test
    void pollAnEntryIsPerClient() {
        Env e = env();
        Client other = IngestionTestKit.client("Other");
        Ingestion i = live(e, "per-client", refDef("{\"kind\":\"sftp\",\"config\":\"shared-name\"}"));
        // Same application code and key, another client's entry: not this client's.
        IngestionTestKit.entry(e.app().code(), other.id(), "shared-name", SFTP_VALUE);
        String rt = "cfg-rt-2-" + unique();
        assertThat(given(poll(e, rt, e.t0()))).isEmpty();
        IngestionTestKit.entry(e.app().code(), e.client().id(), "shared-name", SFTP_VALUE);
        assertThat(given(poll(e, rt, e.t0().plus(Duration.ofMinutes(1))))).containsExactly(i.id());
    }

    @Test
    void fairShareDoesNotCountAnIngestionWhoseEntryIsNotUsable() {
        Env e = env();
        Instant tf = e.t0();
        List<String> running = new ArrayList<>();
        for (String code : List.of("run-a", "run-b")) {
            running.add(live(e, code, refDef("{\"kind\":\"sftp\",\"config\":\"" + code + "\"}")).id());
            IngestionTestKit.entry(e.app().code(), e.client().id(), code, SFTP_VALUE);
        }
        live(e, "wait-a", refDef("{\"kind\":\"sftp\",\"config\":\"wait-a\"}"));
        live(e, "wait-b", refDef("{\"kind\":\"sftp\",\"config\":\"wait-b\"}"));
        String a = "cfgfair-a-" + unique(), b = "cfgfair-b-" + unique();
        assertThat(given(poll(e, a, tf))).as("alone it holds both that run").containsExactlyInAnyOrderElementsOf(running);
        Instant now = tf.plus(Duration.ofMinutes(1));
        poll(e, b, now);
        assertThat(given(poll(e, a, now.plusSeconds(1)))).as("two runtimes share the two that run: one each (four would have made it two)")
                .hasSize(1);
    }

    // ── beyond Go: every lease state against every lease operation ─────────

    private enum LeaseState { FREE, HELD, RELEASED, EXPIRED, EXPIRED_RELEASED, ENDS_NOW }

    /// One row of the table: the state the lease is in (held, when held, by
    /// runtime A), who acts, and what each operation answers.
    private record LeaseCase(LeaseState state, String actor, boolean claims, boolean holds, boolean released,
                             String holderAfterClaim) {
    }

    /// Every lease state against every lease operation, A the holder (or last
    /// holder) and B another runtime, at T: a claim (what a poll takes or
    /// renews) answers 1 only for the holder of a live lease or anyone once it
    /// has expired; the lease is held (state, a report's entry) only while it
    /// has not expired, released or not; a release counts the runtime's own
    /// row whatever its end. Each refusal leaves the row as it was.
    @Test
    void everyLeaseStateAgainstEveryOperation() {
        Env e = env();
        Instant t = e.t0();
        String a = "lease-a-" + unique(), b = "lease-b-" + unique();
        List<LeaseCase> cases = List.of(
                new LeaseCase(LeaseState.FREE, a, true, false, false, "A"),
                new LeaseCase(LeaseState.FREE, b, true, false, false, "B"),
                new LeaseCase(LeaseState.HELD, a, true, true, true, "A"),
                new LeaseCase(LeaseState.HELD, b, false, false, false, "A"),
                new LeaseCase(LeaseState.RELEASED, a, true, true, true, "A"),
                new LeaseCase(LeaseState.RELEASED, b, false, false, false, "A"),
                new LeaseCase(LeaseState.EXPIRED, a, true, false, true, "A"),
                new LeaseCase(LeaseState.EXPIRED, b, true, false, false, "B"),
                new LeaseCase(LeaseState.EXPIRED_RELEASED, a, true, false, true, "A"),
                new LeaseCase(LeaseState.EXPIRED_RELEASED, b, true, false, false, "B"),
                new LeaseCase(LeaseState.ENDS_NOW, a, true, false, true, "A"),
                new LeaseCase(LeaseState.ENDS_NOW, b, true, false, false, "B"));
        var dsl = DSL.using(DS, SQLDialect.POSTGRES);
        int n = 0;
        for (LeaseCase c : cases) {
            String as = c.actor().equals(a) ? "A" : "B";
            String label = c.state() + " by " + as;
            // Each operation on a fresh copy of the state.
            Ingestion i = live(e, "lease-" + n++, sftp());
            setUp(i.id(), c.state(), a, t);
            assertThat(IngestionRuntimeRepository.leaseHeld(dsl, i.id(), c.actor(), t)).as("held: " + label).isEqualTo(c.holds());
            assertThat(refusalCode(RT.getState(i.id(), c.actor(), "k", AsOf.at(t)))).as("read state: " + label)
                    .isEqualTo(c.holds() ? "ok" : "LEASE_NOT_HELD");
            assertThat(refusalCode(putState(i.id(), c.actor(), "k", "v", t))).as("write state: " + label)
                    .isEqualTo(c.holds() ? "ok" : "LEASE_NOT_HELD");
            var summary = report(report(c.actor(), t, List.of(new RouteReport(i.id(), 1, RouteStatus.STARTED, null)), List.of(), List.of()));
            assertThat(summary).as("report: " + label).isEqualTo(c.holds() ? new ReportSummary(1, 0) : new ReportSummary(0, 1));

            Ingestion j = live(e, "lease-" + n++, sftp());
            setUp(j.id(), c.state(), a, t);
            var before = leaseRow(j.id());
            assertThat(release(new ReleaseRequest(c.actor(), null, List.of(j.id()), false, AsOf.at(t))))
                    .as("release: " + label).isEqualTo(c.released() ? 1 : 0);
            var after = leaseRow(j.id());
            if (c.released()) {
                assertThat(after.released()).as("released: " + label).isTrue();
                assertThat(after.expires()).as("ends now or earlier: " + label).isEqualTo(before.expires().isBefore(t) ? before.expires() : t);
            } else {
                assertThat(after).as("a release of what it does not hold changes nothing: " + label).isEqualTo(before);
            }

            Ingestion k = live(e, "lease-" + n++, sftp());
            setUp(k.id(), c.state(), a, t);
            var prior = leaseRow(k.id());
            int claimed = IngestionRuntimeRepository.claimLease(dsl, k.id(), c.actor(), t.atOffset(ZoneOffset.UTC),
                    t.plus(LEASE).atOffset(ZoneOffset.UTC));
            assertThat(claimed).as("claim: " + label).isEqualTo(c.claims() ? 1 : 0);
            var row = leaseRow(k.id());
            assertThat(row.runtime()).as("holder after the claim: " + label).isEqualTo(c.holderAfterClaim().equals("A") ? a : b);
            if (c.claims()) {
                assertThat(row.expires()).isEqualTo(t.plus(LEASE));
                assertThat(row.released()).isFalse();
                boolean renewal = prior != null && prior.runtime().equals(c.actor()) && prior.expires().isAfter(t);
                assertThat(row.acquired()).as("a renewal keeps when it was acquired: " + label).isEqualTo(renewal ? prior.acquired() : t);
            } else {
                assertThat(row).as("a refused claim changes nothing: " + label).isEqualTo(prior);
            }
        }
    }

    private record LeaseRow(String runtime, Instant acquired, Instant expires, boolean released) {
    }

    private static LeaseRow leaseRow(String ingestionId) {
        try (Connection c = DS.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT runtime_id, acquired_at, expires_at, released FROM ing_leases WHERE ingestion_id = ?")) {
            ps.setString(1, ingestionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new LeaseRow(rs.getString(1), rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant(), rs.getBoolean(4));
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static void setUp(String ingestionId, LeaseState state, String holder, Instant t) {
        Instant acquired = t.minus(Duration.ofMinutes(1));
        switch (state) {
            case FREE -> {
            }
            case HELD -> lease(ingestionId, holder, acquired, t.plus(Duration.ofMinutes(2)), false);
            case RELEASED -> lease(ingestionId, holder, acquired, t.plus(Duration.ofMinutes(2)), true);
            case EXPIRED -> lease(ingestionId, holder, acquired, t.minusSeconds(1), false);
            case EXPIRED_RELEASED -> lease(ingestionId, holder, acquired, t.minusSeconds(1), true);
            case ENDS_NOW -> lease(ingestionId, holder, acquired, t, false);
        }
    }

    private static void lease(String ingestionId, String runtime, Instant acquired, Instant expires, boolean released) {
        sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at, released) VALUES (?, ?, ?, ?, ?)",
                ingestionId, runtime, ts(acquired), ts(expires), released);
    }

    // ── beyond Go: concurrent runtimes ─────────────────────────────────────

    /// Runs the calls at once, each on its own thread and transaction, and
    /// answers their results in order; any failure fails the test.
    private static <T> List<T> concurrently(List<Callable<T>> calls) throws Exception {
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> c : calls) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return c.call();
                }));
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) out.add(f.get());
            return out;
        }
    }

    /// A lease that expired is taken by exactly one of the runtimes polling for
    /// it at once, and the old holder, polling with them, does not keep it.
    @Test
    void anExpiredLeaseIsTakenByOneOfManyAtOnce() throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            Env e = env();
            Ingestion i = live(e, "expired", sftp());
            String old = "rt-old-" + unique();
            assertThat(given(poll(e, old, e.t0()))).containsExactly(i.id());
            Instant later = e.t0().plus(LEASE).plusSeconds(1);
            List<String> runtimes = List.of(old, "rt-n1-" + unique(), "rt-n2-" + unique(), "rt-n3-" + unique());
            // The old holder has not polled for a lease: it returns after a gap like the
            // newcomers, so no runtime is capped below one and exactly one takes it.
            List<PollResult> got = concurrently(runtimes.stream().<Callable<PollResult>>map(rt ->
                    () -> poll(request(e, rt, later, null, List.of()))).toList());
            List<String> holders = new ArrayList<>();
            for (int n = 0; n < runtimes.size(); n++) {
                if (given(got.get(n)).contains(i.id())) holders.add(runtimes.get(n));
            }
            assertThat(holders).as("attempt %d", attempt).hasSize(1);
            assertThat(text("SELECT runtime_id FROM ing_leases WHERE ingestion_id = ?", i.id())).isEqualTo(holders.getFirst());
            forgetTheRuntimes();
        }
    }

    /// A renewal that lost: the holder's lease expired and another runtime took
    /// it; the old holder's next poll, at once with the new holder's renewal,
    /// does not get it back, and its state writes and reports are refused or
    /// ignored from then on.
    @Test
    void aRenewalThatLostIsRefused() throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            Env e = env();
            Ingestion i = live(e, "lost", sftp());
            String a = "rt-a-" + unique(), b = "rt-b-" + unique();
            Instant t0 = e.t0();
            assertThat(given(poll(e, a, t0))).containsExactly(i.id());
            Instant takeover = t0.plus(LEASE).plusSeconds(1);
            assertThat(given(poll(e, b, takeover))).containsExactly(i.id());
            Instant next = takeover.plusSeconds(30);
            List<PollResult> got = concurrently(List.<Callable<PollResult>>of(
                    () -> poll(request(e, a, next, null, List.of())), () -> poll(request(e, b, next, null, List.of()))));
            assertThat(given(got.get(0))).as("the old holder's renewal is refused").doesNotContain(i.id());
            assertThat(given(got.get(1))).as("the new holder renews").containsExactly(i.id());
            assertThat(refusalCode(putState(i.id(), a, "k", "late", next))).isEqualTo("LEASE_NOT_HELD");
            assertThat(report(report(a, next, List.of(new RouteReport(i.id(), 1, RouteStatus.STARTED, null)), List.of(), List.of())))
                    .isEqualTo(new ReportSummary(0, 1));
            forgetTheRuntimes();
        }
    }

    /// A report from the runtime that is losing the lease, at once with the
    /// poll that takes it over: the report is ignored (its time is past the
    /// lease), the takeover stands, and nothing it carried is recorded.
    @Test
    void aReportRacingATakeoverIsIgnored() throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            Env e = env();
            Ingestion i = live(e, "race-report", sftp());
            String a = "rt-a-" + unique(), b = "rt-b-" + unique();
            assertThat(given(poll(e, a, e.t0()))).containsExactly(i.id());
            Instant later = e.t0().plus(LEASE).plusSeconds(1);
            Report late = report(a, later, List.of(new RouteReport(i.id(), 1, RouteStatus.STARTED, null)), List.of(),
                    List.of(new FailureReport(i.id(), 1, later, "SOURCE", IngestionFailure.Category.PAYLOAD, "x", null, null)));
            List<Object> got = concurrently(List.<Callable<Object>>of(() -> report(late), () -> poll(request(e, b, later, null, List.of()))));
            assertThat(got.get(0)).isEqualTo(new ReportSummary(0, 2));
            assertThat(given((PollResult) got.get(1))).containsExactly(i.id());
            assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", i.id())).isZero();
            assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ?", i.id())).isZero();
            forgetTheRuntimes();
        }
    }

    /// One runtime id polled from two processes at once, once the id has a
    /// row: the row lock decides them one at a time, so exactly one is accepted
    /// and the other refused, and only the accepted one is stored.
    @Test
    void oneRuntimeIdFromTwoProcessesAtOnce() throws Exception {
        for (int attempt = 0; attempt < 8; attempt++) {
            Env e = env();
            Ingestion i = live(e, "two-processes", sftp());
            String rt = "rt-twice-" + unique();
            poll(withInstance(request(e, rt, e.t0().minus(Duration.ofHours(1)), null, List.of()), "instance-zero"));
            Instant now = e.t0();
            List<Result<PollResult, Refusal>> got = concurrently(List.<Callable<Result<PollResult, Refusal>>>of(
                    () -> tryPoll(withInstance(request(e, rt, now, null, List.of()), "instance-one")),
                    () -> tryPoll(withInstance(request(e, rt, now, null, List.of()), "instance-two"))));
            List<String> codes = got.stream().map(IngestionRuntimeRepositoryTest::refusalCode).sorted().toList();
            assertThat(codes).as("attempt %d", attempt).containsExactly("RUNTIME_ID_IN_USE", "ok");
            String accepted = refusalCode(got.get(0)).equals("ok") ? "instance-one" : "instance-two";
            assertThat(text("SELECT instance_id FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo(accepted);
            var ok = got.stream().filter(r -> r instanceof Result.Ok<PollResult, Refusal>).findFirst().orElseThrow();
            assertThat(given(((Result.Ok<PollResult, Refusal>) ok).value())).containsExactly(i.id());
            forgetTheRuntimes();
        }
    }

    /// The same, for a runtime id never seen: there is no row to lock, so both
    /// processes can be accepted by their first poll (Go has the same gap: the
    /// insert of the row decides, not a lock); from the next poll on, the one
    /// whose instance was not stored is refused.
    @Test
    void aNewRuntimeIdFromTwoProcessesAtOnceIsDecidedByTheNextPoll() throws Exception {
        for (int attempt = 0; attempt < 8; attempt++) {
            Env e = env();
            live(e, "new-twice", sftp());
            String rt = "rt-new-twice-" + unique();
            Instant now = e.t0();
            List<Result<PollResult, Refusal>> got = concurrently(List.<Callable<Result<PollResult, Refusal>>>of(
                    () -> tryPoll(withInstance(request(e, rt, now, null, List.of()), "instance-one")),
                    () -> tryPoll(withInstance(request(e, rt, now, null, List.of()), "instance-two"))));
            assertThat(got).as("attempt %d: at least one is accepted", attempt).anyMatch(r -> refusalCode(r).equals("ok"));
            String stored = text("SELECT instance_id FROM ing_runtimes WHERE runtime_id = ?", rt);
            String other = stored.equals("instance-one") ? "instance-two" : "instance-one";
            assertThat(refusalCode(tryPoll(withInstance(request(e, rt, now.plusSeconds(60), null, List.of()), other))))
                    .isEqualTo("RUNTIME_ID_IN_USE");
            assertThat(refusalCode(tryPoll(withInstance(request(e, rt, now.plusSeconds(61), null, List.of()), stored)))).isEqualTo("ok");
            forgetTheRuntimes();
        }
    }

    // ── beyond Go: what a poll stores, and the activity a report leaves ────

    /// A poll stores what the runtime reports, as Go writes it, and the
    /// permission each extension kind declares; the live runtimes' reads see it.
    @Test
    void aPollStoresWhatTheRuntimeReports() {
        Env e = env();
        String kind = "wiq" + unique();
        var settings = Json.MAPPER.readTree("[{\"name\":\"region\",\"type\":\"text\",\"required\":true}]");
        String rt = "rt-store-" + unique();
        poll(new PollRequest(rt, 1, List.of(new RuntimeKind(kind, "WebIQ feeds", "platform:ingestion:ingestion:wiq", settings),
                RuntimeKind.named("sftp"), new RuntimeKind(kind, "", "", null), RuntimeKind.named("")), List.of("sftp"),
                "https://runtime-1.internal:8443", request(e, rt, e.t0(), null, List.of()).reach(), AsOf.at(e.t0()), LEASE,
                "abcdef12-instance", IngestionRuntime.DEFAULT_UNHEALTHY_COOLDOWN, IngestionRuntime.DEFAULT_RECENT_WINDOW));
        assertThat(Json.MAPPER.readTree(text("SELECT kinds::text FROM ing_runtimes WHERE runtime_id = ?", rt))).isEqualTo(Json.MAPPER.readTree(
                "[{\"kind\":\"" + kind + "\",\"description\":\"WebIQ feeds\",\"requiredPermission\":\"platform:ingestion:ingestion:wiq\","
                        + "\"settings\":[{\"name\":\"region\",\"type\":\"text\",\"required\":true}]},{\"kind\":\"sftp\"},{\"kind\":\""
                        + kind + "\"},{\"kind\":\"\"}]"));
        assertThat(text("SELECT builtin_kinds::text FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo("[\"sftp\"]");
        assertThat(text("SELECT url FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo("https://runtime-1.internal:8443");
        assertThat(count("SELECT contract_version FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo(1);
        assertThat(instant("SELECT first_seen_at FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo(e.t0());
        // The first report of the kind decides; a built-in and an unnamed kind are not recorded.
        assertThat(text("SELECT required_permission FROM ing_kind_requirements WHERE kind = ?", kind)).isEqualTo("platform:ingestion:ingestion:wiq");
        assertThat(text("SELECT runtime_id FROM ing_kind_requirements WHERE kind = ?", kind)).isEqualTo(rt);
        assertThat(count("SELECT count(*) FROM ing_kind_requirements WHERE kind IN ('sftp', '')")).isZero();

        // A later poll replaces the report, keeps when it was first seen, and a builtinKinds
        // left out is stored as none declared.
        poll(request(e, rt, e.t0().plusSeconds(60), null, List.of(new RuntimeKind(kind, "", "", null))));
        assertThat(text("SELECT builtin_kinds::text FROM ing_runtimes WHERE runtime_id = ?", rt)).isNull();
        assertThat(text("SELECT url FROM ing_runtimes WHERE runtime_id = ?", rt)).isNull();
        assertThat(instant("SELECT first_seen_at FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo(e.t0());
        assertThat(instant("SELECT last_seen_at FROM ing_runtimes WHERE runtime_id = ?", rt)).isEqualTo(e.t0().plusSeconds(60));
        assertThat(text("SELECT required_permission FROM ing_kind_requirements WHERE kind = ?", kind))
                .as("the last runtime to report the kind decides, even with none").isEmpty();
    }

    /// The route states and the activity the pages read (Go `ListRouteStates`,
    /// `ActivityOf`): one state per runtime, by runtime id; exchanges over the
    /// day and the week, by the start of their window; the newest exchange,
    /// poll and failure.
    @Test
    void routeStatesAndActivity() {
        Env e = env();
        Ingestion i = live(e, "activity", sqsDef("Activity", "q-activity"));
        Instant now = e.t0();
        String b = "rt-b-" + unique(), a = "rt-a-" + unique();
        report(report(b, now.minusSeconds(30), List.of(new RouteReport(i.id(), 2, RouteStatus.FAILING, "slow")), List.of(), List.of()));
        report(report(a, now.minusSeconds(20), List.of(new RouteReport(i.id(), 1, RouteStatus.STARTED, null)), List.of(), List.of()));
        report(report(a, now.minusSeconds(10), List.of(new RouteReport(i.id(), 2, RouteStatus.STARTED, null)), List.of(), List.of()));
        var states = RT.routeStates(i.id());
        assertThat(states).extracting(IngestionRuntimeRepository.RouteState::runtimeId).containsExactly(a, b);
        assertThat(states.getFirst()).isEqualTo(new IngestionRuntimeRepository.RouteState(a, 2, RouteStatus.STARTED, null, now.minusSeconds(10)));
        assertThat(states.get(1).error()).isEqualTo("slow");

        Instant hourAgo = now.minus(Duration.ofHours(1));
        Instant twoDaysAgo = now.minus(Duration.ofDays(2));
        Instant eightDaysAgo = now.minus(Duration.ofDays(8));
        report(report(a, now, List.of(), List.of(
                new WindowReport(i.id(), hourAgo, hourAgo.plusSeconds(60), 3, 1, 30, 29, 4, hourAgo.plusSeconds(50)),
                new WindowReport(i.id(), twoDaysAgo, twoDaysAgo.plusSeconds(60), 5, 0, 50, 50, 2, twoDaysAgo.plusSeconds(40)),
                new WindowReport(i.id(), eightDaysAgo, eightDaysAgo.plusSeconds(60), 100, 100, 100, 100, 100, eightDaysAgo.plusSeconds(1)),
                new WindowReport(i.id(), now.minusSeconds(120), now.minusSeconds(60), 0, 0, 0, 0, 7, null)), List.of(
                new FailureReport(i.id(), 1, now.minus(Duration.ofDays(3)), "SOURCE", IngestionFailure.Category.PAYLOAD, "old", null, null),
                new FailureReport(i.id(), 1, now.minusSeconds(5), "AUTH", IngestionFailure.Category.PAYLOAD, "new", null, null))));
        var act = RT.activityOf(i.id(), now);
        assertThat(act.day()).isEqualTo(new IngestionRuntimeRepository.Exchanges(3, 1, 30, 29, 11));
        assertThat(act.week()).isEqualTo(new IngestionRuntimeRepository.Exchanges(8, 1, 80, 79, 13));
        assertThat(act.lastExchange()).as("the newest window with an exchange; one of polls only is not").isEqualTo(hourAgo);
        assertThat(act.lastPoll()).isEqualTo(hourAgo.plusSeconds(50));
        assertThat(act.lastFailure()).as("the newest failure kept").isEqualTo(now.minusSeconds(5));

        Ingestion quiet = live(e, "quiet", sqsDef("Quiet", "q-quiet"));
        var none = RT.activityOf(quiet.id(), now);
        assertThat(none.day()).isEqualTo(new IngestionRuntimeRepository.Exchanges(0, 0, 0, 0, 0));
        assertThat(none.lastExchange()).isNull();
        assertThat(none.lastPoll()).isNull();
        assertThat(none.lastFailure()).isNull();
    }

    /// A route state of a status this build does not know is a corrupt row.
    @Test
    void aRouteStateOfAnUnknownStatusIsACorruptRow() {
        Env e = env();
        Ingestion i = live(e, "corrupt-state", sqsDef("Corrupt", "q-corrupt"));
        routeState(i.id(), "rt-x-" + unique(), "RUNNING", e.t0());
        try {
            RT.routeStates(i.id());
            fail("read");
        } catch (io.flowcatalyst.platform.shared.CorruptRowException ex) {
            assertThat(ex.getMessage()).contains("RUNNING");
        }
    }

    /// A row of an ingestion that does not read is left out of the poll and of
    /// a report, and the other ingestions are still listed and recorded.
    @Test
    void oneUnreadableIngestionDoesNotStopThePoll() {
        Env e = env();
        Ingestion good = live(e, "good", sqsDef("Good", "q-good"));
        Ingestion bad = live(e, "bad", sqsDef("Bad", "q-bad"));
        sql("UPDATE ing_ingestions SET source = '{\"kind\":\"sqs\",\"nope\":1}'::jsonb WHERE id = ?", bad.id());
        String rt = "rt-" + unique();
        assertThat(given(poll(e, rt, e.t0()))).containsExactly(good.id());
        assertThat(report(report(rt, e.t0(), List.of(new RouteReport(good.id(), 1, RouteStatus.STARTED, null),
                new RouteReport(bad.id(), 1, RouteStatus.STARTED, null)), List.of(), List.of()))).isEqualTo(new ReportSummary(1, 1));
    }

    /// A report of a caller that does not reach an ingestion is ignored for it
    /// (the runtime API's caller reaches all; the rule is the repository's).
    @Test
    void aReportIsBoundToTheCallersReach() {
        Env e = env();
        Ingestion i = live(e, "reach", sqsDef("Reach", "q-reach"));
        AuthContext narrow = new AuthContext("prn_narrow0000001", Scope.CLIENT, null, List.of("clt_someoneelse0"), List.of(), List.of(), true,
                List.of());
        var r = new Report("rt-" + unique(), List.of(new RouteReport(i.id(), 1, RouteStatus.STARTED, null)), List.of(), List.of(), narrow,
                AsOf.at(e.t0()));
        assertThat(report(r)).isEqualTo(new ReportSummary(0, 1));
        AuthContext otherApp = new AuthContext("prn_narrow0000001", Scope.ANCHOR, null, List.of(), List.of(), List.of("app_other0000000"),
                false, List.of());
        assertThat(report(new Report(r.runtimeId(), r.routes(), List.of(), List.of(), otherApp, r.asOf()))).isEqualTo(new ReportSummary(0, 1));
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", i.id())).isZero();
    }
}
