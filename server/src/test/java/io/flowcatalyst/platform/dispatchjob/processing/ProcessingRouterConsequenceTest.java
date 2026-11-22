package io.flowcatalyst.platform.dispatchjob.processing;

import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.platform.dispatchjob.AttemptErrorType;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobStatus;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.db.generated.Tables;
import io.flowcatalyst.router.policy.BreakerRegistry;
import io.flowcatalyst.router.policy.CircuitBreaker;
import io.flowcatalyst.router.policy.RetryPolicy;
import io.flowcatalyst.router.pool.Broker;
import io.flowcatalyst.router.pool.HttpMediator;
import io.flowcatalyst.router.pool.JdkTransport;
import io.flowcatalyst.router.pool.Pool;
import io.flowcatalyst.router.pool.PoolMetrics;
import io.flowcatalyst.router.pool.QueuedMessage;
import io.flowcatalyst.router.wire.MediationType;
import io.flowcatalyst.router.wire.Message;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// **The consequence of the process callback's 503, not only its status** (Go
/// `2a8cd71e`, owner ruling 2026-11-22). The router's real pipeline, a [Pool] over
/// the real [HttpMediator], delivers a dispatch-job message to the real
/// [ProcessingApi] whose database fails, then comes back to it when the database is
/// back:
///
/// - the 503 is `ErrorProcess` (`RETURN_TO_BROKER`): the pool **nacks** the message
///   back to the broker, so the broker redelivers it, and the redelivered copy is
///   delivered to the subscriber once and its job completes;
/// - a 500 (what the callback answered before) is R-57's rejection: the pool **acks**
///   it to the review flow and the message is gone, with the job left where it was.
///   Shown against a stand-in answering exactly what the callback used to, so the
///   contrast is the router's, not a reverted handler.
///
/// The broker is a recorder ([RecordingBroker]): its redelivery is the test
/// submitting the nacked message again. Nothing here runs SQS, NATS or the Postgres
/// queue; `DeliverySeamTest` and `PoolTest` pin what the pool does with each answer on
/// those.
class ProcessingRouterConsequenceTest {

    private static final String APP_KEY = "router-consequence-app-key-" + DispatchJobFixture.RUN;
    private static final Pool.Backoffs FAST = new Pool.Backoffs(
            new RetryPolicy(List.of(Duration.ofMillis(1), Duration.ofMillis(1)), Duration.ofMillis(1), Duration.ofMillis(2), 12),
            new RetryPolicy(List.of(), Duration.ofMillis(1), Duration.ofMillis(2), 12));

    private static HmacTokenVerifier verifier;
    private static DispatchJobRepository repo;
    private static DispatchJobLifecycle lifecycle;
    private static HttpServer subscriber;
    private static String subscriberUrl;
    private static HttpServer oldPlatform;
    private static final AtomicInteger hits = new AtomicInteger();

    private TestHttp platform;
    private Pool pool;

    @BeforeAll
    static void start() throws IOException {
        verifier = HmacTokenVerifier.fromAppKey(APP_KEY);
        repo = new DispatchJobRepository(DS);
        lifecycle = new DispatchJobLifecycle(DS);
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
        // What the callback answered for an internal error before the ruling.
        oldPlatform = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        oldPlatform.createContext("/api/dispatch/process", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] body = "{\"ack\":false,\"message\":\"load failed\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(500, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        oldPlatform.start();
    }

    @AfterAll
    static void stop() {
        subscriber.stop(0);
        oldPlatform.stop(0);
    }

    @AfterEach
    void close() {
        if (pool != null) pool.close();
        if (platform != null) platform.close();
        hits.set(0);
    }

    /// The real repository, whose `findById` fails while `down` says so: the database
    /// unreachable when the router calls.
    private static final class FlakyRepo implements ProcessingRepository {
        volatile boolean down = true;

        @Override
        public Optional<DispatchJob> findById(String id) {
            if (down) throw new RuntimeException("injected: database unreachable");
            return repo.findById(id);
        }

        @Override
        public boolean groupHeldBefore(DispatchJob job) {
            return repo.groupHeldBefore(job);
        }

        @Override
        public void recordAttempt(String jobId, int attemptNumber, boolean success, Integer responseCode,
                                  String responseBody, String errorMessage, AttemptErrorType errorType,
                                  io.flowcatalyst.platform.dispatchjob.Attempt.RequestInfo requestInfo,
                                  Instant attemptedAt, Instant completedAt, Long durationMillis) {
            repo.recordAttempt(jobId, attemptNumber, success, responseCode, responseBody, errorMessage, errorType,
                    requestInfo, attemptedAt, completedAt, durationMillis);
        }
    }

    /// The pool's broker: records every ack and nack with its reason.
    private static final class RecordingBroker implements Broker {
        final Map<String, String> acked = new ConcurrentHashMap<>();
        final Map<String, String> nacked = new ConcurrentHashMap<>();

        @Override
        public void ack(QueuedMessage message) {
            ack(message, "");
        }

        @Override
        public void ack(QueuedMessage message, String reason) {
            acked.put(message.id(), reason);
        }

        @Override
        public void nack(QueuedMessage message, Duration delay) {
            nack(message, delay, "");
        }

        @Override
        public void nack(QueuedMessage message, Duration delay, String reason) {
            nacked.put(message.id(), reason);
        }

        @Override
        public void defer(QueuedMessage message, Duration delay) {
            nacked.put(message.id(), "deferred");
        }

        @Override
        public void release(QueuedMessage message) {
        }

        @Override
        public boolean honoursDelayedReturn(QueuedMessage message) {
            return true;
        }
    }

    private Pool pool(RecordingBroker broker) {
        var breakers = new BreakerRegistry(CircuitBreaker.Config.DEFAULTS, Clock.systemUTC());
        var mediator = new HttpMediator(new JdkTransport(HttpMediator.defaultClient(true)), Duration.ofSeconds(10), breakers,
                Clock.systemUTC());
        pool = new Pool(new Pool.Config("POOL-503", 2, 0), FAST, mediator, broker, PoolMetrics.NO_OP, Clock.systemUTC());
        return pool;
    }

    private static QueuedMessage message(String jobId, String target, int copy) {
        return QueuedMessage.of(new Message(jobId, "", verifier.sign(jobId), null, MediationType.HTTP, target, null, false,
                DispatchMode.IMMEDIATE), "broker-" + jobId + "-" + copy, "receipt-" + jobId + "-" + copy, "queue-1");
    }

    private static String job(String tag) {
        String id = seedWriteRow(Seed.of(code(tag)).withStatus("QUEUED"));
        DispatchJobFixture.DB.update(Tables.MSG_DISPATCH_JOBS).set(Tables.MSG_DISPATCH_JOBS.TARGET_URL, subscriberUrl)
                .where(Tables.MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        return id;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out");
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    @Test
    void the503IsReturnedToTheBrokerAndTheRedeliveredCopyIsDeliveredOnce() {
        var flaky = new FlakyRepo();
        platform = TestHttp.routes(routes -> {
            HttpError.install(routes);
            ProcessingApi.register(routes, new ProcessingApi.State(flaky, lifecycle, verifier,
                    new SubscriberDelivery(SubscriberDelivery.defaultClient(), ClientCodeResolver.none())));
        });
        String target = "http://127.0.0.1:" + platform.port() + "/api/dispatch/process";
        String id = job("router503");
        var broker = new RecordingBroker();
        var p = pool(broker);

        p.submit(message(id, target, 1));
        await(() -> broker.nacked.containsKey(id) || broker.acked.containsKey(id));
        assertThat(broker.acked).as("not acked away (R-57's rejection)").doesNotContainKey(id);
        assertThat(broker.nacked.get(id)).as("returned to the broker").isEqualTo("target-unavailable");
        assertThat(hits.get()).as("nothing sent").isZero();
        assertThat(repo.findById(id).orElseThrow().status()).isEqualTo(DispatchJobStatus.QUEUED);

        // The database is back, and the broker redelivers the message it was given back.
        flaky.down = false;
        broker.nacked.clear();
        p.submit(message(id, target, 2));
        await(() -> broker.acked.containsKey(id) || broker.nacked.containsKey(id));
        assertThat(broker.acked.get(id)).isEqualTo("delivered");
        assertThat(hits.get()).as("delivered once").isEqualTo(1);
        assertThat(repo.findById(id).orElseThrow().status()).isEqualTo(DispatchJobStatus.COMPLETED);
    }

    /// The contrast: what the router did with the callback's old 500. The message is acked to
    /// the review flow and gone; nothing will bring the job's message back.
    @Test
    void aFiveHundredWouldHaveBeenAckedAwayAsRejected() {
        String id = job("router500");
        var broker = new RecordingBroker();
        var p = pool(broker);

        p.submit(message(id, "http://127.0.0.1:" + oldPlatform.getAddress().getPort() + "/api/dispatch/process", 1));
        await(() -> broker.nacked.containsKey(id) || broker.acked.containsKey(id));
        assertThat(broker.acked.get(id)).as("R-57: rejected, the message dropped").isEqualTo("rejected");
        assertThat(broker.nacked).doesNotContainKey(id);
        assertThat(repo.findById(id).orElseThrow().status()).as("the job stranded where it was")
                .isEqualTo(DispatchJobStatus.QUEUED);
    }
}
