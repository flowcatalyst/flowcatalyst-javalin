package io.flowcatalyst.platform.scheduler;

import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.db.generated.Tables;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobStatus;
import io.flowcatalyst.platform.dispatchjob.processing.ClientCodeResolver;
import io.flowcatalyst.platform.dispatchjob.processing.ProcessingApi;
import io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// The stale-`PROCESSING` sweep (Go `2a8cd71e`, `StaleQueuedJobPoller.recoverOnce` /
/// `Lifecycle.RecoverStaleProcessing`, `StaleProcessingAfter` 75 minutes; owner ruling
/// 2026-11-22), run by [QueueMaintenance] with an **injected clock**.
///
/// The clock is fixed at [#NOW], 2001: a sweep's cutoff is that instant minus 75 minutes, so it
/// reaches only the rows this test backdates to before it, never a row another test left on the
/// shared database (their `updated_at` is today's). A row the sweep returns is stamped by the
/// database clock, as in Go.
class StaleProcessingSweepTest {

    private static final Instant NOW = Instant.parse("2001-06-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Duration AFTER = Duration.ofMinutes(75);
    private static final String APP_KEY = "stale-processing-app-key-" + DispatchJobFixture.RUN;

    private static final DispatchJobLifecycle LIFECYCLE = new DispatchJobLifecycle(DS);
    private static final DispatchJobRepository REPO = new DispatchJobRepository(DS);
    private static HmacTokenVerifier verifier;
    private static TestHttp platform;
    private static HttpServer subscriber;
    private static String subscriberUrl;
    private static final AtomicInteger hits = new AtomicInteger();

    private final List<QueueMaintenance> opened = new ArrayList<>();

    @BeforeAll
    static void start() throws IOException {
        verifier = HmacTokenVerifier.fromAppKey(APP_KEY);
        subscriber = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        subscriber.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        subscriber.createContext("/hook", ex -> {
            hits.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        subscriber.start();
        subscriberUrl = "http://127.0.0.1:" + subscriber.getAddress().getPort() + "/hook";
        platform = TestHttp.routes(routes -> {
            HttpError.install(routes);
            ProcessingApi.register(routes, new ProcessingApi.State(REPO, LIFECYCLE, verifier,
                    new SubscriberDelivery(SubscriberDelivery.defaultClient(), ClientCodeResolver.none())));
        });
    }

    @AfterAll
    static void stop() {
        platform.close();
        subscriber.stop(0);
    }

    @BeforeEach
    void reset() {
        hits.set(0);
    }

    @AfterEach
    void closeAll() {
        opened.forEach(QueueMaintenance::close);
    }

    private QueueMaintenance maintenance(AtomicBoolean leader, SchedulerMetrics metrics) {
        var m = new QueueMaintenance(new DispatchJobLifecycle(DS), REPO, leader::get, metrics, QueueMaintenance.Timing.DEFAULTS, CLOCK);
        opened.add(m);
        return m;
    }

    /// A job left `PROCESSING` by an attempt that died, its claim (and every other write) at `at`.
    private static String processing(String tag, Instant at) {
        String id = seedWriteRow(Seed.of(code(tag)).withStatus("PROCESSING").withUpdatedAt(at));
        var t = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        DB.update(Tables.MSG_DISPATCH_JOBS)
                .set(Tables.MSG_DISPATCH_JOBS.LAST_ATTEMPT_AT, t)
                .set(Tables.MSG_DISPATCH_JOBS.ATTEMPT_COUNT, 1)
                .set(Tables.MSG_DISPATCH_JOBS.TARGET_URL, subscriberUrl)
                .where(Tables.MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        return id;
    }

    private static DispatchJob job(String id) {
        return REPO.findById(id).orElseThrow();
    }

    private static HttpResponse<String> process(String id) {
        return platform.post("/api/dispatch/process", "{\"messageId\":\"%s\"}".formatted(id),
                "Authorization", "Bearer " + verifier.sign(id));
    }

    private static boolean acked(HttpResponse<String> r) {
        return r.statusCode() == 200 && Json.MAPPER.readTree(r.body()).get("ack").booleanValue();
    }

    @Test
    void theDefaultIsGosSeventyFiveMinutesOnTheSixtySecondTick() {
        assertThat(QueueMaintenance.Timing.DEFAULTS.staleProcessingAfter()).as("owner ruling 2026-11-22, Go StaleProcessingAfter")
                .isEqualTo(Duration.ofMinutes(75));
        assertThat(QueueMaintenance.Timing.DEFAULTS.sweepInterval()).as("Go StaleScanInterval").isEqualTo(Duration.ofSeconds(60));
        assertThat(DispatchJobLifecycle.STALE_PROCESSING_REASON)
                .isEqualTo("stale recovery: PROCESSING with no outcome recorded; returned to PENDING");
    }

    /// Just outside the period (75 minutes and a second) the job goes back to `PENDING` with Go's
    /// reason, its attempt count, claim time and schedule untouched; at exactly 75 minutes and just
    /// inside it (a second less) it stays. Go `TestStaleRecovery_ReturnsAStrandedProcessingJobToPending`.
    @Test
    void aJobJustOutsideThePeriodIsSweptAndOneAtOrJustInsideItIsNot() {
        String outside = processing("sp-out", NOW.minus(AFTER).minusSeconds(1));
        String exactly = processing("sp-eq", NOW.minus(AFTER));
        String inside = processing("sp-in", NOW.minus(AFTER).plusSeconds(1));
        var metrics = new SchedulerMetrics(1);
        DispatchJob before = job(outside);

        int recovered = maintenance(new AtomicBoolean(true), metrics).recoverStaleProcessing();

        assertThat(recovered).isEqualTo(1);
        DispatchJob swept = job(outside);
        assertThat(swept.status()).isEqualTo(DispatchJobStatus.PENDING);
        assertThat(swept.lastError()).isEqualTo(DispatchJobLifecycle.STALE_PROCESSING_REASON);
        assertThat(swept.attemptCount()).as("no attempt spent").isEqualTo(before.attemptCount()).isEqualTo(1);
        assertThat(swept.lastAttemptAt()).as("the claim time is left").isEqualTo(before.lastAttemptAt());
        assertThat(swept.scheduledFor()).isEqualTo(before.scheduledFor());
        assertThat(swept.updatedAt()).as("stamped by the database clock").isAfter(NOW);
        assertThat(job(exactly).status()).as("not before the cutoff").isEqualTo(DispatchJobStatus.PROCESSING);
        assertThat(job(inside).status()).isEqualTo(DispatchJobStatus.PROCESSING);
        assertThat(metrics.staleProcessingRecovered.sum()).isEqualTo(1);
    }

    /// A job whose claim is still live (claimed a minute ago, or just taken over by a copy past its
    /// lease) is not swept: a claim and a takeover stamp `updated_at`. The legacy `IN_PROGRESS` is
    /// not swept either (Go's from-status is `PROCESSING` only), nor a stale job in any other status.
    @Test
    void aJobWhoseClaimIsLiveIsNotSwept() {
        String live = processing("sp-live", NOW.minusSeconds(60));
        String takenOver = processing("sp-took", NOW.minus(AFTER).minusSeconds(600));
        assertThat(LIFECYCLE.reclaimStaleDelivery(takenOver, job(takenOver).createdAt(), Instant.now().plusSeconds(3600)))
                .as("a copy past its lease takes the claim over").isTrue();
        String legacy = seedWriteRow(Seed.of(code("sp-legacy")).withStatus("IN_PROGRESS").withUpdatedAt(NOW.minus(Duration.ofHours(3))));
        String failed = seedWriteRow(Seed.of(code("sp-failed")).withStatus("FAILED").withUpdatedAt(NOW.minus(Duration.ofHours(3))));

        int recovered = maintenance(new AtomicBoolean(true), new SchedulerMetrics(1)).recoverStaleProcessing();

        assertThat(recovered).isZero();
        assertThat(job(live).status()).isEqualTo(DispatchJobStatus.PROCESSING);
        assertThat(job(takenOver).status()).isEqualTo(DispatchJobStatus.PROCESSING);
        assertThat(DB.fetchValue("SELECT status FROM msg_dispatch_jobs WHERE id = ?", legacy)).isEqualTo("IN_PROGRESS");
        assertThat(job(failed).status()).isEqualTo(DispatchJobStatus.FAILED);
    }

    /// A swept job is delivered once, not twice, when the original delivery then finishes late. Go
    /// writes the late outcome: `complete` moves a job from any live status, `PENDING` included
    /// (`TComplete`, this port's `COMPLETE`), so the swept job becomes `COMPLETED`, and the copy the
    /// scheduler or the broker sends next finds it terminal and is acked without a delivery.
    @Test
    void aSweptJobWhoseOriginalDeliveryFinishesLateIsNotDeliveredAgain() {
        String id = processing("sp-late", NOW.minus(AFTER).minusSeconds(30));
        assertThat(maintenance(new AtomicBoolean(true), new SchedulerMetrics(1)).recoverStaleProcessing()).isEqualTo(1);
        assertThat(job(id).status()).isEqualTo(DispatchJobStatus.PENDING);

        // The original attempt (it delivered: that is the one delivery) writes its outcome late.
        LIFECYCLE.markCompleted(id, job(id).createdAt(), Instant.now(), 5L);
        assertThat(job(id).status()).isEqualTo(DispatchJobStatus.COMPLETED);

        var copy = process(id);
        assertThat(acked(copy)).as(copy.body()).isTrue();
        assertThat(hits.get()).as("not delivered a second time").isZero();
        assertThat(job(id).status()).isEqualTo(DispatchJobStatus.COMPLETED);
        assertThat(REPO.attemptsByJob(id)).as("no second attempt recorded").isEmpty();
    }

    /// A swept job is delivered by the next copy (the scheduler's or the broker's), once: the copy
    /// claims it from `PENDING` and delivers, and a later copy finds it `COMPLETED` and is acked. The
    /// takeover cannot take a swept job: its guard is `PROCESSING`.
    @Test
    void aSweptJobIsDeliveredOnceByItsNextCopy() {
        String id = processing("sp-next", NOW.minus(AFTER).minusSeconds(30));
        maintenance(new AtomicBoolean(true), new SchedulerMetrics(1)).recoverStaleProcessing();
        assertThat(LIFECYCLE.reclaimStaleDelivery(id, job(id).createdAt(), Instant.now().plusSeconds(3600)))
                .as("a swept job is not PROCESSING, so no takeover").isFalse();

        assertThat(acked(process(id))).isTrue();
        assertThat(acked(process(id))).as("the second copy finds it COMPLETED").isTrue();
        assertThat(hits.get()).isEqualTo(1);
        assertThat(job(id).status()).isEqualTo(DispatchJobStatus.COMPLETED);
    }

    /// Two platform instances both sweeping at once (two leaders for a moment, or a standby that
    /// has just taken over) take each job once: the second statement waits on the first's row locks
    /// and re-evaluates its `WHERE` on the new version, which is `PENDING` and fresh.
    @Test
    void concurrentSweepsOnTwoInstancesTakeEachJobOnce() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 40; i++) ids.add(processing("sp-race", NOW.minus(AFTER).minusSeconds(60 + i)));
        var a = maintenance(new AtomicBoolean(true), new SchedulerMetrics(1));
        var b = maintenance(new AtomicBoolean(true), new SchedulerMetrics(1));
        var barrier = new CyclicBarrier(2);
        int total = 0;
        for (int round = 0; round < 3; round++) {
            var fa = CompletableFuture.supplyAsync(() -> await(barrier, a::recoverStaleProcessing));
            var fb = CompletableFuture.supplyAsync(() -> await(barrier, b::recoverStaleProcessing));
            total += fa.get(30, TimeUnit.SECONDS) + fb.get(30, TimeUnit.SECONDS);
        }
        assertThat(total).as("every job taken exactly once across both instances").isEqualTo(ids.size());
        for (String id : ids) {
            assertThat(job(id).status()).isEqualTo(DispatchJobStatus.PENDING);
            assertThat(job(id).lastError()).isEqualTo(DispatchJobLifecycle.STALE_PROCESSING_REASON);
        }
    }

    private static int await(CyclicBarrier barrier, java.util.function.IntSupplier sweep) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return sweep.getAsInt();
    }

    /// Only the leader sweeps, and its periodic tick runs the `PROCESSING` sweep after the `QUEUED` one.
    @Test
    void onlyTheLeaderSweepsAndTheTickRunsBothSweeps() {
        String stale = processing("sp-standby", NOW.minus(Duration.ofHours(2)));
        String queued = seedWriteRow(Seed.of(code("sp-standby-q")).withStatus("QUEUED").withUpdatedAt(NOW.minus(Duration.ofHours(2))));
        var leader = new AtomicBoolean(false);
        var m = maintenance(leader, new SchedulerMetrics(1));

        m.sweepAll();
        assertThat(job(stale).status()).as("a standby sweeps nothing").isEqualTo(DispatchJobStatus.PROCESSING);

        leader.set(true);
        m.sweepAll();
        assertThat(job(stale).status()).isEqualTo(DispatchJobStatus.PENDING);
        assertThat(job(queued).status()).isEqualTo(DispatchJobStatus.PENDING);
    }
}
