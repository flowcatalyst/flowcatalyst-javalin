package io.flowcatalyst.platform.ingest.api;

import io.flowcatalyst.db.generated.tables.records.MsgDispatchJobsRecord;
import io.flowcatalyst.db.generated.tables.records.MsgEventsRecord;
import io.flowcatalyst.db.generated.tables.records.MsgPayloadsRecord;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.processing.DeliverySigningGuard;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.serviceaccount.SigningAccounts;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadConfig;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures.Store;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;
import static org.assertj.core.api.Assertions.assertThat;

/// The request caps of the ingest routes and the largest payload, whatever the writers'
/// switch says (payload-store spec, "Request caps"; `docs/spec/sdk-ingest.md` §2.2; Go
/// `event/api/request_caps_pg_test.go`), end to end through the listener: a batch route takes
/// a body up to the batch cap, a single route up to twice the largest payload plus 64 KiB, a
/// larger body is 413 `BODY_TOO_LARGE`, and an item larger than the largest payload is
/// `PAYLOAD_TOO_LARGE` in its own slot (the rest stored) or the single route's 400.
class IngestRequestCapsTest {

    private static final DataSource DS = TestPg.dataSource();
    private static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(Locale.ROOT);

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};

    /// The listener's default body limit, which every route without a cap of its own keeps.
    private static final long DEFAULT_LIMIT = 1_000_000;
    private static final int INLINE_MAX = (int) PayloadConfig.DEFAULT_INLINE_MAX_BYTES; // 1 MiB
    private static final int OFFLOAD_MAX = (int) PayloadConfig.DEFAULT_MAX_BYTES; // 5 MB

    private static final List<TestHttp> OPEN = new ArrayList<>();

    /// The ingest routes over `payloads`, with the SPA's batch mount beside them.
    private static TestHttp server(PayloadService payloads) {
        var subscriptions = new SubscriptionRepository(DS);
        var connections = new ConnectionRepository(DS);
        var state = new IngestApi.State(new EventRepository(DS, payloads), new DispatchJobLifecycle(DS, payloads),
                new AuditLogRepository(DS), new ClientRepository(DS)::findByIdentifier,
                new ApplicationRepository(DS)::findByCode, subscriptions::findById, connections::findById,
                new DeliverySigningGuard(subscriptions::findById, connections::findById, SigningAccounts.reach(DS)));
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before("/bff/*", auth);
            IngestApi.register(routes, state);
            IngestApi.registerEventsBatchAt(routes, "/bff/events/batch", state);
        });
        OPEN.add(http);
        return http;
    }

    @AfterAll
    static void stop() {
        OPEN.forEach(TestHttp::close);
    }

    // ── helpers ─────────────────────────────────────────────────────────

    /// A JSON object of exactly `bytes` bytes that needs no escaping inside a JSON string
    /// beyond its four quotes.
    private static String jsonOf(int bytes, char fill) {
        String head = "{\"s\":\"";
        String tail = "\"}";
        return head + String.valueOf(fill).repeat(bytes - head.length() - tail.length()) + tail;
    }

    private static String type(String tag) {
        return "rc" + RUN + tag + Tsid.generate().toLowerCase(Locale.ROOT) + ":orders:order:made";
    }

    private static String jobCode(String tag) {
        return "rj" + RUN + tag + Tsid.generate().toLowerCase(Locale.ROOT) + ":billing:invoice:sync";
    }

    private static String eventItem(String id, String type, String data) {
        return "{\"id\":\"" + id + "\",\"type\":\"" + type + "\",\"source\":\"s\",\"data\":" + data + "}";
    }

    private static String batchOf(String... items) {
        return "{\"items\":[" + String.join(",", items) + "]}";
    }

    private static String singleEvent(String type, String data) {
        return "{\"eventType\":\"" + type + "\",\"source\":\"s\",\"data\":" + data + "}";
    }

    private static String jobItem(String code, String payload) {
        return "{\"code\":\"" + code + "\",\"targetUrl\":\"https://target.test/hook\",\"serviceAccountId\":\"sa\",\"payload\":"
                + Json.write(payload) + "}";
    }

    private static JsonNode json(HttpResponse<String> r) {
        return Json.MAPPER.readTree(r.body());
    }

    private static JsonNode slot(HttpResponse<String> r, int i) {
        return json(r).get("results").get(i);
    }

    private static MsgEventsRecord event(String id) {
        return DB.fetchOne(MSG_EVENTS, MSG_EVENTS.ID.eq(id));
    }

    private static MsgDispatchJobsRecord job(String id) {
        return DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id));
    }

    private static MsgPayloadsRecord payloadOf(MsgEventsRecord e) {
        return DB.fetchOne(MSG_PAYLOADS, MSG_PAYLOADS.ID.eq(e.getPayloadId()).and(MSG_PAYLOADS.CREATED_AT.eq(e.getCreatedAt())));
    }

    /// Asserts the 413 the listener answers for a body over `limit`, in the platform's envelope.
    private static void assertBodyTooLarge(HttpResponse<String> r, long limit) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(413);
        assertThat(json(r).get("error").stringValue()).isEqualTo("BODY_TOO_LARGE");
        assertThat(json(r).get("message").stringValue()).isEqualTo("request body is too large limit=" + limit + " bytes");
    }

    // ── the switch off: the inline maximum, 1 MiB ───────────────────────

    /// Several events at the largest payload in one batch: well over the listener's default
    /// limit, under the batch cap, every one stored; one byte more is refused in its own
    /// slot, and nothing is written for it. Mutants: no cap on the batch route (413); no
    /// check with the switch off (the oversized event is stored).
    @Test
    void switchOffABatchTakesSeveralLargestPayloadsAndRefusesALargerOneInItsSlot() {
        var http = server(PayloadFixtures.writes(false, Store.NONE).service());
        String type = type("offbatch");
        String a = Tsid.generate();
        String b = Tsid.generate();
        String c = Tsid.generate();
        String over = Tsid.generate();
        String body = batchOf(eventItem(a, type, jsonOf(INLINE_MAX, 'a')), eventItem(b, type, jsonOf(INLINE_MAX, 'b')),
                eventItem(over, type, jsonOf(INLINE_MAX + 1, 'o')), eventItem(c, type, jsonOf(INLINE_MAX, 'c')));
        assertThat(body.length()).isGreaterThan(4 * INLINE_MAX);

        var r = http.post("/api/events/batch", body, ANCHOR);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 1).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 2).get("id").stringValue()).isEqualTo(over);
        assertThat(slot(r, 2).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 2).get("error").stringValue())
                .isEqualTo("PAYLOAD_TOO_LARGE: " + (INLINE_MAX + 1) + " bytes, the largest accepted is " + INLINE_MAX);
        assertThat(slot(r, 3).get("status").stringValue()).isEqualTo("SUCCESS");
        for (String id : List.of(a, b, c)) {
            MsgEventsRecord row = event(id);
            assertThat(row).as(id).isNotNull();
            assertThat(row.getPayloadId()).as("the switch off writes the legacy shape").isNull();
            assertThat(row.getData().data()).hasSizeGreaterThan(INLINE_MAX - 10);
        }
        assertThat(event(over)).as("nothing is written for the refused event").isNull();
    }

    /// The SPA's mount of the same handler takes the same cap.
    @Test
    void theBffBatchMountTakesTheBatchCap() {
        var http = server(PayloadFixtures.writes(false, Store.NONE).service());
        String type = type("bff");
        String a = Tsid.generate();
        String b = Tsid.generate();

        var r = http.post("/bff/events/batch", batchOf(eventItem(a, type, jsonOf(INLINE_MAX, 'a')),
                eventItem(b, type, jsonOf(INLINE_MAX, 'b'))), ANCHOR);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(event(a)).isNotNull();
        assertThat(event(b)).isNotNull();
    }

    /// A single event at the largest payload is a body over the listener's default limit and
    /// is stored; one byte more is 400 `PAYLOAD_TOO_LARGE`; a body over twice the largest plus
    /// 64 KiB is 413 naming that cap.
    @Test
    void switchOffTheSingleEventRouteTakesTheLargestPayloadAndNoMore() {
        var http = server(PayloadFixtures.writes(false, Store.NONE).service());
        String type = type("offsingle");
        String atLimit = singleEvent(type, jsonOf(INLINE_MAX, 'a'));
        assertThat((long) atLimit.length()).isGreaterThan(DEFAULT_LIMIT);

        var ok = http.post("/api/events", atLimit, ANCHOR);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
        assertThat(event(json(ok).get("event").get("id").stringValue())).isNotNull();

        String refusedType = type("offsinglerefused");
        var tooLarge = http.post("/api/events", singleEvent(refusedType, jsonOf(INLINE_MAX + 1, 'o')), ANCHOR);
        assertThat(tooLarge.statusCode()).as(tooLarge.body()).isEqualTo(400);
        assertThat(json(tooLarge).get("error").stringValue()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(DB.fetchCount(MSG_EVENTS, MSG_EVENTS.TYPE.eq(refusedType))).isZero();

        long cap = 2L * INLINE_MAX + PayloadConfig.PAYLOAD_REQUEST_OVERHEAD;
        assertThat(cap).isEqualTo(2_162_688);
        assertBodyTooLarge(http.post("/api/events", singleEvent(refusedType, jsonOf((int) cap, 'x')), ANCHOR), cap);
    }

    /// The job routes: a single job at the largest payload is stored, one byte more is 400;
    /// a batch of jobs at the largest payload is stored with a larger one refused in its slot.
    @Test
    void switchOffTheJobRoutesHoldEachPayloadToTheLargest() {
        var http = server(PayloadFixtures.writes(false, Store.NONE).service());
        String code = jobCode("off");

        var ok = http.post("/api/dispatch-jobs", jobItem(code, jsonOf(INLINE_MAX, 'j')), ANCHOR);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
        assertThat(job(json(ok).get("id").stringValue()).getPayload()).hasSize(INLINE_MAX);

        var tooLarge = http.post("/api/dispatch-jobs", jobItem(code, jsonOf(INLINE_MAX + 1, 'k')), ANCHOR);
        assertThat(tooLarge.statusCode()).as(tooLarge.body()).isEqualTo(400);
        assertThat(json(tooLarge).get("error").stringValue()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertBodyTooLarge(http.post("/api/dispatch-jobs", jobItem(code, jsonOf(2_162_688, 'k')), ANCHOR), 2_162_688);

        var r = http.post("/api/dispatch-jobs/batch", batchOf(jobItem(code, jsonOf(INLINE_MAX, 'a')),
                jobItem(code, jsonOf(INLINE_MAX + 1, 'o')), jobItem(code, jsonOf(INLINE_MAX, 'b'))), ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 1).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 1).get("error").stringValue()).startsWith("PAYLOAD_TOO_LARGE: " + (INLINE_MAX + 1) + " bytes");
        assertThat(slot(r, 2).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.CODE.eq(code)))
                .as("the single job and the two batch jobs; never the refused ones").isEqualTo(3);
    }

    // ── the batch cap is the one configured ─────────────────────────────

    /// With `FC_INGEST_BATCH_MAX_BYTES` at 3 MiB, the batch routes take a body up to it and
    /// refuse one byte more with 413 naming it. Mutant: the routes read the default cap.
    @Test
    void theBatchRoutesTakeTheConfiguredCap() {
        long cap = 3L << 20;
        var http = server(PayloadFixtures.writes(false, Store.NONE, cap).service());
        String type = type("cap");
        String fits = batchOf(eventItem(Tsid.generate(), type, jsonOf(INLINE_MAX, 'a')),
                eventItem(Tsid.generate(), type, jsonOf(INLINE_MAX, 'b')),
                eventItem(Tsid.generate(), type, jsonOf((int) (cap - 2L * INLINE_MAX - 400), 'c')));
        assertThat((long) fits.length()).isBetween(cap - 400, cap);

        var ok = http.post("/api/events/batch", fits, ANCHOR);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);

        String over = batchOf(eventItem(Tsid.generate(), type, jsonOf((int) cap, 'x')));
        assertBodyTooLarge(http.post("/api/events/batch", over, ANCHOR), cap);
        assertBodyTooLarge(http.post("/bff/events/batch", over, ANCHOR), cap);
        assertBodyTooLarge(http.post("/api/dispatch-jobs/batch", batchOf(jobItem(jobCode("cap"), jsonOf((int) cap, 'y'))),
                ANCHOR), cap);
    }

    /// The default batch cap is 16 MiB.
    @Test
    void theDefaultBatchCapIsSixteenMebibytes() {
        var http = server(PayloadFixtures.writes(false, Store.NONE).service());
        long cap = PayloadConfig.DEFAULT_INGEST_BATCH_MAX_BYTES;
        assertThat(cap).isEqualTo(16L << 20);

        assertBodyTooLarge(http.post("/api/events/batch", batchOf(eventItem(Tsid.generate(), type("sixteen"),
                jsonOf((int) cap, 'x'))), ANCHOR), cap);
    }

    /// A route that takes no payload keeps the listener's default limit.
    @Test
    void theAuditRouteKeepsTheDefaultLimit() {
        var http = server(PayloadFixtures.writes(false, Store.NONE).service());
        String item = "{\"entityType\":\"X\",\"entityId\":\"1\",\"operation\":\"Op\",\"principalId\":\"p\",\"operationData\":"
                + jsonOf((int) DEFAULT_LIMIT, 'z') + "}";

        assertBodyTooLarge(http.post("/api/audit-logs/batch", batchOf(item), ANCHOR), DEFAULT_LIMIT);
    }

    // ── the switch on, a store, offloading: 5 MB ────────────────────────

    /// With payloads offloaded the largest is `FC_PAYLOAD_MAX_BYTES`: a single event and a
    /// single job of 5 MB are stored (offloaded), one byte more is 400; a batch of several
    /// large payloads is stored with a larger one refused in its slot.
    @Test
    void switchOnWithAStoreTheLargestIsTheOffloadingMaximum() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY);
        var http = server(writes.service());
        String type = type("on");

        var ok = http.post("/api/events", singleEvent(type, jsonOf(OFFLOAD_MAX, 'a')), ANCHOR);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
        MsgPayloadsRecord stored = payloadOf(event(json(ok).get("event").get("id").stringValue()));
        assertThat(stored.getRef()).as("offloaded").startsWith("v1:");
        assertThat(stored.getSize()).isEqualTo(OFFLOAD_MAX);

        var tooLarge = http.post("/api/events", singleEvent(type, jsonOf(OFFLOAD_MAX + 1, 'o')), ANCHOR);
        assertThat(tooLarge.statusCode()).as(tooLarge.body()).isEqualTo(400);
        assertThat(json(tooLarge).get("error").stringValue()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(json(tooLarge).get("message").stringValue())
                .isEqualTo((OFFLOAD_MAX + 1) + " bytes, the largest accepted is " + OFFLOAD_MAX);

        String code = jobCode("on");
        var job = http.post("/api/dispatch-jobs", jobItem(code, jsonOf(OFFLOAD_MAX, 'j')), ANCHOR);
        assertThat(job.statusCode()).as(job.body()).isEqualTo(201);
        assertThat(job(json(job).get("id").stringValue()).getPayloadId()).isNotNull();

        String a = Tsid.generate();
        String over = Tsid.generate();
        String b = Tsid.generate();
        var r = http.post("/api/events/batch", batchOf(eventItem(a, type, jsonOf(3_000_000, 'a')),
                eventItem(over, type, jsonOf(OFFLOAD_MAX + 1, 'o')), eventItem(b, type, jsonOf(3_000_000, 'b'))), ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 1).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 1).get("error").stringValue()).startsWith("PAYLOAD_TOO_LARGE: ");
        assertThat(slot(r, 2).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(payloadOf(event(a)).getSize()).isEqualTo(3_000_000);
        assertThat(payloadOf(event(b)).getSize()).isEqualTo(3_000_000);
        assertThat(event(over)).isNull();
    }

    /// The switch on with no store keeps every payload in the database: the largest is the
    /// inline maximum, refused before the payload service is asked.
    @Test
    void switchOnWithoutAStoreTheLargestIsTheInlineMaximum() {
        var http = server(PayloadFixtures.writes(true, Store.NONE).service());
        String type = type("onnostore");

        var r = http.post("/api/events", singleEvent(type, jsonOf(INLINE_MAX + 1, 'o')), ANCHOR);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(json(r).get("message").stringValue())
                .isEqualTo((INLINE_MAX + 1) + " bytes, the largest accepted is " + INLINE_MAX);
    }
}
