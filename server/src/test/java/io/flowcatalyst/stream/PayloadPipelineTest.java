package io.flowcatalyst.stream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.db.generated.tables.records.MsgDispatchJobsRecord;
import io.flowcatalyst.db.generated.tables.records.MsgEventsReadRecord;
import io.flowcatalyst.db.generated.tables.records.MsgEventsRecord;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.processing.ClientCodeResolver;
import io.flowcatalyst.platform.dispatchjob.processing.DeliveryCredentials;
import io.flowcatalyst.platform.dispatchjob.processing.DeliverySigningGuard;
import io.flowcatalyst.platform.dispatchjob.processing.ProcessingApi;
import io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.event.api.EventApi;
import io.flowcatalyst.platform.ingest.api.IngestApi;
import io.flowcatalyst.platform.serviceaccount.SigningAccounts;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures.Store;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.platform.subscription.Subscription;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.router.wire.WebhookSigner;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.DomainEvent;
import io.flowcatalyst.sdk.usecase.EventMetadata;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS_READ;
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;
import static io.flowcatalyst.db.generated.Tables.MSG_SUBSCRIPTIONS;
import static io.flowcatalyst.stream.StreamFixture.DB;
import static io.flowcatalyst.stream.StreamFixture.DS;
import static org.assertj.core.api.Assertions.assertThat;

/// An event from ingest to a subscriber with the writers' switch on and off
/// (payload-store spec, "Writers"; Go `event/api/payload_pipeline_pg_test.go`): the batch
/// route stores the bytes sent, the projection and the fan-out carry the event's
/// `payload_id` (decided by the event row's shape, never the switch), the jobs share the
/// event's payload row, and delivery through the real callback posts exactly those bytes
/// and signs them. A legacy backlog met with the switch on, and the whole pipeline with it
/// off, keep the legacy shape.
class PayloadPipelineTest {

    private static final int BIG_BATCH = 200_000;
    private static final String SECRET = "pipeline-secret-" + StreamFixture.RUN;
    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};
    /// Data JSONB would have changed: keys out of order, spacing, a repeated key and an
    /// integer no double holds.
    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2, \"n\": 123456789012345678901234567890}";
    private static final String ODD_COMPACT = "{\"z\":1,\"a\":[3,1],\"z\":2,\"n\":123456789012345678901234567890}";

    private static HttpServer subscriber;
    private static String subscriberUrl;
    private static HmacTokenVerifier verifier;
    private static final List<AutoCloseable> OPEN = new ArrayList<>();

    /// What the subscriber received, by the job id the delivery names in its header.
    private final Map<String, byte[]> bodies = new ConcurrentHashMap<>();
    private final Map<String, Map<String, String>> headers = new ConcurrentHashMap<>();
    private final List<String> received = java.util.Collections.synchronizedList(new ArrayList<>());

    @BeforeAll
    static void start() throws IOException {
        verifier = HmacTokenVerifier.fromAppKey("pipeline-app-key-" + StreamFixture.RUN);
        subscriber = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        subscriber.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        subscriber.start();
        subscriberUrl = "http://127.0.0.1:" + subscriber.getAddress().getPort() + "/hook";
    }

    @AfterAll
    static void stop() throws Exception {
        for (AutoCloseable c : OPEN) c.close();
        subscriber.stop(0);
    }

    @BeforeEach
    void listen() {
        subscriber.createContext("/hook", this::handle);
    }

    @AfterEach
    void unlisten() {
        subscriber.removeContext("/hook");
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        var h = new ConcurrentHashMap<String, String>();
        exchange.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), v.getFirst()));
        String key = String.valueOf(received.size());
        received.add(key);
        bodies.put(key, body);
        headers.put(key, h);
        exchange.sendResponseHeaders(200, -1);
        exchange.close();
    }

    // ── the servers ─────────────────────────────────────────────────────

    /// The ingest routes and the event reads over `payloads`.
    private static TestHttp api(PayloadService payloads) {
        var subscriptions = new SubscriptionRepository(DS);
        var connections = new ConnectionRepository(DS);
        var eventRepo = new EventRepository(DS, payloads);
        var state = new IngestApi.State(eventRepo, new DispatchJobLifecycle(DS, payloads), new AuditLogRepository(DS),
                new ClientRepository(DS)::findByIdentifier, new ApplicationRepository(DS)::findByCode,
                subscriptions::findById, connections::findById,
                new DeliverySigningGuard(subscriptions::findById, connections::findById, SigningAccounts.reach(DS)));
        var keys = SigningKeys.generateEphemeral();
        var jwt = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(jwt, ClaimsResolver.none(), Authenticator.Config.of(true));
        var http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            IngestApi.register(routes, state);
            EventApi.register(routes, new EventApi.State(eventRepo));
        });
        OPEN.add(http::close);
        return http;
    }

    /// The delivery callback over `payloads`, signing with [#SECRET].
    private static TestHttp processing(PayloadService payloads) {
        DeliveryCredentials credentials = job -> new DeliveryCredentials.Resolved(null, SECRET, "", "pipeline-sa");
        var http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            ProcessingApi.register(routes, new ProcessingApi.State(new DispatchJobRepository(DS, payloads),
                    new DispatchJobLifecycle(DS), verifier,
                    new SubscriberDelivery(SubscriberDelivery.defaultClient(), ClientCodeResolver.none()),
                    credentials, Clock.systemUTC(), payloads));
        });
        OPEN.add(http::close);
        return http;
    }

    // ── the pipeline's steps ────────────────────────────────────────────

    private static String type() {
        return StreamFixture.type("pp" + Tsid.generate().toLowerCase(Locale.ROOT));
    }

    /// An `ACTIVE` platform-wide subscription to `type` delivering to the stand-in subscriber.
    private static String subscription(String type, boolean dataOnly) {
        String id = StreamFixture.subscription("pp" + Tsid.generate().toLowerCase(Locale.ROOT), subscriberUrl,
                DispatchMode.IMMEDIATE, null, type);
        DB.update(MSG_SUBSCRIPTIONS).set(MSG_SUBSCRIPTIONS.DATA_ONLY, dataOnly).where(MSG_SUBSCRIPTIONS.ID.eq(id)).execute();
        return id;
    }

    private static String ingest(TestHttp api, String type, String data) {
        String id = Tsid.generate();
        var r = api.post("/api/events/batch", "{\"items\":[{\"id\":\"" + id + "\",\"type\":\"" + type
                + "\",\"source\":\"s\",\"data\":" + data + "}]}", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(Json.MAPPER.readTree(r.body()).get("results").get(0).get("status").stringValue()).isEqualTo("SUCCESS");
        return id;
    }

    /// Projects until `eventId` is in `msg_events_read`.
    private static MsgEventsReadRecord project(String eventId) {
        var projection = new EventProjection(DS);
        for (int i = 0; i < 20; i++) {
            projection.step(BIG_BATCH);
            var row = DB.fetchOne(MSG_EVENTS_READ, MSG_EVENTS_READ.ID.eq(eventId));
            if (row != null) return row;
        }
        throw new AssertionError("event " + eventId + " was not projected");
    }

    /// Fans out to `subscriptionIds` until `eventId` is claimed; its jobs, by subscription id.
    private static Map<String, MsgDispatchJobsRecord> fanOut(String eventId, String... subscriptionIds) {
        var ids = List.of(subscriptionIds);
        List<Subscription> subs = new SubscriptionRepository(DS).findActiveOrderedById().stream()
                .filter(s -> ids.contains(s.id())).toList();
        var fanOut = new FanOut(DS, () -> subs, Duration.ofSeconds(9999), Clock.systemUTC());
        for (int i = 0; i < 20; i++) {
            fanOut.step(BIG_BATCH);
            var fanned = DB.select(MSG_EVENTS.FANNED_OUT_AT).from(MSG_EVENTS).where(MSG_EVENTS.ID.eq(eventId)).fetchOne();
            if (fanned != null && fanned.value1() != null) break;
        }
        var jobs = new java.util.HashMap<String, MsgDispatchJobsRecord>();
        for (var j : DB.fetch(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.EVENT_ID.eq(eventId))) jobs.put(j.getSubscriptionId(), j);
        assertThat(jobs.keySet()).containsExactlyInAnyOrderElementsOf(ids);
        return jobs;
    }

    /// Delivers `job` through the callback (as the router would, once it holds the message);
    /// what the subscriber received.
    private byte[] deliver(TestHttp processing, MsgDispatchJobsRecord job) {
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.STATUS, "QUEUED").where(MSG_DISPATCH_JOBS.ID.eq(job.getId())).execute();
        int before = received.size();
        HttpResponse<String> r = processing.post("/api/dispatch/process", "{\"messageId\":\"" + job.getId() + "\"}",
                "Authorization", "Bearer " + verifier.sign(job.getId()));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(received).as("one delivery").hasSize(before + 1);
        String key = received.get(before);
        byte[] body = bodies.get(key);
        Map<String, String> h = headers.get(key);
        assertThat(h.get("x-flowcatalyst-signature")).as("the signature verifies over exactly the bytes sent")
                .isEqualTo(WebhookSigner.sign(SECRET, h.get("x-flowcatalyst-timestamp"), body));
        assertThat(DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(job.getId())).getStatus()).isEqualTo("COMPLETED");
        return body;
    }

    private static MsgEventsRecord eventRow(String id) {
        return DB.fetchOne(MSG_EVENTS, MSG_EVENTS.ID.eq(id));
    }

    private static int payloadRowsOf(MsgEventsRecord e) {
        return DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.CREATED_AT.eq(e.getCreatedAt()));
    }

    // ── switch on ───────────────────────────────────────────────────────

    @Test
    void theBytesSentReachTwoSubscribersThroughOnePayloadRow() {
        PayloadService payloads = PayloadFixtures.writes(true, Store.NONE).service();
        var api = api(payloads);
        var processing = processing(payloads);
        String type = type();
        String dataOnly = subscription(type, true);
        String envelope = subscription(type, false);

        String eventId = ingest(api, type, ODD);
        MsgEventsRecord event = eventRow(eventId);
        assertThat(event.getData()).isNull();
        assertThat(event.getPayloadId()).isNotNull();

        MsgEventsReadRecord projected = project(eventId);
        assertThat(projected.getPayloadId()).as("the projection copies payload_id").isEqualTo(event.getPayloadId());
        assertThat(projected.getData()).as("and no data").isNull();
        var read = api.get("/api/events/" + eventId, ANCHOR);
        assertThat(read.statusCode()).as(read.body()).isEqualTo(200);
        assertThat(read.body()).as("the read API returns the bytes sent").contains("\"data\":" + ODD_COMPACT);

        var jobs = fanOut(eventId, dataOnly, envelope);
        for (var job : jobs.values()) {
            assertThat(job.getPayloadId()).as("the event's payload row").isEqualTo(event.getPayloadId());
            assertThat(job.getPayload()).as("no payload of its own").isNull();
            assertThat(job.getCreatedAt()).as("the event's created_at").isEqualTo(event.getCreatedAt());
        }
        assertThat(payloadRowsOf(event)).as("the fan-out writes no payload row").isEqualTo(1);

        byte[] dataOnlyBody = deliver(processing, jobs.get(dataOnly));
        assertThat(new String(dataOnlyBody, StandardCharsets.UTF_8)).as("exactly the producer's bytes").isEqualTo(ODD);

        JsonNode env = Json.MAPPER.readTree(deliver(processing, jobs.get(envelope)));
        assertThat(env.get("id").stringValue()).isEqualTo(jobs.get(envelope).getId());
        assertThat(env.get("type").stringValue()).isEqualTo(type);
        assertThat(env.get("data")).as("the envelope's data parsed from the payload row")
                .isEqualTo(Json.MAPPER.readTree(ODD));
    }

    @Test
    void anOffloadedPayloadIsResolvedForEachJobAndSentByteForByte() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, 2048, 64 * 1024, 5_000_000);
        var api = api(writes.service());
        var processing = processing(writes.service());
        String type = type();
        String a = subscription(type, true);
        String b = subscription(type, true);
        String big = PayloadFixtures.oddJson(6000, "pipe");

        String eventId = ingest(api, type, big);
        assertThat(writes.puts()).isEqualTo(1);
        var jobs = fanOut(eventId, a, b);
        int reads = writes.reads();

        assertThat(deliver(processing, jobs.get(a))).isEqualTo(big.getBytes(StandardCharsets.UTF_8));
        assertThat(deliver(processing, jobs.get(b))).isEqualTo(big.getBytes(StandardCharsets.UTF_8));
        assertThat(writes.reads()).as("each delivery read the store (no cache here)").isEqualTo(reads + 2);
    }

    /// The platform's own event with no data, with the switch on and off: its subscriber
    /// receives `{}` either way.
    @Test
    void anEventWithNoDataDeliversWhatItAlwaysHas() {
        for (boolean on : new boolean[] {true, false}) {
            PayloadService payloads = PayloadFixtures.writes(on, Store.NONE).service();
            var processing = processing(payloads);
            String type = type();
            String sub = subscription(type, true);
            var uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER, payloads));
            var metadata = new EventMetadata(Tsid.generate(), EventMetadata.SPEC_VERSION, "platform:admin", type,
                    "platform.thing.1", Instant.now(), null, null, "prn_test", UUID.randomUUID().toString(), null);
            String eventId = uow.emitEvent(new NoData(metadata), "cmd").eventId();
            assertThat(eventRow(eventId).getPayloadId() != null).as("the shape follows the switch").isEqualTo(on);

            var jobs = fanOut(eventId, sub);
            assertThat(new String(deliver(processing, jobs.get(sub)), StandardCharsets.UTF_8))
                    .as("switch " + (on ? "on" : "off")).isEqualTo("{}");
        }
    }

    record NoData(EventMetadata metadata) implements DomainEvent {
        @Override
        public Object data() {
            return null;
        }
    }

    /// A legacy event left unprojected and unfanned when the switch is turned on is
    /// projected and fanned out the legacy way: the shape is the row's, not the switch's.
    @Test
    void aLegacyBacklogIsProjectedAndFannedOutTheLegacyWayWithTheSwitchOn() {
        PayloadService payloads = PayloadFixtures.writes(true, Store.NONE).service();
        var processing = processing(payloads);
        String type = type();
        String sub = subscription(type, true);
        Instant at = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MICROS);
        String eventId = StreamFixture.event(type, "s", null, "{\"legacy\": [1, 2]}", null, null, null, at);
        String withoutData = StreamFixture.event(type, "s", null, null, null, null, null, at);

        MsgEventsReadRecord projected = project(eventId);
        assertThat(projected.getPayloadId()).isNull();
        assertThat(projected.getData()).isEqualTo("{\"legacy\": [1, 2]}");

        var job = fanOut(eventId, sub).get(sub);
        assertThat(job.getPayloadId()).isNull();
        assertThat(job.getPayload()).isEqualTo("{\"legacy\": [1, 2]}");
        assertThat(new String(deliver(processing, job), StandardCharsets.UTF_8)).isEqualTo("{\"legacy\": [1, 2]}");

        var none = fanOut(withoutData, sub).get(sub);
        assertThat(none.getPayload()).as("a legacy event with no data: the literal null, as before").isEqualTo("null");
        assertThat(none.getPayloadId()).isNull();
    }

    // ── switch off ──────────────────────────────────────────────────────

    @Test
    void withTheSwitchOffIngestProjectionAndFanOutWriteTheLegacyShapeAndNoPayloadRow() {
        PayloadService payloads = PayloadFixtures.writes(false, Store.NONE).service();
        var api = api(payloads);
        var processing = processing(payloads);
        String type = type();
        String sub = subscription(type, true);

        String eventId = ingest(api, type, ODD);
        MsgEventsRecord event = eventRow(eventId);
        assertThat(event.getPayloadId()).isNull();
        assertThat(event.getData()).isNotNull();

        MsgEventsReadRecord projected = project(eventId);
        assertThat(projected.getPayloadId()).isNull();
        assertThat(Json.MAPPER.readTree(projected.getData())).isEqualTo(Json.MAPPER.readTree(ODD));

        var job = fanOut(eventId, sub).get(sub);
        assertThat(job.getPayloadId()).isNull();
        assertThat(job.getPayload()).as("the JSONB rendering, as before").isEqualTo(event.getData().data());
        assertThat(payloadRowsOf(event)).isZero();
        assertThat(new String(deliver(processing, job), StandardCharsets.UTF_8)).isEqualTo(event.getData().data());
    }
}
