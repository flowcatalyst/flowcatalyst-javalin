package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.JobKey;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.PollRequest;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.PollResult;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.Refusal;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.CONFIGS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.DS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.REPO;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.UOW;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/// The transaction that makes a runtime's jobs (`docs/spec/ingestion.md`
/// §13.1; Go `jobs.go` `WithJobKeys`), below the route: no key outlives a
/// create that failed; the lease row is held `FOR SHARE` until the jobs commit,
/// so a takeover waits for them; the keys' order is Go's.
class IngestionJobKeysTest {

    private static final IngestionRuntimeRepository RT = new IngestionRuntimeRepository(DS, REPO, CONFIGS);
    private static final String SFTP = "{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
            + "\"credential\":{\"name\":\"pw\"},\"every\":\"PT5M\",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}";

    @AfterEach
    void forget() {
        for (String table : List.of("ing_runtimes", "ing_leases", "ing_kind_requirements")) sql("DELETE FROM " + table);
        sql("UPDATE ing_ingestions SET active = false");
    }

    private record Env(Application app, Client client) {
    }

    private static Ingestion polled(Env e) {
        Definition def = Definition.parse("{\"name\":\"N\",\"source\":" + SFTP + ",\"split\":{\"kind\":\"none\"},\"target\":{\"code\":\""
                + e.app().code() + ":a:b:c\",\"targetUrl\":\"https://h.example.com\",\"pool\":\"p\",\"batchSize\":10}}")
                .orElseThrow(x -> new IllegalStateException(x.message()));
        Ingestion i = Ingestion.create(e.app().id(), e.client().id(), "k-" + unique(), def, true, null, null, Instant.now());
        IngestionTestKit.save(i);
        return IngestionTestKit.find(i.id());
    }

    private static PollResult poll(Env e, String runtime, Instant at) {
        var req = new PollRequest(runtime, IngestionRuntime.CONTRACT_VERSION, List.of(), null, null,
                new IngestionReach.ListReach(new Visibility.Tenants(List.of(e.client().id())), new IngestionRepository.Applications.All()),
                AsOf.at(at), IngestionRuntime.DEFAULT_LEASE, null, IngestionRuntime.DEFAULT_UNHEALTHY_COOLDOWN, IngestionRuntime.DEFAULT_RECENT_WINDOW);
        return switch (UOW.inTransaction(t -> RT.poll(t.dbTx(), req))) {
            case Result.Ok<PollResult, Refusal>(PollResult ok) -> ok;
            case Result.Err<PollResult, Refusal>(Refusal why) -> fail("refused: %s", why);
        };
    }

    /// If making the jobs fails, the transaction rolls back and no key is kept,
    /// so a retry is never told a job exists that was never made.
    @Test
    void aCreateThatFailsKeepsNoKey() {
        Env e = new Env(IngestionTestKit.integration("ijk"), IngestionTestKit.client("Acme"));
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Ingestion i = polled(e);
        String rt = "rt-" + unique();
        assertThat(poll(e, rt, t0).ingestions()).hasSize(1);
        assertThatThrownBy(() -> UOW.inTransaction(t -> RT.withJobKeys(t.dbTx(), i, rt, List.of(new JobKey("x", "J000000000001")), AsOf.at(t0),
                (tx, existing) -> {
                    throw new IllegalStateException("insert failed");
                }))).hasMessage("insert failed");
        assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", i.id())).isZero();

        // And the keys a create sees: a new one is its own; one held earlier answers its holder.
        AtomicReference<Map<String, String>> seen = new AtomicReference<>();
        Result<Integer, Refusal> r = UOW.inTransaction(t -> RT.withJobKeys(t.dbTx(), i, rt,
                List.of(new JobKey("a", "J000000000001"), new JobKey("a", "J000000000002")), AsOf.at(t0), (tx, existing) -> {
                    seen.set(existing);
                    return 0;
                }));
        assertThat(r).isInstanceOf(Result.Ok.class);
        assertThat(seen.get()).isEqualTo(Map.of("J000000000002", "J000000000001"));
        UOW.inTransaction(t -> RT.withJobKeys(t.dbTx(), i, rt, List.of(new JobKey("a", "J000000000003")), AsOf.at(t0), (tx, existing) -> {
            seen.set(existing);
            return 0;
        }));
        assertThat(seen.get()).isEqualTo(Map.of("J000000000003", "J000000000001"));
    }

    /// The lease row is held `FOR SHARE` while the jobs are made: a poll by
    /// another runtime after the lease has run out (as of its own time) waits
    /// for the jobs' transaction to commit before it takes the lease over, so
    /// the jobs are never made by a runtime that no longer holds it.
    @Test
    void aTakeoverWaitsForTheJobsBeingMade() throws Exception {
        Env e = new Env(IngestionTestKit.integration("ijk"), IngestionTestKit.client("Acme"));
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Ingestion i = polled(e);
        String holder = "rt-h-" + unique(), next = "rt-n-" + unique();
        assertThat(poll(e, holder, t0).ingestions()).hasSize(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch inside = new CountDownLatch(1);
            CountDownLatch finish = new CountDownLatch(1);
            Future<Result<Integer, Refusal>> jobs = pool.submit(() -> UOW.inTransaction(t -> RT.withJobKeys(t.dbTx(), i, holder, List.of(),
                    AsOf.at(t0.plusSeconds(60)), (tx, existing) -> {
                        inside.countDown();
                        try {
                            assertThat(finish.await(30, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException x) {
                            throw new IllegalStateException(x);
                        }
                        return 1;
                    })));
            assertThat(inside.await(30, TimeUnit.SECONDS)).isTrue();
            Future<PollResult> takeover = pool.submit(() -> poll(e, next, t0.plus(Duration.ofMinutes(4))));
            Thread.sleep(700);
            assertThat(takeover.isDone()).as("the takeover waits on the lease row the jobs hold").isFalse();
            finish.countDown();
            assertThat(jobs.get(30, TimeUnit.SECONDS)).isInstanceOf(Result.Ok.class);
            assertThat(takeover.get(30, TimeUnit.SECONDS).ingestions()).as("then it takes the expired lease").hasSize(1);
            assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND runtime_id = ?", i.id(), next)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    /// Go's order of external ids: the byte order of UTF-8, which is code point
    /// order, not Java's UTF-16 order (they differ where a surrogate pair meets
    /// a character from U+E000 to U+FFFF).
    @Test
    void keysAreOrderedAsGoOrdersThem() {
        String astral = new String(Character.toChars(0x1F600)); // a surrogate pair
        String high = "Ａ"; // U+FF21
        assertThat(astral.compareTo(high)).as("Java's UTF-16 order").isNegative();
        assertThat(IngestionRuntime.compareCodePoints(astral, high)).as("code point order").isPositive();
        assertThat(IngestionRuntime.compareCodePoints("a", "ab")).isNegative();
        assertThat(IngestionRuntime.compareCodePoints("ab", "a")).isPositive();
        assertThat(IngestionRuntime.compareCodePoints("ab", "ab")).isZero();
        assertThat(IngestionRuntime.compareCodePoints("b", "ab")).isPositive();
    }
}
