package io.flowcatalyst.platform.event.api;

import io.flowcatalyst.platform.bff.api.DebugBff;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.event.EventFixture;
import io.flowcatalyst.platform.event.EventRepository;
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
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.jooq.JSONB;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;
import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS_READ;
import static io.flowcatalyst.platform.event.EventFixture.DB;
import static org.assertj.core.api.Assertions.assertThat;

/// The event routes over both shapes of the data (payload-store spec, "Readers"; Go
/// `event/api/payload_read_pg_test.go`): which route carries which of `dataSize`,
/// `dataOffloaded` and `dataUnavailable`, the data of the new shape on the wire exactly as
/// the producer sent it (compacted, order and a repeated key kept), and a store that
/// cannot be read answering 200 without the data.
class EventPayloadApiTest {

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};

    private static final Instant CREATED = Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MICROS);
    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2}";
    private static final String ODD_COMPACT = "{\"z\":1,\"a\":[3,1],\"z\":2}";
    private static final String APP = EventFixture.application("papi");
    private static final String TYPE = EventFixture.type(APP, "orders", "order", "made");

    private static final PayloadFixtures.Memory MEMORY = PayloadFixtures.memory();
    private static final PayloadFixtures.Failing FAILING = PayloadFixtures.failing();
    private static TestHttp http;
    private static TestHttp failingHttp;
    private static String legacy;
    private static String held;
    private static String offloaded;
    private static String big;

    private static TestHttp over(PayloadService payloads) {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var repo = new EventRepository(EventFixture.DS, payloads);
        return TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before("/bff/*", auth);
            EventApi.register(routes, new EventApi.State(repo));
            DebugBff.register(routes, new DebugBff.State(repo, new DispatchJobRepository(EventFixture.DS)));
        });
    }

    @BeforeAll
    static void start() {
        http = over(MEMORY.service());
        failingHttp = over(FAILING.service());
        legacy = put("{\"b\": 1}", null);
        held = put(null, payloadRow(ODD).id());
        big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "api");
        PayloadRow off = payloadRow(big);
        assertThat(off.offloaded()).isTrue();
        offloaded = put(null, off.id());
    }

    @AfterAll
    static void stop() {
        http.close();
        failingHttp.close();
    }

    private static PayloadRow payloadRow(String data) {
        PayloadRow row = PayloadFixtures.prepare(MEMORY.service(), null, CREATED, data);
        PayloadFixtures.insert(DB, row);
        return row;
    }

    /// One event in both tables: `legacyData` (the legacy shape) or `payloadId`.
    private static String put(String legacyData, String payloadId) {
        String id = Tsid.generate();
        DB.insertInto(MSG_EVENTS)
                .set(MSG_EVENTS.ID, id).set(MSG_EVENTS.SPEC_VERSION, "1.0").set(MSG_EVENTS.TYPE, TYPE)
                .set(MSG_EVENTS.SOURCE, "test://payload").set(MSG_EVENTS.TIME, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS.DATA, legacyData == null ? null : JSONB.jsonb(legacyData))
                .set(MSG_EVENTS.DEDUPLICATION_ID, id).set(MSG_EVENTS.CREATED_AT, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS.PAYLOAD_ID, payloadId)
                .execute();
        DB.insertInto(MSG_EVENTS_READ)
                .set(MSG_EVENTS_READ.ID, id).set(MSG_EVENTS_READ.SPEC_VERSION, "1.0").set(MSG_EVENTS_READ.TYPE, TYPE)
                .set(MSG_EVENTS_READ.SOURCE, "test://payload").set(MSG_EVENTS_READ.TIME, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS_READ.DATA, legacyData).set(MSG_EVENTS_READ.DEDUPLICATION_ID, id)
                .set(MSG_EVENTS_READ.APPLICATION, APP).set(MSG_EVENTS_READ.SUBDOMAIN, "orders")
                .set(MSG_EVENTS_READ.AGGREGATE, "order")
                .set(MSG_EVENTS_READ.CREATED_AT, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS_READ.PROJECTED_AT, CREATED.atOffset(ZoneOffset.UTC))
                .set(MSG_EVENTS_READ.PAYLOAD_ID, payloadId)
                .execute();
        return id;
    }

    private static JsonNode json(HttpResponse<String> r) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return Json.MAPPER.readTree(r.body());
    }

    private static JsonNode row(JsonNode array, String id) {
        for (JsonNode n : array) {
            if (n.get("id").stringValue().equals(id)) return n;
        }
        throw new AssertionError(id + " not listed");
    }

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    void theListCarriesDataSizeAndFlagsWhatItLeftOut() {
        int readsBefore = MEMORY.reads();
        for (String path : new String[] {"/api/events?applications=" + APP, "/api/events/list-raw?applications=" + APP,
                "/api/events/raw?applications=" + APP}) {
            JsonNode body = json(http.get(path, ANCHOR));
            assertThat(row(body, legacy).get("dataSize").intValue()).isEqualTo(bytes("{\"b\": 1}"));
            assertThat(row(body, legacy).has("dataOffloaded")).isFalse();
            assertThat(row(body, held).get("dataSize").intValue()).isEqualTo(bytes(ODD));
            assertThat(row(body, held).has("dataOffloaded")).isFalse();
            JsonNode off = row(body, offloaded);
            assertThat(off.get("dataSize").intValue()).isEqualTo(bytes(big));
            assertThat(off.get("dataOffloaded").booleanValue()).isTrue();
            assertThat(off.has("dataUnavailable")).as("not a list field").isFalse();
        }
        assertThat(MEMORY.reads()).as("a list never reads the payload store").isEqualTo(readsBefore);
    }

    @Test
    void theDetailReturnsTheProducersBytesCompacted() {
        var r = http.get("/api/events/" + held, ANCHOR);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).as("order and the repeated key as sent, which a parsed tree would lose")
                .contains("\"data\":" + ODD_COMPACT + ",\"dataSize\":" + bytes(ODD) + ",");
        JsonNode body = json(r);
        assertThat(body.has("dataUnavailable")).isFalse();
        assertThat(body.has("dataOffloaded")).as("a detail never leaves the data out").isFalse();
    }

    @Test
    void theDetailResolvesAnOffloadedPayload() {
        int readsBefore = MEMORY.reads();
        var r = http.get("/api/events/" + offloaded, ANCHOR);
        assertThat(r.body()).contains("\"data\":" + compact(big) + ",\"dataSize\":" + bytes(big) + ",");
        assertThat(MEMORY.reads()).isEqualTo(readsBefore + 1);
    }

    @Test
    void aStoreThatCannotBeReadAnswers200WithoutTheData() {
        JsonNode body = json(failingHttp.get("/api/events/" + offloaded, ANCHOR));
        assertThat(body.has("data")).isFalse();
        assertThat(body.get("dataUnavailable").booleanValue()).isTrue();
        assertThat(body.get("dataSize").intValue()).isEqualTo(bytes(big));
        assertThat(body.get("id").stringValue()).isEqualTo(offloaded);

        JsonNode raw = json(failingHttp.get("/bff/debug/events/" + offloaded, ANCHOR));
        assertThat(raw.has("data")).isFalse();
        assertThat(raw.get("dataUnavailable").booleanValue()).isTrue();
    }

    @Test
    void theDebugListReturnsHeldDataAndFlagsOffloadedData() {
        int readsBefore = MEMORY.reads();
        var r = http.get("/bff/debug/events?size=1000", ANCHOR);
        assertThat(r.body()).contains("\"data\":" + ODD_COMPACT);
        JsonNode body = json(r);
        JsonNode off = row(body, offloaded);
        assertThat(off.has("data")).isFalse();
        assertThat(off.get("dataOffloaded").booleanValue()).isTrue();
        assertThat(off.get("dataSize").intValue()).isEqualTo(bytes(big));
        assertThat(row(body, held).has("dataOffloaded")).isFalse();
        assertThat(MEMORY.reads()).isEqualTo(readsBefore);

        var detail = http.get("/bff/debug/events/" + offloaded, ANCHOR);
        assertThat(detail.body()).contains("\"data\":" + compact(big) + ",\"dataSize\":" + bytes(big) + ",");
        assertThat(json(detail).has("dataOffloaded")).isFalse();
    }

    /// The expected compaction of the fixture's JSON: its only insignificant whitespace is
    /// single spaces outside strings, and its strings hold none.
    private static String compact(String json) {
        return json.replace(" ", "");
    }
}
