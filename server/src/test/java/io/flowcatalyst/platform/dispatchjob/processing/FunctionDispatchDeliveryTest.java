package io.flowcatalyst.platform.dispatchjob.processing;

import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.function.api.FunctionDispatchFixture;
import io.flowcatalyst.platform.serviceaccount.OutboundCredentials;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountRepository;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.router.wire.WebhookSigner;
import org.jooq.Record;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.flowcatalyst.db.generated.Tables.IAM_SERVICE_ACCOUNTS;
import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.DB;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.DS;
import static org.assertj.core.api.Assertions.assertThat;

/// A job a function creates (`POST /control/functions/dispatch-jobs`), delivered by the real
/// `POST /api/dispatch/process` with the real delivery-credentials resolver over real service
/// account rows (Go `function/control/dispatch_payload_test.go`, and the signing half of F24):
/// with `FC_PAYLOAD_TABLE_WRITES` on, the job has a payload row of its own under its `created_at`
/// (offloaded when it is long) and the subscriber receives exactly the bytes the function sent,
/// signed by its connection's service account, not the application's; with the switch off the
/// payload is the job's own column. The 256 KiB cap stays.
class FunctionDispatchDeliveryTest {

    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
    private static final PayloadFixtures.Writes WRITES = PayloadFixtures.writes(true, PayloadFixtures.Store.MEMORY);
    private static HmacTokenVerifier verifier;
    private static TestHttp controlOn;
    private static TestHttp controlOff;
    private static TestHttp processing;
    private static HttpServer subscriber;
    private static String subscriberUrl;
    private static final AtomicInteger HITS = new AtomicInteger();
    private static final AtomicReference<byte[]> LAST_BODY = new AtomicReference<>();
    private static final Map<String, String> LAST_HEADERS = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws IOException {
        verifier = HmacTokenVerifier.fromAppKey("function-dispatch-delivery-" + RUN);
        controlOn = FunctionDispatchFixture.http(WRITES.service(), true);
        controlOff = FunctionDispatchFixture.http(PayloadService.none(), true);
        var accounts = new ServiceAccountRepository(DS, Optional.empty());
        DeliveryCredentials credentials = DeliveryCredentials.resolve(new SubscriptionRepository(DS)::findById,
                new ConnectionRepository(DS)::findById, new ApplicationRepository(DS)::findByCode,
                id -> OutboundCredentials.resolveById(accounts, id),
                applicationId -> OutboundCredentials.resolve(accounts, applicationId));
        processing = TestHttp.routes(routes -> {
            HttpError.install(routes);
            ProcessingApi.register(routes, new ProcessingApi.State(new DispatchJobRepository(DS, WRITES.service()),
                    new DispatchJobLifecycle(DS), verifier,
                    new SubscriberDelivery(SubscriberDelivery.defaultClient(), ClientCodeResolver.none()),
                    credentials, Clock.systemUTC(), WRITES.service()));
        });
        subscriber = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        subscriber.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        subscriber.createContext("/hook", exchange -> {
            HITS.incrementAndGet();
            LAST_BODY.set(exchange.getRequestBody().readAllBytes());
            exchange.getRequestHeaders().forEach((k, v) -> LAST_HEADERS.put(k.toLowerCase(), v.getFirst()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        subscriber.start();
        subscriberUrl = "http://127.0.0.1:" + subscriber.getAddress().getPort() + "/hook";
    }

    @AfterAll
    static void stop() {
        controlOn.close();
        controlOff.close();
        processing.close();
        subscriber.stop(0);
    }

    /// An active account of `applicationId` with webhook credentials; `id` given, so a
    /// connection's account can be the one the fixture's connection already names.
    private static void account(String id, String applicationId, String token, String secret, Instant createdAt) {
        DB.insertInto(IAM_SERVICE_ACCOUNTS)
                .set(IAM_SERVICE_ACCOUNTS.ID, id)
                .set(IAM_SERVICE_ACCOUNTS.CODE, "fdd-" + id.toLowerCase())
                .set(IAM_SERVICE_ACCOUNTS.NAME, "function dispatch delivery " + id)
                .set(IAM_SERVICE_ACCOUNTS.APPLICATION_ID, applicationId)
                .set(IAM_SERVICE_ACCOUNTS.ACTIVE, true)
                .set(IAM_SERVICE_ACCOUNTS.WH_AUTH_TYPE, "BEARER_TOKEN")
                .set(IAM_SERVICE_ACCOUNTS.WH_AUTH_TOKEN_REF, token)
                .set(IAM_SERVICE_ACCOUNTS.WH_SIGNING_SECRET_REF, secret)
                .set(IAM_SERVICE_ACCOUNTS.CREATED_AT, createdAt.atOffset(ZoneOffset.UTC))
                .execute();
    }

    /// The fixture, with its connection's account and (older, so it would be the application's
    /// signer) an account of the application itself, each with its own secret.
    private static FunctionDispatchFixture fixture(String tag) {
        var f = FunctionDispatchFixture.create();
        account(f.connection.serviceAccountId(), f.appId, "conn-token-" + tag, "conn-secret-" + tag, Instant.now());
        account(EntityType.SERVICE_ACCOUNT.generate(), f.appId, "app-token-" + tag, "app-secret-" + tag,
                Instant.now().minusSeconds(3600));
        return f;
    }

    /// The router's delivery of `jobId`: the job is marked QUEUED (its message published) and
    /// pointed at the stand-in subscriber, its connection kept so the connection signs. Returns
    /// the body the subscriber received.
    private static byte[] deliver(String jobId) {
        HITS.set(0);
        LAST_BODY.set(null);
        LAST_HEADERS.clear();
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.TARGET_URL, subscriberUrl).set(MSG_DISPATCH_JOBS.STATUS, "QUEUED")
                .where(MSG_DISPATCH_JOBS.ID.eq(jobId)).execute();
        var r = processing.post("/api/dispatch/process", "{\"messageId\":\"" + jobId + "\"}",
                "Authorization", "Bearer " + verifier.sign(jobId));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(HITS.get()).as("the subscriber was called once").isEqualTo(1);
        assertThat(DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(jobId)).getStatus()).isEqualTo("COMPLETED");
        return LAST_BODY.get();
    }

    private static Record row(String jobId) {
        return DB.select(MSG_DISPATCH_JOBS.PAYLOAD, MSG_DISPATCH_JOBS.PAYLOAD_ID, MSG_PAYLOADS.DATA, MSG_PAYLOADS.REF,
                        MSG_PAYLOADS.SIZE)
                .from(MSG_DISPATCH_JOBS)
                .leftJoin(MSG_PAYLOADS).on(MSG_PAYLOADS.ID.eq(MSG_DISPATCH_JOBS.PAYLOAD_ID)
                        .and(MSG_PAYLOADS.CREATED_AT.eq(MSG_DISPATCH_JOBS.CREATED_AT)))
                .where(MSG_DISPATCH_JOBS.ID.eq(jobId)).fetchOne();
    }

    /// Go `TestDispatch_NewShapePayloadRow`, delivered through the connection: held in the
    /// database and offloaded. Mutants: create the job outside the payload service (the legacy
    /// column with the switch on), sign by the application's account, drop the job's connection.
    @Test
    void withTheSwitchOnTheJobHasItsOwnPayloadRowAndItsDeliveryIsTheBytesSignedByTheConnection() {
        var f = fixture("on");
        for (String payload : new String[]{"{\"order\": 42,  \"a\":1}",
                "{\"pad\":\"" + "f".repeat(3 * PayloadFixtures.OFFLOAD_MIN_BYTES) + "\"}"}) {
            DispatchJob job = FunctionDispatchFixture.created(f.req().payload(payload).post(controlOn));
            Record row = row(job.id());
            assertThat(row.get(MSG_DISPATCH_JOBS.PAYLOAD)).as("no legacy column").isNull();
            assertThat(row.get(MSG_DISPATCH_JOBS.PAYLOAD_ID)).isNotNull();
            assertThat(row.get(MSG_PAYLOADS.SIZE)).as("the payload row is under the job's created_at")
                    .isEqualTo(payload.getBytes(StandardCharsets.UTF_8).length);
            assertThat(row.get(MSG_PAYLOADS.REF) != null).as("offloaded exactly when long")
                    .isEqualTo(payload.length() > PayloadFixtures.OFFLOAD_MIN_BYTES);

            byte[] sent = deliver(job.id());
            assertThat(new String(sent, StandardCharsets.UTF_8)).as("the bytes the function sent").isEqualTo(payload);
            String timestamp = LAST_HEADERS.get("x-flowcatalyst-timestamp");
            assertThat(LAST_HEADERS.get("x-flowcatalyst-signature")).as("signed by the connection's account")
                    .isEqualTo(WebhookSigner.sign("conn-secret-on", timestamp, sent));
            assertThat(LAST_HEADERS.get("authorization")).isEqualTo("Bearer conn-token-on");
        }

        var tooLarge = f.req().payload("\"" + "x".repeat(300 << 10) + "\"").post(controlOn);
        FunctionDispatchFixture.refused(tooLarge, 400, "DISPATCH_PAYLOAD_TOO_LARGE");
        assertThat(FunctionDispatchFixture.body(tooLarge).path("message").asString()).contains("256 KiB");
    }

    /// With the switch off the payload is the job's own column, and the delivery the same.
    @Test
    void withTheSwitchOffThePayloadIsTheJobsColumn() {
        var f = fixture("off");
        String payload = "{\"z\": 1,\"a\":  [3, 1]}";
        DispatchJob job = FunctionDispatchFixture.created(f.req().payload(payload).post(controlOff));
        Record row = row(job.id());
        assertThat(row.get(MSG_DISPATCH_JOBS.PAYLOAD_ID)).isNull();
        assertThat(row.get(MSG_DISPATCH_JOBS.PAYLOAD)).isEqualTo(payload);
        byte[] sent = deliver(job.id());
        assertThat(new String(sent, StandardCharsets.UTF_8)).isEqualTo(payload);
        assertThat(LAST_HEADERS.get("x-flowcatalyst-signature"))
                .isEqualTo(WebhookSigner.sign("conn-secret-off", LAST_HEADERS.get("x-flowcatalyst-timestamp"), sent));
    }

    /// A payload the payload table refuses answers as the ingest routes' refusals do, and writes
    /// no job: here the largest payload the service allows is smaller than the dispatch cap.
    @Test
    void aPayloadThePayloadServiceRefusesIsTheIngestRoutesRefusal() {
        var small = PayloadFixtures.writes(true, PayloadFixtures.Store.NONE, 0, 128, 128);
        try (var control = FunctionDispatchFixture.http(small.service(), true)) {
            var f = fixture("cap");
            var r = f.req().payload("{\"pad\":\"" + "x".repeat(200) + "\"}").post(control);
            FunctionDispatchFixture.refused(r, 400, "PAYLOAD_TOO_LARGE");
            assertThat(f.jobsFrom()).isZero();
        }
        // The largest payload holds whatever the switch says, as on the ingest routes.
        var smallOff = PayloadFixtures.writes(false, PayloadFixtures.Store.NONE, 0, 128, 128);
        try (var control = FunctionDispatchFixture.http(smallOff.service(), true)) {
            var f = fixture("capoff");
            FunctionDispatchFixture.refused(f.req().payload("{\"pad\":\"" + "x".repeat(200) + "\"}").post(control),
                    400, "PAYLOAD_TOO_LARGE");
            assertThat(f.jobsFrom()).isZero();
        }
    }
}
