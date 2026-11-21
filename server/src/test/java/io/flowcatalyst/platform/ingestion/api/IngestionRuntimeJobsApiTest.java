package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Env;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures.Store;
import io.flowcatalyst.platform.subscription.Subscription;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.stream.FanOut;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SFTP;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SQS;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.anchor;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.body;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.conforms;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.env;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.error;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.jobsPath;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.json;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.listed;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.rec;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.records;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.runtime;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.service;
import static org.assertj.core.api.Assertions.assertThat;

/// The runtime's jobs call over HTTP (`docs/spec/ingestion.md` §13.1): Go
/// `runtimeapi/jobs_pg_test.go` (the jobs tests), `events_pg_test.go`,
/// `payload_pg_test.go`, `hardening_pg_test.go` (`TestJobs_*` and the jobs half
/// of `TestRuntime_DatabaseClock`) and `config_pg_test.go`
/// `TestConfig_JobsUseTheValuesTargetUrl`, test for test. Beyond Go: concurrent
/// duplicate requests (real transactions), the lease row held while the jobs
/// are made, what a refused request leaves (no job, key or payload row; an
/// offloaded segment, as Go leaves it), the store down, every answer against
/// the lockfile.
class IngestionRuntimeJobsApiTest {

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

    private static HttpResponse<String> post(String id, String runtime, JsonNode body) {
        var r = h.send("POST", jobsPath(id, runtime), body, runtime());
        if (r.statusCode() == 200) conforms(json(r), "CreateJobsResponse");
        return r;
    }

    private static JsonNode results(HttpResponse<String> r) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json(r).get("results");
    }

    /// One row as column → value (text columns as strings).
    static Map<String, Object> row(String query, Object... args) {
        try (var c = IngestionTestKit.DS.getConnection(); PreparedStatement ps = c.prepareStatement(query)) {
            for (int n = 0; n < args.length; n++) ps.setObject(n + 1, args[n]);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).as("a row for " + query).isTrue();
                ResultSetMetaData md = rs.getMetaData();
                Map<String, Object> out = new HashMap<>();
                for (int k = 1; k <= md.getColumnCount(); k++) out.put(md.getColumnLabel(k), rs.getObject(k));
                return out;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static Map<String, Object> job(String id) {
        return row("SELECT source, code, target_url, mode, payload, payload_content_type, dispatch_pool_id, connection_id, "
                + "service_account_id, client_id, message_group, correlation_id, subject, external_id, metadata::text AS metadata, "
                + "data_only, kind FROM msg_dispatch_jobs WHERE id = ?", id);
    }

    static Map<String, Object> event(String id) {
        return row("SELECT type, source, subject, data::text AS data, client_id, message_group, correlation_id, deduplication_id "
                + "FROM msg_events WHERE id = ?", id);
    }

    // ── jobs_pg_test.go ────────────────────────────────────────────────────

    /// A job is built from the ingestion's own target: its code and URL, the pool
    /// resolved, the connection (so pausing it holds the job) with the
    /// connection's account signing, the ingestion's client and mode, a source
    /// naming the ingestion, and metadata naming it and the runtime.
    @Test
    void builtFromTheIngestionsTarget() {
        Env e = env();
        Ingestion i = e.save("via-connection", SQS, e.viaConnection(), true);
        String rt = "rt-" + unique();
        h.poll(rt);

        var r = post(i.id(), rt, body(rec("{\"order\":1}").put("payloadContentType", "application/x-ndjson").put("messageGroup", "order-1")
                .put("externalId", "ext-1").put("correlationId", "corr-1").put("subject", "orders/1"), rec("plain")));
        JsonNode res = results(r);
        assertThat(json(r).get("created").asInt()).isEqualTo(2);
        assertThat(json(r).get("kind").asString()).isEqualTo("DISPATCH_JOB");
        assertThat(res).hasSize(2);

        var j = job(res.get(0).get("id").asString());
        assertThat(j.get("source")).isEqualTo("ingestion:" + e.app().code() + ":via-connection");
        assertThat(j.get("code")).isEqualTo(e.app().code() + ":orders:order:received");
        assertThat(j.get("target_url")).isEqualTo("https://hooks.example.com/orders");
        assertThat(j.get("mode")).isEqualTo("NEXT_ON_ERROR");
        assertThat(j.get("dispatch_pool_id")).isEqualTo(e.pool().id());
        assertThat(j.get("connection_id")).as("the job carries the connection, so its pause holds it").isEqualTo(e.connection().id());
        assertThat(j.get("service_account_id")).as("the connection's account signs").isEqualTo(e.connection().serviceAccountId());
        assertThat(j.get("client_id")).isEqualTo(e.client().id());
        assertThat(j.get("payload")).isEqualTo("{\"order\":1}");
        assertThat(j.get("payload_content_type")).isEqualTo("application/x-ndjson");
        assertThat(j.get("message_group")).isEqualTo("order-1");
        assertThat(j.get("external_id")).isEqualTo("ext-1");
        assertThat(j.get("correlation_id")).isEqualTo("corr-1");
        assertThat(j.get("subject")).isEqualTo("orders/1");
        assertThat(j.get("kind")).isEqualTo("EVENT");
        assertThat(Json.MAPPER.readTree((String) j.get("metadata"))).containsExactlyInAnyOrder(
                Json.MAPPER.readTree("{\"key\":\"ingestionId\",\"value\":\"" + i.id() + "\"}"),
                Json.MAPPER.readTree("{\"key\":\"runtimeId\",\"value\":\"" + rt + "\"}"));
        assertThat(job(res.get(1).get("id").asString()).get("payload_content_type")).as("the default content type")
                .isEqualTo("application/json");

        // Without a connection, the explicit service account signs.
        Ingestion direct = e.save("via-account", SQS, e.viaAccount(), true);
        j = job(results(post(direct.id(), rt, records(1, "a"))).get(0).get("id").asString());
        assertThat(j.get("connection_id")).isNull();
        assertThat(j.get("service_account_id")).isEqualTo(e.account().id());

        // And with neither, the delivery is unsigned.
        Ingestion bare = e.save("bare", SQS, e.target(""), true);
        j = job(results(post(bare.id(), rt, records(1, "b"))).get(0).get("id").asString());
        assertThat(j.get("connection_id")).isNull();
        assertThat(j.get("service_account_id")).isNull();
    }

    /// Where a job goes, what signs it and for whom are the ingestion's: a field
    /// for any of them in a record is refused (huma's 422 is this port's 400
    /// `VALIDATION`), and one beside the records is ignored.
    @Test
    void runtimeCannotChangeTheTarget() {
        Env e = env();
        Ingestion i = e.save("fixed", SQS, e.viaConnection(), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        for (String field : List.of("targetUrl", "code", "dispatchPoolId", "serviceAccountId", "clientId", "clientCode", "connectionId",
                "mode", "source")) {
            var r = post(i.id(), rt, body(rec("x").put(field, "https://evil.example.com")));
            assertThat(r.statusCode()).as("%s in a record: %s", field, r.body()).isEqualTo(400);
            assertThat(error(r)).isEqualTo("VALIDATION");
        }
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE dispatch_pool_id = ?", e.pool().id())).as("nothing was made").isZero();

        ObjectNode b = body(rec("x")).put("targetUrl", "https://evil.example.com").put("clientId", "clt_other0000000")
                .put("serviceAccountId", "sac_other0000000");
        var j = job(results(post(i.id(), rt, b)).get(0).get("id").asString());
        assertThat(j.get("target_url")).isEqualTo("https://hooks.example.com/orders");
        assertThat(j.get("client_id")).isEqualTo(e.client().id());
        assertThat(j.get("service_account_id")).isEqualTo(e.connection().serviceAccountId());
    }

    /// An externalId makes one job per ingestion however often it is sent,
    /// across requests and within one; another ingestion's same key is its own.
    @Test
    void externalIdIsIdempotent() {
        Env e = env();
        Ingestion i = e.save("idem", SQS, e.viaAccount(), true);
        Ingestion other = e.save("idem-other", SQS, e.viaAccount(), true);
        String rt = "rt-" + unique();
        h.poll(rt);

        var first = post(i.id(), rt, body(rec("1").put("externalId", "k1"), rec("2").put("externalId", "k2")));
        JsonNode firstRes = results(first);
        assertThat(json(first).get("created").asInt()).isEqualTo(2);

        var again = post(i.id(), rt, body(rec("2").put("externalId", "k2"), rec("3").put("externalId", "k3"), rec("4"),
                rec("3 again").put("externalId", "k3")));
        JsonNode res = results(again);
        assertThat(json(again).get("created").asInt()).as("k3 once and the record with no key").isEqualTo(2);
        assertThat(res).hasSize(4);
        assertThat(res.get(0).get("id")).as("the redelivery answers the job it made").isEqualTo(firstRes.get(1).get("id"));
        assertThat(res.get(0).get("existing").asBoolean()).isTrue();
        assertThat(res.get(3).get("id")).as("the same key within one request is one job").isEqualTo(res.get(1).get("id"));
        assertThat(res.get(3).get("existing").asBoolean()).isTrue();
        assertThat(res.get(1).has("existing")).isFalse();
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE external_id = 'k2' AND source = ?", e.source() + "idem")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE external_id = 'k3' AND source = ?", e.source() + "idem")).isEqualTo(1);
        assertThat(job(res.get(1).get("id").asString()).get("payload")).as("the first record of a key wins").isEqualTo("3");

        var r = post(other.id(), rt, body(rec("1").put("externalId", "k1")));
        assertThat(json(r).get("created").asInt()).as("keys are per ingestion").isEqualTo(1);
        assertThat(results(r).get(0).get("id")).isNotEqualTo(firstRes.get(0).get("id"));
    }

    /// The runtime must have reported the ingestion's kind, and for a polled
    /// source hold its lease.
    @Test
    void kindAndLease() {
        Env e = env();
        h.now.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        Ingestion shared = e.save("shared", SQS, e.viaAccount(), true);
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        ObjectNode b = records(1, "x");

        String never = "rt-never-" + unique();
        var r = post(shared.id(), never, b);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).as("a runtime that has not polled carries nothing").isEqualTo("RUNTIME_KIND_NOT_CARRIED");
        assertThat(json(r).get("message").asString())
                .isEqualTo("runtime " + never + " has not reported that it carries kind sqs; it must poll first");

        String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
        h.poll(holder);
        assertThat(post(shared.id(), holder, b).statusCode()).isEqualTo(200);
        assertThat(post(polled.id(), holder, b).statusCode()).as("the holder of the lease").isEqualTo(200);

        h.poll(other);
        assertThat(post(shared.id(), other, b).statusCode()).as("a shared source is any carrier's").isEqualTo(200);
        r = post(polled.id(), other, b);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("LEASE_NOT_HELD");
        assertThat(json(r).get("message").asString()).isEqualTo("runtime " + other + " does not hold the lease of ingestion " + polled.id());

        String limited = "rt-l-" + unique();
        h.poll(limited, "{\"kind\":\"http\"}");
        r = post(shared.id(), limited, b);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).as("it reported http only, not sqs").isEqualTo("RUNTIME_KIND_NOT_CARRIED");

        h.now.set(h.now.get().plus(Duration.ofMinutes(4))); // the holder's lease runs out unrenewed
        assertThat(error(post(polled.id(), holder, b))).isEqualTo("LEASE_NOT_HELD");
    }

    /// Only a live, active ingestion takes jobs.
    @Test
    void unknownPausedAndNotLive() {
        Env e = env();
        String rt = "rt-" + unique();
        h.poll(rt);
        ObjectNode b = records(1, "x");

        var missing = post("ing_nothing0000", rt, b);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(error(missing)).isEqualTo("INGESTION_NOT_FOUND");

        Ingestion paused = e.save("paused", SQS, e.viaAccount(), true);
        e.pause(paused.id());
        var r = post(paused.id(), rt, b);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_NOT_LIVE");
        assertThat(json(r).get("message").asString()).isEqualTo("ingestion " + paused.id() + " is paused or has no live version");

        Ingestion draft = e.save("draft", SQS, e.viaAccount(), false);
        assertThat(error(post(draft.id(), rt, b))).isEqualTo("INGESTION_NOT_LIVE");
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source IN (?, ?)", e.source() + "paused", e.source() + "draft")).isZero();

        // A target that no longer resolves is a conflict on the ingestion.
        Ingestion broken = e.save("broken", SQS, e.viaAccount(), true);
        IngestionTestKit.save(e.pool().suspend());
        r = post(broken.id(), rt, b);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_TARGET_INVALID");
    }

    /// A request carries at most 1000 records, and 1000 is fine.
    @Test
    void recordCap() {
        Env e = env();
        Ingestion i = e.save("cap", SQS, e.viaAccount(), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        var r = post(i.id(), rt, records(1001, "over"));
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", i.id())).isZero();

        r = post(i.id(), rt, records(1000, "full"));
        assertThat(results(r)).hasSize(1000);
        assertThat(json(r).get("created").asInt()).isEqualTo(1000);
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source = ?", e.source() + "cap")).isEqualTo(1000);
    }

    /// A record that cannot become a job is answered with its error; the rest of
    /// the request is made, and a refused record claims no key.
    @Test
    void recordErrorsAreIsolated() {
        Env e = env();
        Ingestion i = e.save("isolated", SQS, e.viaAccount(), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        var r = post(i.id(), rt, body(rec("ok-0").put("externalId", "i0"), rec(""), rec("long group").put("messageGroup", "g".repeat(201)),
                rec("blank key").put("externalId", "  "), rec("ok-4").put("externalId", "i4")));
        JsonNode res = results(r);
        assertThat(json(r).get("created").asInt()).isEqualTo(2);
        assertThat(res).hasSize(5);
        Map<Integer, String> want = Map.of(1, "payload is required", 2, "messageGroup is longer than 200 characters",
                3, "externalId may not be blank");
        want.forEach((n, w) -> {
            assertThat(res.get(n).get("index").asInt()).isEqualTo(n);
            assertThat(res.get(n).get("error").asString()).isEqualTo(w);
            assertThat(res.get(n).has("id")).isFalse();
        });
        for (int n : new int[]{0, 4}) {
            assertThat(res.get(n).get("id").asString()).isNotEmpty();
            assertThat(res.get(n).has("error")).isFalse();
        }
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source = ?", e.source() + "isolated")).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", i.id())).as("a refused record claims no key").isEqualTo(2);
    }

    /// The runtime permission is needed, and reach still applies: a forged or
    /// mis-provisioned runtime account (below anchor tier, or an application's)
    /// is refused even for its own client's ingestion.
    @Test
    void permissionAndReach() {
        Env e = env();
        Ingestion i = e.save("reach", SQS, e.viaAccount(), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        ObjectNode b = records(1, "x");
        assertThat(h.send("POST", jobsPath(i.id(), rt), b, service(RuntimeApiHarness.P + "view", RuntimeApiHarness.P + "test"))
                .statusCode()).isEqualTo(403);
        var r = h.send("POST", jobsPath(i.id(), rt), b, runtime().atClient(e.client().id()));
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_RUNTIME_ANCHOR_REQUIRED");
        r = h.send("POST", jobsPath(i.id(), rt), b, runtime().boundTo(e.app().id()));
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_RUNTIME_APPLICATION_BOUND");
        assertThat(post(i.id(), rt, b).statusCode()).as("the runtime role is platform-wide").isEqualTo(200);
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source = ?", e.source() + "reach")).as("only the runtime's").isEqualTo(1);
    }

    // ── events_pg_test.go ──────────────────────────────────────────────────

    /// A job of a target with dataOnly is made to be delivered raw; without it, in the envelope.
    @Test
    void dataOnlyIsTheTargets() {
        Env e = env();
        Ingestion raw = e.save("raw", SQS, e.target(",\"dataOnly\":true"), true);
        Ingestion wrapped = e.save("wrapped", SQS, e.target(""), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        var r = post(raw.id(), rt, body(rec("<a/>").put("payloadContentType", "application/xml")));
        assertThat(json(r).get("kind").asString()).isEqualTo("DISPATCH_JOB");
        var j = job(results(r).get(0).get("id").asString());
        assertThat(j.get("data_only")).isEqualTo(true);
        assertThat(j.get("payload_content_type")).isEqualTo("application/xml");
        r = post(wrapped.id(), rt, records(1, "w"));
        assertThat(job(results(r).get(0).get("id").asString()).get("data_only")).isEqualTo(false);
    }

    /// An EVENT target stores one event per record through the event insert
    /// path, of the target's type, from the ingestion's source and client.
    @Test
    void eventTargetMakesEvents() {
        Env e = env();
        String code = e.eventType();
        Ingestion i = e.save("evt", SQS, e.eventTarget(code, ""), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        var r = post(i.id(), rt, body(rec("{\"order\":1}").put("payloadContentType", "application/json").put("messageGroup", "order-1")
                        .put("externalId", "ext-1").put("correlationId", "corr-1").put("subject", "orders/1"),
                rec("{\"order\":2}").put("payloadContentType", "application/vnd.acme+json; charset=utf-8"), rec("[1,2]")));
        JsonNode res = results(r);
        assertThat(json(r).get("kind").asString()).isEqualTo("EVENT");
        assertThat(json(r).get("created").asInt()).isEqualTo(3);
        var ev = event(res.get(0).get("id").asString());
        assertThat(ev.get("type")).isEqualTo(code);
        assertThat(ev.get("source")).isEqualTo(e.source() + "evt");
        assertThat(ev.get("subject")).isEqualTo("orders/1");
        assertThat(Json.MAPPER.readTree((String) ev.get("data"))).isEqualTo(Json.MAPPER.readTree("{\"order\":1}"));
        assertThat(ev.get("client_id")).isEqualTo(e.client().id());
        assertThat(ev.get("message_group")).isEqualTo("order-1");
        assertThat(ev.get("correlation_id")).isEqualTo("corr-1");
        assertThat(ev.get("deduplication_id")).isEqualTo("ing:" + i.id() + ":ext-1");
        assertThat(res.get(0).has("existing")).isFalse();
        assertThat(Json.MAPPER.readTree((String) event(res.get(1).get("id").asString()).get("data"))).as("+json is JSON")
                .isEqualTo(Json.MAPPER.readTree("{\"order\":2}"));
        assertThat(Json.MAPPER.readTree((String) event(res.get(2).get("id").asString()).get("data"))).as("no content type is JSON")
                .isEqualTo(Json.MAPPER.readTree("[1,2]"));
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE metadata::text LIKE ?", "%" + i.id() + "%"))
                .as("an event target makes no job").isZero();
    }

    @Test
    void eventTargetWrapsOrRefusesWhatIsNotJson() {
        Env e = env();
        String code = e.eventType();
        Ingestion wrap = e.save("wrap", SQS, e.eventTarget(code, ",\"wrapNonJson\":true"), true);
        Ingestion plain = e.save("plain", SQS, e.eventTarget(code, ""), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        ObjectNode recs = body(rec("<a>1</a>").put("payloadContentType", "application/xml"),
                rec("a,b\n1,2").put("payloadContentType", "text/csv"),
                rec("not json").put("payloadContentType", "application/json"), // says JSON, is not
                rec("{\"fine\":true}").put("payloadContentType", "application/json"));
        var r = post(wrap.id(), rt, recs);
        JsonNode res = results(r);
        assertThat(json(r).get("created").asInt()).isEqualTo(4);
        assertThat(data(res, 0)).isEqualTo(Json.MAPPER.readTree("{\"contentType\":\"application/xml\",\"body\":\"<a>1</a>\"}"));
        assertThat(data(res, 1)).isEqualTo(Json.MAPPER.readTree("{\"contentType\":\"text/csv\",\"body\":\"a,b\\n1,2\"}"));
        assertThat(data(res, 2)).isEqualTo(Json.MAPPER.readTree("{\"contentType\":\"application/json\",\"body\":\"not json\"}"));
        assertThat(data(res, 3)).as("JSON is not wrapped").isEqualTo(Json.MAPPER.readTree("{\"fine\":true}"));

        r = post(wrap.id(), rt, body(rec("plain text")));
        assertThat(data(results(r), 0)).as("text/plain when the record has no type and is not JSON")
                .isEqualTo(Json.MAPPER.readTree("{\"contentType\":\"text/plain\",\"body\":\"plain text\"}"));

        // Without wrapNonJson each such record is its own error and the rest land.
        r = post(plain.id(), rt, recs);
        res = results(r);
        assertThat(json(r).get("created").asInt()).isEqualTo(1);
        for (int n : new int[]{0, 1, 2}) {
            assertThat(res.get(n).has("id")).as("%d", n).isFalse();
            assertThat(res.get(n).get("error").asString()).isEqualTo("the record is not JSON and the target's wrapNonJson is off");
        }
        assertThat(res.get(3).has("error")).isFalse();
        assertThat(data(res, 3)).isEqualTo(Json.MAPPER.readTree("{\"fine\":true}"));
    }

    private static JsonNode data(JsonNode res, int n) {
        return Json.MAPPER.readTree((String) event(res.get(n).get("id").asString()).get("data"));
    }

    /// A record with an externalId makes its event once: a resend, or the same
    /// key twice in one request, answers the first event with existing: true.
    @Test
    void eventTargetIsIdempotent() {
        Env e = env();
        String code = e.eventType();
        Ingestion i = e.save("evt-idem", SQS, e.eventTarget(code, ",\"wrapNonJson\":true"), true);
        Ingestion other = e.save("evt-idem-other", SQS, e.eventTarget(code, ",\"wrapNonJson\":true"), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        var first = post(i.id(), rt, body(rec("{\"n\":1}").put("externalId", "k1"), rec("{\"n\":2}").put("externalId", "k2")));
        JsonNode f = results(first);
        assertThat(json(first).get("created").asInt()).isEqualTo(2);

        var again = post(i.id(), rt, body(rec("{\"n\":2}").put("externalId", "k2"), rec("{\"n\":3}").put("externalId", "k3"),
                rec("{\"n\":4}"), rec("{\"n\":\"3 again\"}").put("externalId", "k3")));
        JsonNode res = results(again);
        assertThat(json(again).get("kind").asString()).isEqualTo("EVENT");
        assertThat(json(again).get("created").asInt()).as("k3 once and the record with no key").isEqualTo(2);
        assertThat(res.get(0).get("id")).as("the resend answers the event it made").isEqualTo(f.get(1).get("id"));
        assertThat(res.get(0).get("existing").asBoolean()).isTrue();
        assertThat(res.get(3).get("id")).as("the same key within one request is one event").isEqualTo(res.get(1).get("id"));
        assertThat(res.get(3).get("existing").asBoolean()).isTrue();
        assertThat(res.get(1).has("existing")).isFalse();
        assertThat(res.get(2).has("existing")).isFalse();
        assertThat(count("SELECT count(*) FROM msg_events WHERE deduplication_id = ?", "ing:" + i.id() + ":k2")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE deduplication_id = ?", "ing:" + i.id() + ":k3")).isEqualTo(1);
        assertThat(data(res, 1)).as("the first record of a key wins").isEqualTo(Json.MAPPER.readTree("{\"n\":3}"));

        var r = post(other.id(), rt, body(rec("{\"n\":1}").put("externalId", "k1")));
        assertThat(json(r).get("created").asInt()).as("keys are per ingestion").isEqualTo(1);
        assertThat(results(r).get(0).get("id")).isNotEqualTo(f.get(0).get("id"));
    }

    /// The event target resolves as at save: an event type that has gone is a 409
    /// on the ingestion, and the usual record and ingestion checks still hold.
    @Test
    void eventTargetChecks() {
        Env e = env();
        Ingestion gone = e.save("evt-gone", SQS, e.eventTarget(e.app().code() + ":orders:order:missing", ",\"wrapNonJson\":true"), true);
        String code = e.eventType();
        Ingestion ok = e.save("evt-ok", SQS, e.eventTarget(code, ",\"wrapNonJson\":true"), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        var r = post(gone.id(), rt, records(1, "a"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_TARGET_INVALID");
        assertThat(count("SELECT count(*) FROM msg_events WHERE source = ?", e.source() + "evt-gone")).isZero();

        r = post(ok.id(), rt, body(rec(""), rec("x").put("externalId", " "), rec("x")));
        JsonNode res = results(r);
        assertThat(json(r).get("created").asInt()).isEqualTo(1);
        assertThat(res.get(0).get("error").asString()).isEqualTo("payload is required");
        assertThat(res.get(1).get("error").asString()).isEqualTo("externalId may not be blank");
        assertThat(res.get(2).has("error")).isFalse();

        e.pause(ok.id());
        r = post(ok.id(), rt, records(1, "p"));
        assertThat(r.statusCode()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_NOT_LIVE");
    }

    /// An EVENT target's records of a polled source need the lease, and the
    /// client active, as a dispatch job's do (checked before the insert, Go's design).
    @Test
    void eventTargetNeedsTheLeaseAndAnActiveClient() {
        Env e = env();
        String code = e.eventType();
        Ingestion polled = e.save("evt-polled", SFTP, e.eventTarget(code, ",\"wrapNonJson\":true"), true);
        String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
        assertThat(listed(h.poll(holder))).contains(polled.id());
        h.poll(other);
        var r = post(polled.id(), other, records(1, "l"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("LEASE_NOT_HELD");
        assertThat(json(post(polled.id(), holder, records(1, "l"))).get("created").asInt()).isEqualTo(1);
        e.suspendClient();
        r = post(polled.id(), holder, records(1, "m"));
        assertThat(error(r)).isEqualTo("CLIENT_NOT_ACTIVE");
        assertThat(count("SELECT count(*) FROM msg_events WHERE source = ?", e.source() + "evt-polled")).isEqualTo(1);
    }

    /// An event an ingestion made reaches a subscription of its type like any
    /// other event: the stream fans it out into a dispatch job for the subscription.
    @Test
    void eventTargetEventReachesASubscription() {
        Env e = env();
        String code = e.eventType();
        Ingestion i = e.save("evt-sub", SQS, e.eventTarget(code, ",\"wrapNonJson\":true"), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        String sub = "sub_" + unique();
        IngestionTestKit.sql("INSERT INTO msg_subscriptions (id, code, name, target, status, mode, source, client_id) "
                + "VALUES (?, ?, 'Orders listener', 'https://sub.ingest.test/hook', 'ACTIVE', 'IMMEDIATE', 'UI', ?)", sub, sub, e.client().id());
        IngestionTestKit.sql("INSERT INTO msg_subscription_event_types (subscription_id, event_type_code) VALUES (?, ?)", sub, code);

        String eventId = results(post(i.id(), rt, body(rec("{\"order\":7}").put("externalId", "o7")))).get(0).get("id").asString();
        List<Subscription> subs = new SubscriptionRepository(IngestionTestKit.DS).findActiveOrderedById().stream()
                .filter(x -> x.id().equals(sub)).toList();
        var fan = new FanOut(IngestionTestKit.DS, () -> subs, Duration.ofSeconds(9999), Clock.systemUTC());
        for (int n = 0; n < 50 && count("SELECT count(*) FROM msg_events WHERE id = ? AND fanned_out_at IS NOT NULL", eventId) == 0; n++) {
            fan.step(200_000);
        }
        var j = row("SELECT target_url, payload, client_id FROM msg_dispatch_jobs WHERE event_id = ? AND subscription_id = ?", eventId, sub);
        assertThat(j.get("target_url")).isEqualTo("https://sub.ingest.test/hook");
        assertThat(Json.MAPPER.readTree((String) j.get("payload"))).isEqualTo(Json.MAPPER.readTree("{\"order\":7}"));
        assertThat(j.get("client_id")).isEqualTo(e.client().id());
        IngestionTestKit.sql("UPDATE msg_subscriptions SET status = 'PAUSED' WHERE id = ?", sub);
    }

    // ── hardening_pg_test.go ───────────────────────────────────────────────

    /// Two records of one request with the same key: the first makes the job and
    /// the second answers it, every time (the keys are claimed in a stable order).
    /// The key the runtime sends is a sha256 hex, 64 characters.
    @Test
    void sameKeyInOneRequestFirstRecordWins() throws Exception {
        Env e = env();
        Ingestion i = e.save("dup", SQS, e.viaAccount(), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        for (int n = 0; n < 8; n++) {
            String key = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((i.id() + "/" + n).getBytes(StandardCharsets.UTF_8)));
            assertThat(key).hasSize(64);
            JsonNode res = results(post(i.id(), rt, body(rec("{\"first\":true}").put("externalId", key),
                    rec("x").put("externalId", "other-" + key.substring(0, 10)), rec("{\"first\":false}").put("externalId", key))));
            assertThat(res.get(0).has("existing")).as("round %d: the first record makes the job", n).isFalse();
            assertThat(res.get(2).get("existing").asBoolean()).as("round %d", n).isTrue();
            assertThat(res.get(0).get("id")).isEqualTo(res.get(2).get("id"));
            assertThat(job(res.get(0).get("id").asString()).get("payload")).isEqualTo("{\"first\":true}");
        }
    }

    /// A suspended or deactivated client's ingestions take no jobs (R6), even
    /// from the runtime holding the lease, and are listed to no runtime.
    @Test
    void inactiveClientIsRefused() {
        Env e = env();
        Ingestion shared = e.save("shared", SQS, e.viaAccount(), true);
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        String rt = "rt-" + unique();
        assertThat(listed(h.poll(rt))).contains(shared.id(), polled.id());
        e.suspendClient();
        for (String id : List.of(shared.id(), polled.id())) {
            var r = post(id, rt, records(1, "susp"));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
            assertThat(error(r)).isEqualTo("CLIENT_NOT_ACTIVE");
            assertThat(json(r).get("message").asString()).isEqualTo("client " + e.client().id() + " is SUSPENDED: its ingestions take no jobs");
        }
        assertThat(listed(h.poll(rt))).as("and is listed to no runtime").doesNotContain(shared.id(), polled.id());
        assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id IN (?, ?)", shared.id(), polled.id())).isZero();
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source IN (?, ?)", e.source() + "shared", e.source() + "polled")).isZero();
    }

    /// The lease is checked in the transaction that makes the jobs: a lease that
    /// ran out is LEASE_NOT_HELD there, and no job or key is written.
    @Test
    void leaseCheckedWithTheJobs() {
        Env e = env();
        h.now.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        String rt = "rt-" + unique();
        assertThat(listed(h.poll(rt))).contains(polled.id());
        h.now.set(h.now.get().plus(Duration.ofMinutes(4))); // past the 3-minute lease
        var r = post(polled.id(), rt, records(2, "late"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("LEASE_NOT_HELD");
        assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", polled.id())).isZero();
        assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source = ?", e.source() + "polled")).isZero();
    }

    /// With no test clock the runtime API times leases by the database's clock:
    /// poll, state and jobs agree on who holds the lease.
    @Test
    void databaseClock() {
        Env e = env();
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        String rt = "rt-" + unique();
        JsonNode p = h.poll(rt);
        assertThat(listed(p)).contains(polled.id());
        assertThat(Duration.between(Instant.parse(p.get("asOf").asString()), Instant.now()).abs()).isLessThan(Duration.ofMinutes(1));
        assertThat(h.send("PUT", RuntimeApiHarness.BASE + "/state/" + polled.id() + "/watermark?runtimeId=" + rt,
                Json.MAPPER.createObjectNode().put("value", "1"), runtime()).statusCode()).isEqualTo(204);
        var r = post(polled.id(), rt, records(1, "clock"));
        assertThat(json(r).get("created").asInt()).isEqualTo(1);
    }

    // ── config_pg_test.go ──────────────────────────────────────────────────

    /// The jobs call builds jobs from the effective target: the delivery URL is
    /// the entry's when the definition leaves it out. While the entry is not
    /// there, the call is told the entry is not ready.
    @Test
    void jobsUseTheValuesTargetUrl() {
        Env e = env();
        String target = e.target("").replace("\"targetUrl\":\"https://hooks.example.com/orders\",", "");
        Ingestion i = e.save("queue", "{\"kind\":\"sqs\",\"config\":true}", target, true);
        String rt = "rt-" + unique();
        h.poll(rt);
        var r = post(i.id(), rt, records(1, "cfg"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).as("no entry yet: the runtime carries sqs, but the entry is missing").isEqualTo("INGESTION_CONFIG_NOT_READY");
        assertThat(json(r).get("message").asString()).isEqualTo("the ingestion's config entry queue is missing; it runs once the entry is valid");

        IngestionTestKit.entry(e.app().code(), e.client().id(), "queue",
                "{\"region\":\"eu-west-1\",\"queue\":\"orders\",\"targetUrl\":\"https://hooks.example.com/from-the-entry\"}");
        assertThat(listed(h.poll(rt))).contains(i.id());
        r = post(i.id(), rt, records(1, "cfg"));
        assertThat(json(r).get("created").asInt()).isEqualTo(1);
        var j = job(results(r).get(0).get("id").asString());
        assertThat(j.get("target_url")).isEqualTo("https://hooks.example.com/from-the-entry");
        assertThat(j.get("code")).isEqualTo(e.app().code() + ":orders:order:received");
    }

    // ── beyond Go ──────────────────────────────────────────────────────────

    /// Eight requests with the same twenty keys at once, each in its own
    /// transaction: every key makes exactly one job and one key row, every
    /// request answers each key with that job, and the jobs created over all
    /// requests are exactly twenty. Repeated, so an interleaving that would
    /// make a key twice has its chances.
    @Test
    void concurrentDuplicateRequestsMakeEachKeyOnce() throws Exception {
        Env e = env();
        Ingestion i = e.save("race", SQS, e.viaAccount(), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 5; round++) {
                String prefix = "r" + round;
                CountDownLatch go = new CountDownLatch(1);
                List<Future<HttpResponse<String>>> sent = new ArrayList<>();
                for (int t = 0; t < 8; t++) {
                    ObjectNode b = records(20, prefix);
                    // Each request its own payloads, so the job's payload says which request made it.
                    int who = t;
                    b.get("records").forEach(x -> ((ObjectNode) x).put("payload", "{\"by\":" + who + "}"));
                    if (t % 2 == 1) {
                        // Every other request sends its records in the reverse order: the keys are still
                        // claimed in one order, so the requests wait on each other rather than deadlock.
                        List<JsonNode> rs = new ArrayList<>();
                        b.get("records").forEach(rs::add);
                        java.util.Collections.reverse(rs);
                        var arr = b.putArray("records");
                        rs.forEach(arr::add);
                    }
                    sent.add(pool.submit((Callable<HttpResponse<String>>) () -> {
                        go.await();
                        return post(i.id(), rt, b);
                    }));
                }
                go.countDown();
                int created = 0;
                Map<String, String> jobOfKey = new HashMap<>();
                for (var f : sent) {
                    var r = f.get();
                    JsonNode res = results(r);
                    created += json(r).get("created").asInt();
                    for (JsonNode one : res) {
                        String id = one.get("id").asString();
                        int k = Integer.parseInt(((String) job(id).get("external_id")).substring(prefix.length() + 1));
                        String prior = jobOfKey.putIfAbsent(prefix + "-" + k, id);
                        assertThat(prior == null ? id : prior).as("round %d key %d: every request names one job", round, k).isEqualTo(id);
                    }
                }
                assertThat(created).as("round %d: twenty jobs over all requests", round).isEqualTo(20);
                assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source = ? AND external_id LIKE ?", e.source() + "race",
                        prefix + "-%")).isEqualTo(20);
                assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ? AND external_id LIKE ?", i.id(), prefix + "-%"))
                        .isEqualTo(20);
                for (var kv : jobOfKey.entrySet()) {
                    assertThat(job(kv.getValue()).get("external_id")).isEqualTo(kv.getKey());
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /// Eight resends of the same keyed records to an EVENT target at once. Go's
    /// deduplication is a lookup before the insert (the insert's own conflict
    /// target includes `created_at`), so two requests that both pass the lookup
    /// each store one, and each may answer its own (Go accepts that window: the
    /// runtime's retries are sequential). What holds: every answer names an
    /// event stored under its key, no request is refused, and a resend after the
    /// race answers the earliest with `existing: true` and stores nothing.
    @Test
    void concurrentEventResendsEachAnswerAStoredEventOfTheKey() throws Exception {
        Env e = env();
        String code = e.eventType();
        Ingestion i = e.save("evt-race", SQS, e.eventTarget(code, ""), true);
        String rt = "rt-" + unique();
        h.poll(rt);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch go = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> sent = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                sent.add(pool.submit((Callable<HttpResponse<String>>) () -> {
                    go.await();
                    return post(i.id(), rt, records(10, "ev"));
                }));
            }
            go.countDown();
            for (var f : sent) {
                JsonNode res = results(f.get());
                for (int k = 0; k < 10; k++) {
                    String dedup = "ing:" + i.id() + ":ev-" + k;
                    assertThat(count("SELECT count(*) FROM msg_events WHERE id = ? AND deduplication_id = ?", res.get(k).get("id").asString(),
                            dedup)).as("key %d: the answer is an event of the key", k).isEqualTo(1);
                }
            }
            long stored = count("SELECT count(*) FROM msg_events WHERE deduplication_id LIKE ?", "ing:" + i.id() + ":ev-%");
            assertThat(stored).as("at least one per key, at most one per request and key").isBetween(10L, 80L);
            JsonNode after = results(post(i.id(), rt, records(10, "ev")));
            assertThat(count("SELECT count(*) FROM msg_events WHERE deduplication_id LIKE ?", "ing:" + i.id() + ":ev-%"))
                    .as("a resend after the race stores nothing").isEqualTo(stored);
            for (int k = 0; k < 10; k++) {
                String earliest = (String) row("SELECT id FROM msg_events WHERE deduplication_id = ? ORDER BY created_at, id LIMIT 1",
                        "ing:" + i.id() + ":ev-" + k).get("id");
                assertThat(after.get(k).get("id").asString()).isEqualTo(earliest);
                assertThat(after.get(k).get("existing").asBoolean()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /// A refused request leaves nothing behind in the database: no job, no key,
    /// no payload row. A payload offloaded before the refusal stays in the
    /// payload store, referenced by nothing (Go leaves the same: the store is
    /// written before the transaction that checks the lease; it expires with
    /// the store).
    @Test
    void aRefusedRequestLeavesNoRowsAndAnOffloadedSegmentAsGoDoes() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, 2048, 8192, 65_536);
        try (var hw = new RuntimeApiHarness(writes.service(), IngestionRuntimeSettings.defaults(), SecretReferences.disabled())) {
            Env e = env();
            hw.now.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
            Ingestion polled = e.save("orphan", SFTP, e.viaAccount(), true);
            String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
            hw.poll(holder);
            hw.poll(other);
            long payloads = count("SELECT count(*) FROM msg_payloads");
            int puts = writes.puts();
            var r = hw.send("POST", jobsPath(polled.id(), other), body(rec("{\"pad\":\"" + "o".repeat(4000) + "\"}").put("externalId", "big"),
                    rec("{\"small\":1}").put("externalId", "small")), runtime());
            assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
            assertThat(error(r)).isEqualTo("LEASE_NOT_HELD");
            assertThat(writes.puts()).as("the offloaded payload was written before the lease was checked").isEqualTo(puts + 1);
            assertThat(count("SELECT count(*) FROM msg_payloads")).as("no payload row").isEqualTo(payloads);
            assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ?", polled.id())).isZero();
            assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE source = ?", e.source() + "orphan")).isZero();

            // The holder's request makes both, each with its payload row.
            r = hw.send("POST", jobsPath(polled.id(), holder), body(rec("{\"pad\":\"" + "o".repeat(4000) + "\"}").put("externalId", "big"),
                    rec("{\"small\":1}").put("externalId", "small")), runtime());
            assertThat(json(r).get("created").asInt()).isEqualTo(2);
            assertThat(count("SELECT count(*) FROM msg_payloads")).isEqualTo(payloads + 2);
        } finally {
            h.forget();
        }
    }

    // ── payload_pg_test.go ─────────────────────────────────────────────────

    /// An ingestion's records with the payload table written: each job or event
    /// gets a payload row of its own, and a record whose payload is refused
    /// answers why in its own result and makes nothing (and claims no key).
    @Test
    void payloadTableWrites() {
        var writes = PayloadFixtures.writes(true, Store.MEMORY, PayloadFixtures.OFFLOAD_MIN_BYTES, 8192, 16384);
        try (var hw = new RuntimeApiHarness(writes.service(), IngestionRuntimeSettings.defaults(), SecretReferences.disabled())) {
            Env e = env();
            Ingestion jobs = e.save("payload-jobs", SQS, e.viaAccount(), true);
            String code = e.eventType();
            Ingestion events = e.save("payload-events", SQS, e.eventTarget(code, ""), true);
            String rt = "rt-" + unique();
            hw.poll(rt);
            String big = "{\"pad\":\"" + "i".repeat(20000) + "\"}";
            String offloaded = "{\"pad\":\"" + "o".repeat(3 * PayloadFixtures.OFFLOAD_MIN_BYTES) + "\"}";
            for (var tc : List.of(new String[]{"jobs", jobs.id(), "msg_dispatch_jobs"}, new String[]{"events", events.id(), "msg_events"})) {
                var r = hw.send("POST", jobsPath(tc[1], rt), body(rec("{\"a\":  1}").put("externalId", tc[0] + "-0"),
                        rec(big).put("externalId", tc[0] + "-1"), rec(offloaded).put("externalId", tc[0] + "-2")), runtime());
                JsonNode res = results(r);
                assertThat(json(r).get("created").asInt()).as(tc[0]).isEqualTo(2);
                var held = row("SELECT p.data, p.ref FROM " + tc[2] + " x JOIN msg_payloads p ON p.id = x.payload_id AND p.created_at = x.created_at "
                        + "WHERE x.id = ?", res.get(0).get("id").asString());
                assertThat(held.get("data")).as("%s: the record's bytes", tc[0]).isEqualTo("{\"a\":  1}");
                assertThat(res.get(1).get("error").asString()).startsWith("PAYLOAD_TOO_LARGE: ");
                assertThat(res.get(1).has("id")).isFalse();
                var off = row("SELECT p.data, p.ref FROM " + tc[2] + " x JOIN msg_payloads p ON p.id = x.payload_id AND p.created_at = x.created_at "
                        + "WHERE x.id = ?", res.get(2).get("id").asString());
                assertThat(off.get("ref")).as("%s: offloaded", tc[0]).isNotNull();
                assertThat(off.get("data")).isNull();
            }
            assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ? AND external_id = 'jobs-1'", jobs.id()))
                    .as("a refused record claims no key").isZero();
            assertThat(count("SELECT count(*) FROM msg_events WHERE deduplication_id = ?", "ing:" + events.id() + ":events-1")).isZero();
        } finally {
            h.forget();
        }
    }

    /// The payload store down: a record above the threshold that fits the
    /// database is kept there (the service's fallback), one that does not answers
    /// `PAYLOAD_STORE_UNAVAILABLE` (send it again) and makes nothing; the others
    /// are made. With the switch off nothing is refused for its size beyond the
    /// request's own cap (Go's 9.7 note).
    @Test
    void theStoreDownRefusesOnlyWhatCannotBeKeptAndTheSwitchOffRefusesNothing() {
        var failing = PayloadFixtures.writes(true, Store.FAILING, 2048, 8192, 65_536);
        try (var hw = new RuntimeApiHarness(failing.service(), IngestionRuntimeSettings.defaults(), SecretReferences.disabled())) {
            Env e = env();
            Ingestion i = e.save("down", SQS, e.viaAccount(), true);
            String rt = "rt-" + unique();
            hw.poll(rt);
            var r = hw.send("POST", jobsPath(i.id(), rt), body(rec("{\"a\":1}"), rec("{\"pad\":\"" + "x".repeat(4000) + "\"}"),
                    rec("{\"pad\":\"" + "y".repeat(20000) + "\"}").put("externalId", "retry-me")), runtime());
            JsonNode res = results(r);
            assertThat(json(r).get("created").asInt()).isEqualTo(2);
            assertThat(res.get(2).get("error").asString()).isEqualTo("PAYLOAD_STORE_UNAVAILABLE: the payload store could not be written and "
                    + "the payload is too large to keep in the database; send it again later");
            assertThat(count("SELECT count(*) FROM ing_job_keys WHERE ingestion_id = ? AND external_id = 'retry-me'", i.id()))
                    .as("so a retry makes it").isZero();
        } finally {
            h.forget();
        }
        var off = PayloadFixtures.writes(false, Store.NONE, 0, 8192, 16384);
        try (var hw = new RuntimeApiHarness(off.service(), IngestionRuntimeSettings.defaults(), SecretReferences.disabled())) {
            Env e = env();
            Ingestion i = e.save("off", SQS, e.viaAccount(), true);
            String rt = "rt-" + unique();
            hw.poll(rt);
            var r = hw.send("POST", jobsPath(i.id(), rt), body(rec("{\"pad\":\"" + "z".repeat(20000) + "\"}")), runtime());
            assertThat(json(r).get("created").asInt()).as("over the largest payload, made in the legacy shape").isEqualTo(1);
            assertThat(job(results(r).get(0).get("id").asString()).get("payload")).asString().hasSize(20010);
            assertThat(off.puts()).isZero();
        } finally {
            h.forget();
        }
    }

    /// `FC_INGESTION_JOBS_MAX_BYTES` bounds the jobs call's body (10 MiB by
    /// default; within it a request reaches the handler, over it 413 before
    /// anything is read).
    @Test
    void theJobsCallHasItsOwnBodyLimit() {
        var who = RuntimeApiHarness.service();
        String path = jobsPath("ing_1", "rt-1");
        var within = h.send("POST", path, body(rec("x".repeat(9 << 20))), who);
        assertThat(within.statusCode()).as("9 MiB reaches the handler: %.200s", within.body()).isEqualTo(403);
        var over = h.send("POST", path, body(rec("x".repeat(11 << 20))), who);
        assertThat(over.statusCode()).isEqualTo(413);
        assertThat(json(over).get("message").asString()).isEqualTo("request body is too large limit=" + (10 << 20) + " bytes");
        try (var small = new RuntimeApiHarness(io.flowcatalyst.platform.shared.payloadstore.PayloadService.none(),
                IngestionRuntimeSettings.defaults().withJobsMaxBytes(1L << 20), SecretReferences.disabled())) {
            var r = small.send("POST", path, body(rec("x".repeat(2 << 20))), who);
            assertThat(r.statusCode()).as("refused before the handler").isEqualTo(413);
            assertThat(json(r).get("message").asString()).isEqualTo("request body is too large limit=1048576 bytes");
        }
    }
}
