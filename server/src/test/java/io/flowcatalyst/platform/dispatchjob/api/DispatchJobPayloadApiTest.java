package io.flowcatalyst.platform.dispatchjob.api;

import io.flowcatalyst.platform.bff.api.DebugBff;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.processing.ClientCodeResolver;
import io.flowcatalyst.platform.dispatchjob.processing.DeliveryCredentials;
import io.flowcatalyst.platform.dispatchjob.processing.DeliverySigningGuard;
import io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.serviceaccount.SigningAccounts;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.router.wire.WebhookSigner;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// The dispatch-job routes over both shapes of the payload (payload-store spec,
/// "Readers"; Go `dispatchjob/api/payload_read_pg_test.go`): a read of one job returns the
/// payload resolved, byte for byte, or `payloadUnavailable` with a 200; `sign` builds the
/// plan over the resolved payload and refuses one it cannot read (409 `PAYLOAD_MISSING`,
/// 500 `PAYLOAD_UNAVAILABLE`); the debug list's `payloadLength` is the payload row's size
/// and costs no store read.
class DispatchJobPayloadApiTest {

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};

    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2}";
    private static final String SECRET = "payload-api-sign-secret";

    private static final PayloadFixtures.Memory MEMORY = PayloadFixtures.memory();
    private static final PayloadFixtures.Failing FAILING = PayloadFixtures.failing();
    private static TestHttp http;
    private static TestHttp failingHttp;

    private static TestHttp over(PayloadService payloads) {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var repo = new DispatchJobRepository(DS, payloads);
        var uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER));
        DeliveryCredentials credentials = job -> new DeliveryCredentials.Resolved(null, SECRET, "", "payload-sa");
        var sign = new DispatchJobApi.SignState(repo,
                new SubscriberDelivery(SubscriberDelivery.defaultClient(), ClientCodeResolver.none()),
                credentials, Clock.systemUTC(),
                new DeliverySigningGuard(new SubscriptionRepository(DS)::findById,
                        new ConnectionRepository(DS)::findById, SigningAccounts.reach(DS)));
        return TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before("/bff/*", auth);
            DispatchJobApi.register(routes, new DispatchJobApi.State(repo, uow));
            DispatchJobApi.registerSign(routes, "/api/dispatch-jobs", sign);
            DebugBff.register(routes, new DebugBff.State(new EventRepository(DS), repo));
        });
    }

    @BeforeAll
    static void start() {
        http = over(MEMORY.service());
        failingHttp = over(FAILING.service());
    }

    @AfterAll
    static void stop() {
        http.close();
        failingHttp.close();
    }

    private static Instant created() {
        return Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MICROS);
    }

    /// A job pointed at a payload row holding `payload`, prepared through the in-memory
    /// store (offloaded when it is long), in `status`.
    private static String job(String payload, String status) {
        Instant at = created();
        PayloadRow row = PayloadFixtures.prepare(MEMORY.service(), null, at, payload);
        PayloadFixtures.insert(DB, row);
        return pointedAt(row.id(), at, status);
    }

    private static String pointedAt(String payloadId, Instant at, String status) {
        String id = seedWriteRow(Seed.of(code("papi")).withCreatedAt(at).withStatus(status));
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.PAYLOAD_ID, payloadId)
                .setNull(MSG_DISPATCH_JOBS.PAYLOAD).where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        return id;
    }

    private static JsonNode json(HttpResponse<String> r) {
        return Json.MAPPER.readTree(r.body());
    }

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    void aReadOfOneJobReturnsThePayloadRowsBytes() {
        String held = job(ODD, "PENDING");
        for (String path : new String[] {"/api/dispatch-jobs/" + held, "/api/dispatch-jobs/" + held + "/raw"}) {
            var r = http.get(path, ANCHOR);
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            assertThat(json(r).get("payload").stringValue()).as("byte for byte, as a string").isEqualTo(ODD);
            assertThat(json(r).has("payloadUnavailable")).isFalse();
        }
    }

    @Test
    void anOffloadedPayloadIsResolvedForOneJobAndNeverForTheDebugList() {
        String big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "papi");
        String id = job(big, "PENDING");

        int before = MEMORY.reads();
        var list = json(http.get("/bff/debug/dispatch-jobs?size=1000", ANCHOR));
        JsonNode row = null;
        for (JsonNode n : list) {
            if (n.get("id").stringValue().equals(id)) row = n;
        }
        assertThat(row).as("listed").isNotNull();
        assertThat(row.get("payloadLength").intValue()).as("the payload row's size").isEqualTo(bytes(big));
        assertThat(MEMORY.reads()).as("the list reads no payload").isEqualTo(before);

        var attempts = http.get("/api/dispatch-jobs/" + id + "/attempts", ANCHOR);
        assertThat(attempts.statusCode()).isEqualTo(200);
        assertThat(MEMORY.reads()).as("the attempts route loads the job, not its payload").isEqualTo(before);

        var r = http.get("/api/dispatch-jobs/" + id, ANCHOR);
        assertThat(json(r).get("payload").stringValue()).isEqualTo(big);
        assertThat(MEMORY.reads()).isEqualTo(before + 1);
    }

    @Test
    void aPayloadThatCannotBeReadAnswers200WithPayloadUnavailable() {
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "papi-fail");
        String id = job(big, "FAILED");
        for (String path : new String[] {"/api/dispatch-jobs/" + id, "/api/dispatch-jobs/" + id + "/raw"}) {
            var r = failingHttp.get(path, ANCHOR);
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            assertThat(json(r).has("payload")).isFalse();
            assertThat(json(r).get("payloadUnavailable").booleanValue()).isTrue();
            assertThat(json(r).get("id").stringValue()).isEqualTo(id);
        }
        // The reload after an operator action is a read of one job too.
        var cancelled = failingHttp.post("/api/dispatch-jobs/" + id + "/cancel", "", ANCHOR);
        assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(200);
        assertThat(json(cancelled).get("status").stringValue()).isEqualTo("CANCELLED");
        assertThat(json(cancelled).get("payloadUnavailable").booleanValue()).isTrue();
    }

    @Test
    void theReloadAfterCompleteResolvesThePayload() {
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "papi-done");
        String id = job(big, "FAILED");
        var r = http.post("/api/dispatch-jobs/" + id + "/complete", "", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("payload").stringValue()).isEqualTo(big);
    }

    @Test
    void signBuildsThePlanOverTheResolvedBytesAndSignsExactlyThem() {
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "papi-sign");
        String id = job(big, "PENDING");
        var r = http.post("/api/dispatch-jobs/" + id + "/sign", "", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        JsonNode plan = json(r);
        assertThat(plan.get("body").stringValue()).as("dataOnly: the payload row's bytes").isEqualTo(big);
        String timestamp = plan.get("headers").get("X-FlowCatalyst-Timestamp").stringValue();
        assertThat(plan.get("headers").get("X-FlowCatalyst-Signature").stringValue())
                .isEqualTo(WebhookSigner.sign(SECRET, timestamp, big.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void signRefusesAPayloadThatIsGoneWith409AndOneItCannotReadWith500() {
        String gone = pointedAt(Tsid.generate(), created(), "PENDING");
        var missing = http.post("/api/dispatch-jobs/" + gone + "/sign", "", ANCHOR);
        assertThat(missing.statusCode()).as(missing.body()).isEqualTo(409);
        assertThat(json(missing).get("error").stringValue()).isEqualTo("PAYLOAD_MISSING");

        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "papi-sign-fail");
        String id = job(big, "PENDING");
        var unavailable = failingHttp.post("/api/dispatch-jobs/" + id + "/sign", "", ANCHOR);
        assertThat(unavailable.statusCode()).as(unavailable.body()).isEqualTo(500);
        assertThat(json(unavailable).get("error").stringValue()).isEqualTo("PAYLOAD_UNAVAILABLE");
    }
}
