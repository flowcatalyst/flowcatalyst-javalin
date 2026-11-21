package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Env;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Who;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.BASE;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.P;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.RUNTIME;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SQS;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.anchor;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.conforms;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.env;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.error;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.json;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.obj;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.runtime;
import static org.assertj.core.api.Assertions.assertThat;

/// Test connection over HTTP (`docs/spec/ingestion.md` §13.4): Go
/// `runtimeapi/api_pg_test.go` `TestIngestionTest_Lifecycle`,
/// `_PermissionAndReach`, `config_pg_test.go`
/// `TestConfig_TestsAreQueuedWithTheEffectiveDefinition` and
/// `api/hardening_pg_test.go` `TestSourceAddressGuard`'s test half, test for
/// test. Beyond Go: the answer over the runtime's real report with its
/// excerpt kept for a definition that keeps payloads, the request kept to the
/// operator's reach by application, a request a runtime outside the
/// operator's kind never sees, every answer against the lockfile.
class IngestionTestConnectionApiTest {

    private static final List<String> OPERATOR = List.of(P + "view", P + "create", P + "update", P + "test");
    private static RuntimeApiHarness h;

    @BeforeAll
    static void start() {
        h = new RuntimeApiHarness();
    }

    @AfterAll
    static void stop() {
        h.close();
    }

    @AfterEach
    void forget() {
        h.forget();
    }

    private static Who operator(String... more) {
        var perms = new java.util.ArrayList<>(OPERATOR);
        perms.addAll(List.of(more));
        return anchor(perms.toArray(String[]::new));
    }

    private static HttpResponse<String> queue(JsonNode body, Who who) {
        var r = h.send("POST", "/api/ingestion-tests", body, who);
        if (r.statusCode() == 202) conforms(json(r), "IngestionTestResponse");
        return r;
    }

    private static HttpResponse<String> get(String id, Who who) {
        var r = h.send("GET", "/api/ingestion-tests/" + id, null, who);
        if (r.statusCode() == 200) conforms(json(r), "IngestionTestResponse");
        return r;
    }

    private static String custom(String kind) {
        return "{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"settings\":{}}";
    }

    private static ObjectNode definition(Env e, String source, boolean keep) {
        return obj("{\"name\":\"Orders\"," + (keep ? "\"keepFailedPayloads\":true," : "") + "\"source\":" + source
                + ",\"split\":{\"kind\":\"none\"},\"target\":" + e.target("") + "}");
    }

    private static ObjectNode unsaved(Env e, JsonNode def) {
        ObjectNode b = Json.MAPPER.createObjectNode().put("application", e.app().code()).put("client", e.client().identifier());
        b.set("definition", def);
        return b;
    }

    /// Test connection end to end: queued by the operator, taken by a runtime
    /// that carries the kind at its next poll, answered through its report, read back.
    @Test
    void lifecycle() {
        Env e = env();
        String kind = "mix" + unique();
        Ingestion i = e.save("custom", custom(kind), e.target(""), true);

        var r = queue(Json.MAPPER.createObjectNode().put("ingestionId", i.id()), operator());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(202);
        String id = json(r).get("id").asString();
        assertThat(id).startsWith("itr_");
        assertThat(json(r).get("status").asString()).isEqualTo("PENDING");
        assertThat(json(r).get("kind").asString()).isEqualTo(kind);
        assertThat(json(r).get("ingestionId").asString()).isEqualTo(i.id());
        assertThat(json(r).get("notice").asString()).as("waiting for a runtime is not a failure").isEqualTo("no runtime carries this kind");
        assertThat(count("SELECT count(*) FROM ing_test_requests WHERE id = ? AND requested_by = ?", id, operator().id())).isEqualTo(1);

        String rt = "rt-" + unique();
        JsonNode polled = h.poll(rt, "{\"kind\":\"" + kind + "\"}");
        JsonNode tests = polled.get("tests");
        assertThat(tests).hasSize(1);
        assertThat(tests.get(0).get("id").asString()).isEqualTo(id);
        JsonNode ri = tests.get(0).get("ingestion");
        assertThat(ri.get("id").asString()).isEqualTo(i.id());
        assertThat(ri.get("code").asString()).isEqualTo("custom");
        assertThat(ri.get("version").asInt()).as("a test's version is 0").isZero();
        assertThat(ri.get("clientIdentifier").asString()).isEqualTo(e.client().identifier());
        assertThat(ri.get("source").get("kind").asString()).isEqualTo("custom");
        assertThat(ri.get("source").get("type").asString()).isEqualTo(kind);
        assertThat(Instant.parse(tests.get(0).get("expiresAt").asString())).isAfter(Instant.now());
        var running = get(id, operator());
        assertThat(json(running).get("status").asString()).isEqualTo("RUNNING");
        assertThat(json(running).get("runtimeId").asString()).isEqualTo(rt);
        assertThat(json(running).has("notice")).as("a runtime carries it now").isFalse();
        assertThat(h.poll("rt-" + unique(), "{\"kind\":\"" + kind + "\"}").get("tests")).as("taken once").isEmpty();

        ObjectNode answer = obj("{\"runtimeId\":\"" + rt + "\",\"tests\":[{\"id\":\"" + id + "\",\"outcome\":\"NO_RESULTS\","
                + "\"steps\":[\"logged in\",\"asked once\"],\"records\":0,\"excerpt\":\"{}\"}]}");
        assertThat(h.send("POST", BASE + "/report", answer, runtime()).statusCode()).isEqualTo(204);
        r = get(id, operator());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("status").asString()).isEqualTo("DONE");
        assertThat(json(r).get("outcome").asString()).isEqualTo("NO_RESULTS");
        assertThat(json(r).get("steps")).isEqualTo(Json.MAPPER.readTree("[\"logged in\",\"asked once\"]"));
        assertThat(json(r).get("records").asLong()).isZero();
        assertThat(json(r).has("excerpt")).as("the ingestion does not keep payloads").isFalse();
        assertThat(json(r).get("runtimeId").asString()).isEqualTo(rt);
        assertThat(json(r).get("completedAt").asString()).isNotEmpty();

        // Once answered there is no notice, even with no runtime left that carries the kind.
        sql("DELETE FROM ing_runtimes");
        assertThat(json(get(id, operator())).has("notice")).isFalse();

        // A definition that is not saved yet is tried the same way, as ing_test, version 0.
        var u = queue(unsaved(e, definition(e, custom(kind), true)), operator());
        assertThat(u.statusCode()).as(u.body()).isEqualTo(202);
        assertThat(json(u).has("ingestionId")).isFalse();
        tests = h.poll(rt, "{\"kind\":\"" + kind + "\"}").get("tests");
        assertThat(tests).hasSize(1);
        assertThat(tests.get(0).get("ingestion").get("id").asString()).isEqualTo("ing_test");
        assertThat(tests.get(0).get("ingestion").get("code").asString()).isEqualTo("test");
        assertThat(tests.get(0).get("ingestion").get("applicationCode").asString()).isEqualTo(e.app().code());
        assertThat(tests.get(0).get("ingestion").get("keepFailedPayloads").asBoolean()).isTrue();
        String uid = json(u).get("id").asString();
        answer = obj("{\"runtimeId\":\"" + rt + "\",\"tests\":[{\"id\":\"" + uid + "\",\"outcome\":\"RESULTS\",\"steps\":[\"ok\"],"
                + "\"excerpt\":\"id,name\"}]}");
        assertThat(h.send("POST", BASE + "/report", answer, runtime()).statusCode()).isEqualTo(204);
        assertThat(json(get(uid, operator())).get("excerpt").asString()).as("kept: the definition keeps payloads").isEqualTo("id,name");

        // An answer with no steps leaves them out.
        var bare = queue(unsaved(e, definition(e, custom(kind), false)), operator());
        assertThat(h.poll(rt, "{\"kind\":\"" + kind + "\"}").get("tests")).hasSize(1);
        String bid = json(bare).get("id").asString();
        assertThat(h.send("POST", BASE + "/report", obj("{\"runtimeId\":\"" + rt + "\",\"tests\":[{\"id\":\"" + bid
                + "\",\"outcome\":\"NOT_SUPPORTED\",\"steps\":[]}]}"), runtime()).statusCode()).isEqualTo(204);
        var bareGot = json(get(bid, operator()));
        assertThat(bareGot.get("outcome").asString()).isEqualTo("NOT_SUPPORTED");
        assertThat(bareGot.has("steps")).as("left out when empty (Go omitempty)").isFalse();

        // Unanswered, a request expires after two minutes (the operator's routes use the real
        // clock, so the expiry is moved back).
        var late = queue(unsaved(e, definition(e, custom(kind), false)), operator());
        assertThat(Duration.between(Instant.parse(json(late).get("createdAt").asString()),
                Instant.parse(json(late).get("expiresAt").asString()))).isEqualTo(Duration.ofMinutes(2));
        sql("UPDATE ing_test_requests SET expires_at = now() - interval '1 second' WHERE id = ?", json(late).get("id").asString());
        assertThat(json(get(json(late).get("id").asString(), operator())).get("status").asString()).isEqualTo("EXPIRED");
    }

    /// The test routes need the test grant, and reach is by client and application.
    @Test
    void permissionAndReach() {
        Env e = env();
        Ingestion i = e.save("sqs", SQS, e.target(""), true);
        var r = queue(Json.MAPPER.createObjectNode().put("ingestionId", i.id()), operator());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(202);
        String id = json(r).get("id").asString();

        Who noTest = anchor(P + "view", RUNTIME);
        assertThat(queue(Json.MAPPER.createObjectNode().put("ingestionId", i.id()), noTest).statusCode()).isEqualTo(403);
        assertThat(get(id, noTest).statusCode()).isEqualTo(403);

        Who elsewhere = operator().atClient("clt_someoneelse0");
        assertThat(queue(Json.MAPPER.createObjectNode().put("ingestionId", i.id()), elsewhere).statusCode()).as("another client's ingestion")
                .isEqualTo(403);
        assertThat(get(id, elsewhere).statusCode()).isEqualTo(403);
        Who otherApp = operator().boundTo("app_other0000000");
        assertThat(queue(Json.MAPPER.createObjectNode().put("ingestionId", i.id()), otherApp).statusCode()).as("another application's")
                .isEqualTo(403);
        assertThat(get(id, otherApp).statusCode()).isEqualTo(403);
        Who otherAppIdentity = anchor(P + "test", P + "runtime-identity").boundTo("app_other0000000");
        var u = queue(unsaved(e, definition(e, SQS, false)), otherAppIdentity);
        assertThat(u.statusCode()).as("an unsaved one of another application: %s", u.body()).isEqualTo(403);
        assertThat(error(u)).isEqualTo("SCOPE_FORBIDDEN");
        var otherClient = IngestionTestKit.client("Other");
        u = queue(unsaved(e, definition(e, SQS, false)), anchor(P + "test", P + "runtime-identity").atClient(otherClient.id()));
        assertThat(u.statusCode()).as("an unsaved one for a client out of reach: %s", u.body()).isEqualTo(403);
        assertThat(count("SELECT count(*) FROM ing_test_requests WHERE client_id = ? AND ingestion_id IS NULL", e.client().id())).isZero();

        var missing = get("itr_nothing00000", operator());
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(error(missing)).isEqualTo("INGESTION_TEST_NOT_FOUND");
        assertThat(json(missing).get("message").asString()).isEqualTo("Ingestion test not found: itr_nothing00000");
        var nothing = queue(Json.MAPPER.createObjectNode(), operator());
        assertThat(nothing.statusCode()).as("names nothing to test").isEqualTo(400);
        assertThat(error(nothing)).isEqualTo("INGESTION_TEST_INVALID");
        assertThat(json(nothing).get("message").asString()).isEqualTo("name either ingestionId, or application, client and definition");
        assertThat(queue(Json.MAPPER.createObjectNode().put("ingestionId", i.id()).put("application", e.app().code()), operator())
                .statusCode()).as("names both").isEqualTo(400);
        assertThat(queue(Json.MAPPER.createObjectNode().put("ingestionId", "ing_nothing0000"), operator()).statusCode()).isEqualTo(404);
    }

    /// A test of a saved ingestion is given the effective definition; so is a
    /// test of an unsaved one, from the entry read when it is queued. A missing
    /// entry is a 400, not a test no runtime could run; an unsaved test is
    /// judged as a save would be; `config: true` in an unsaved definition needs the code.
    @Test
    void testsAreQueuedWithTheEffectiveDefinition() {
        Env e = env();
        String key = "vendor-" + unique();
        String source = "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}";
        Ingestion saved = e.save("feed", source, e.target(""), true);
        Who bind = operator(P + "bind-secrets");

        var r = queue(Json.MAPPER.createObjectNode().put("ingestionId", saved.id()), bind);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_MISSING");
        assertThat(json(r).get("message").asString()).isEqualTo("the config entry " + key
                + " is not set for this client; set it (PUT /api/ingestions/{id}/config) before testing");
        ObjectNode body = unsaved(e, definition(e, source, false));
        r = queue(body, bind);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_MISSING");

        IngestionTestKit.entry(e.app().code(), e.client().id(), key, "{\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\","
                + "\"username\":\"feed\",\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\","
                + "\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}");
        for (var c : Map.of("saved", (JsonNode) Json.MAPPER.createObjectNode().put("ingestionId", saved.id()), "unsaved", body).entrySet()) {
            r = queue(c.getValue(), bind);
            assertThat(r.statusCode()).as("%s: %s", c.getKey(), r.body()).isEqualTo(202);
            String def = (String) IngestionRuntimeJobsApiTest.row("SELECT definition::text AS d FROM ing_test_requests WHERE id = ?",
                    json(r).get("id").asString()).get("d");
            assertThat(def).as(c.getKey()).contains("\"host\": \"sftp.example.com\"").doesNotContain("config")
                    .contains("https://hooks.example.com/orders");
        }

        // An unsaved test is judged as a save would be: bind-secrets for the secret the entry points at a host.
        r = queue(body, operator());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");

        // config: true in an unsaved definition needs the code.
        r = queue(unsaved(e, definition(e, "{\"kind\":\"sftp\",\"config\":true}", false)), bind);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_KEY_UNKNOWN");
        // ... and with it, the entry under the code is read.
        IngestionTestKit.entry(e.app().code(), e.client().id(), "with-code", "{\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\","
                + "\"username\":\"feed\",\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\","
                + "\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}");
        ObjectNode withCode = unsaved(e, definition(e, "{\"kind\":\"sftp\",\"config\":true}", false)).put("code", " with-code ");
        assertThat(queue(withCode, bind).statusCode()).isEqualTo(202);

        // An invalid entry is refused with its problems, each naming the entry.
        IngestionTestKit.entry(e.app().code(), e.client().id(), key, "{\"host\":7}");
        r = queue(Json.MAPPER.createObjectNode().put("ingestionId", saved.id()), bind);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("(config entry " + key + ")");
    }

    /// The outbound guard refuses a loopback, link-local or metadata address
    /// when a test is queued, a saved definition included (one saved before the
    /// guard existed).
    @Test
    void sourceAddressGuard() {
        Env e = env();
        String loop = "{\"kind\":\"sftp\",\"host\":\"169.254.169.254\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
                + "\"credential\":{\"name\":\"pw\"},\"every\":\"PT5M\"}";
        var r = queue(unsaved(e, definition(e, loop, false)), operator(P + "bind-secrets"));
        assertThat(r.statusCode()).as("an unsaved definition: %s", r.body()).isEqualTo(400);
        assertThat(r.body()).contains("source.host");

        Ingestion old = e.save("old", SQS, e.target(""), true);
        sql("UPDATE ing_ingestions SET source = ?::jsonb WHERE id = ?",
                "{\"kind\":\"sftp\",\"host\":\"localhost\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\",\"credential\":{\"name\":\"pw\"},"
                        + "\"every\":\"PT5M\"}", old.id());
        r = queue(Json.MAPPER.createObjectNode().put("ingestionId", old.id()), operator());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("source.host");
        assertThat(count("SELECT count(*) FROM ing_test_requests WHERE ingestion_id = ?", old.id())).isZero();
    }
}
