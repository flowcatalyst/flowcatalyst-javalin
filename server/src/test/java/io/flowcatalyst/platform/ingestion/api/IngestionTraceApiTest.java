package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.IngestionTestKit.SettableClock;
import io.flowcatalyst.platform.ingestion.IngestionTrace;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Env;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Who;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.BASE;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.P;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SFTP;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SQS;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.anchor;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.conforms;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.env;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.error;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.json;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.listed;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.runtime;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.service;
import static org.assertj.core.api.Assertions.assertThat;

/// Ingestion traces over HTTP (`docs/spec/ingestion.md` §14): Go
/// `api/trace_pg_test.go` and `runtimeapi/traces_pg_test.go` test for test, the
/// window's states and transitions as a table, the permission and reach of every
/// route both ways, what a trace line holding a bound secret's value shows to
/// whom, and every answer against the lockfile's schema. The operations' clock
/// is the class's [SettableClock]; the runtime's is the harness's `now`.
class IngestionTraceApiTest {

    private static final String MANAGE = "platform:ingestion:trace:manage";
    private static final String VIEW = "platform:ingestion:trace:view";
    private static final String BODIES = "platform:ingestion:trace:view-bodies";
    private static final List<String> TRACE_ADMIN = List.of(P + "view", MANAGE, VIEW, BODIES);
    private static final SettableClock CLOCK = new SettableClock(Instant.now().truncatedTo(ChronoUnit.MICROS));

    private static RuntimeApiHarness h;

    @BeforeAll
    static void start() {
        h = new RuntimeApiHarness(PayloadService.none(), IngestionRuntimeSettings.defaults(), SecretReferences.disabled(), CLOCK,
                IngestionTrace.Settings.defaults());
    }

    @AfterAll
    static void stop() {
        h.close();
    }

    @BeforeEach
    void now() {
        CLOCK.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    @AfterEach
    void forget() {
        h.forget();
    }

    private static Who admin() {
        return anchor(TRACE_ADMIN.toArray(String[]::new));
    }

    private static String tracePath(String id) {
        return "/api/ingestions/" + id + "/trace";
    }

    private static HttpResponse<String> enable(String id, String body, Who who) {
        return h.send("PUT", tracePath(id), RuntimeApiHarness.obj(body), who);
    }

    private static JsonNode enabled(String id, String body) {
        var r = enable(id, body, admin());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        conforms(json(r), "IngestionTraceStateResponse");
        return json(r);
    }

    private static JsonNode read(String id) {
        var r = h.send("GET", tracePath(id), null, admin());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        conforms(json(r), "IngestionTraceStateResponse");
        return json(r);
    }

    private static int disable(String id, Who who) {
        return h.send("DELETE", tracePath(id), null, who).statusCode();
    }

    private static long events(String id, String which) {
        return count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = ?", "platform.ingestion." + id,
                "platform:ingestion:trace:" + which);
    }

    private static long audits(String id, String command) {
        return count("SELECT count(*) FROM aud_logs WHERE operation = ? AND operation_json->>'ingestionId' = ?", command, id);
    }

    private static JsonNode log(String id, String query, Who who) {
        var r = h.send("GET", "/api/ingestions/" + id + "/trace-log" + query, null, who);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        conforms(json(r), "IngestionTraceLogResponse");
        return json(r);
    }

    private static List<String> kinds(JsonNode log) {
        List<String> out = new ArrayList<>();
        log.get("records").forEach(r -> out.add(r.get("kind").asString()));
        return out;
    }

    private static void store(String ingestionId, String window, String capture, String rt, String kind, Instant at, String message,
                              String data) {
        IngestionTestKit.REPO.traces().insert(List.of(new IngestionTrace.LogRecord("itr_" + unique() + unique(), ingestionId, 1, window,
                capture, rt, kind, "info", message, data, at, Instant.now())));
    }

    private static ObjectNode rec(String ingestion, String window, Instant at, String kind) {
        ObjectNode r = Json.MAPPER.createObjectNode().put("id", "rec" + unique() + unique() + "abcdefgh").put("ingestionId", ingestion)
                .put("version", 1).put("windowId", window).put("captureId", "c-" + unique()).put("at", at.toEpochMilli()).put("kind", kind)
                .put("level", "info").put("message", kind + " message");
        r.putObject("data").put("outcome", "ok");
        return r;
    }

    private static HttpResponse<String> traces(String runtimeId, ObjectNode... records) {
        ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", runtimeId);
        ArrayNode a = b.putArray("records");
        for (ObjectNode r : records) a.add(r);
        var resp = h.send("POST", BASE + "/traces", b, runtime());
        if (resp.statusCode() == 202) conforms(json(resp), "IngestionTraceAck");
        return resp;
    }

    private static List<IngestionTrace.LogRecord> stored(String id) {
        return IngestionTestKit.REPO.traces().query(IngestionTrace.Filter.of(id, 1000));
    }

    // ── api/trace_pg_test.go ───────────────────────────────────────────────

    /// Go `TestTrace_PermissionsAndReach`: each route needs its permission and
    /// the ingestion's reach; switching on needs manage and view-bodies,
    /// because capture records bodies. Reach both ways: another client's
    /// operator and another application's account are refused; one of the
    /// ingestion's own client and application is not.
    @Test
    void permissionsAndReach() {
        Env e = env();
        Env other = env();
        String id = e.save("trace-perm-" + unique(), SQS, e.viaAccount(), true).id();
        record Route(String name, String method, String path, String body, List<String> need) {
        }
        List<Route> routes = List.of(
                new Route("read", "GET", tracePath(id), null, List.of(VIEW)),
                new Route("log", "GET", "/api/ingestions/" + id + "/trace-log", null, List.of(VIEW)),
                new Route("enable", "PUT", tracePath(id), "{\"windowSecs\":60}", List.of(MANAGE, BODIES)),
                new Route("disable", "DELETE", tracePath(id), null, List.of(MANAGE)));
        for (Route rt : routes) {
            JsonNode body = rt.body() == null ? null : RuntimeApiHarness.obj(rt.body());
            var none = h.send(rt.method(), rt.path(), body, anchor());
            assertThat(none.statusCode()).as("%s: no permission: %s", rt.name(), none.body()).isEqualTo(403);
            assertThat(error(none)).isEqualTo("PERMISSION_REQUIRED");
            for (String drop : rt.need()) {
                var r = h.send(rt.method(), rt.path(), body, anchor(rt.need().stream().filter(p -> !p.equals(drop)).toArray(String[]::new)));
                assertThat(r.statusCode()).as("%s without %s: %s", rt.name(), drop, r.body()).isEqualTo(403);
                assertThat(error(r)).as(rt.name()).isEqualTo("PERMISSION_REQUIRED");
                assertThat(json(r).get("message").asString()).isEqualTo("permission required: " + drop);
            }
            var ok = h.send(rt.method(), rt.path(), body, anchor(rt.need().toArray(String[]::new)));
            assertThat(ok.statusCode()).as("%s with %s: %s", rt.name(), rt.need(), ok.body()).isLessThan(300);
            var ownClient = h.send(rt.method(), rt.path(), body, anchor(rt.need().toArray(String[]::new)).atClient(e.client().id()));
            assertThat(ownClient.statusCode()).as("%s: the ingestion's own client: %s", rt.name(), ownClient.body()).isLessThan(300);
            var ownApp = h.send(rt.method(), rt.path(), body, service(rt.need().toArray(String[]::new)).boundTo(e.app().id()));
            assertThat(ownApp.statusCode()).as("%s: the ingestion's own application: %s", rt.name(), ownApp.body()).isLessThan(300);

            String windowBefore = count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", id) == 0 ? null
                    : read(id).get("windowId").asString();
            var otherClient = h.send(rt.method(), rt.path(), body, anchor(rt.need().toArray(String[]::new)).atClient(other.client().id()));
            assertThat(otherClient.statusCode()).as("%s: another client: %s", rt.name(), otherClient.body()).isEqualTo(403);
            assertThat(error(otherClient)).isEqualTo("SCOPE_FORBIDDEN");
            var otherApp = h.send(rt.method(), rt.path(), body, service(rt.need().toArray(String[]::new)).boundTo(other.app().id()));
            assertThat(otherApp.statusCode()).as("%s: another application: %s", rt.name(), otherApp.body()).isEqualTo(403);
            String windowAfter = count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", id) == 0 ? null
                    : read(id).get("windowId").asString();
            assertThat(windowAfter).as("%s: a refused caller changed nothing", rt.name()).isEqualTo(windowBefore);
        }
        var missing = h.send("GET", tracePath("ing_nothing0000"), null, admin());
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(error(missing)).isEqualTo("INGESTION_NOT_FOUND");
        assertThat(h.send("GET", "/api/ingestions/ing_nothing0000/trace-log", null, admin()).statusCode()).isEqualTo(404);
        assertThat(enable("ing_nothing0000", "{}", admin()).statusCode()).isEqualTo(404);
        assertThat(disable("ing_nothing0000", admin())).isEqualTo(404);
    }

    /// Go `TestTrace_EnableDisable`: switching on opens a window with a new id
    /// every time, whose hard stop is the enable time plus the window plus the
    /// pickup grace; switching off sets the hard stop to now, and is
    /// idempotent. Each is audited by an event; off only for a window that was live.
    @Test
    void enableDisable() {
        Env e = env();
        String id = e.save("trace-switch-" + unique(), SQS, e.viaAccount(), true).id();
        JsonNode r = read(id);
        assertThat(r.get("live").asBoolean()).isFalse();
        assertThat(r.get("windowId").isNull()).as("never switched on: the fields are null").isTrue();
        assertThat(r.get("hardStop").isNull()).isTrue();
        assertThat(r.get("enabledBy").isNull()).isTrue();
        assertThat(r.get("maxWindowSecs").asInt()).isEqualTo(900);

        // Defaults: a minute, a capture every 5 seconds.
        r = enabled(id, "{}");
        assertThat(r.get("live").asBoolean()).isTrue();
        assertThat(r.get("windowSecs").asInt()).isEqualTo(60);
        assertThat(r.get("sampleEverySecs").asInt()).isEqualTo(5);
        String first = r.get("windowId").asString();
        assertThat(first).startsWith("itw_");
        assertThat(r.get("enabledBy").asString()).isEqualTo("prn_operator00001");
        assertThat(Instant.parse(r.get("hardStop").asString())).isEqualTo(CLOCK.instant().plusSeconds(60).plus(Duration.ofMinutes(2)));

        CLOCK.advance(Duration.ofSeconds(1));
        r = enabled(id, "{\"windowSecs\":300,\"sampleEverySecs\":10}");
        String second = r.get("windowId").asString();
        assertThat(second).as("a new window id every time, so runtimes start a fresh capture").isNotEqualTo(first);
        Instant enabledAt = Instant.parse(r.get("enabledAt").asString());
        assertThat(enabledAt).isEqualTo(CLOCK.instant());
        assertThat(Duration.between(enabledAt, Instant.parse(r.get("hardStop").asString())))
                .as("enable time + window + pickup grace").isEqualTo(Duration.ofSeconds(300).plus(IngestionTrace.DEFAULT_PICKUP_GRACE));
        // What GET reads is what PUT answered.
        assertThat(read(id)).isEqualTo(r);

        for (String bad : List.of("{\"windowSecs\":61}", "{\"windowSecs\":1800}", "{\"windowSecs\":-60}")) {
            var refused = enable(id, bad, admin());
            assertThat(refused.statusCode()).as("%s: %s", bad, refused.body()).isEqualTo(400);
            assertThat(error(refused)).as(bad).isEqualTo("TRACE_WINDOW_INVALID");
            assertThat(json(refused).get("message").asString()).isEqualTo("windowSecs must be 60, 300 or 900");
        }
        for (String bad : List.of("{\"sampleEverySecs\":61}", "{\"sampleEverySecs\":-1}")) {
            var refused = enable(id, bad, admin());
            assertThat(refused.statusCode()).as("%s: %s", bad, refused.body()).isEqualTo(400);
            assertThat(error(refused)).as(bad).isEqualTo("TRACE_SAMPLE_INVALID");
            assertThat(json(refused).get("message").asString()).isEqualTo("sampleEverySecs must be between 1 and 60");
        }
        assertThat(read(id).get("windowId").asString()).as("a refused enable changed nothing").isEqualTo(second);

        CLOCK.advance(Duration.ofSeconds(5));
        Instant off = CLOCK.instant();
        assertThat(disable(id, admin())).isEqualTo(204);
        r = read(id);
        assertThat(r.get("live").asBoolean()).isFalse();
        assertThat(r.get("windowId").asString()).as("the window stays, ended").isEqualTo(second);
        assertThat(Instant.parse(r.get("hardStop").asString())).as("switching off sets the hard stop to now").isEqualTo(off);
        CLOCK.advance(Duration.ofSeconds(5));
        assertThat(disable(id, admin())).as("idempotent").isEqualTo(204);
        assertThat(Instant.parse(read(id).get("hardStop").asString())).as("again changes nothing").isEqualTo(off);

        // A never-switched-on ingestion switches off without a row or an event.
        String never = e.save("trace-never-" + unique(), SQS, e.viaAccount(), true).id();
        assertThat(disable(never, admin())).isEqualTo(204);
        assertThat(events(never, "disabled")).isZero();
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", never)).isZero();

        assertThat(events(id, "enabled")).isEqualTo(2);
        assertThat(events(id, "disabled")).as("off is audited only when a live window ended").isEqualTo(1);
        assertThat(audits(id, "EnableTraceCommand")).isEqualTo(2);
        assertThat(audits(id, "DisableTraceCommand")).isEqualTo(1);
        JsonNode data = Json.MAPPER.readTree(eventData(id, "enabled"));
        assertThat(data.get("windowId").asString()).isEqualTo(second);
        assertThat(data.get("windowSecs").asInt()).isEqualTo(300);
        assertThat(data.get("sampleEverySecs").asInt()).isEqualTo(10);
        assertThat(data.get("code").asString()).isEqualTo(IngestionTestKit.find(id).code());
        assertThat(Instant.parse(data.get("hardStop").asString())).isEqualTo(enabledAt.plusSeconds(420));
        JsonNode disabled = Json.MAPPER.readTree(eventData(id, "disabled"));
        assertThat(disabled.get("windowId").asString()).isEqualTo(second);
        assertThat(disabled.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("ingestionId", "code", "windowId");
    }

    /// The data of the newest event of a trace type.
    private static String eventData(String id, String which) {
        try (var c = IngestionTestKit.DS.getConnection(); var ps = c.prepareStatement(
                "SELECT data::text FROM msg_events WHERE subject = ? AND type = ? ORDER BY time DESC LIMIT 1")) {
            ps.setString(1, "platform.ingestion." + id);
            ps.setString(2, "platform:ingestion:trace:" + which);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getString(1);
            }
        } catch (java.sql.SQLException ex) {
            throw new RuntimeException(ex);
        }
    }

    /// Every state of a window (never on, open, switched off, run out) against
    /// every action (read, switch on, a refused switch on, switch off, a record
    /// shipped under the window, either switch without its permission): the
    /// answer, the state it leaves, the window id, the events and audit rows written.
    @Test
    void everyStateAgainstEveryAction() {
        enum St { NEVER, OPEN, SWITCHED_OFF, RAN_OUT }
        enum Act { READ, ENABLE, ENABLE_BAD_WINDOW, ENABLE_BAD_SAMPLE, ENABLE_WITHOUT_BODIES, DISABLE, DISABLE_WITHOUT_MANAGE, RECORD }
        record Want(int status, boolean liveAfter, boolean windowChanged, int enabledEvents, int disabledEvents, int accepted) {
        }
        Map<St, Map<Act, Want>> table = new HashMap<>();
        for (St st : St.values()) table.put(st, new HashMap<>());
        // read: what it is, nothing written
        table.get(St.NEVER).put(Act.READ, new Want(200, false, false, 0, 0, -1));
        table.get(St.OPEN).put(Act.READ, new Want(200, true, false, 0, 0, -1));
        table.get(St.SWITCHED_OFF).put(Act.READ, new Want(200, false, false, 0, 0, -1));
        table.get(St.RAN_OUT).put(Act.READ, new Want(200, false, false, 0, 0, -1));
        for (St st : St.values()) {
            // switching on from any state opens a new window
            table.get(st).put(Act.ENABLE, new Want(200, true, true, 1, 0, -1));
            // every refusal leaves the state as it was
            boolean live = st == St.OPEN;
            table.get(st).put(Act.ENABLE_BAD_WINDOW, new Want(400, live, false, 0, 0, -1));
            table.get(st).put(Act.ENABLE_BAD_SAMPLE, new Want(400, live, false, 0, 0, -1));
            table.get(st).put(Act.ENABLE_WITHOUT_BODIES, new Want(403, live, false, 0, 0, -1));
            table.get(st).put(Act.DISABLE_WITHOUT_MANAGE, new Want(403, live, false, 0, 0, -1));
        }
        // switching off ends only an open window, and only that is an event
        table.get(St.NEVER).put(Act.DISABLE, new Want(204, false, false, 0, 0, -1));
        table.get(St.OPEN).put(Act.DISABLE, new Want(204, false, false, 0, 1, -1));
        table.get(St.SWITCHED_OFF).put(Act.DISABLE, new Want(204, false, false, 0, 0, -1));
        table.get(St.RAN_OUT).put(Act.DISABLE, new Want(204, false, false, 0, 0, -1));
        // a record dated now under the window: kept while open, and within ten seconds of a switch-off
        table.get(St.NEVER).put(Act.RECORD, new Want(202, false, false, 0, 0, 0));
        table.get(St.OPEN).put(Act.RECORD, new Want(202, true, false, 0, 0, 1));
        table.get(St.SWITCHED_OFF).put(Act.RECORD, new Want(202, false, false, 0, 0, 1));
        table.get(St.RAN_OUT).put(Act.RECORD, new Want(202, false, false, 0, 0, 0));

        Env e = env();
        int rows = 0;
        for (St st : St.values()) {
            for (Act act : Act.values()) {
                Want want = table.get(st).get(act);
                assertThat(want).as("%s %s has a row", st, act).isNotNull();
                CLOCK.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
                String id = e.save("trace-st-" + unique(), SQS, e.viaAccount(), true).id();
                String window = null;
                switch (st) {
                    case NEVER -> {
                    }
                    case OPEN -> window = enabled(id, "{}").get("windowId").asString();
                    case SWITCHED_OFF -> {
                        window = enabled(id, "{}").get("windowId").asString();
                        CLOCK.advance(Duration.ofSeconds(5));
                        assertThat(disable(id, admin())).isEqualTo(204);
                        CLOCK.advance(Duration.ofSeconds(5)); // within the ten seconds of slack after it
                    }
                    case RAN_OUT -> {
                        window = enabled(id, "{}").get("windowId").asString();
                        CLOCK.advance(Duration.ofSeconds(60).plus(IngestionTrace.DEFAULT_PICKUP_GRACE).plusSeconds(11));
                    }
                }
                h.now.set(CLOCK.instant());
                long enabledBefore = events(id, "enabled");
                long disabledBefore = events(id, "disabled");
                long auditsBefore = audits(id, "EnableTraceCommand") + audits(id, "DisableTraceCommand");
                int status;
                int accepted = -1;
                switch (act) {
                    case READ -> status = h.send("GET", tracePath(id), null, admin()).statusCode();
                    case ENABLE -> status = enable(id, "{\"windowSecs\":300}", admin()).statusCode();
                    case ENABLE_BAD_WINDOW -> status = enable(id, "{\"windowSecs\":120}", admin()).statusCode();
                    case ENABLE_BAD_SAMPLE -> status = enable(id, "{\"sampleEverySecs\":61}", admin()).statusCode();
                    case ENABLE_WITHOUT_BODIES -> status = enable(id, "{}", anchor(P + "view", MANAGE, VIEW)).statusCode();
                    case DISABLE -> status = disable(id, admin());
                    case DISABLE_WITHOUT_MANAGE -> status = disable(id, anchor(P + "view", VIEW, BODIES));
                    case RECORD -> {
                        var r = traces("rt-" + unique(), rec(id, window == null ? "itw_none" : window, CLOCK.instant(), "poll"));
                        status = r.statusCode();
                        accepted = json(r).get("accepted").asInt();
                    }
                    default -> throw new AssertionError(act);
                }
                String what = st + " " + act;
                assertThat(status).as(what).isEqualTo(want.status());
                JsonNode after = read(id);
                assertThat(after.get("live").asBoolean()).as(what + ": live after").isEqualTo(want.liveAfter());
                String windowAfter = after.get("windowId").isNull() ? null : after.get("windowId").asString();
                assertThat(windowAfter != null && !windowAfter.equals(window)).as(what + ": a new window").isEqualTo(want.windowChanged());
                assertThat(events(id, "enabled") - enabledBefore).as(what + ": enabled events").isEqualTo(want.enabledEvents());
                assertThat(events(id, "disabled") - disabledBefore).as(what + ": disabled events").isEqualTo(want.disabledEvents());
                assertThat(audits(id, "EnableTraceCommand") + audits(id, "DisableTraceCommand") - auditsBefore)
                        .as(what + ": an audit row with each event").isEqualTo(want.enabledEvents() + want.disabledEvents());
                if (want.accepted() >= 0) {
                    assertThat(accepted).as(what + ": accepted").isEqualTo(want.accepted());
                    assertThat(stored(id)).as(what + ": stored").hasSize(want.accepted());
                }
                rows++;
            }
        }
        assertThat(rows).isEqualTo(St.values().length * Act.values().length);
    }

    /// Go `TestTraceLog_FiltersCursorAndWithholding`: the trace log is read
    /// newest first with filters and a keyset cursor, and a reader without
    /// view-bodies gets each record with the sensitive parts withheld.
    @Test
    void logFiltersCursorAndWithholding() {
        Env e = env();
        String id = e.save("trace-log-" + unique(), SQS, e.viaAccount(), true).id();
        Instant base = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String httpData = "{\"client\":\"mix\",\"request\":{\"method\":\"POST\",\"url\":\"https://api.example.com/token?code=SECRET-QUERY\","
                + "\"headers\":{\"Authorization\":[\"[redacted]\"]},\"body\":\"grant_type=password&password=[redacted]\",\"bodyEncoding\":\"utf8\","
                + "\"bodyBytes\":42,\"bodyTruncated\":false},\"response\":{\"status\":200,\"headers\":{\"X-Trace\":[\"h\"]},"
                + "\"body\":\"{\\\"access_token\\\":\\\"[redacted]\\\"}\",\"bodyEncoding\":\"utf8\",\"bodyBytes\":30,\"bodyTruncated\":false},"
                + "\"durationMs\":85,\"attempt\":1}";
        String exchData = "{\"source\":{\"fileName\":\"SECRET-FILE.csv\"},\"payloadBytes\":120,\"payload\":\"SECRET-PAYLOAD\",\"records\":3,"
                + "\"jobs\":3,\"outcome\":\"completed\",\"error\":\"SECRET-ERR\"}";
        String pollData = "{\"startedAt\":\"2026-10-30T10:00:00Z\",\"durationMs\":90,\"httpCalls\":1,\"payloads\":1,\"records\":3,\"jobs\":3,"
                + "\"outcome\":\"failed\",\"error\":\"SECRET-POLL-ERR\"}";
        store(id, "itw_1", "cap-a", "rt-1", "http", base.minusSeconds(4), "POST https://api.example.com/token?code=SECRET-QUERY -> 200", httpData);
        store(id, "itw_1", "cap-a", "rt-1", "exchange", base.minusSeconds(3), "file SECRET-FILE.csv", exchData);
        store(id, "itw_1", "cap-a", "rt-1", "poll", base.minusSeconds(2), "poll: 1 call, 1 payload", pollData);
        store(id, "itw_1", "cap-b", "rt-2", "error", base.minusSeconds(1), "boom SECRET-ERR-MSG", "{\"error\":\"SECRET-ERR\",\"kind\":\"x\"}");

        Who full = admin();
        assertThat(kinds(log(id, "", full))).as("newest first").containsExactly("error", "poll", "exchange", "http");
        assertThat(kinds(log(id, "?kind=http", full))).containsExactly("http");
        assertThat(kinds(log(id, "?runtimeId=rt-2", full))).containsExactly("error");
        assertThat(kinds(log(id, "?captureId=cap-a", full))).containsExactly("poll", "exchange", "http");
        assertThat(kinds(log(id, "?since=" + enc(base.minusMillis(3500).toString()) + "&until=" + enc(base.minusMillis(1500).toString()), full)))
                .containsExactly("poll", "exchange");
        assertThat(kinds(log(id, "?since=" + base.minusMillis(3500).toEpochMilli() + "&until=" + base.minusMillis(1500).toEpochMilli(), full)))
                .as("unix milliseconds").containsExactly("poll", "exchange");
        assertThat(kinds(log(id, "?since=" + base.minusSeconds(3).toEpochMilli(), full))).as("since is inclusive")
                .containsExactly("error", "poll", "exchange");
        var badTime = h.send("GET", "/api/ingestions/" + id + "/trace-log?since=yesterday", null, full);
        assertThat(badTime.statusCode()).isEqualTo(400);
        assertThat(error(badTime)).isEqualTo("TRACE_TIME_INVALID");
        assertThat(json(badTime).get("message").asString()).isEqualTo("since must be RFC 3339 or unix milliseconds");
        assertThat(error(h.send("GET", "/api/ingestions/" + id + "/trace-log?until=nope", null, full))).isEqualTo("TRACE_TIME_INVALID");
        var badCursor = h.send("GET", "/api/ingestions/" + id + "/trace-log?cursor=junk", null, full);
        assertThat(badCursor.statusCode()).isEqualTo(400);
        assertThat(error(badCursor)).isEqualTo("TRACE_CURSOR_INVALID");
        assertThat(h.send("GET", "/api/ingestions/" + id + "/trace-log?kind=mystery", null, full).statusCode())
                .as("the lockfile's enum").isEqualTo(400);

        // Keyset paging: two a page, no record twice or missed.
        JsonNode page1 = log(id, "?limit=2", full);
        assertThat(kinds(page1)).containsExactly("error", "poll");
        String next = page1.get("nextCursor").asString();
        assertThat(next).isNotEmpty();
        JsonNode page2 = log(id, "?limit=2&cursor=" + enc(next), full);
        assertThat(kinds(page2)).containsExactly("exchange", "http");
        assertThat(page2.get("nextCursor").isNull()).as("the last page has no cursor").isTrue();
        assertThat(kinds(log(id, "?limit=0", full))).as("0 is the default page").hasSize(4);
        String many = e.save("trace-log-many-" + unique(), SQS, e.viaAccount(), true).id();
        sql("INSERT INTO ing_trace_log (id, ingestion_id, version, window_id, capture_id, runtime_id, kind, level, message, at, created_at) "
                + "SELECT 'itr_many' || n || '" + unique() + "', ?, 1, 'w', 'c', 'rt', 'poll', 'info', 'm', now() - n * interval '1 ms', now() "
                + "FROM generate_series(1, 501) AS n", many);
        JsonNode capped = log(many, "?limit=100000", full);
        assertThat(capped.get("records")).as("a page is at most 500").hasSize(500);
        assertThat(capped.get("nextCursor").isNull()).isFalse();
        assertThat(log(many, "", full).get("records")).as("the default page is 100").hasSize(100);
        assertThat(log(id, "", full).get("nextCursor").isNull()).isTrue();

        // With bodies: everything the runtime sent, the stored JSON as written.
        JsonNode http = log(id, "?kind=http", full).get("records").get(0);
        assertThat(Json.write(http.get("data"))).contains("grant_type=password");
        assertThat(http.get("data")).isEqualTo(Json.MAPPER.readTree(httpData));
        assertThat(http.has("redacted")).as("left out when nothing was withheld").isFalse();
        assertThat(http.get("message").asString()).isEqualTo("POST https://api.example.com/token?code=SECRET-QUERY -> 200");

        // Without view-bodies: metadata only, marked redacted.
        var r = h.send("GET", "/api/ingestions/" + id + "/trace-log", null, anchor(P + "view", VIEW));
        assertThat(r.statusCode()).isEqualTo(200);
        conforms(json(r), "IngestionTraceLogResponse");
        for (String secret : List.of("SECRET-QUERY", "SECRET-FILE", "SECRET-PAYLOAD", "SECRET-ERR", "SECRET-POLL-ERR", "Authorization",
                "grant_type", "access_token", "X-Trace", "api.example.com")) {
            assertThat(r.body()).as("withheld from a reader without view-bodies: %s", secret).doesNotContain(secret);
        }
        Map<String, JsonNode> byKind = new HashMap<>();
        json(r).get("records").forEach(rec -> byKind.put(rec.get("kind").asString(), rec));
        for (var rec : byKind.values()) assertThat(rec.get("redacted").asBoolean()).as(rec.get("kind").asString()).isTrue();
        JsonNode hd = byKind.get("http").get("data");
        assertThat(hd.get("client").asString()).isEqualTo("mix");
        assertThat(hd.get("request").get("url").asString()).as("the URL path only").isEqualTo("/token");
        assertThat(hd.get("request").get("method").asString()).isEqualTo("POST");
        assertThat(hd.get("response").get("status").asInt()).isEqualTo(200);
        assertThat(hd.get("durationMs").asInt()).isEqualTo(85);
        assertThat(byKind.get("http").get("message").asString()).as("rebuilt from what stays, without the query").isEqualTo("POST /token -> 200");
        JsonNode ex = byKind.get("exchange").get("data");
        assertThat(ex.get("outcome").asString()).isEqualTo("completed");
        assertThat(ex.get("records").asInt()).isEqualTo(3);
        assertThat(ex.has("payload")).isFalse();
        assertThat(byKind.get("exchange").get("message").asString()).isEqualTo("exchange: completed");
        JsonNode poll = byKind.get("poll").get("data");
        assertThat(poll.get("outcome").asString()).isEqualTo("failed");
        assertThat(poll.get("durationMs").asInt()).isEqualTo(90);
        assertThat(poll.has("error")).as("a poll keeps everything but its error").isFalse();
        assertThat(byKind.get("error").get("data").isNull()).as("an error record keeps nothing in data").isTrue();
        assertThat(byKind.get("error").get("message").asString()).isEmpty();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /// Go `TestTrace_DeleteIngestionRemovesWindowAndRecords`.
    @Test
    void deletingAnIngestionRemovesItsWindowAndRecords() {
        Env e = env();
        String id = e.save("trace-del-" + unique(), SQS, e.viaAccount(), true).id();
        String keep = e.save("trace-keep-" + unique(), SQS, e.viaAccount(), true).id();
        for (String i : List.of(id, keep)) {
            enabled(i, "{}");
            store(i, "itw_x", "cap", "rt", "poll", Instant.now(), "poll", null);
        }
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", id)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_trace_log WHERE ingestion_id = ?", id)).isEqualTo(1);
        var r = h.send("DELETE", "/api/ingestions/" + id, null, anchor(P + "delete"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(204);
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", id)).isZero();
        assertThat(count("SELECT count(*) FROM ing_trace_log WHERE ingestion_id = ?", id)).isZero();
        assertThat(count("SELECT count(*) FROM ing_trace_windows WHERE ingestion_id = ?", keep)).as("another ingestion's trace stays").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_trace_log WHERE ingestion_id = ?", keep)).isEqualTo(1);
    }

    // ── runtimeapi/traces_pg_test.go ───────────────────────────────────────

    private static JsonNode traceOf(JsonNode poll, String id) {
        JsonNode t = poll.get("traces");
        if (t == null) return null;
        for (JsonNode x : t) {
            if (x.get("ingestionId").asString().equals(id)) return x;
        }
        return null;
    }

    /// Go `TestPoll_TracesListOpenWindowsOfTheListedIngestions`: a poll answer
    /// lists the open windows of the ingestions it lists to that runtime and
    /// nothing else: a polled ingestion only to its lease holder, an ended
    /// window not at all, and no window at all as no `traces` field.
    @Test
    void pollListsTheOpenWindowsOfTheListedIngestions() {
        Env e = env();
        Ingestion shared = e.save("shared", SQS, e.viaAccount(), true);
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        Ingestion untraced = e.save("untraced", SQS, e.viaAccount(), true);
        String holder = "rt-h-" + unique();
        String other = "rt-o-" + unique();

        JsonNode r = h.poll(holder);
        assertThat(listed(r)).containsExactlyInAnyOrder(shared.id(), polled.id(), untraced.id());
        assertThat(r.has("traces")).as("nothing is traced: the field is absent, and an older runtime is none the wiser").isFalse();

        JsonNode w1 = enabled(shared.id(), "{\"windowSecs\":300,\"sampleEverySecs\":10}");
        JsonNode w2 = enabled(polled.id(), "{}");
        r = h.poll(holder);
        JsonNode got = traceOf(r, shared.id());
        assertThat(got).as(r.toString()).isNotNull();
        assertThat(got.get("windowId").asString()).isEqualTo(w1.get("windowId").asString());
        assertThat(got.get("windowSecs").asInt()).isEqualTo(300);
        assertThat(got.get("sampleEverySecs").asInt()).isEqualTo(10);
        assertThat(got.get("hardStop").asString()).as("the platform's hard stop").isEqualTo(w1.get("hardStop").asString());
        assertThat(traceOf(r, polled.id())).as("the lease holder is told of its polled ingestion's window").isNotNull();
        assertThat(traceOf(r, polled.id()).get("windowId").asString()).isEqualTo(w2.get("windowId").asString());
        assertThat(traceOf(r, untraced.id())).isNull();

        // Another runtime is given the shared ingestion and so its window, not the polled one it does not hold.
        r = h.poll(other);
        assertThat(traceOf(r, shared.id())).isNotNull();
        assertThat(traceOf(r, polled.id())).as("a polled ingestion's window goes only to its lease holder").isNull();

        // Switched on again: a new window id, so runtimes start afresh.
        JsonNode again = enabled(shared.id(), "{}");
        assertThat(again.get("windowId").asString()).isNotEqualTo(w1.get("windowId").asString());
        assertThat(traceOf(h.poll(holder), shared.id()).get("windowId").asString()).isEqualTo(again.get("windowId").asString());

        // Switched off: an ended window is no longer listed.
        assertThat(disable(shared.id(), admin())).isEqualTo(204);
        h.now.set(CLOCK.instant().plusSeconds(1));
        assertThat(traceOf(h.poll(holder), shared.id())).as("switched off").isNull();
        assertThat(traceOf(h.poll(holder), polled.id())).isNotNull();
        // At its hard stop exactly a window is no longer open.
        h.now.set(Instant.parse(w2.get("hardStop").asString()));
        assertThat(traceOf(h.poll(holder), polled.id())).as("at the hard stop itself").isNull();
        h.now.set(Instant.parse(w2.get("hardStop").asString()).minus(Duration.of(1, ChronoUnit.MICROS)));
        assertThat(traceOf(h.poll(holder), polled.id())).as("a microsecond before it").isNotNull();

        // A window that ran out is not listed either (its hard stop is past).
        h.now.set(CLOCK.instant().plusSeconds(3600));
        assertThat(traceOf(h.poll(holder), polled.id())).as("past its hard stop").isNull();
        // A paused ingestion is not listed, nor its window.
        h.now.set(null);
        enabled(shared.id(), "{}");
        e.pause(shared.id());
        assertThat(traceOf(h.poll(other), shared.id())).as("not listed, not traced").isNull();
    }

    /// Go `TestTraces_AcceptanceRules`: records are accepted only inside the
    /// ingestion's own window: the right window id, dated no later than the
    /// hard stop plus 10 seconds, of an ingestion that was switched on; a record
    /// dated a minute ahead is clamped to arrival and one more than an hour
    /// behind is dropped.
    @Test
    void acceptanceRules() {
        Env e = env();
        Ingestion i = e.save("traced", SQS, e.viaAccount(), true);
        Ingestion untraced = e.save("untraced", SQS, e.viaAccount(), true);
        JsonNode win = enabled(i.id(), "{\"windowSecs\":60}");
        String window = win.get("windowId").asString();
        Instant hardStop = Instant.parse(win.get("hardStop").asString());
        Instant now = CLOCK.instant().truncatedTo(ChronoUnit.MILLIS);
        h.now.set(now);

        var r = traces("rt-1",
                rec(i.id(), window, now.minusSeconds(1), "poll"),
                rec(i.id(), "itw_other", now, "poll"),
                rec(untraced.id(), window, now, "poll"),
                rec("ing_unknown0000", window, now, "poll"),
                rec(i.id(), window, now, "mystery"),
                rec(i.id(), window, now, "poll").put("captureId", ""),
                rec(i.id(), window, now.minusSeconds(7200), "poll"),
                rec(i.id(), window, now, "poll").put("at", 0));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(202);
        assertThat(json(r).get("accepted").asInt()).isEqualTo(1);
        assertThat(json(r).get("dropped").asInt()).isEqualTo(7);
        assertThat(stored(i.id())).hasSize(1);

        r = traces("rt-1", rec(i.id(), window, now.plusSeconds(600), "http"), rec(i.id(), window, now.plusSeconds(30), "exchange"));
        assertThat(json(r).get("accepted").asInt()).as(r.body()).isEqualTo(2);
        Map<String, IngestionTrace.LogRecord> byKind = new HashMap<>();
        for (var rec : stored(i.id())) byKind.put(rec.kind(), rec);
        assertThat(byKind.get("http").at()).as("clamped to arrival").isEqualTo(now);
        assertThat(byKind.get("exchange").at()).isEqualTo(now.plusSeconds(30));
        assertThat(byKind.get("http").createdAt()).as("the platform sets created_at").isEqualTo(now);
        assertThat(byKind.get("exchange").createdAt()).as("created_at is the arrival, not the runtime's at").isEqualTo(now);

        // After the hard stop (+10 s) nothing is accepted: the platform's clock is moved past it so `at` is not clamped back.
        h.now.set(hardStop.plusSeconds(30));
        r = traces("rt-1", rec(i.id(), window, hardStop.plusSeconds(5), "poll"), rec(i.id(), window, hardStop.plusSeconds(20), "poll"));
        assertThat(json(r).get("accepted").asInt()).as(r.body()).isEqualTo(1);
        assertThat(json(r).get("dropped").asInt()).isEqualTo(1);

        // A switched-off window refuses records dated after the switch-off (+10 s).
        CLOCK.set(hardStop.minusSeconds(100));
        Instant off = CLOCK.instant();
        JsonNode w2 = enabled(i.id(), "{}");
        String window2 = w2.get("windowId").asString();
        assertThat(disable(i.id(), admin())).isEqualTo(204);
        h.now.set(off.plusSeconds(60));
        r = traces("rt-1", rec(i.id(), window2, off.minusSeconds(1), "error"), rec(i.id(), window2, off.plusSeconds(40), "error"));
        assertThat(json(r).get("accepted").asInt()).as("captured just before the switch-off, still queued: kept").isEqualTo(1);
        assertThat(json(r).get("dropped").asInt()).isEqualTo(1);
        // The window before is not this one any more.
        r = traces("rt-1", rec(i.id(), window, off.minusSeconds(1), "error"));
        assertThat(json(r).get("accepted").asInt()).as("a replaced window's id").isZero();
    }

    /// Go `TestTraces_LimitsAndIdempotence`: a record's id makes a retried
    /// batch store once, a message is cut to 1000 characters, data over 80 KiB
    /// becomes a stub, 500 records at most, and an ingestion takes 50 records a second.
    @Test
    void limitsAndIdempotence() {
        Env e = env();
        Ingestion i = e.save("limits", SQS, e.viaAccount(), true);
        String window = enabled(i.id(), "{}").get("windowId").asString();
        Instant now = CLOCK.instant();
        h.now.set(now);

        ObjectNode a = rec(i.id(), window, now, "http").put("message", "é".repeat(1500));
        a.putObject("data").put("blob", "x".repeat(100 << 10));
        ObjectNode b = rec(i.id(), window, now, "poll");
        var r = traces("rt-1", a, b);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(202);
        assertThat(json(r).get("accepted").asInt()).isEqualTo(2);
        // The same batch again (a retry) stores nothing new.
        r = traces("rt-1", a, b);
        assertThat(r.statusCode()).isEqualTo(202);
        var recs = stored(i.id());
        assertThat(recs).as("a record id the platform already holds is skipped").hasSize(2);
        for (var rec : recs) {
            assertThat(rec.id()).isEqualTo("itr_" + (rec.kind().equals("http") ? a : b).get("id").asString());
            assertThat(rec.runtimeId()).isEqualTo("rt-1");
            if (!rec.kind().equals("http")) continue;
            assertThat(rec.message().codePointCount(0, rec.message().length())).as("cut to 1000 characters").isEqualTo(1000);
            JsonNode stub = Json.MAPPER.readTree(rec.data());
            assertThat(stub.get("truncated").asBoolean()).isTrue();
            assertThat(stub.get("bytes").asLong()).as("the data's bytes as sent").isEqualTo(("{\"blob\":\"" + "x".repeat(100 << 10) + "\"}").length());
        }

        // 500 records a batch at most.
        ObjectNode[] many = new ObjectNode[501];
        for (int k = 0; k < many.length; k++) many[k] = rec(i.id(), window, now, "poll");
        r = traces("rt-1", many);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).as("the lockfile's maxItems (Go: 422)").isEqualTo("VALIDATION");
        ObjectNode[] five = new ObjectNode[500];
        for (int k = 0; k < five.length; k++) five[k] = rec(i.id(), window, now.minusSeconds(7200), "poll");
        assertThat(json(traces("rt-1", five)).get("dropped").asInt()).as("500 is within").isEqualTo(500);

        // 50 records a second per ingestion: the burst is a second's worth, the rest of a batch counts as dropped.
        Ingestion other = e.save("limits-2", SQS, e.viaAccount(), true);
        String otherWindow = enabled(other.id(), "{}").get("windowId").asString();
        ObjectNode[] burst = new ObjectNode[120];
        for (int k = 0; k < burst.length; k++) burst[k] = rec(other.id(), otherWindow, now, "poll");
        r = traces("rt-1", burst);
        assertThat(r.statusCode()).isEqualTo(202);
        assertThat(json(r).get("accepted").asInt()).isEqualTo(50);
        assertThat(json(r).get("dropped").asInt()).isEqualTo(70);
        // The cap is per ingestion: another one is not held back by it.
        r = traces("rt-1", rec(i.id(), otherWindow, now, "poll"), rec(i.id(), window, now, "poll"));
        assertThat(json(r).get("accepted").asInt()).as(r.body()).isEqualTo(1);
        // A second later the bucket has refilled.
        h.now.set(now.plusSeconds(1));
        r = traces("rt-1", rec(other.id(), otherWindow, now, "poll"));
        assertThat(json(r).get("accepted").asInt()).isEqualTo(1);
        r = traces("rt-1");
        assertThat(r.statusCode()).as("an empty batch").isEqualTo(202);
        assertThat(json(r).get("accepted").asInt()).isZero();
        assertThat(json(r).get("dropped").asInt()).isZero();
        // The runtime id the lockfile's pattern refuses.
        var badId = h.send("POST", BASE + "/traces", RuntimeApiHarness.obj("{\"runtimeId\":\"bad id\",\"records\":[]}"), runtime());
        assertThat(badId.statusCode()).isEqualTo(400);
    }

    /// Go `TestTraces_RuntimeOnly`: the traces route is the runtime's; another
    /// principal is refused. A newer runtime's extra fields are ignored.
    @Test
    void runtimeOnly() {
        Env e = env();
        Ingestion i = e.save("runtime-only", SQS, e.viaAccount(), true);
        String window = enabled(i.id(), "{}").get("windowId").asString();
        ObjectNode body = Json.MAPPER.createObjectNode().put("runtimeId", "rt-1");
        body.putArray("records").add(rec(i.id(), window, Instant.now(), "poll"));
        var r = h.send("POST", BASE + "/traces", body, service(P + "view", VIEW));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(stored(i.id())).isEmpty();
        var operator = h.send("POST", BASE + "/traces", body, admin());
        assertThat(error(operator)).as("an operator with every trace permission is no runtime").isEqualTo("PERMISSION_REQUIRED");
        ObjectNode newer = Json.MAPPER.createObjectNode().put("runtimeId", "rt-1").put("extra", true);
        newer.putArray("records").add(rec(i.id(), window, Instant.now(), "poll").put("futureField", 1));
        r = h.send("POST", BASE + "/traces", newer, runtime());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(202);
        assertThat(stored(i.id())).hasSize(1);
    }

    /// Go `TestReport_PollsAndLastPollAt`: a report stores polls and lastPollAt
    /// on the window beside the counts, a window sent again replaces them, and
    /// the activity read sums polls per period and reads the newest last poll.
    @Test
    void reportPollsAndLastPollAt() {
        Env e = env();
        Ingestion i = e.save("polling", SQS, e.viaAccount(), true);
        String rt = "rt-" + unique();
        Instant t0 = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        h.now.set(t0);
        record W(Instant from, int polls, Instant last) {
        }
        java.util.function.Consumer<List<W>> report = ws -> {
            ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", rt);
            ArrayNode m = b.putArray("metrics");
            for (W w : ws) {
                m.addObject().put("ingestionId", i.id()).put("from", w.from().toString()).put("to", w.from().plusSeconds(60).toString())
                        .put("completed", 0).put("failed", 0).put("records", 0).put("dispatchJobs", 0).put("polls", w.polls())
                        .put("lastPollAt", w.last().toString());
            }
            var r = h.send("POST", BASE + "/report", b, runtime());
            assertThat(r.statusCode()).as(r.body()).isEqualTo(204);
        };
        report.accept(List.of(new W(t0.minusSeconds(180), 4, t0.minusSeconds(150)), new W(t0.minusSeconds(120), 6, t0.minusSeconds(70))));
        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ? AND completed = 0 AND polls > 0 "
                + "AND last_poll_at IS NOT NULL", i.id(), rt)).isEqualTo(2);
        report.accept(List.of(new W(t0.minusSeconds(180), 5, t0.minusSeconds(140))));
        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ? AND polls = 5", i.id(), rt))
                .as("sent again, the window replaces its polls").isEqualTo(1);
        ObjectNode old = Json.MAPPER.createObjectNode().put("runtimeId", rt);
        old.putArray("metrics").addObject().put("ingestionId", i.id()).put("from", t0.minusSeconds(60).toString()).put("to", t0.toString())
                .put("completed", 1).put("failed", 0).put("records", 1).put("dispatchJobs", 1);
        assertThat(h.send("POST", BASE + "/report", old, runtime()).statusCode()).isEqualTo(204);
        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ? AND polls = 0 AND last_poll_at IS NULL",
                i.id(), rt)).as("an older runtime's window reads zero polls, no last poll").isEqualTo(1);
        report.accept(List.of(new W(t0.minusSeconds(300), 1, t0.plusSeconds(86_400))));
        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND last_poll_at = ?", i.id(),
                java.sql.Timestamp.from(t0))).as("a last poll from a clock a day ahead is recorded as now").isEqualTo(1);

        var runtimeRepo = new io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository(IngestionTestKit.DS, IngestionTestKit.REPO,
                IngestionTestKit.CONFIGS);
        var a = runtimeRepo.activityOf(i.id(), t0);
        assertThat(a.day().polls()).as("summed over the windows").isEqualTo(5 + 6 + 1);
        assertThat(a.week().polls()).isEqualTo(5 + 6 + 1);
        assertThat(a.lastPoll()).as("the newest last poll reported").isEqualTo(t0);
    }

    // ── what a trace can carry ─────────────────────────────────────────────

    /// A bound secret's value a runtime puts into trace lines is stored as sent
    /// (Go redacts nothing on the way in: the runtime is trusted to redact), read
    /// back whole by a holder of view-bodies, and withheld from a reader without
    /// it only where the withholding rule reaches: an http record's headers,
    /// query, host, bodies and message; an exchange record's payload, source
    /// and error; a poll record's error; an error record's message and data.
    /// What it does not reach, Go shows too: an http record's URL path, client
    /// and failure, and a poll record's message and every other field of its data.
    @Test
    void aBoundSecretsValueInATraceLineIsHandledAsGoHandlesIt() {
        Env e = env();
        String value = "s3cr3t-" + unique();
        Ingestion i = e.save("secrets", SFTP, e.viaAccount(), true);
        IngestionTestKit.secret(e.app().code(), e.client().id(), "sftp-password", value);
        String holder = "rt-" + unique();
        assertThat(listed(h.poll(holder))).contains(i.id());
        var fetched = h.send("GET", RuntimeApiHarness.secretPath(i.id(), "sftp-password", holder), null, runtime());
        assertThat(json(fetched).get("value").asString()).as("the runtime holds the value").isEqualTo(value);
        String window = enabled(i.id(), "{}").get("windowId").asString();
        Instant now = CLOCK.instant();
        h.now.set(now);

        ObjectNode withheldHttp = rec(i.id(), window, now, "http").put("message", "GET https://h/x?password=" + value);
        withheldHttp.set("data", RuntimeApiHarness.obj("{\"client\":\"sftp\",\"request\":{\"method\":\"GET\",\"url\":\"https://user:" + value
                + "@h/x?password=" + value + "\",\"headers\":{\"Authorization\":[\"" + value + "\"]},\"body\":\"" + value + "\"},"
                + "\"response\":{\"status\":401,\"body\":\"" + value + "\"},\"durationMs\":1,\"attempt\":1}"));
        ObjectNode exchange = rec(i.id(), window, now, "exchange").put("message", "file " + value);
        exchange.set("data", RuntimeApiHarness.obj("{\"source\":{\"file\":\"" + value + "\"},\"payload\":\"" + value + "\",\"error\":\""
                + value + "\",\"records\":1,\"jobs\":1,\"outcome\":\"completed\"}"));
        ObjectNode pollError = rec(i.id(), window, now, "poll").put("message", "poll");
        pollError.set("data", RuntimeApiHarness.obj("{\"outcome\":\"failed\",\"error\":\"login " + value + " refused\"}"));
        ObjectNode error = rec(i.id(), window, now, "error").put("message", "boom " + value);
        error.set("data", RuntimeApiHarness.obj("{\"error\":\"" + value + "\"}"));
        var r = traces(holder, withheldHttp, exchange, pollError, error);
        assertThat(json(r).get("accepted").asInt()).as(r.body()).isEqualTo(4);
        for (var rec : stored(i.id())) {
            assertThat(rec.message() + rec.data()).as("stored as sent: %s", rec.kind()).contains(value);
        }
        var full = h.send("GET", "/api/ingestions/" + i.id() + "/trace-log", null, admin());
        assertThat(full.body()).as("a holder of view-bodies reads it").contains(value);
        var metadata = h.send("GET", "/api/ingestions/" + i.id() + "/trace-log", null, anchor(P + "view", VIEW));
        assertThat(metadata.statusCode()).isEqualTo(200);
        assertThat(metadata.body()).as("withheld from a reader without view-bodies").doesNotContain(value);

        // Where Go's rule does not reach, the value is shown to that reader too.
        sql("DELETE FROM ing_trace_log WHERE ingestion_id = ?", i.id());
        ObjectNode pathAndFailure = rec(i.id(), window, now, "http");
        pathAndFailure.set("data", RuntimeApiHarness.obj("{\"client\":\"" + value + "\",\"request\":{\"method\":\"GET\",\"url\":\"https://h/keys/"
                + value + "\"},\"response\":null,\"durationMs\":1,\"attempt\":1,\"failure\":\"refused " + value + "\"}"));
        ObjectNode pollMessage = rec(i.id(), window, now, "poll").put("message", "poll as " + value);
        pollMessage.set("data", RuntimeApiHarness.obj("{\"outcome\":\"ok\",\"note\":\"" + value + "\"}"));
        assertThat(json(traces(holder, pathAndFailure, pollMessage)).get("accepted").asInt()).isEqualTo(2);
        metadata = h.send("GET", "/api/ingestions/" + i.id() + "/trace-log", null, anchor(P + "view", VIEW));
        Map<String, JsonNode> byKind = new HashMap<>();
        json(metadata).get("records").forEach(x -> byKind.put(x.get("kind").asString(), x));
        JsonNode hd = byKind.get("http").get("data");
        assertThat(hd.get("request").get("url").asString()).as("the URL path is kept").isEqualTo("/keys/" + value);
        assertThat(hd.get("client").asString()).as("the client is kept").isEqualTo(value);
        assertThat(hd.get("failure").asString()).as("the failure is kept").isEqualTo("refused " + value);
        assertThat(byKind.get("http").get("message").asString()).isEqualTo("GET /keys/" + value);
        assertThat(byKind.get("poll").get("message").asString()).as("a poll keeps its message").isEqualTo("poll as " + value);
        assertThat(byKind.get("poll").get("data").get("note").asString()).as("and every field but error").isEqualTo(value);
        assertThat(byKind.get("poll").has("redacted")).as("nothing withheld from a poll without an error").isFalse();
    }

    /// Found in Go and mirrored: one record id twice in a batch is counted
    /// accepted twice and stored once (the insert skips the second).
    @Test
    void oneIdTwiceInABatchIsCountedTwiceAndStoredOnce() {
        Env e = env();
        Ingestion i = e.save("one-statement", SQS, e.viaAccount(), true);
        String window = enabled(i.id(), "{}").get("windowId").asString();
        h.now.set(CLOCK.instant());
        String rt = "r".repeat(100);
        ObjectNode dup = rec(i.id(), window, CLOCK.instant(), "poll");
        var r = traces(rt, dup, dup.deepCopy().put("message", "the same id twice in one batch"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(202);
        assertThat(json(r).get("accepted").asInt()).as("both counted, as Go counts them").isEqualTo(2);
        assertThat(stored(i.id())).as("the second of one id is skipped by the insert").hasSize(1);
        assertThat(stored(i.id()).getFirst().message()).isEqualTo("poll message");
        assertThat(stored(i.id()).getFirst().runtimeId()).isEqualTo(rt);
    }
}
