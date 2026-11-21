package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.PollRequest;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.PollResult;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.Refusal;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.Report;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest.Outcome;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest.Status;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest.TestAnswer;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest.TestResult;
import io.flowcatalyst.platform.shared.CorruptRowException;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.DS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.REPO;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.CONFIGS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.UOW;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/// "Test connection" requests (`docs/spec/ingestion.md` §13.4; Go
/// `testrequest.go`): Go `runtime_test.go` `TestTestRequest_EffectiveStatus`,
/// `runtime_pg_test.go` `TestTestRequest_Lifecycle` and
/// `_ExpiresWhenTakenButUnanswered`, test for test. Beyond Go: every status
/// against every runtime action as a table (each refusal with the row it
/// leaves), polls racing for the same requests in real transactions, the
/// reach and the per-poll bound of a claim, what a claim does with a request
/// that names a config entry or does not read, NUL in an answer.
class IngestionTestRequestTest {

    private static final IngestionRuntimeRepository RT = new IngestionRuntimeRepository(DS, REPO, CONFIGS);
    private static final Duration LEASE = IngestionRuntime.DEFAULT_LEASE;

    @AfterEach
    void forget() {
        for (String table : List.of("ing_runtimes", "ing_leases", "ing_kind_requirements", "ing_test_requests")) sql("DELETE FROM " + table);
    }

    private record Env(Application app, Client client, Instant t0) {
    }

    private static Env env() {
        return new Env(IngestionTestKit.integration("itr"), IngestionTestKit.client("Acme"),
                Instant.parse("2031-01-01T00:00:00Z").plusSeconds(Long.parseLong(unique(), 36) % 1_000_000).truncatedTo(ChronoUnit.MICROS));
    }

    /// A definition of the extension kind `kind` (a kind nothing else in the database carries).
    private static Definition custom(String kind, boolean keep) {
        return Definition.parse("{\"name\":\"Test\"," + (keep ? "\"keepFailedPayloads\":true," : "") + "\"source\":{\"kind\":\"custom\",\"type\":\""
                + kind + "\",\"settings\":{}},\"split\":{\"kind\":\"none\"},\"target\":{\"code\":\"x:a:b:c\",\"targetUrl\":\"https://h.example.com\","
                + "\"pool\":\"p\",\"batchSize\":10}}").orElseThrow(e -> new IllegalStateException(e.message()));
    }

    private static IngestionTestRequest queue(Env e, Definition def, Instant at) {
        return UOW.inTransaction(t -> REPO.queueTest(t.dbTx(), null, e.app().id(), e.client().id(), def, null, at));
    }

    private static PollResult poll(Env e, String runtime, Instant at, String... kinds) {
        return poll(new IngestionReach.ListReach(new Visibility.Tenants(List.of(e.client().id())), new IngestionRepository.Applications.All()),
                runtime, at, kinds);
    }

    private static PollResult poll(IngestionReach.ListReach reach, String runtime, Instant at, String... kinds) {
        var req = new PollRequest(runtime, IngestionRuntime.CONTRACT_VERSION, java.util.Arrays.stream(kinds).map(RuntimeKind::named).toList(),
                null, null, reach, AsOf.at(at), LEASE, null, IngestionRuntime.DEFAULT_UNHEALTHY_COOLDOWN, IngestionRuntime.DEFAULT_RECENT_WINDOW);
        return switch (UOW.inTransaction(t -> RT.poll(t.dbTx(), req))) {
            case Result.Ok<PollResult, Refusal>(PollResult ok) -> ok;
            case Result.Err<PollResult, Refusal>(Refusal why) -> fail("refused: %s", why);
        };
    }

    private static List<String> taken(PollResult r) {
        return r.tests().stream().map(IngestionTestRequest::id).toList();
    }

    private static final AuthContext RUNTIME = new AuthContext("prn_runtime000001", Scope.ANCHOR, null, List.of(), List.of(),
            List.of(), true, List.of());

    private static void answer(String runtime, Instant at, TestAnswer a) {
        UOW.inTransaction(t -> RT.record(t.dbTx(), new Report(runtime, List.of(), List.of(), List.of(), List.of(a), RUNTIME, AsOf.at(at))));
    }

    private static IngestionTestRequest find(String id) {
        return REPO.findTest(id).orElseThrow(() -> new AssertionError("test request " + id + " not found"));
    }

    private static TestResult result(Outcome o, String... steps) {
        return new TestResult(o, List.of(steps), 7L, "{\"secret\":1}");
    }

    // ── runtime_test.go ────────────────────────────────────────────────────

    @Test
    void effectiveStatus() {
        Instant at = Instant.parse("2030-01-01T00:00:00Z");
        Definition def = custom("k", false);
        for (Status status : new Status[]{Status.PENDING, Status.RUNNING}) {
            var req = new IngestionTestRequest("itr_1", null, "app_1", "clt_1", "k", def, status, null, null, at, at.plus(IngestionTestRequest.TTL),
                    null, "", "", "");
            assertThat(req.effectiveStatus(at)).as(status.name()).isEqualTo(status);
            assertThat(req.effectiveStatus(at.plus(IngestionTestRequest.TTL).minusNanos(1000))).isEqualTo(status);
            assertThat(req.effectiveStatus(at.plus(IngestionTestRequest.TTL))).as("open past expiry: " + status).isEqualTo(Status.EXPIRED);
        }
        var done = new IngestionTestRequest("itr_1", null, "app_1", "clt_1", "k", def, Status.DONE, "rt", null, at, at, at, "", "", "");
        assertThat(done.effectiveStatus(at.plus(Duration.ofHours(1)))).as("an answer does not expire").isEqualTo(Status.DONE);
        assertThat(IngestionTestRequest.TTL).isEqualTo(Duration.ofMinutes(2));
        assertThat(IngestionTestRequest.MAX_PER_POLL).isEqualTo(10);
    }

    // ── runtime_pg_test.go ─────────────────────────────────────────────────

    /// A test request is taken once, by a runtime that carries its kind, and
    /// answered by that runtime; a request nobody answers in time reads as EXPIRED.
    @Test
    void lifecycle() {
        Env e = env();
        String kind = "wiq" + unique();
        Definition def = custom(kind, false);
        var queued = queue(e, def, e.t0());
        assertThat(queued.kind()).isEqualTo(kind);
        assertThat(queued.effectiveStatus(e.t0())).isEqualTo(Status.PENDING);

        assertThat(poll(e, "rt-none-" + unique(), e.t0().plusSeconds(1)).tests()).as("a runtime that does not carry the kind is not asked").isEmpty();
        String ext = "rt-ext-" + unique(), other = "rt-other-" + unique();
        var res = poll(e, ext, e.t0().plusSeconds(1), kind);
        assertThat(taken(res)).containsExactly(queued.id());
        assertThat(res.tests().getFirst().applicationCode()).isEqualTo(e.app().code());
        assertThat(res.tests().getFirst().clientIdentifier()).isEqualTo(e.client().identifier());
        assertThat(poll(e, other, e.t0().plusSeconds(2), kind).tests()).as("taken once").isEmpty();
        assertThat(find(queued.id()).effectiveStatus(e.t0().plus(Duration.ofMinutes(1)))).isEqualTo(Status.RUNNING);
        assertThat(find(queued.id()).claimedBy()).isEqualTo(ext);

        var a = new TestAnswer(queued.id(), result(Outcome.RESULTS, "logged in", "asked once"));
        answer(other, e.t0().plusSeconds(10), a);
        assertThat(find(queued.id()).status()).as("only the runtime that took it answers it").isEqualTo(Status.RUNNING);

        answer(ext, e.t0().plusSeconds(20), a);
        var done = find(queued.id());
        assertThat(done.effectiveStatus(e.t0().plus(Duration.ofHours(1)))).as("an answered request does not expire").isEqualTo(Status.DONE);
        assertThat(done.result().outcome()).isEqualTo(Outcome.RESULTS);
        assertThat(done.result().steps()).containsExactly("logged in", "asked once");
        assertThat(done.result().records()).isEqualTo(7L);
        assertThat(done.result().excerpt()).as("the definition does not keep payloads, so the excerpt is dropped").isNull();
        assertThat(done.completedAt()).isEqualTo(e.t0().plusSeconds(20));

        // Nobody answers in time: EXPIRED, never claimed after, never answered after.
        var late = queue(e, def, e.t0());
        Instant pastExpiry = e.t0().plus(IngestionTestRequest.TTL);
        assertThat(late.effectiveStatus(pastExpiry)).isEqualTo(Status.EXPIRED);
        assertThat(poll(e, ext, pastExpiry, kind).tests()).isEmpty();
        answer(ext, pastExpiry, new TestAnswer(late.id(), a.result()));
        assertThat(find(late.id()).effectiveStatus(pastExpiry)).isEqualTo(Status.EXPIRED);
        assertThat(find(late.id()).result()).isNull();
    }

    /// A request taken but not answered before its expiry expires too, and a late answer is dropped.
    @Test
    void expiresWhenTakenButUnanswered() {
        Env e = env();
        String kind = "wiq" + unique();
        var queued = queue(e, custom(kind, false), e.t0());
        String rt = "rt-" + unique();
        assertThat(taken(poll(e, rt, e.t0().plusSeconds(1), kind))).containsExactly(queued.id());
        Instant pastExpiry = e.t0().plus(IngestionTestRequest.TTL).plusSeconds(1);
        answer(rt, pastExpiry, new TestAnswer(queued.id(), result(Outcome.FAILED, "too late")));
        var got = find(queued.id());
        assertThat(got.effectiveStatus(pastExpiry)).isEqualTo(Status.EXPIRED);
        assertThat(got.result()).isNull();
    }

    // ── beyond Go ──────────────────────────────────────────────────────────

    /// Every stored status against every runtime action, with the row each leaves.
    @Test
    void everyStatusAgainstEveryAction() {
        Env e = env();
        String kind = "tbl" + unique();
        String taker = "rt-taker-" + unique(), other = "rt-other-" + unique();
        var answer = result(Outcome.NO_RESULTS, "asked");
        record Row(String name, String status, String claimedBy, Instant expiresAt, String action, Status want, String wantClaimedBy,
                   boolean wantResult) {
        }
        Instant now = e.t0().plusSeconds(30);
        Instant open = e.t0().plus(IngestionTestRequest.TTL);
        Instant closed = e.t0().plusSeconds(10);
        List<Row> rows = List.of(
                new Row("pending, a carrier polls", "PENDING", null, open, "poll-taker", Status.RUNNING, taker, false),
                new Row("pending, a non-carrier polls", "PENDING", null, open, "poll-none", Status.PENDING, null, false),
                new Row("pending past expiry, a carrier polls", "PENDING", null, closed, "poll-taker", Status.EXPIRED, null, false),
                new Row("pending, answered", "PENDING", null, open, "answer-taker", Status.PENDING, null, false),
                new Row("running, answered by its taker", "RUNNING", taker, open, "answer-taker", Status.DONE, taker, true),
                new Row("running, answered by another", "RUNNING", taker, open, "answer-other", Status.RUNNING, taker, false),
                new Row("running past expiry, answered by its taker", "RUNNING", taker, closed, "answer-taker", Status.EXPIRED, taker, false),
                new Row("running, polled again", "RUNNING", taker, open, "poll-taker", Status.RUNNING, taker, false),
                new Row("done, answered again", "DONE", taker, open, "answer-taker", Status.DONE, taker, true),
                new Row("done, polled", "DONE", taker, open, "poll-taker", Status.DONE, taker, true));
        for (Row r : rows) {
            var t = queue(e, custom(kind, false), e.t0());
            sql("UPDATE ing_test_requests SET status = ?, claimed_by = ?, expires_at = ?, result = CASE WHEN ? = 'DONE' "
                    + "THEN '{\"outcome\":\"RESULTS\",\"steps\":[\"first\"]}'::jsonb END WHERE id = ?", r.status(), r.claimedBy(),
                    java.sql.Timestamp.from(r.expiresAt()), r.status(), t.id());
            switch (r.action()) {
                case "poll-taker" -> poll(e, taker, now, kind);
                case "poll-none" -> poll(e, other, now);
                case "answer-taker" -> answer(taker, now, new TestAnswer(t.id(), answer));
                case "answer-other" -> answer(other, now, new TestAnswer(t.id(), answer));
                default -> fail("no action " + r.action());
            }
            var got = find(t.id());
            assertThat(got.effectiveStatus(now)).as(r.name()).isEqualTo(r.want());
            assertThat(got.claimedBy()).as(r.name()).isEqualTo(r.wantClaimedBy());
            assertThat(got.result() != null).as(r.name()).isEqualTo(r.wantResult());
            if (r.status().equals("DONE")) {
                assertThat(got.result().steps()).as("%s: the first answer stands", r.name()).containsExactly("first");
            }
            sql("DELETE FROM ing_test_requests WHERE id = ?", t.id());
        }
        // An answer to a request that does not exist is dropped.
        answer(taker, now, new TestAnswer("itr_nothing00000", answer));
    }

    /// A poll takes at most ten, oldest first, only within its reach: another
    /// client's requests stay pending.
    @Test
    void aPollTakesTenOldestFirstWithinItsReach() {
        Env e = env();
        Env elsewhere = new Env(e.app(), IngestionTestKit.client("Other"), e.t0());
        String kind = "cap" + unique();
        List<String> queued = new ArrayList<>();
        for (int n = 0; n < 12; n++) queued.add(queue(e, custom(kind, false), e.t0().plusMillis(n)).id());
        String theirs = queue(elsewhere, custom(kind, false), e.t0().minusSeconds(1)).id();
        String rt = "rt-" + unique();
        assertThat(taken(poll(e, rt, e.t0().plusSeconds(1), kind))).containsExactlyElementsOf(queued.subList(0, 10));
        assertThat(taken(poll(e, rt, e.t0().plusSeconds(2), kind))).containsExactlyElementsOf(queued.subList(10, 12));
        assertThat(find(theirs).status()).as("another client's request, outside the reach").isEqualTo(Status.PENDING);
        // An application-bound reach likewise.
        var appOnly = new IngestionReach.ListReach(Visibility.Everything.INSTANCE, new IngestionRepository.Applications.Only(List.of("app_none")));
        assertThat(poll(appOnly, rt, e.t0().plusSeconds(3), kind).tests()).isEmpty();
        assertThat(find(theirs).status()).isEqualTo(Status.PENDING);
    }

    /// Several runtimes polling at once, each in its own transaction, take
    /// different requests, never the same one (`FOR UPDATE SKIP LOCKED`), and
    /// between them every one.
    @Test
    void concurrentPollsTakeEachRequestOnce() throws Exception {
        Env e = env();
        String kind = "race" + unique();
        Set<String> queued = new HashSet<>();
        for (int n = 0; n < 25; n++) queued.add(queue(e, custom(kind, false), e.t0().plusMillis(n)).id());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<PollResult>> polls = new ArrayList<>();
            for (int r = 0; r < 4; r++) {
                String rt = "rt-" + r + "-" + unique();
                polls.add(pool.submit((Callable<PollResult>) () -> {
                    go.await();
                    return poll(e, rt, e.t0().plusSeconds(1), kind);
                }));
            }
            go.countDown();
            List<String> all = new ArrayList<>();
            for (var f : polls) {
                var res = f.get();
                assertThat(res.tests()).hasSizeLessThanOrEqualTo(10);
                for (var t : res.tests()) {
                    all.add(t.id());
                    assertThat(find(t.id()).claimedBy()).as("the row names the runtime that was answered it")
                            .isEqualTo(t.claimedBy());
                }
            }
            assertThat(all).as("no request twice").doesNotHaveDuplicates();
            assertThat(new HashSet<>(all)).isEqualTo(queued);
        } finally {
            pool.shutdownNow();
        }
    }

    /// A request another transaction holds locked is skipped, not waited for:
    /// the poll answers at once with the others (`SKIP LOCKED`).
    @Test
    void aPollSkipsARequestAnotherTransactionHolds() throws Exception {
        Env e = env();
        String kind = "skip" + unique();
        var held = queue(e, custom(kind, false), e.t0());
        var free = queue(e, custom(kind, false), e.t0().plusMillis(1));
        try (var c = DS.getConnection()) {
            c.setAutoCommit(false);
            try (var ps = c.prepareStatement("SELECT id FROM ing_test_requests WHERE id = ? FOR UPDATE")) {
                ps.setString(1, held.id());
                ps.executeQuery().close();
            }
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<PollResult> f = pool.submit(() -> poll(e, "rt-" + unique(), e.t0().plusSeconds(1), kind));
                PollResult r = f.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(taken(r)).containsExactly(free.id());
            } finally {
                c.rollback();
                pool.shutdownNow();
            }
        }
        assertThat(find(held.id()).status()).isEqualTo(Status.PENDING);
    }

    /// The excerpt is kept for a definition that keeps failed payloads; NUL
    /// characters are dropped from it and from every step.
    @Test
    void anAnswerKeepsTheExcerptOnlyWhenTheDefinitionKeepsPayloadsAndDropsNul() {
        Env e = env();
        String kind = "nul" + unique();
        var keep = queue(e, custom(kind, true), e.t0());
        String rt = "rt-" + unique();
        assertThat(taken(poll(e, rt, e.t0().plusSeconds(1), kind))).containsExactly(keep.id());
        answer(rt, e.t0().plusSeconds(2), new TestAnswer(keep.id(), new TestResult(Outcome.RESULTS, List.of("a\u0000b"), null, "x\u0000y")));
        var got = find(keep.id());
        assertThat(got.result().excerpt()).isEqualTo("xy");
        assertThat(got.result().steps()).containsExactly("ab");
        assertThat(got.result().records()).isNull();
    }

    /// A request that names a config entry (never queued so: a request holds the
    /// effective definition) or does not read is taken but not handed to the
    /// runtime, and expires unanswered; a read by id of one that does not read
    /// is a corrupt row.
    @Test
    void aRequestThatCannotBeTriedIsTakenAndNotHandedOut() {
        Env e = env();
        String kind = "bad" + unique();
        var named = queue(e, custom(kind, false), e.t0());
        sql("UPDATE ing_test_requests SET definition = jsonb_set(definition, '{source}', ?::jsonb) WHERE id = ?",
                "{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"config\":\"vendor\"}", named.id());
        var broken = queue(e, custom(kind, false), e.t0().plusMillis(1));
        sql("UPDATE ing_test_requests SET definition = '{\"source\":7}'::jsonb WHERE id = ?", broken.id());
        String rt = "rt-" + unique();
        assertThat(poll(e, rt, e.t0().plusSeconds(1), kind).tests()).isEmpty();
        assertThat(count("SELECT count(*) FROM ing_test_requests WHERE id IN (?, ?) AND status = 'RUNNING'", named.id(), broken.id())).isEqualTo(2);
        assertThat(find(named.id()).effectiveStatus(e.t0().plus(IngestionTestRequest.TTL))).isEqualTo(Status.EXPIRED);
        assertThatThrownBy(() -> REPO.findTest(broken.id())).isInstanceOf(CorruptRowException.class);
        assertThat(REPO.findTest("itr_nothing00000")).isEqualTo(Optional.empty());
    }
}
