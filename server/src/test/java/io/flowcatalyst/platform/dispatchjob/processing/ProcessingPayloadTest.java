package io.flowcatalyst.platform.dispatchjob.processing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.db.generated.tables.records.MsgDispatchJobsRecord;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.router.wire.WebhookSigner;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOB_ATTEMPTS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.RUN;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// `POST /api/dispatch/process` over a job of the new shape (payload-store spec,
/// "Delivery"; Go `processing/payload_pg_test.go`), against a real subscriber: the body is
/// the payload row's bytes and the signature is over exactly them; an offloaded payload is
/// read before the claim; a store that cannot be read costs no attempt and moves nothing
/// (503, the queue redelivers); a payload that is gone fails the job `PAYLOAD_MISSING`
/// with no attempt, nothing sent, and holds its `BLOCK_ON_ERROR` group. After a stale-claim
/// takeover the reloaded job's payload is resolved again, with the same outcomes (Go
/// `processing/payload_takeover_pg_test.go`).
class ProcessingPayloadTest {

    private static final String SECRET = "processing-payload-secret-" + RUN;
    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2}";

    private static final PayloadFixtures.Memory MEMORY = PayloadFixtures.memory();
    private static final PayloadFixtures.Failing FAILING = PayloadFixtures.failing();
    private static HmacTokenVerifier verifier;
    private static DispatchJobLifecycle lifecycle;
    private static HttpServer subscriber;
    private static String subscriberUrl;
    private static TestHttp http;
    private static TestHttp failingHttp;
    private static TestHttp noStoreHttp;

    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicReference<byte[]> lastBody = new AtomicReference<>();
    private final Map<String, String> lastHeaders = new ConcurrentHashMap<>();

    private static TestHttp over(PayloadService payloads, ProcessingTransitions transitions) {
        var repo = new DispatchJobRepository(DS, payloads);
        DeliveryCredentials credentials = job -> new DeliveryCredentials.Resolved(null, SECRET, "", "payload-sa");
        return TestHttp.routes(routes -> {
            HttpError.install(routes);
            ProcessingApi.register(routes, new ProcessingApi.State(repo, transitions, verifier,
                    new SubscriberDelivery(SubscriberDelivery.defaultClient(), ClientCodeResolver.none()),
                    credentials, Clock.systemUTC(), payloads));
        });
    }

    @BeforeAll
    static void start() throws IOException {
        verifier = HmacTokenVerifier.fromAppKey("processing-payload-app-key-" + RUN);
        lifecycle = new DispatchJobLifecycle(DS);
        subscriber = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        subscriber.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        subscriber.start();
        subscriberUrl = "http://127.0.0.1:" + subscriber.getAddress().getPort() + "/hook";
        http = over(MEMORY.service(), lifecycle);
        failingHttp = over(FAILING.service(), lifecycle);
        noStoreHttp = over(PayloadService.none(), lifecycle);
    }

    @AfterAll
    static void stop() {
        http.close();
        failingHttp.close();
        noStoreHttp.close();
        subscriber.stop(0);
    }

    @BeforeEach
    void resetSubscriber() {
        hits.set(0);
        lastBody.set(null);
        lastHeaders.clear();
        subscriber.createContext("/hook", this::handle);
    }

    @AfterEach
    void removeContext() {
        subscriber.removeContext("/hook");
    }

    private void handle(HttpExchange exchange) throws IOException {
        hits.incrementAndGet();
        lastBody.set(exchange.getRequestBody().readAllBytes());
        exchange.getRequestHeaders().forEach((k, v) -> lastHeaders.put(k.toLowerCase(), v.getFirst()));
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
    }

    // ── fixtures ────────────────────────────────────────────────────────

    private static Instant created() {
        return Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
    }

    /// A `QUEUED` job (the router has its message) delivered to the stand-in subscriber,
    /// pointed at `payloadId`, its own payload column NULL.
    private static String job(Seed seed, String payloadId) {
        String id = seedWriteRow(seed.withStatus("QUEUED"));
        DB.update(MSG_DISPATCH_JOBS)
                .set(MSG_DISPATCH_JOBS.TARGET_URL, subscriberUrl)
                .set(MSG_DISPATCH_JOBS.PAYLOAD_ID, payloadId)
                .setNull(MSG_DISPATCH_JOBS.PAYLOAD)
                .set(MSG_DISPATCH_JOBS.MAX_RETRIES, 5)
                .where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        return id;
    }

    /// A job pointed at a payload row holding `payload` (offloaded when it is long).
    private static String jobWith(String payload) {
        Instant at = created();
        PayloadRow row = PayloadFixtures.prepare(MEMORY.service(), null, at, payload);
        PayloadFixtures.insert(DB, row);
        return job(Seed.of(code("ppay")).withCreatedAt(at), row.id());
    }

    private static MsgDispatchJobsRecord row(String id) {
        return DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id));
    }

    private static int attempts(String id) {
        return DB.fetchCount(MSG_DISPATCH_JOB_ATTEMPTS, MSG_DISPATCH_JOB_ATTEMPTS.DISPATCH_JOB_ID.eq(id));
    }

    private static HttpResponse<String> process(TestHttp over, String id) {
        return over.post("/api/dispatch/process", "{\"messageId\":\"" + id + "\"}",
                "Authorization", "Bearer " + verifier.sign(id));
    }

    private static JsonNode json(HttpResponse<String> r) {
        return Json.MAPPER.readTree(r.body());
    }

    // ── the body ────────────────────────────────────────────────────────

    @Test
    void dataOnlySendsThePayloadRowsBytesAndSignsExactlyThem() {
        String id = jobWith(ODD);
        var r = process(http, id);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(hits.get()).isEqualTo(1);
        assertThat(new String(lastBody.get(), StandardCharsets.UTF_8))
                .as("the producer's bytes, not a JSONB rendering").isEqualTo(ODD);
        String timestamp = lastHeaders.get("x-flowcatalyst-timestamp");
        assertThat(lastHeaders.get("x-flowcatalyst-signature"))
                .as("the signature verifies over exactly the bytes sent")
                .isEqualTo(WebhookSigner.sign(SECRET, timestamp, ODD.getBytes(StandardCharsets.UTF_8)));
        assertThat(row(id).getStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void theEnvelopeCarriesTheDataParsedFromThePayloadRow() {
        String id = jobWith("{\"order\":\"o-1\",\"lines\":[1,2]}");
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.DATA_ONLY, false).where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        assertThat(process(http, id).statusCode()).isEqualTo(200);
        JsonNode body = Json.MAPPER.readTree(lastBody.get());
        assertThat(body.get("id").stringValue()).isEqualTo(id);
        assertThat(body.get("attemptNumber").intValue()).isEqualTo(1);
        assertThat(body.get("data").get("order").stringValue()).isEqualTo("o-1");
        assertThat(body.get("data").get("lines")).hasSize(2);
        String timestamp = lastHeaders.get("x-flowcatalyst-timestamp");
        assertThat(lastHeaders.get("x-flowcatalyst-signature")).isEqualTo(WebhookSigner.sign(SECRET, timestamp, lastBody.get()));
    }

    @Test
    void anOffloadedPayloadIsReadFromTheStoreAndSentByteForByte() {
        String big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "deliver");
        String id = jobWith(big);
        int before = MEMORY.reads();
        assertThat(process(http, id).statusCode()).isEqualTo(200);
        assertThat(MEMORY.reads()).isEqualTo(before + 1);
        assertThat(lastBody.get()).isEqualTo(big.getBytes(StandardCharsets.UTF_8));
        String timestamp = lastHeaders.get("x-flowcatalyst-timestamp");
        assertThat(lastHeaders.get("x-flowcatalyst-signature"))
                .isEqualTo(WebhookSigner.sign(SECRET, timestamp, big.getBytes(StandardCharsets.UTF_8)));
    }

    // ── a store that cannot be read: a platform fault, no attempt ──────

    @Test
    void aStoreThatCannotBeReadIs503AndLeavesTheJobExactlyAsItWas() {
        String id = jobWith(PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "down"));
        var before = row(id);
        int readsBefore = FAILING.reads();

        var r = process(failingHttp, id);

        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(json(r).get("ack").booleanValue()).as("nacked: the queue redelivers").isFalse();
        assertThat(json(r).get("message").stringValue()).isEqualTo("payload store unavailable");
        assertThat(FAILING.reads()).as("the store was asked").isEqualTo(readsBefore + 1);
        assertThat(hits.get()).as("nothing sent").isZero();
        assertThat(attempts(id)).as("no attempt recorded").isZero();
        var after = row(id);
        assertThat(after.getStatus()).as("not claimed, not failed").isEqualTo("QUEUED");
        assertThat(after.getAttemptCount()).as("no retry budget spent").isEqualTo(before.getAttemptCount());
        assertThat(after.getUpdatedAt()).as("not moved at all").isEqualTo(before.getUpdatedAt());
        assertThat(after.getLastError()).isNull();
    }

    @Test
    void noStoreConfiguredIs503PayloadStoreNotConfigured() {
        String id = jobWith(PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "nostore"));
        var r = process(noStoreHttp, id);
        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(json(r).get("ack").booleanValue()).isFalse();
        assertThat(json(r).get("message").stringValue()).isEqualTo("payload store not configured");
        assertThat(hits.get()).isZero();
        assertThat(attempts(id)).isZero();
        assertThat(row(id).getStatus()).isEqualTo("QUEUED");
    }

    @Test
    void aPayloadHeldInTheDatabaseIsDeliveredWithoutAStore() {
        String id = jobWith(ODD);
        assertThat(process(noStoreHttp, id).statusCode()).isEqualTo(200);
        assertThat(new String(lastBody.get(), StandardCharsets.UTF_8)).isEqualTo(ODD);
    }

    // ── a payload that is gone: failed, never retried ───────────────────

    @Test
    void aMissingPayloadFailsTheJobWithoutAnAttemptAndHoldsItsGroup() {
        String group = "ppay-group-" + Tsid.generate();
        Instant at = created();
        // The head points at a payload row that does not exist; the sibling behind it is deliverable.
        String head = job(Seed.of(code("ppay")).withCreatedAt(at).withMode("BLOCK_ON_ERROR")
                .withMessageGroup(group).withSequence(1), Tsid.generate());
        PayloadRow siblingPayload = PayloadFixtures.prepare(MEMORY.service(), null, at, ODD);
        PayloadFixtures.insert(DB, siblingPayload);
        String sibling = job(Seed.of(code("ppay")).withCreatedAt(at).withMode("BLOCK_ON_ERROR")
                .withMessageGroup(group).withSequence(2), siblingPayload.id());
        var before = row(head);

        var r = process(http, head);

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(json(r).get("ack").booleanValue()).as("acked: retrying cannot bring it back").isTrue();
        assertThat(json(r).get("message").stringValue()).isEqualTo("payload missing");
        assertThat(hits.get()).as("nothing sent").isZero();
        assertThat(attempts(head)).as("no attempt recorded").isZero();
        var after = row(head);
        assertThat(after.getStatus()).isEqualTo("FAILED");
        assertThat(after.getLastError()).startsWith("PAYLOAD_MISSING: ").endsWith("; not retried");
        assertThat(after.getCompletedAt()).as("settled").isNotNull();
        assertThat(after.getAttemptCount()).as("no attempt counted").isEqualTo(before.getAttemptCount());
        assertThat(after.getScheduledFor()).as("no retry scheduled").isEqualTo(before.getScheduledFor());

        var held = process(http, sibling);
        assertThat(json(held).get("message").stringValue()).as("the FAILED head holds its group")
                .isEqualTo("group blocked");
        assertThat(hits.get()).isZero();
        assertThat(row(sibling).getStatus()).isEqualTo("PENDING");
    }

    @Test
    void anObjectGoneFromTheStoreIsMissingToo() {
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "gone");
        Instant at = created();
        PayloadRow row = PayloadFixtures.prepare(MEMORY.service(), null, at, big);
        PayloadFixtures.insert(DB, row);
        MEMORY.deleteObjectOf(row);
        String id = job(Seed.of(code("ppay")).withCreatedAt(at), row.id());

        var r = process(http, id);
        assertThat(json(r).get("message").stringValue()).isEqualTo("payload missing");
        assertThat(row(id).getStatus()).isEqualTo("FAILED");
        assertThat(row(id).getLastError()).contains("object not found");
        assertThat(hits.get()).isZero();
    }

    // ── after a stale-claim takeover: the payload resolved again ────────

    /// The state a platform killed mid-delivery leaves behind: `PROCESSING`, claimed
    /// `claimedAgo` ago (past the default 60 s lease when it is minutes).
    private static void markProcessing(String id, Duration claimedAgo) {
        OffsetDateTime at = OffsetDateTime.now(ZoneOffset.UTC).minus(claimedAgo);
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.STATUS, "PROCESSING")
                .set(MSG_DISPATCH_JOBS.LAST_ATTEMPT_AT, at).set(MSG_DISPATCH_JOBS.UPDATED_AT, at)
                .where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
    }

    /// A job pointed at a payload row `service` prepared (offloaded: it is long).
    private static String offloadedJob(PayloadService service, String payload) {
        Instant at = created();
        PayloadRow row = PayloadFixtures.prepare(service, null, at, payload);
        assertThat(row.content()).isInstanceOf(PayloadRow.Content.Offloaded.class);
        PayloadFixtures.insert(DB, row);
        return job(Seed.of(code("ppay")).withCreatedAt(at), row.id());
    }

    /// Go `TestProcess_TakeoverOfANewShapeJobResolvesThePayloadAgain`: the call that takes a
    /// dead attempt's claim over delivers the job it reloaded, so it reads the payload again
    /// (once before the claim, once after), and sends exactly its bytes, signed. Mutant: deliver
    /// the payload resolved before the claim (one store read).
    @Test
    void aTakeoverResolvesTheOffloadedPayloadAgainAndSendsItsBytes() {
        String big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "takeover");
        String id = offloadedJob(MEMORY.service(), big);
        markProcessing(id, Duration.ofMinutes(10));
        int before = MEMORY.reads();

        var r = process(http, id);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("ack").booleanValue()).isTrue();
        assertThat(hits.get()).as("the dead attempt's job is delivered again").isEqualTo(1);
        assertThat(MEMORY.reads()).as("read before the claim, and again for the reloaded job").isEqualTo(before + 2);
        assertThat(lastBody.get()).as("byte for byte").isEqualTo(big.getBytes(StandardCharsets.UTF_8));
        String timestamp = lastHeaders.get("x-flowcatalyst-timestamp");
        assertThat(lastHeaders.get("x-flowcatalyst-signature"))
                .isEqualTo(WebhookSigner.sign(SECRET, timestamp, big.getBytes(StandardCharsets.UTF_8)));
        assertThat(row(id).getStatus()).isEqualTo("COMPLETED");
    }

    /// Go `TestProcess_TakeoverWithTheStoreDownLeavesTheClaimToLapse`: the store fails on the
    /// read after the takeover. Nothing is sent and no attempt is counted or recorded; the job
    /// stays `PROCESSING` under the claim taken over, which lapses: a copy inside its lease is
    /// deferred, and a copy past it (the store back) takes it over and delivers. Mutants: skip
    /// the second resolution (delivered at once); release or fail the job on the 503.
    @Test
    void aTakeoverWithTheStoreDownAnswers503AndLeavesTheClaimToLapse() {
        var flaky = PayloadFixtures.flaky();
        try (TestHttp flakyHttp = over(flaky.service(), lifecycle)) {
            String big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "lapse");
            String id = offloadedJob(flaky.service(), big);
            markProcessing(id, Duration.ofMinutes(10));
            OffsetDateTime deadClaim = row(id).getLastAttemptAt();
            flaky.afterFirstRead(PayloadFixtures.AfterFirstRead.FAIL);

            var r = process(flakyHttp, id);

            assertThat(r.statusCode()).as(r.body()).isEqualTo(503);
            assertThat(json(r).get("ack").booleanValue()).as("the queue keeps the message").isFalse();
            assertThat(json(r).get("message").stringValue()).isEqualTo("payload store unavailable");
            assertThat(flaky.reads()).as("before the claim, and after the takeover").isEqualTo(2);
            assertThat(hits.get()).as("nothing sent").isZero();
            var after = row(id);
            assertThat(after.getStatus()).as("the claim taken over is left to lapse").isEqualTo("PROCESSING");
            assertThat(after.getLastAttemptAt()).as("it was taken over").isAfter(deadClaim);
            assertThat(after.getAttemptCount()).as("no attempt counted").isZero();
            assertThat(attempts(id)).as("no attempt recorded").isZero();

            flaky.afterFirstRead(PayloadFixtures.AfterFirstRead.ANSWER);
            var early = process(flakyHttp, id);
            assertThat(json(early).get("ack").booleanValue()).as("inside the new claim's lease: " + early.body()).isFalse();
            assertThat(json(early).get("delaySeconds").intValue()).isBetween(55, 60);
            assertThat(hits.get()).isZero();

            markProcessing(id, Duration.ofMinutes(10)); // the claim taken over has lapsed
            var late = process(flakyHttp, id);
            assertThat(late.statusCode()).as(late.body()).isEqualTo(200);
            assertThat(json(late).get("ack").booleanValue()).isTrue();
            assertThat(lastBody.get()).isEqualTo(big.getBytes(StandardCharsets.UTF_8));
            assertThat(row(id).getStatus()).isEqualTo("COMPLETED");
            assertThat(attempts(id)).isEqualTo(1);
        }
    }

    /// The object is gone by the read after the takeover: the job, `PROCESSING` and live, fails
    /// `PAYLOAD_MISSING` with no attempt and nothing sent, as before a claim. Mutant: answer the
    /// missing payload as a store failure.
    @Test
    void aTakeoverThatFindsThePayloadGoneFailsTheJobUndelivered() {
        var flaky = PayloadFixtures.flaky();
        try (TestHttp flakyHttp = over(flaky.service(), lifecycle)) {
            String id = offloadedJob(flaky.service(), PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "gone"));
            markProcessing(id, Duration.ofMinutes(10));
            flaky.afterFirstRead(PayloadFixtures.AfterFirstRead.GONE);

            var r = process(flakyHttp, id);

            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            assertThat(json(r).get("ack").booleanValue()).isTrue();
            assertThat(json(r).get("message").stringValue()).isEqualTo("payload missing");
            assertThat(flaky.reads()).isEqualTo(2);
            assertThat(hits.get()).isZero();
            assertThat(row(id).getStatus()).isEqualTo("FAILED");
            assertThat(row(id).getLastError()).startsWith("PAYLOAD_MISSING: ");
            assertThat(attempts(id)).isZero();
        }
    }

    @Test
    void whenFailingTheJobFailsTheCallbackNacksAndNothingIsSent() {
        // A transitions seam that predates the payload table: its failUndelivered is the
        // interface's default, which refuses.
        ProcessingTransitions old = new ProcessingTransitions() {
            @Override
            public void reschedule(String id, Instant createdAt, Instant scheduledFor) {
                lifecycle.reschedule(id, createdAt, scheduledFor);
            }

            @Override
            public boolean claimForDelivery(String id, Instant createdAt) {
                return lifecycle.claimForDelivery(id, createdAt);
            }

            @Override
            public boolean reclaimStaleDelivery(String id, Instant createdAt, Instant claimedBefore) {
                return lifecycle.reclaimStaleDelivery(id, createdAt, claimedBefore);
            }

            @Override
            public void markCompleted(String id, Instant createdAt, Instant completedAt, Long durationMillis) {
                lifecycle.markCompleted(id, createdAt, completedAt, durationMillis);
            }

            @Override
            public void scheduleRetry(String id, Instant createdAt, Instant scheduledFor, int attemptCount, String lastError) {
                lifecycle.scheduleRetry(id, createdAt, scheduledFor, attemptCount, lastError);
            }

            @Override
            public void markFailed(String id, Instant createdAt, String lastError) {
                lifecycle.markFailed(id, createdAt, lastError);
            }
        };
        try (TestHttp oldHttp = over(MEMORY.service(), old)) {
            String id = job(Seed.of(code("ppay")).withCreatedAt(created()), Tsid.generate());
            var r = process(oldHttp, id);
            assertThat(r.statusCode()).isEqualTo(503);
            assertThat(json(r).get("ack").booleanValue()).isFalse();
            assertThat(json(r).get("message").stringValue()).isEqualTo("status update failed");
            assertThat(hits.get()).isZero();
            assertThat(row(id).getStatus()).isEqualTo("QUEUED");
        }
    }
}
