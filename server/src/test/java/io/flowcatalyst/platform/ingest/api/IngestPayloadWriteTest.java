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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;
import static org.assertj.core.api.Assertions.assertThat;

/// The ingest routes with the writers' switch on and off (payload-store spec, "Writers";
/// `docs/spec/sdk-ingest.md` §2.1; Go `event/api/payload_pipeline_pg_test.go` and
/// `dispatchjob/payload_write_pg_test.go`), end to end through the listener: each event's
/// data is stored as the bytes sent, each refusal answers in its own slot (or as the
/// single route's status), and a job whose idempotency key is held leaves no payload row.
class IngestPayloadWriteTest {

    private static final DataSource DS = TestPg.dataSource();
    private static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(Locale.ROOT);

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};

    /// Data JSONB would have changed: keys out of order, spacing, a repeated key and an
    /// integer no double holds.
    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2, \"n\": 123456789012345678901234567890}";

    private static final List<TestHttp> OPEN = new ArrayList<>();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    /// The ingest routes over `payloads` (events, jobs and the payload service).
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
            IngestApi.register(routes, state);
        });
        OPEN.add(http);
        return http;
    }

    @AfterAll
    static void stop() {
        OPEN.forEach(TestHttp::close);
        CLIENT.close();
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private static String type(String tag) {
        return "pw" + RUN + tag + Tsid.generate().toLowerCase(Locale.ROOT) + ":orders:order:made";
    }

    /// Posts `body`'s bytes as they are (which a `String` cannot always hold).
    private static HttpResponse<String> postBytes(TestHttp http, String path, byte[] body) {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + http.port() + path))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .header("Content-Type", "application/json")
                .headers(ANCHOR);
        try {
            return CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /// Bytes from parts that are text or raw bytes.
    private static byte[] bytes(Object... parts) {
        var out = new ByteArrayOutputStream();
        for (Object p : parts) {
            out.writeBytes(p instanceof byte[] b ? b : p.toString().getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    /// A string holding an overlong NUL (C0 80): JSON the platform's mapper reads, bytes
    /// that are not UTF-8.
    private static final byte[] NOT_TEXT_DATA = {'{', '"', 'k', '"', ':', '"', (byte) 0xC0, (byte) 0x80, '"', '}'};

    private static String item(String id, String type, String data) {
        return "{\"id\":\"" + id + "\",\"type\":\"" + type + "\",\"source\":\"s\",\"data\":" + data + "}";
    }

    private static String clientItem(String id, String type, String clientId, String data) {
        return "{\"id\":\"" + id + "\",\"type\":\"" + type + "\",\"source\":\"s\",\"clientId\":\"" + clientId
                + "\",\"data\":" + data + "}";
    }

    private static HttpResponse<String> batch(TestHttp http, String... items) {
        return http.post("/api/events/batch", "{\"items\":[" + String.join(",", items) + "]}", ANCHOR);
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

    private static MsgPayloadsRecord payloadOf(MsgEventsRecord e) {
        return DB.fetchOne(MSG_PAYLOADS, MSG_PAYLOADS.ID.eq(e.getPayloadId()).and(MSG_PAYLOADS.CREATED_AT.eq(e.getCreatedAt())));
    }

    private static MsgDispatchJobsRecord job(String id) {
        return DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id));
    }

    private static MsgPayloadsRecord payloadOf(MsgDispatchJobsRecord j) {
        return DB.fetchOne(MSG_PAYLOADS, MSG_PAYLOADS.ID.eq(j.getPayloadId()).and(MSG_PAYLOADS.CREATED_AT.eq(j.getCreatedAt())));
    }

    private static int payloadRowsHolding(String marker) {
        return DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.DATA.contains(marker));
    }

    private static int payloadRowsReferencing(String segmentKey) {
        return DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.REF.startsWith("v1:" + segmentKey + ":"));
    }

    private static String big(int bytes, String seed) {
        return PayloadFixtures.oddJson(bytes, seed);
    }

    /// A JSON string literal holding `text`.
    private static String quoted(String text) {
        return Json.write(text);
    }

    // ── event batch, switch on ──────────────────────────────────────────

    @Test
    void eachEventsDataIsStoredAsTheBytesSentAndTheEventsDataColumnIsNull() {
        var http = server(PayloadFixtures.writes(true, Store.NONE).service());
        String type = type("exact");
        String odd = Tsid.generate();
        String encoded = Tsid.generate();

        var r = batch(http, item(odd, type, ODD), item(encoded, type, quoted(" {\"b\": 1,\"a\":2} ")));

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        MsgEventsRecord row = event(odd);
        assertThat(row.getData()).as("msg_events.data").isNull();
        assertThat(payloadOf(row).getData()).as("the bytes sent").isEqualTo(ODD);
        assertThat(payloadOf(event(encoded)).getData()).as("an encoded value: its own text, unwrapped")
                .isEqualTo("{\"b\": 1,\"a\":2}");
    }

    @Test
    void offloadedDataWritesOneSegmentPerClientOfTheBatch() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, 2048, 64 * 1024, 5_000_000);
        var http = server(writes.service());
        String type = type("offload");
        String a1 = Tsid.generate();
        String b1 = Tsid.generate();
        String a2 = Tsid.generate();
        String small = Tsid.generate();
        String bigB = big(5000, "b1");

        var r = batch(http, clientItem(a1, type, "cli_" + RUN + "a", big(3000, "a1")),
                clientItem(b1, type, "cli_" + RUN + "b", bigB),
                clientItem(a2, type, "cli_" + RUN + "a", big(4000, "a2")),
                clientItem(small, type, "cli_" + RUN + "a", "{\"s\":1}"));

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(writes.puts()).as("one store write per client per batch").isEqualTo(2);
        String refA1 = payloadOf(event(a1)).getRef();
        String refA2 = payloadOf(event(a2)).getRef();
        MsgPayloadsRecord pb = payloadOf(event(b1));
        assertThat(refA1.split(":")[1]).isEqualTo(refA2.split(":")[1]).startsWith("v1/cli_" + RUN + "a/");
        assertThat(pb.getRef()).startsWith("v1:v1/cli_" + RUN + "b/");
        assertThat(pb.getData()).isNull();
        assertThat(pb.getSize()).isEqualTo(bigB.length());
        assertThat(payloadOf(event(small)).getData()).isEqualTo("{\"s\":1}");
    }

    @Test
    void aStoreThatCannotBeWrittenKeepsWhatFitsAndGivesTheRestARetryableSlot() {
        var writes = PayloadFixtures.writes(true, Store.FAILING, 2048, 8192, 65_536);
        var http = server(writes.service());
        String type = type("down");
        String fits = Tsid.generate();
        String tooBig = Tsid.generate();
        String small = Tsid.generate();
        String fitsData = big(4000, "fits");

        var r = batch(http, item(fits, type, fitsData), item(tooBig, type, big(10_000, "big")), item(small, type, "{}"));

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 1).get("id").stringValue()).isEqualTo(tooBig);
        assertThat(slot(r, 1).get("status").stringValue()).as("retried by an outbox processor").isEqualTo("INTERNAL_ERROR");
        assertThat(slot(r, 1).get("error").stringValue()).startsWith("PAYLOAD_STORE_UNAVAILABLE: ");
        assertThat(slot(r, 2).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(writes.puts()).isEqualTo(1);
        assertThat(payloadOf(event(fits)).getData()).as("kept in the database").isEqualTo(fitsData);
        assertThat(event(tooBig)).isNull();
        assertThat(event(small)).isNotNull();
    }

    @Test
    void tooLargeAndNotTextAnswerInTheirOwnSlotsAndTheOtherItemsAreStored() {
        var http = server(PayloadFixtures.writes(true, Store.NONE, 0, 256, 256).service());
        String type = type("slots");
        String ok1 = Tsid.generate();
        String tooLarge = Tsid.generate();
        String notText = Tsid.generate();
        String noType = Tsid.generate();
        String ok2 = Tsid.generate();

        byte[] body = bytes("{\"items\":[", item(ok1, type, "{\"one\":1}"), ",", item(tooLarge, type, big(300, "tl")),
                ",{\"id\":\"" + notText + "\",\"type\":\"" + type + "\",\"source\":\"s\",\"data\":", NOT_TEXT_DATA, "},",
                "{\"id\":\"" + noType + "\",\"source\":\"s\",\"data\":{}},", item(ok2, type, "{\"two\":2}"), "]}");
        var r = postBytes(http, "/api/events/batch", body);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("results")).hasSize(5);
        assertThat(slot(r, 0).get("id").stringValue()).isEqualTo(ok1);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 1).get("id").stringValue()).isEqualTo(tooLarge);
        assertThat(slot(r, 1).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 1).get("error").stringValue()).startsWith("PAYLOAD_TOO_LARGE: ");
        assertThat(slot(r, 2).get("id").stringValue()).isEqualTo(notText);
        assertThat(slot(r, 2).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 2).get("error").stringValue()).startsWith("PAYLOAD_NOT_TEXT: ");
        assertThat(slot(r, 3).get("error").stringValue()).isEqualTo("type is required");
        assertThat(slot(r, 4).get("id").stringValue()).isEqualTo(ok2);
        assertThat(slot(r, 4).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(payloadOf(event(ok1)).getData()).isEqualTo("{\"one\":1}");
        assertThat(payloadOf(event(ok2)).getData()).isEqualTo("{\"two\":2}");
        assertThat(event(tooLarge)).isNull();
        assertThat(event(notText)).isNull();
    }

    // ── single event route ──────────────────────────────────────────────

    private static String single(String type, String data) {
        return "{\"eventType\":\"" + type + "\",\"source\":\"s\",\"data\":" + data + "}";
    }

    private static int eventsOf(String type) {
        return DB.fetchCount(MSG_EVENTS, MSG_EVENTS.TYPE.eq(type));
    }

    @Test
    void theSingleRouteStoresTheBytesSentAndAnswersARefusalWithItsStatus() {
        var http = server(PayloadFixtures.writes(true, Store.NONE, 0, 256, 256).service());
        String type = type("single");
        var ok = http.post("/api/events", single(type, ODD), ANCHOR);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(201);
        assertThat(payloadOf(event(json(ok).get("event").get("id").stringValue())).getData()).isEqualTo(ODD);

        String refusedType = type("singlerefused");
        var tooLarge = http.post("/api/events", single(refusedType, big(300, "s")), ANCHOR);
        assertThat(tooLarge.statusCode()).isEqualTo(400);
        assertThat(json(tooLarge).get("error").stringValue()).isEqualTo("PAYLOAD_TOO_LARGE");

        var notText = postBytes(http, "/api/events", bytes("{\"eventType\":\"" + refusedType + "\",\"source\":\"s\",\"data\":",
                NOT_TEXT_DATA, "}"));
        assertThat(notText.statusCode()).as(notText.body()).isEqualTo(400);
        assertThat(json(notText).get("error").stringValue()).isEqualTo("PAYLOAD_NOT_TEXT");

        var down = server(PayloadFixtures.writes(true, Store.FAILING, 2048, 4096, 65_536).service());
        var unavailable = down.post("/api/events", single(refusedType, big(6000, "s")), ANCHOR);
        assertThat(unavailable.statusCode()).isEqualTo(503);
        assertThat(json(unavailable).get("error").stringValue()).isEqualTo("PAYLOAD_STORE_UNAVAILABLE");

        assertThat(eventsOf(refusedType)).as("nothing written for a refusal").isZero();
    }

    // ── dispatch jobs, switch on ────────────────────────────────────────

    private String jobItem(String code, String payload, String extra) {
        return "{\"code\":\"" + code + "\",\"targetUrl\":\"https://target.test/hook\""
                + (payload == null ? "" : ",\"payload\":" + quoted(payload)) + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private static String jobCode(String tag) {
        return "pj" + RUN + tag + Tsid.generate().toLowerCase(Locale.ROOT) + ":billing:invoice:sync";
    }

    @Test
    void aDirectJobGetsAPayloadRowOfItsOwnUnderItsCreatedAt() {
        var http = server(PayloadFixtures.writes(true, Store.NONE).service());
        String code = jobCode("single");
        var r = http.post("/api/dispatch-jobs", jobItem(code, ODD, "\"serviceAccountId\":\"sa\""), ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);

        MsgDispatchJobsRecord row = job(json(r).get("id").stringValue());
        assertThat(row.getPayload()).as("the payload column is NULL in the new shape").isNull();
        MsgPayloadsRecord p = payloadOf(row);
        assertThat(p).as("found by (payload_id, the job's created_at)").isNotNull();
        assertThat(p.getData()).isEqualTo(ODD);
        assertThat(p.getSize()).isEqualTo(ODD.length());
    }

    @Test
    void theJobBatchAnswersRefusalsInTheirSlotsAndAJobWithNoPayloadGetsNoRow() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, 2048, 8192, 16_384);
        var http = server(writes.service());
        String code = jobCode("batch");
        String bigPayload = big(5000, "jb");

        var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + String.join(",",
                jobItem(code, bigPayload, ""),
                jobItem(code, big(20_000, "tl"), ""),
                jobItem(code, null, ""),
                jobItem(code, "{\"k\":\"" + (char) 0 + "\"}", ""), // a NUL: sent escaped, decoded to the byte
                jobItem(code, "{\"small\":1}", "")) + "]}", ANCHOR);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 1).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 1).get("error").stringValue()).startsWith("PAYLOAD_TOO_LARGE: ");
        assertThat(slot(r, 2).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 3).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 3).get("error").stringValue()).startsWith("PAYLOAD_NOT_TEXT: ");
        assertThat(slot(r, 4).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.CODE.eq(code))).as("the refused are not created").isEqualTo(3);

        MsgDispatchJobsRecord offloaded = job(slot(r, 0).get("id").stringValue());
        assertThat(offloaded.getPayload()).isNull();
        assertThat(payloadOf(offloaded).getRef()).startsWith("v1:v1/_/");
        assertThat(payloadOf(offloaded).getSize()).isEqualTo(bigPayload.length());
        assertThat(writes.puts()).isEqualTo(1);

        MsgDispatchJobsRecord none = job(slot(r, 2).get("id").stringValue());
        assertThat(none.getPayload()).isNull();
        assertThat(none.getPayloadId()).as("no payload: no payload row, as before").isNull();

        assertThat(payloadOf(job(slot(r, 4).get("id").stringValue())).getData()).isEqualTo("{\"small\":1}");
    }

    @Test
    void aJobWhoseIdempotencyKeyIsHeldLeavesNoPayloadRowAndReferencesNoSegment() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, 2048, 64 * 1024, 5_000_000);
        var http = server(writes.service());
        String code = jobCode("idem");
        String key = "idem-" + Tsid.generate();
        String keyed = "\"idempotencyKey\":\"" + key + "\",\"serviceAccountId\":\"sa\"";

        var first = http.post("/api/dispatch-jobs", jobItem(code, big(5000, "first"), keyed), ANCHOR);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        String firstId = json(first).get("id").stringValue();
        assertThat(writes.keys()).hasSize(1);
        String firstSegment = writes.keys().getFirst();

        var repeat = http.post("/api/dispatch-jobs", jobItem(code, big(5000, "repeat"), keyed), ANCHOR);

        assertThat(repeat.statusCode()).isEqualTo(201);
        assertThat(json(repeat).get("id").stringValue()).as("the job holding the key").isEqualTo(firstId);
        assertThat(writes.puts()).as("the repeat's segment was written before the key was checked").isEqualTo(2);
        String repeatSegment = writes.keys().stream().filter(k -> !k.equals(firstSegment)).findFirst().orElseThrow();
        assertThat(payloadRowsReferencing(firstSegment)).isEqualTo(1);
        assertThat(payloadRowsReferencing(repeatSegment)).as("no row references the repeat's segment").isZero();
        assertThat(DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.CODE.eq(code))).isEqualTo(1);

        // Two items of one batch with one key: the second answers the first and leaves no row.
        String batchKey = "idem-b-" + Tsid.generate();
        String m1 = "m1-" + Tsid.generate();
        String m2 = "m2-" + Tsid.generate();
        var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + String.join(",",
                jobItem(code, "{\"m\":\"" + m1 + "\"}", "\"idempotencyKey\":\"" + batchKey + "\""),
                jobItem(code, "{\"m\":\"" + m2 + "\"}", "\"idempotencyKey\":\"" + batchKey + "\"")) + "]}", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 1).get("id").stringValue()).isEqualTo(slot(r, 0).get("id").stringValue());
        assertThat(payloadRowsHolding(m1)).isEqualTo(1);
        assertThat(payloadRowsHolding(m2)).as("the job not created has no payload row").isZero();
    }

    /// A refused job is not created, so the id it supplied is not checked against the
    /// stored jobs (the batch is not refused `DUPLICATE_ID` for a job it will not create).
    @Test
    void aRefusedJobsSuppliedIdTakesNoPartInTheDuplicateCheck() {
        var http = server(PayloadFixtures.writes(true, Store.NONE, 0, 256, 256).service());
        String code = jobCode("supplied");
        String taken = Tsid.generate();
        var first = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + jobItem(code, "{}", "\"id\":\"" + taken + "\"") + "]}", ANCHOR);
        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);

        var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + String.join(",",
                jobItem(code, big(300, "dup"), "\"id\":\"" + taken + "\""),
                jobItem(code, "{\"fresh\":1}", "")) + "]}", ANCHOR);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 0).get("error").stringValue()).startsWith("PAYLOAD_TOO_LARGE: ");
        assertThat(slot(r, 1).get("status").stringValue()).isEqualTo("SUCCESS");
    }

    // ── switch off ──────────────────────────────────────────────────────

    /// With the switch off the routes write the legacy shape and never call the store, even
    /// for a payload over the threshold. Since slice 4 the largest payload (the inline
    /// maximum with the switch off) holds here too (`IngestRequestCapsTest` for the rest).
    @Test
    void withTheSwitchOffTheRoutesWriteTheLegacyShapeAndNeverCallTheStore() {
        var writes = PayloadFixtures.writes(false, Store.MEMORY, 2048, 8192, 65_536);
        var http = server(writes.service());
        String type = type("off");
        String id = Tsid.generate();
        String tooLarge = Tsid.generate();
        String marker = "off-" + Tsid.generate();
        // Over the threshold, within the inline maximum: offloaded were the switch on.
        String data = big(6_000, marker);

        var r = batch(http, item(id, type, data), item(tooLarge, type, big(10_000, "over")));

        assertThat(slot(r, 0).get("status").stringValue()).isEqualTo("SUCCESS");
        assertThat(slot(r, 1).get("status").stringValue()).isEqualTo("BAD_REQUEST");
        assertThat(slot(r, 1).get("error").stringValue()).startsWith("PAYLOAD_TOO_LARGE: ");
        assertThat(event(tooLarge)).isNull();
        MsgEventsRecord row = event(id);
        assertThat(row.getPayloadId()).isNull();
        assertThat(Json.MAPPER.readTree(row.getData().data())).isEqualTo(Json.MAPPER.readTree(data));

        String code = jobCode("off");
        var j = http.post("/api/dispatch-jobs", jobItem(code, "{\"" + marker + "\":1}", "\"serviceAccountId\":\"sa\""), ANCHOR);
        assertThat(j.statusCode()).as(j.body()).isEqualTo(201);
        MsgDispatchJobsRecord jobRow = job(json(j).get("id").stringValue());
        assertThat(jobRow.getPayload()).isEqualTo("{\"" + marker + "\":1}");
        assertThat(jobRow.getPayloadId()).isNull();

        assertThat(payloadRowsHolding(marker)).isZero();
        assertThat(writes.puts()).isZero();
    }
}
