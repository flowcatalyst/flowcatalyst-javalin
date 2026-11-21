package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionRuntime;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.seed.PlatformRoles;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.openapi.Lockfile;
import io.flowcatalyst.platform.shared.openapi.SchemaValidation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// The runtime API over HTTP (`docs/spec/ingestion.md` §12.7), behind the
/// lockfile's request validation as the server mounts it, every answer checked
/// against the lockfile's schema. Go `runtimeapi/api_test.go`,
/// `api_pg_test.go`, `hardening_pg_test.go`, `robustness_pg_test.go` and
/// `config_pg_test.go`'s `TestConfig_PollGivesTheRuntimeTheEffectiveSource`,
/// test for test, as far as they reach poll, release, report and state (the
/// jobs, secrets and test-connection calls are slice 5b's, the unheld notice
/// slice 7's). Beyond Go: the seeded runtime role is enough and nothing else
/// is; a runtime cannot read, write, report on or release what another runtime
/// holds; Go's bounds on what a runtime may send; the operator routes that
/// show what runtimes report (the runtime notice, the source kinds, the
/// settings check of an entry) fed by a real poll.
class IngestionRuntimeApiTest {

    private static final String BASE = "/api/ingestion-runtime/v1";
    private static final String RUNTIME = "platform:ingestion:runtime:operate";
    private static final String P = "platform:ingestion:ingestion:";
    private static final List<String> ADMIN = List.of(P + "view", P + "create", P + "update", P + "delete", P + "promote",
            P + "runtime-identity", P + "bind-secrets");
    private static final String SFTP = "{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
            + "\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}";
    private static final String SQS = "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders\"}";
    private static final String INSTANCE_ONE = "6f1c2a9e-1b7d-4c55-9a8e-0d1e2f3a4b5c";
    private static final String INSTANCE_TWO = "0a9b8c7d-6e5f-4a3b-8c2d-1e0f9a8b7c6d";

    private static final Lockfile LOCK = Lockfile.load(Json.MAPPER);
    /// The time the runtime API decides as of; `null` is the database's clock.
    private static final AtomicReference<Instant> NOW = new AtomicReference<>();
    private static TestHttp http;
    private static TestHttp smallReports;

    @BeforeAll
    static void start() {
        IngestionTestKit.pool("orders", null);
        http = server(IngestionRuntimeSettings.defaults());
        var d = IngestionRuntimeSettings.defaults();
        smallReports = server(d.withReportMaxBytes(1L << 20));
    }

    private static TestHttp server(IngestionRuntimeSettings settings) {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var services = IngestionTestKit.services();
        var state = new IngestionApi.State(services, IngestionTestKit.RUNTIME_KINDS, IngestionTestKit.APPS,
                IngestionTestKit.CLIENTS, new AuditLogRepository(IngestionTestKit.DS), IngestionTestKit.UOW);
        var runtime = new IngestionRuntimeApi.State(
                new IngestionRuntimeRepository(IngestionTestKit.DS, IngestionTestKit.REPO, IngestionTestKit.CONFIGS),
                services, settings, IngestionTestKit.UOW,
                () -> NOW.get() == null ? AsOf.database() : AsOf.at(NOW.get()),
                new io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle(IngestionTestKit.DS,
                        io.flowcatalyst.platform.shared.payloadstore.PayloadService.none()),
                new io.flowcatalyst.platform.event.EventRepository(IngestionTestKit.DS), IngestionTestKit.CONNECTIONS,
                new AuditLogRepository(IngestionTestKit.DS));
        return TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before(SchemaValidation.build(LOCK));
            IngestionApi.register(routes, state);
            IngestionRuntimeApi.register(routes, runtime);
        });
    }

    @AfterAll
    static void stop() {
        http.close();
        smallReports.close();
    }

    /// The tests share the class's database and a poll reaches every client: what one
    /// test made runs nowhere after it, and what runtimes wrote is gone.
    @AfterEach
    void forgetTheRuntimes() {
        for (String table : List.of("ing_runtimes", "ing_leases", "ing_route_states", "ing_kind_requirements", "ing_state",
                "ing_exchange_metrics", "ing_failures")) {
            sql("DELETE FROM " + table);
        }
        sql("UPDATE ing_ingestions SET active = false");
        NOW.set(null);
    }

    // ── principals ─────────────────────────────────────────────────────────

    private record Who(String type, String scope, List<String> clients, boolean allApps, List<String> apps, List<String> perms) {
        String[] headers() {
            List<String> h = new ArrayList<>(List.of(Authenticator.TEST_PRINCIPAL, "prn_runtime000001", Authenticator.TEST_SCOPE, scope,
                    Authenticator.TEST_PERMISSIONS, String.join(",", perms), Authenticator.TEST_ALL_APPLICATIONS, Boolean.toString(allApps)));
            if (!clients.isEmpty()) h.addAll(List.of(Authenticator.TEST_CLIENTS, String.join(",", clients)));
            if (!apps.isEmpty()) h.addAll(List.of(Authenticator.TEST_APPLICATIONS, String.join(",", apps)));
            if (type != null) h.addAll(List.of(Authenticator.TEST_PRINCIPAL_TYPE, type));
            return h.toArray(String[]::new);
        }

        Who withPerms(String... more) {
            List<String> p = new ArrayList<>(perms);
            p.addAll(List.of(more));
            return new Who(type, scope, clients, allApps, apps, p);
        }
    }

    /// A runtime's service account: anchor tier, bound to no application, the runtime permission.
    private static Who runtime() {
        return new Who("SERVICE", "ANCHOR", List.of(), true, List.of(), List.of(RUNTIME));
    }

    private static Who operator() {
        return new Who(null, "ANCHOR", List.of(), true, List.of(), ADMIN);
    }

    // ── the environment ────────────────────────────────────────────────────

    private record Env(Application app, Client client) {
        Ingestion save(String code, String source, boolean live) {
            return save(code, source, live, false);
        }

        Ingestion save(String code, String source, boolean live, boolean keep) {
            Definition def = Definition.parse("{\"name\":\"Orders\"," + (keep ? "\"keepFailedPayloads\":true," : "") + "\"source\":" + source + ",\"split\":{\"kind\":\"none\"},\"target\":"
                    + target(true) + "}").orElseThrow(e -> new IllegalStateException(e.message()));
            Ingestion i = Ingestion.create(app.id(), client.id(), code, def, live, null, null, Instant.now());
            IngestionTestKit.save(i);
            return IngestionTestKit.find(i.id());
        }

        String target(boolean url) {
            return "{\"code\":\"" + app.code() + ":orders:order:received\"," + (url ? "\"targetUrl\":\"https://hooks.example.com/orders\"," : "")
                    + "\"pool\":\"orders\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}";
        }
    }

    private static Env env() {
        return new Env(IngestionTestKit.integration("ingr"), IngestionTestKit.client("Acme"));
    }

    private static ObjectNode obj(String json) {
        return (ObjectNode) Json.MAPPER.readTree(json);
    }

    private static HttpResponse<String> send(String method, String path, JsonNode body, Who who) {
        return send(http, method, path, body, who);
    }

    private static HttpResponse<String> send(TestHttp on, String method, String path, JsonNode body, Who who) {
        return on.send(method, path, body == null ? null : Json.write(body), who.headers());
    }

    private static JsonNode json(HttpResponse<String> r) {
        return r.body() == null || r.body().isEmpty() ? Json.MAPPER.nullNode() : Json.MAPPER.readTree(r.body());
    }

    private static String error(HttpResponse<String> r) {
        JsonNode e = json(r).get("error");
        return e == null ? null : e.asString();
    }

    private static ObjectNode pollBody(String runtime, int version) {
        return Json.MAPPER.createObjectNode().put("runtimeId", runtime).put("contractVersion", version);
    }

    private static HttpResponse<String> poll(ObjectNode body, Who who) {
        HttpResponse<String> r = send("POST", BASE + "/poll", body, who);
        if (r.statusCode() == 200) conforms(json(r), "PollResponse");
        return r;
    }

    /// The ingestions a poll lists of the test's own application.
    private static List<JsonNode> listed(HttpResponse<String> r, Env e) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode i : json(r).get("ingestions")) {
            if (i.get("applicationCode").asString().equals(e.app().code())) out.add(i);
        }
        return out;
    }

    private static List<JsonNode> poll(Env e, String runtime, String... kinds) {
        ObjectNode b = pollBody(runtime, IngestionRuntime.CONTRACT_VERSION);
        if (kinds.length > 0) {
            ArrayNode k = b.putArray("kinds");
            for (String kind : kinds) k.add(obj(kind));
        }
        return listed(poll(b, runtime()), e);
    }

    private static String statePath(String ingestionId, String key, String runtime) {
        return BASE + "/state/" + ingestionId + "/" + key + "?runtimeId=" + runtime;
    }

    private static ObjectNode value(String v) {
        return Json.MAPPER.createObjectNode().put("value", v);
    }

    // ── the answer's shape ─────────────────────────────────────────────────

    private static void conforms(JsonNode body, String name) {
        conformsTo(body, LOCK.json().path("components").path("schemas").path(name), name);
    }

    private static void conformsTo(JsonNode value, JsonNode schema, String where) {
        if (schema.has("$ref")) schema = LOCK.resolveRef(schema);
        if (value.isNull()) return;
        if (value.isArray() && schema.has("items")) {
            for (JsonNode item : value) conformsTo(item, schema.get("items"), where + "[]");
            return;
        }
        if (!value.isObject() || !schema.has("properties")) return;
        JsonNode props = schema.get("properties");
        Set<String> allowed = new TreeSet<>();
        props.propertyNames().forEach(allowed::add);
        for (Iterator<String> it = value.propertyNames().iterator(); it.hasNext(); ) {
            String k = it.next();
            if (!allowed.contains(k)) {
                if (schema.path("additionalProperties").isObject() || schema.path("additionalProperties").asBoolean(false)) continue;
                throw new AssertionError(where + ": field " + k + " is not in the lockfile's schema " + allowed);
            }
            if (!k.equals("source") && !k.equals("split")) conformsTo(value.get(k), props.get(k), where + "." + k);
        }
        for (JsonNode req : schema.path("required")) {
            assertThat(value.has(req.asString())).as(where + " requires " + req.asString()).isTrue();
        }
    }

    // ── api_test.go ────────────────────────────────────────────────────────

    /// One request to each runtime route.
    private record Route(String method, String path, JsonNode body) {
    }

    private static List<Route> routes() {
        return List.of(
                new Route("POST", BASE + "/poll", pollBody("rt-1", IngestionRuntime.CONTRACT_VERSION)),
                new Route("POST", BASE + "/leases/release", obj("{\"runtimeId\":\"rt-1\",\"ingestionIds\":[],\"goodbye\":false}")),
                new Route("POST", BASE + "/report", obj("{\"runtimeId\":\"rt-1\"}")),
                new Route("GET", statePath("ing_1", "watermark", "rt-1"), null),
                new Route("PUT", statePath("ing_1", "watermark", "rt-1"), value("x")),
                new Route("POST", BASE + "/ingestions/ing_1/jobs?runtimeId=rt-1", obj("{\"records\":[{\"payload\":\"x\"}]}")),
                new Route("GET", BASE + "/ingestions/ing_1/secrets/sftp-password?runtimeId=rt-1", null),
                new Route("POST", BASE + "/traces", obj("{\"runtimeId\":\"rt-1\",\"records\":[]}")));
    }

    /// Holding the runtime permission is not enough (owner ruling R1): the caller
    /// must be a service account at anchor tier that belongs to no application.
    /// A forged or mis-provisioned principal is refused on every route with a
    /// code that says which.
    @Test
    void refuseAPrincipalThatIsNotARuntime() {
        record Case(String name, Who who, String code) {
        }
        List<Case> cases = List.of(
                new Case("a person", new Who("USER", "ANCHOR", List.of(), true, List.of(), List.of(RUNTIME)),
                        "INGESTION_RUNTIME_SERVICE_ACCOUNT_REQUIRED"),
                new Case("an unknown principal type", new Who(null, "ANCHOR", List.of(), true, List.of(), List.of(RUNTIME)),
                        "INGESTION_RUNTIME_SERVICE_ACCOUNT_REQUIRED"),
                new Case("client tier", new Who("SERVICE", "CLIENT", List.of("clt_0000000000001"), true, List.of(), List.of(RUNTIME)),
                        "INGESTION_RUNTIME_ANCHOR_REQUIRED"),
                new Case("partner tier", new Who("SERVICE", "PARTNER", List.of("clt_0000000000001", "clt_0000000000002"), true, List.of(),
                        List.of(RUNTIME)), "INGESTION_RUNTIME_ANCHOR_REQUIRED"),
                new Case("an application's account", new Who("SERVICE", "ANCHOR", List.of(), false, List.of("app_0000000000001"),
                        List.of(RUNTIME)), "INGESTION_RUNTIME_APPLICATION_BOUND"));
        for (Case c : cases) {
            for (Route rt : routes()) {
                var r = send(rt.method(), rt.path(), rt.body(), c.who());
                assertThat(r.statusCode()).as("%s: %s %s: %s", c.name(), rt.method(), rt.path(), r.body()).isEqualTo(403);
                assertThat(error(r)).as("%s: %s %s", c.name(), rt.method(), rt.path()).isEqualTo(c.code());
            }
        }
        assertThat(count("SELECT count(*) FROM ing_runtimes WHERE runtime_id = 'rt-1'")).as("a refused poll registers nothing").isZero();
    }

    /// An account bound to no application passes whether its principal holds
    /// every application or none.
    @Test
    void anApplicationlessAccountIsARuntime() {
        Env e = env();
        Ingestion i = e.save("anywhere", SFTP, true);
        for (boolean all : new boolean[]{true, false}) {
            var who = new Who("SERVICE", "ANCHOR", List.of(), all, List.of(), List.of(RUNTIME));
            // Bound to no application, it reaches every application: it is given every ingestion,
            // and keeps the state of the one it holds.
            String rt = "rt-" + unique();
            assertThat(listed(poll(pollBody(rt, IngestionRuntime.CONTRACT_VERSION), who), e))
                    .as("allApplications=%s", all).extracting(n -> n.get("id").asString()).containsExactly(i.id());
            assertThat(send("PUT", statePath(i.id(), "k", rt), value("v"), who).statusCode()).as("allApplications=%s", all).isEqualTo(204);
            assertThat(send("GET", statePath(i.id(), "k", rt), null, who).statusCode()).as("allApplications=%s", all).isEqualTo(200);
            sql("DELETE FROM ing_leases");
        }
    }

    /// The seeded `platform:ingestion-runtime` role is all a runtime's account
    /// needs, and the other seeded ingestion roles do not open the runtime API.
    @Test
    void theSeededRuntimeRoleIsEnough() {
        for (var role : PlatformRoles.all()) {
            if (!role.name().startsWith("platform:ingestion")) continue;
            var who = new Who("SERVICE", "ANCHOR", List.of(), true, List.of(), role.permissions());
            int status = poll(pollBody("rt-" + unique(), IngestionRuntime.CONTRACT_VERSION), who).statusCode();
            assertThat(status).as(role.name()).isEqualTo(role.name().equals("platform:ingestion-runtime") ? 200 : 403);
        }
    }

    /// A poll for a contract version the platform does not serve is a 426 that
    /// names the range it does, and registers nothing.
    @Test
    void unsupportedContractVersionIs426() {
        for (int v : new int[]{0, IngestionRuntime.MIN_CONTRACT_VERSION - 1, IngestionRuntime.CONTRACT_VERSION + 1}) {
            String rt = "rt-" + unique();
            var r = poll(pollBody(rt, v), runtime());
            assertThat(r.statusCode()).as("version %d: %s", v, r.body()).isEqualTo(426);
            JsonNode b = json(r);
            assertThat(b.get("error").asString()).isEqualTo("CONTRACT_VERSION_UNSUPPORTED");
            assertThat(b.get("message").asString()).isEqualTo("contract version " + v + " is not supported; the platform serves 1 to 2");
            assertThat(b.get("details").get("minContractVersion").asInt()).isEqualTo(IngestionRuntime.MIN_CONTRACT_VERSION);
            assertThat(b.get("details").get("maxContractVersion").asInt()).isEqualTo(IngestionRuntime.CONTRACT_VERSION);
            assertThat(count("SELECT count(*) FROM ing_runtimes WHERE runtime_id = ?", rt)).isZero();
        }
    }

    /// Every runtime route needs the runtime permission, whatever the scope.
    @Test
    void refusedWithoutPermission() {
        var who = new Who("SERVICE", "ANCHOR", List.of(), true, List.of(), List.of(P + "view", P + "update"));
        for (Route rt : routes()) {
            var r = send(rt.method(), rt.path(), rt.body(), who);
            assertThat(r.statusCode()).as("%s %s: %s", rt.method(), rt.path(), r.body()).isEqualTo(403);
            assertThat(error(r)).isEqualTo("PERMISSION_REQUIRED");
            assertThat(json(r).get("message").asString()).isEqualTo("permission required: " + RUNTIME);
        }
    }

    private static ObjectNode reportBody(int bytes) {
        ObjectNode b = obj("{\"runtimeId\":\"rt-1\"}");
        b.putArray("routes").addObject().put("ingestionId", "x".repeat(bytes)).put("version", 1).put("status", "STARTED");
        return b;
    }

    /// The report takes bodies up to 4 MiB; every other runtime call keeps the
    /// listener's default. A body within the limit reaches the handler (here
    /// refused for want of the permission, 403); one over it is refused
    /// before anything is read.
    @Test
    void bodyLimits() {
        var who = new Who("SERVICE", "ANCHOR", List.of(), true, List.of(), List.of());
        var within = send("POST", BASE + "/report", reportBody(3 << 20), who);
        assertThat(within.statusCode()).as("report at 3 MiB reaches the handler: %.200s", within.body()).isEqualTo(403);
        var over = send("POST", BASE + "/report", reportBody(5 << 20), who);
        assertThat(over.statusCode()).isEqualTo(413);
        assertThat(error(over)).isEqualTo("BODY_TOO_LARGE");
        assertThat(json(over).get("message").asString()).isEqualTo("request body is too large limit=" + (4 << 20) + " bytes");
        var poll = send("POST", BASE + "/poll", pollBody("rt-1", 2).put("url", "https://" + "x".repeat(2 << 20)), who);
        assertThat(poll.statusCode()).as("poll over the default").isEqualTo(413);
        assertThat(json(poll).get("message").asString()).isEqualTo("request body is too large limit=1000000 bytes");
        // The traces call keeps the design's 1 MiB batch cap (Go MaxTraceBatchBytes), not the listener's default.
        var traces = send("POST", BASE + "/traces", obj("{\"runtimeId\":\"rt-1\",\"records\":[],\"pad\":\"" + "x".repeat(1_040_000) + "\"}"), who);
        assertThat(traces.statusCode()).as("traces at 1,040,000 bytes reaches the handler: %.200s", traces.body()).isEqualTo(403);
        var tracesOver = send("POST", BASE + "/traces", obj("{\"runtimeId\":\"rt-1\",\"records\":[],\"pad\":\"" + "x".repeat(1 << 20) + "\"}"), who);
        assertThat(tracesOver.statusCode()).isEqualTo(413);
        assertThat(json(tracesOver).get("message").asString()).isEqualTo("request body is too large limit=" + (1 << 20) + " bytes");
    }

    /// `FC_INGESTION_REPORT_MAX_BYTES` moves the report's limit.
    @Test
    void bodyLimitsAreConfigurable() {
        var who = new Who("SERVICE", "ANCHOR", List.of(), true, List.of(), List.of());
        var r = send(smallReports, "POST", BASE + "/report", reportBody(2 << 20), who);
        assertThat(r.statusCode()).as("refused before the handler").isEqualTo(413);
        assertThat(json(r).get("message").asString()).isEqualTo("request body is too large limit=1048576 bytes");
    }

    // ── api_pg_test.go ─────────────────────────────────────────────────────

    /// The platform serves the current contract version and the one before it;
    /// a runtime of either gets the same answer, in the contract's form.
    @Test
    void servesCurrentAndPreviousContract() {
        Env e = env();
        Ingestion i = e.save("orders", SQS, true);
        for (int v : new int[]{IngestionRuntime.CONTRACT_VERSION, IngestionRuntime.MIN_CONTRACT_VERSION}) {
            var r = poll(pollBody("rt-" + unique(), v), runtime());
            assertThat(r.statusCode()).as("version %d: %s", v, r.body()).isEqualTo(200);
            assertThat(json(r).get("leaseFor").asString()).isEqualTo("PT3M");
            assertThat(json(r).get("asOf").asString()).isNotEmpty();
            assertThat(json(r).has("traces")).as("absent when none").isFalse();
            assertThat(json(r).get("tests")).isEmpty();
            List<JsonNode> got = listed(r, e);
            assertThat(got).hasSize(1);
            JsonNode g = got.getFirst();
            assertThat(g.get("id").asString()).isEqualTo(i.id());
            assertThat(g.get("version").asInt()).isEqualTo(1);
            assertThat(g.get("clientId").asString()).isEqualTo(e.client().id());
            assertThat(g.get("clientIdentifier").asString()).isEqualTo(e.client().identifier());
            assertThat(g.get("applicationCode").asString()).isEqualTo(e.app().code());
            assertThat(g.get("code").asString()).isEqualTo("orders");
            assertThat(g.get("name").asString()).isEqualTo("Orders");
            assertThat(g.get("source")).isEqualTo(obj(SQS));
            assertThat(g.get("split")).isEqualTo(obj("{\"kind\":\"none\"}"));
            assertThat(g.get("keepFailedPayloads").asBoolean()).isFalse();
            JsonNode target = g.get("target");
            assertThat(target.get("targetUrl").asString()).isEqualTo("https://hooks.example.com/orders");
            assertThat(target.get("pool").asString()).isEqualTo("orders");
            assertThat(target.get("mode").asString()).isEqualTo("IMMEDIATE");
            assertThat(target.get("batchSize").asInt()).isEqualTo(100);
            // Field for field and in Go's order.
            List<String> fields = new ArrayList<>();
            g.propertyNames().forEach(fields::add);
            assertThat(fields).containsExactly("id", "version", "clientId", "clientIdentifier", "applicationCode", "code", "name",
                    "source", "split", "target", "keepFailedPayloads");
            List<String> top = new ArrayList<>();
            json(r).propertyNames().forEach(top::add);
            assertThat(top).containsExactly("asOf", "leaseFor", "ingestions", "tests");
        }
        for (int v : new int[]{IngestionRuntime.CONTRACT_VERSION + 1, IngestionRuntime.MIN_CONTRACT_VERSION - 1}) {
            assertThat(poll(pollBody("rt-" + unique(), v), runtime()).statusCode()).as("version %d", v).isEqualTo(426);
        }
    }

    /// A runtime receives the live version only: a newer saved version waits
    /// until it is made live.
    @Test
    void liveVersionOnly() {
        Env e = env();
        Ingestion i = e.save("versions", SQS, true);
        Definition next = Definition.parse("{\"name\":\"Orders\",\"source\":{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders-v2\"},"
                + "\"split\":{\"kind\":\"none\"},\"target\":" + e.target(true) + "}").orElseThrow(x -> new IllegalStateException(x.message()));
        IngestionTestKit.save(i.saveVersion(next, false, null, null, Instant.now()).ingestion());
        List<JsonNode> got = poll(e, "rt-" + unique());
        assertThat(got).hasSize(1);
        assertThat(got.getFirst().get("version").asInt()).isEqualTo(1);
        assertThat(got.getFirst().get("source").get("queue").asString()).isEqualTo("orders");
    }

    /// State belongs to the lease holder: a write from any other runtime is a
    /// 409, a value is limited to 4000 characters, and a missing key is a 404.
    @Test
    void stateRoutes() {
        Env e = env();
        NOW.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        Ingestion i = e.save("polled", SFTP, true);
        String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
        assertThat(poll(e, holder)).hasSize(1);

        var missing = send("GET", statePath(i.id(), "watermark", holder), null, runtime());
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(error(missing)).isEqualTo("STATE_NOT_FOUND");
        assertThat(json(missing).get("message").asString()).isEqualTo("nothing is stored under that key");
        assertThat(send("PUT", statePath(i.id(), "watermark", holder), value("2030-01-01"), runtime()).statusCode()).isEqualTo(204);
        var r = send("GET", statePath(i.id(), "watermark", holder), null, runtime());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(json(r)).isEqualTo(obj("{\"value\":\"2030-01-01\"}"));
        conforms(json(r), "StateValue");

        r = send("PUT", statePath(i.id(), "watermark", other), value("stolen"), runtime());
        assertThat(r.statusCode()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("LEASE_NOT_HELD");
        assertThat(json(r).get("message").asString()).isEqualTo("runtime " + other + " does not hold the lease of ingestion " + i.id());
        assertThat(error(send("GET", statePath(i.id(), "watermark", other), null, runtime()))).isEqualTo("LEASE_NOT_HELD");
        assertThat(json(send("GET", statePath(i.id(), "watermark", holder), null, runtime())).get("value").asString())
                .as("the refused write changed nothing").isEqualTo("2030-01-01");

        assertThat(send("PUT", statePath(i.id(), "long", holder), value("é".repeat(4000)), runtime()).statusCode())
                .as("4000 characters, however many bytes").isEqualTo(204);
        assertThat(send("PUT", statePath(i.id(), "long", holder), value("a".repeat(4001)), runtime()).statusCode()).isEqualTo(400);
        assertThat(send("PUT", statePath(i.id(), "long", holder), value("\uD834\uDD1E".repeat(4000)), runtime()).statusCode())
                .as("4000 characters outside the BMP").isEqualTo(204);
        assertThat(send("PUT", statePath(i.id(), "bad%20key!", holder), value("x"), runtime()).statusCode()).isEqualTo(400);
        assertThat(send("PUT", statePath(i.id(), "k".repeat(101), holder), value("x"), runtime()).statusCode()).isEqualTo(400);
        assertThat(send("PUT", BASE + "/state/" + i.id() + "/k?runtimeId=bad%20id", value("x"), runtime()).statusCode()).isEqualTo(400);
        assertThat(send("PUT", BASE + "/state/" + i.id() + "/k", value("x"), runtime()).statusCode()).as("runtimeId is required").isEqualTo(400);
        var none = send("PUT", BASE + "/state/ing_nothing0000/k?runtimeId=" + holder, value("x"), runtime());
        assertThat(none.statusCode()).isEqualTo(404);
        assertThat(error(none)).isEqualTo("INGESTION_NOT_FOUND");

        NOW.set(NOW.get().plus(Duration.ofMinutes(4))); // past the 3-minute lease the holder never renewed
        assertThat(error(send("PUT", statePath(i.id(), "watermark", holder), value("late"), runtime()))).isEqualTo("LEASE_NOT_HELD");
    }

    private static ObjectNode report(String runtime, String ingestionId) {
        return obj("{\"runtimeId\":\"" + runtime + "\","
                + "\"routes\":[{\"ingestionId\":\"" + ingestionId + "\",\"version\":1,\"status\":\"STARTED\"}],"
                + "\"metrics\":[{\"ingestionId\":\"" + ingestionId + "\",\"from\":\"2030-01-01T11:59:00Z\",\"to\":\"2030-01-01T12:00:00Z\","
                + "\"completed\":3,\"failed\":0,\"records\":30,\"dispatchJobs\":30}],"
                + "\"failures\":[{\"ingestionId\":\"" + ingestionId + "\",\"version\":1,\"at\":\"2030-01-01T12:00:00Z\",\"kind\":\"SOURCE\",\"message\":\"timeout\"}]}");
    }

    /// The report route records for a holder and ignores a runtime that lost its lease.
    @Test
    void reportRoute() {
        Env e = env();
        Ingestion i = e.save("polled", SFTP, true);
        String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
        assertThat(poll(e, holder)).hasSize(1);
        var r = send("POST", BASE + "/report", report(other, i.id()), runtime());
        assertThat(r.statusCode()).as("ignored, not refused").isEqualTo(204);
        assertThat(r.body()).isEmpty();
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", i.id())).isZero();
        assertThat(send("POST", BASE + "/report", report(holder, i.id()), runtime()).statusCode()).isEqualTo(204);
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ? AND runtime_id = ?", i.id(), holder)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_exchange_metrics WHERE ingestion_id = ? AND runtime_id = ? AND completed = 3", i.id(), holder))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ?", i.id())).isEqualTo(1);

        ObjectNode bad = report(holder, i.id());
        bad.set("metrics", Json.MAPPER.readTree("[{\"ingestionId\":\"" + i.id() + "\",\"from\":\"2030-01-01T12:00:00Z\",\"to\":\"2030-01-01T11:00:00Z\","
                + "\"completed\":1,\"failed\":0,\"records\":1,\"dispatchJobs\":1}]"));
        var windowBad = send("POST", BASE + "/report", bad, runtime());
        assertThat(error(windowBad)).isEqualTo("REPORT_WINDOW_INVALID");
        assertThat(json(windowBad).get("message").asString()).isEqualTo("a window ends after it starts and lasts at most a day: " + i.id());
        bad = report(holder, i.id());
        bad.set("routes", Json.MAPPER.readTree("[{\"ingestionId\":\"" + i.id() + "\",\"version\":1,\"status\":\"RUNNING\"}]"));
        assertThat(send("POST", BASE + "/report", bad, runtime()).statusCode()).as("a status the contract does not name").isEqualTo(400);
        bad = report(holder, i.id());
        bad.set("failures", Json.MAPPER.readTree("[{\"ingestionId\":\"" + i.id() + "\",\"version\":1,\"at\":\"2030-01-01T12:00:00Z\","
                + "\"kind\":\"SOURCE\",\"message\":\"" + "x".repeat(2001) + "\"}]"));
        assertThat(send("POST", BASE + "/report", bad, runtime()).statusCode()).as("a message over 2000 characters").isEqualTo(400);
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ?", i.id())).as("a refused report writes nothing").isEqualTo(1);
    }

    /// A failure's excerpt over the wire is kept for an ingestion that keeps
    /// failed payloads, and dropped for one that does not.
    @Test
    void failureExcerptOverTheWire() {
        Env e = env();
        Ingestion keep = e.save("keep", SQS, true, true);
        Ingestion plain = e.save("plain", SQS, true);
        ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", "rt-" + unique());
        ArrayNode f = b.putArray("failures");
        for (Ingestion i : List.of(keep, plain)) {
            f.addObject().put("ingestionId", i.id()).put("version", 1).put("at", "2030-01-01T12:00:00Z").put("kind", "REJECTED")
                    .put("message", "not json").put("afterRecords", 3).put("excerpt", "id,name\n1,Ann");
        }
        assertThat(send("POST", BASE + "/report", b, runtime()).statusCode()).isEqualTo(204);
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ? AND excerpt = ? AND after_records = 3",
                keep.id(), "id,name\n1,Ann")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ? AND excerpt IS NULL", plain.id())).isEqualTo(1);
    }

    /// The runtime role is platform-wide; a narrower account is refused, never
    /// confined to its reach.
    @Test
    void reachIsPlatformWide() {
        Env e = env();
        Ingestion i = e.save("mine", SQS, true);
        List<JsonNode> got = poll(e, "rt-" + unique());
        assertThat(got).hasSize(1);
        assertThat(got.getFirst().get("id").asString()).isEqualTo(i.id());

        var r = poll(pollBody("rt-" + unique(), 2), new Who("SERVICE", "CLIENT", List.of(e.client().id()), true, List.of(), List.of(RUNTIME)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_RUNTIME_ANCHOR_REQUIRED");
        r = poll(pollBody("rt-" + unique(), 2), new Who("SERVICE", "ANCHOR", List.of(), false, List.of(e.app().id()), List.of(RUNTIME)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).as("even bound to the very application whose ingestions it would run").isEqualTo("INGESTION_RUNTIME_APPLICATION_BOUND");
    }

    // ── hardening_pg_test.go ───────────────────────────────────────────────

    /// With no test clock the runtime API times leases by the database's
    /// clock: poll and state agree on who holds the lease.
    @Test
    void databaseClock() {
        Env e = env();
        Ingestion polled = e.save("polled", SFTP, true);
        String rt = "rt-" + unique();
        var r = poll(pollBody(rt, 2), runtime());
        assertThat(listed(r, e)).hasSize(1);
        Instant asOf = Instant.parse(json(r).get("asOf").asString());
        assertThat(Duration.between(asOf, Instant.now()).abs()).isLessThan(Duration.ofMinutes(1));
        assertThat(json(r).get("asOf").asString()).as("Go's fixed six digits").matches(".*T\\d\\d:\\d\\d:\\d\\d\\.\\d{6}Z");
        assertThat(send("PUT", statePath(polled.id(), "watermark", rt), value("1"), runtime()).statusCode()).isEqualTo(204);
        assertThat(json(send("GET", statePath(polled.id(), "watermark", rt), null, runtime())).get("value").asString()).isEqualTo("1");
    }

    /// `builtinKinds` over the wire: a runtime is listed only the built-in kinds
    /// it declares (a name the platform does not know is ignored); one that
    /// sends none is the v2 baseline.
    @Test
    void builtinKinds() {
        Env e = env();
        Ingestion queue = e.save("queue", SQS, true);
        e.save("files", SFTP, true);
        String rt = "rt-" + unique();
        ObjectNode b = pollBody(rt, 2);
        b.putArray("builtinKinds").add("sqs").add("ftp").add("custom").add("sqs");
        assertThat(listed(poll(b, runtime()), e)).extracting(n -> n.get("id").asString())
                .as("sqs only; a name the platform does not know is ignored").containsExactly(queue.id());
        assertThat(count("SELECT count(*) FROM ing_runtimes WHERE runtime_id = ? AND builtin_kinds = '[\"sqs\"]'::jsonb", rt))
                .as("and is not stored, nor custom, nor a name twice").isEqualTo(1);
        assertThat(poll(e, "rt-" + unique())).as("an N-1 runtime that sends none carries the baseline").hasSize(2);
    }

    /// A failure's category over the wire: rejected is stored and shows as a
    /// notice; absent is payload; anything else is refused.
    @Test
    void failureCategory() {
        Env e = env();
        Ingestion i = e.save("queue", SQS, true);
        String rt = "rt-" + unique();
        java.util.function.Function<String, HttpResponse<String>> report = category -> {
            ObjectNode f = obj("{\"ingestionId\":\"" + i.id() + "\",\"version\":1,\"at\":\"2030-01-01T12:00:00Z\",\"kind\":\"NOT_DISPATCHED\","
                    + "\"message\":\"target refused\"}");
            if (category != null) f.put("category", category);
            ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", rt);
            b.putArray("failures").add(f);
            return send("POST", BASE + "/report", b, runtime());
        };
        assertThat(report.apply("rejected").statusCode()).isEqualTo(204);
        assertThat(report.apply(null).statusCode()).isEqualTo(204);
        assertThat(report.apply("fatal").statusCode()).isEqualTo(400);
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ? AND category = 'rejected'", i.id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ? AND category = 'payload'", i.id())).isEqualTo(1);
        var got = send("GET", "/api/ingestions/" + i.id(), null, operator());
        assertThat(json(got).get("notices").asInt()).as("the rejected one shows as a notice").isEqualTo(1);
        assertThat(json(got).get("latestNotice").asString()).isEqualTo("target refused");
    }

    // ── robustness_pg_test.go ──────────────────────────────────────────────

    /// The instance guard on the wire: a second process polling as a live
    /// runtime's id is answered 409 `RUNTIME_ID_IN_USE`.
    @Test
    void runtimeIdInUse() {
        String rt = "rt-" + unique();
        java.util.function.Function<String, HttpResponse<String>> poll = instance -> poll(pollBody(rt, 2).put("instanceId", instance), runtime());
        assertThat(poll.apply(INSTANCE_ONE).statusCode()).isEqualTo(200);
        var second = poll.apply(INSTANCE_TWO);
        assertThat(second.statusCode()).as(second.body()).isEqualTo(409);
        assertThat(error(second)).isEqualTo("RUNTIME_ID_IN_USE");
        assertThat(json(second).get("message").asString()).isEqualTo("runtime id " + rt + " is in use by another live process");
        assertThat(poll.apply(INSTANCE_ONE).statusCode()).as("the first keeps polling").isEqualTo(200);
        var bad = poll.apply("short");
        assertThat(bad.statusCode()).as("an instanceId is 8 to 64 of [A-Za-z0-9-]: %s", bad.body()).isEqualTo(400);
    }

    /// The release route: the leases the runtime holds end now and are
    /// counted, an imposter is refused, and goodbye marks the runtime gone.
    @Test
    void releaseRoute() {
        Env e = env();
        NOW.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        Ingestion i = e.save("release", SFTP, true);
        String rt = "rt-" + unique();
        assertThat(poll(pollBody(rt, 2).put("instanceId", INSTANCE_ONE), runtime()).statusCode()).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND runtime_id = ?", i.id(), rt)).isEqualTo(1);

        var imposter = send("POST", BASE + "/leases/release", obj("{\"runtimeId\":\"" + rt + "\",\"instanceId\":\"" + INSTANCE_TWO
                + "\",\"ingestionIds\":[\"" + i.id() + "\"],\"goodbye\":true}"), runtime());
        assertThat(imposter.statusCode()).as(imposter.body()).isEqualTo(409);
        assertThat(error(imposter)).isEqualTo("RUNTIME_ID_IN_USE");

        var ok = send("POST", BASE + "/leases/release", obj("{\"runtimeId\":\"" + rt + "\",\"instanceId\":\"" + INSTANCE_ONE
                + "\",\"ingestionIds\":[\"" + i.id() + "\",\"ing_nottheirs00\"],\"goodbye\":true}"), runtime());
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        assertThat(json(ok)).isEqualTo(obj("{\"released\":1}"));
        conforms(json(ok), "ReleaseResponse");
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND released AND expires_at <= ?", i.id(),
                java.sql.Timestamp.from(NOW.get()))).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_runtimes WHERE runtime_id = ? AND left_at IS NOT NULL", rt)).isEqualTo(1);

        var empty = send("POST", BASE + "/leases/release", obj("{\"runtimeId\":\"" + rt + "\",\"ingestionIds\":[],\"goodbye\":true}"), runtime());
        assertThat(empty.statusCode()).as("a goodbye with nothing to release: %s", empty.body()).isEqualTo(200);

        assertThat(send("POST", BASE + "/leases/release", obj("{\"runtimeId\":\"" + rt + "\",\"ingestionIds\":[],\"goodbye\":false}"),
                operator().withPerms(P + "view")).statusCode()).as("the runtime role only, as poll").isEqualTo(403);
    }

    /// Release never answers 404: the runtime reads a 404 as "older platform
    /// without this route" and stops calling it.
    @Test
    void releaseUnknownIsNeverNotFound() {
        Env e = env();
        Ingestion held = e.save("held-elsewhere", SFTP, true);
        String holder = "rt-" + unique();
        assertThat(poll(e, holder)).hasSize(1);
        String unknown = "rt-never-seen-" + unique();
        for (String body : List.of(
                "{\"runtimeId\":\"" + unknown + "\",\"ingestionIds\":[\"ing_doesnotexist0\"],\"goodbye\":false}",
                "{\"runtimeId\":\"" + unknown + "\",\"instanceId\":\"" + INSTANCE_ONE + "\",\"ingestionIds\":[\"ing_doesnotexist0\",\"" + held.id()
                        + "\"],\"goodbye\":true}",
                "{\"runtimeId\":\"" + unknown + "\",\"ingestionIds\":[],\"goodbye\":true}",
                "{\"runtimeId\":\"" + holder + "\",\"ingestionIds\":[\"ing_doesnotexist0\"],\"goodbye\":false}")) {
            var r = send("POST", BASE + "/leases/release", obj(body), runtime());
            assertThat(r.statusCode()).as("%s: %s", body, r.body()).isEqualTo(200);
            assertThat(json(r).get("released").asInt()).as(body).isZero();
        }
        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND runtime_id = ? AND NOT released", held.id(), holder))
                .as("another runtime's lease is untouched").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_runtimes WHERE runtime_id = ?", unknown)).as("a release creates no runtime").isZero();
    }

    // ── config_pg_test.go ──────────────────────────────────────────────────

    @Test
    void configPollGivesTheRuntimeTheEffectiveSource() {
        Env e = env();
        ObjectNode create = Json.MAPPER.createObjectNode().put("application", e.app().code()).put("client", e.client().identifier())
                .put("code", "queue").put("name", "Orders");
        create.set("source", obj("{\"kind\":\"sqs\",\"config\":\"vendor-queue\"}"));
        create.set("split", obj("{\"kind\":\"none\"}"));
        create.set("target", obj(e.target(false)));
        var created = send("POST", "/api/ingestions", create, operator());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        String id = json(created).get("id").asString();
        String rt = "rt-" + unique();
        assertThat(poll(e, rt)).as("while the entry is missing").isEmpty();

        ObjectNode put = Json.MAPPER.createObjectNode();
        put.set("value", obj("{\"region\":\"eu-west-1\",\"queue\":\"orders\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\","
                + "\"secretAccessKey\":{\"name\":\"aws-secret\"}},\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        var written = send("PUT", "/api/ingestions/" + id + "/config", put, operator());
        assertThat(written.statusCode()).as(written.body()).isEqualTo(200);
        List<JsonNode> got = poll(e, rt);
        assertThat(got).hasSize(1);
        assertThat(got.getFirst().get("id").asString()).isEqualTo(id);
        assertThat(got.getFirst().get("source")).isEqualTo(obj("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders\","
                + "\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\",\"secretAccessKey\":{\"name\":\"aws-secret\"}}}"));
        assertThat(got.getFirst().get("target").get("targetUrl").asString()).isEqualTo("https://hooks.example.com/orders");

        // An entry that stops being valid takes the ingestion off the poll again (here by deleting it).
        assertThat(send("DELETE", "/api/ingestions/" + id + "/config", null, operator()).statusCode()).isEqualTo(200);
        assertThat(poll(e, rt)).isEmpty();
    }

    // ── beyond Go ──────────────────────────────────────────────────────────

    /// A runtime cannot act on what another runtime holds: not read or write
    /// its state, not have its report recorded, not end its lease; and the
    /// holder's lease, state and route are untouched by every attempt.
    @Test
    void aRuntimeCannotActOnWhatAnotherHolds() {
        Env e = env();
        Ingestion i = e.save("theirs", SFTP, true);
        String holder = "rt-h-" + unique(), thief = "rt-t-" + unique();
        assertThat(poll(e, holder)).hasSize(1);
        assertThat(send("PUT", statePath(i.id(), "cursor", holder), value("mine"), runtime()).statusCode()).isEqualTo(204);
        assertThat(poll(e, thief)).as("a poll never hands it over").isEmpty();

        assertThat(error(send("GET", statePath(i.id(), "cursor", thief), null, runtime()))).isEqualTo("LEASE_NOT_HELD");
        assertThat(error(send("PUT", statePath(i.id(), "cursor", thief), value("theirs"), runtime()))).isEqualTo("LEASE_NOT_HELD");
        assertThat(send("POST", BASE + "/report", report(thief, i.id()), runtime()).statusCode()).isEqualTo(204);
        var released = send("POST", BASE + "/leases/release", obj("{\"runtimeId\":\"" + thief + "\",\"ingestionIds\":[\"" + i.id()
                + "\"],\"goodbye\":true}"), runtime());
        assertThat(json(released).get("released").asInt()).isZero();

        assertThat(count("SELECT count(*) FROM ing_leases WHERE ingestion_id = ? AND runtime_id = ? AND NOT released", i.id(), holder)).isEqualTo(1);
        assertThat(json(send("GET", statePath(i.id(), "cursor", holder), null, runtime())).get("value").asString()).isEqualTo("mine");
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", i.id())).isZero();
        assertThat(count("SELECT count(*) FROM ing_failures WHERE ingestion_id = ?", i.id())).isZero();
        assertThat(poll(e, holder)).as("the holder renews as before").hasSize(1);
    }

    /// What a runtime may send is bounded as Go bounds it (the lockfile's
    /// schemas): every limit is refused one past it, and accepted at it.
    @Test
    void whatARuntimeMaySendIsBounded() {
        Env e = env();
        Ingestion i = e.save("bounded", SQS, true);
        record Bound(String what, String route, ObjectNode at, ObjectNode over) {
        }
        java.util.function.IntFunction<ObjectNode> kinds = n -> {
            ObjectNode b = pollBody("rt-k", 2);
            ArrayNode a = b.putArray("kinds");
            for (int k = 0; k < n; k++) a.addObject().put("kind", "k" + k);
            return b;
        };
        java.util.function.IntFunction<ObjectNode> builtins = n -> {
            ObjectNode b = pollBody("rt-b", 2);
            ArrayNode a = b.putArray("builtinKinds");
            for (int k = 0; k < n; k++) a.add("sqs");
            return b;
        };
        java.util.function.BiFunction<String, Integer, ObjectNode> entries = (field, n) -> {
            ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", "rt-r");
            ArrayNode a = b.putArray(field);
            for (int k = 0; k < n; k++) {
                switch (field) {
                    case "routes" -> a.addObject().put("ingestionId", i.id()).put("version", 1).put("status", "STARTED");
                    case "metrics" -> a.addObject().put("ingestionId", i.id()).put("from", "2030-01-01T11:00:00Z")
                            .put("to", "2030-01-01T11:01:00Z").put("completed", 0).put("failed", 0).put("records", 0).put("dispatchJobs", 0);
                    case "failures" -> a.addObject().put("ingestionId", i.id()).put("version", 1).put("at", "2030-01-01T12:00:00Z")
                            .put("kind", "SOURCE").put("message", "m");
                    default -> a.addObject().put("id", "ingt_x" + k).put("outcome", "RESULTS").putArray("steps");
                }
            }
            return b;
        };
        java.util.function.BiFunction<String, String, ObjectNode> text = (field, v) -> {
            ObjectNode b = pollBody("rt-t", 2);
            b.put(field, v);
            return b;
        };
        java.util.function.IntFunction<ObjectNode> release = n -> {
            ObjectNode b = obj("{\"runtimeId\":\"rt-rel\",\"goodbye\":false}");
            ArrayNode a = b.putArray("ingestionIds");
            for (int k = 0; k < n; k++) a.add("ing_" + k);
            return b;
        };
        java.util.function.BiFunction<String, String, ObjectNode> failure = (field, v) -> {
            ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", "rt-f");
            ObjectNode f = b.putArray("failures").addObject().put("ingestionId", i.id()).put("version", 1).put("at", "2030-01-01T12:00:00Z")
                    .put("kind", "SOURCE").put("message", "m");
            f.put(field, v);
            return b;
        };
        java.util.function.BiFunction<String, String, ObjectNode> kindText = (field, v) -> {
            ObjectNode b = pollBody("rt-kt", 2);
            b.putArray("kinds").addObject().put("kind", "kt").put(field, v);
            return b;
        };
        java.util.function.IntFunction<ObjectNode> steps = n -> {
            ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", "rt-s");
            ArrayNode s = b.putArray("tests").addObject().put("id", "ingt_steps").put("outcome", "FAILED").putArray("steps");
            for (int k = 0; k < n; k++) s.add("step");
            return b;
        };
        List<Bound> bounds = List.of(
                new Bound("kinds", "/poll", kinds.apply(100), kinds.apply(101)),
                new Bound("builtinKinds", "/poll", builtins.apply(50), builtins.apply(51)),
                new Bound("runtimeId", "/poll", pollBody("r".repeat(100), 2), pollBody("r".repeat(101), 2)),
                new Bound("runtimeId characters", "/poll", pollBody("rt-1.a_b:c", 2), pollBody("rt 1", 2)),
                new Bound("url", "/poll", text.apply("url", "https://" + "u".repeat(492)), text.apply("url", "https://" + "u".repeat(493))),
                new Bound("url scheme", "/poll", text.apply("url", "http://rt"), text.apply("url", "ftp://rt")),
                new Bound("instanceId", "/poll", text.apply("instanceId", "i".repeat(64)), text.apply("instanceId", "i".repeat(65))),
                new Bound("kind name", "/poll", kindText.apply("kind", "k".repeat(50)), kindText.apply("kind", "k".repeat(51))),
                new Bound("kind characters", "/poll", kindText.apply("kind", "a-1"), kindText.apply("kind", "-a")),
                new Bound("kind description", "/poll", kindText.apply("description", "d".repeat(500)), kindText.apply("description", "d".repeat(501))),
                new Bound("kind permission", "/poll", kindText.apply("requiredPermission", "p".repeat(200)),
                        kindText.apply("requiredPermission", "p".repeat(201))),
                new Bound("routes", "/report", entries.apply("routes", 2000), entries.apply("routes", 2001)),
                new Bound("metrics", "/report", entries.apply("metrics", 2000), entries.apply("metrics", 2001)),
                new Bound("failures", "/report", entries.apply("failures", 500), entries.apply("failures", 501)),
                new Bound("tests", "/report", entries.apply("tests", 20), entries.apply("tests", 21)),
                new Bound("steps", "/report", steps.apply(50), steps.apply(51)),
                new Bound("message", "/report", failure.apply("message", "m".repeat(2000)), failure.apply("message", "m".repeat(2001))),
                new Bound("excerpt", "/report", failure.apply("excerpt", "x".repeat(2048)), failure.apply("excerpt", "x".repeat(2049))),
                new Bound("ingestionIds", "/leases/release", release.apply(1000), release.apply(1001)));
        for (Bound b : bounds) {
            var at = send("POST", BASE + b.route(), b.at(), runtime());
            assertThat(at.statusCode()).as("%s at the bound: %.300s", b.what(), at.body()).isIn(200, 204);
            var over = send("POST", BASE + b.route(), b.over(), runtime());
            assertThat(over.statusCode()).as("%s past the bound: %.300s", b.what(), over.body()).isEqualTo(400);
            assertThat(error(over)).as(b.what()).isEqualTo("VALIDATION");
        }
    }

    /// A step of a test answer is at most 500 characters (Go checks it after
    /// the body); an answer to a test request that does not exist is dropped,
    /// and the rest of the report is recorded.
    @Test
    void testAnswersInAReport() {
        Env e = env();
        Ingestion i = e.save("answers", SQS, true);
        ObjectNode b = obj("{\"runtimeId\":\"rt-ans\",\"routes\":[{\"ingestionId\":\"" + i.id() + "\",\"version\":1,\"status\":\"STARTED\"}],"
                + "\"tests\":[{\"id\":\"ingt_unknown0001\",\"outcome\":\"RESULTS\",\"steps\":[\"" + "s".repeat(501) + "\"]}]}");
        var tooLong = send("POST", BASE + "/report", b, runtime());
        assertThat(tooLong.statusCode()).isEqualTo(400);
        assertThat(error(tooLong)).isEqualTo("REPORT_STEP_TOO_LONG");
        assertThat(json(tooLong).get("message").asString()).isEqualTo("a step of test ingt_unknown0001 is longer than 500 characters");
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", i.id())).as("nothing of a refused report").isZero();

        ((ObjectNode) b.get("tests").get(0)).putArray("steps").add("\uD834\uDD1E".repeat(501));
        assertThat(error(send("POST", BASE + "/report", b, runtime()))).as("501 characters outside the BMP").isEqualTo("REPORT_STEP_TOO_LONG");
        ((ObjectNode) b.get("tests").get(0)).putArray("steps").add("\uD834\uDD1E".repeat(500));
        assertThat(send("POST", BASE + "/report", b, runtime()).statusCode()).as("500 characters, however many bytes or UTF-16 units")
                .isEqualTo(204);
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", i.id())).isEqualTo(1);
    }

    /// A window ends after it starts (or when it starts) and lasts at most a
    /// day; a window exactly a day long is taken.
    @Test
    void windowsAreAtMostADay() {
        Env e = env();
        Ingestion i = e.save("windows", SQS, true);
        java.util.function.BiFunction<String, String, HttpResponse<String>> window = (from, to) -> send("POST", BASE + "/report",
                obj("{\"runtimeId\":\"rt-w\",\"metrics\":[{\"ingestionId\":\"" + i.id() + "\",\"from\":\"" + from + "\",\"to\":\"" + to
                        + "\",\"completed\":1,\"failed\":0,\"records\":1,\"dispatchJobs\":1,\"polls\":2,\"lastPollAt\":\"" + to + "\"}]}"),
                runtime());
        assertThat(window.apply("2030-01-01T00:00:00Z", "2030-01-02T00:00:00Z").statusCode()).as("a day").isEqualTo(204);
        assertThat(window.apply("2030-01-03T00:00:00Z", "2030-01-03T00:00:00Z").statusCode()).as("empty").isEqualTo(204);
        assertThat(error(window.apply("2030-01-01T00:00:00Z", "2030-01-02T00:00:00.000001Z"))).as("a day and a microsecond")
                .isEqualTo("REPORT_WINDOW_INVALID");
        assertThat(error(window.apply("2030-01-01T00:00:01Z", "2030-01-01T00:00:00Z"))).isEqualTo("REPORT_WINDOW_INVALID");
        assertThat(count("SELECT max(window_secs) FROM ing_exchange_metrics WHERE ingestion_id = ?", i.id())).isEqualTo(86400);
        assertThat(count("SELECT sum(polls) FROM ing_exchange_metrics WHERE ingestion_id = ?", i.id())).isEqualTo(4);
    }

    /// A newer runtime may add a field anywhere in its poll or report (an
    /// additive change within a contract version): it is ignored, not refused.
    @Test
    void aNewerRuntimesFieldsAreIgnored() {
        Env e = env();
        Ingestion i = e.save("newer", SQS, true);
        ObjectNode p = pollBody("rt-newer", 2).put("futureField", true);
        p.putArray("kinds").addObject().put("kind", "mix").put("futureKindField", 1);
        assertThat(listed(poll(p, runtime()), e)).hasSize(1);
        ObjectNode r = obj("{\"runtimeId\":\"rt-newer\",\"futureField\":[1],\"routes\":[{\"ingestionId\":\"" + i.id()
                + "\",\"version\":1,\"status\":\"STARTED\",\"futureRouteField\":\"x\"}]}");
        assertThat(send("POST", BASE + "/report", r, runtime()).statusCode()).isEqualTo(204);
        assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ?", i.id())).isEqualTo(1);
    }

    /// The operator routes show what a runtime reports through a real poll:
    /// the source kinds lists a kind a live runtime reports (its description,
    /// permission and settings), the runtime notice clears while a live
    /// runtime carries the kind, and both come back once it says goodbye.
    @Test
    void theOperatorRoutesShowWhatARealPollReports() {
        Env e = env();
        String kind = "wiq-" + unique();
        Ingestion i = e.save("feed", "{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"settings\":{}}", true);
        assertThat(json(send("GET", "/api/ingestions/" + i.id(), null, operator())).get("runtimeNotice").asString())
                .isEqualTo("no runtime carries this kind");
        String rt = "rt-" + unique();
        String reported = "{\"kind\":\"" + kind + "\",\"description\":\"WebIQ feeds\",\"requiredPermission\":\"platform:ingestion:ingestion:wiq\","
                + "\"settings\":[{\"name\":\"region\",\"label\":\"Region\",\"type\":\"TEXT\",\"required\":true}]}";
        assertThat(poll(e, rt, reported)).extracting(n -> n.get("id").asString()).containsExactly(i.id());

        assertThat(json(send("GET", "/api/ingestions/" + i.id(), null, operator())).has("runtimeNotice"))
                .as("a live runtime carries it").isFalse();
        JsonNode kinds = json(send("GET", "/api/ingestion-source-kinds", null, operator())).get("kinds");
        JsonNode listed = null;
        for (JsonNode k : kinds) if (k.get("kind").asString().equals(kind)) listed = k;
        assertThat(listed).as("the kind a live runtime reports").isNotNull();
        assertThat(listed.get("description").asString()).isEqualTo("WebIQ feeds");
        assertThat(listed.get("requiredPermission").asString()).isEqualTo("platform:ingestion:ingestion:wiq");
        assertThat(listed.get("builtIn").asBoolean()).isFalse();
        assertThat(listed.get("singleOwner").asBoolean()).isTrue();
        assertThat(listed.get("settings")).isEqualTo(Json.MAPPER.readTree("[{\"name\":\"region\",\"label\":\"Region\",\"type\":\"TEXT\",\"required\":true}]"));

        assertThat(send("POST", BASE + "/leases/release", obj("{\"runtimeId\":\"" + rt + "\",\"ingestionIds\":[\"" + i.id()
                + "\"],\"goodbye\":true}"), runtime()).statusCode()).isEqualTo(200);
        assertThat(json(send("GET", "/api/ingestions/" + i.id(), null, operator())).get("runtimeNotice").asString())
                .as("gone with a goodbye").isEqualTo("no runtime carries this kind");
        boolean stillListed = false;
        for (JsonNode k : json(send("GET", "/api/ingestion-source-kinds", null, operator())).get("kinds")) {
            stillListed |= k.get("kind").asString().equals(kind);
        }
        assertThat(stillListed).isFalse();
    }

    /// An extension kind's settings are checked against the fields a runtime
    /// actually reported in its poll (slice 4 tested it with a row written by
    /// hand): unchecked while none is live, refused against the fields once
    /// one is, checked and taken when they fit.
    @Test
    void anEntryIsCheckedAgainstTheSchemaARuntimeReported() {
        Env e = env();
        String kind = "acme-" + unique();
        ObjectNode create = Json.MAPPER.createObjectNode().put("application", e.app().code()).put("client", e.client().identifier())
                .put("code", "erp").put("name", "ERP");
        create.set("source", obj("{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"config\":\"erp\"}"));
        create.set("split", obj("{\"kind\":\"none\"}"));
        create.set("target", obj(e.target(false)));
        var created = send("POST", "/api/ingestions", create, operator());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        String id = json(created).get("id").asString();
        java.util.function.Function<String, HttpResponse<String>> put = v -> {
            ObjectNode b = Json.MAPPER.createObjectNode();
            b.set("value", obj(v));
            return send("PUT", "/api/ingestions/" + id + "/config", b, operator());
        };
        var r = put.apply("{\"baseUrl\":\"https://erp.example.com\",\"count\":\"not a number\",\"targetUrl\":\"https://hooks.example.com/orders\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("schemaChecked").asBoolean()).isFalse();

        String rt = "rt-" + unique();
        ObjectNode p = pollBody(rt, 2);
        p.putArray("kinds").add(obj("{\"kind\":\"" + kind + "\",\"description\":\"ERP\",\"settings\":["
                + "{\"name\":\"baseUrl\",\"label\":\"Base URL\",\"type\":\"URL\",\"required\":true},"
                + "{\"name\":\"count\",\"label\":\"Count\",\"type\":\"INTEGER\",\"min\":\"1\",\"max\":\"10\"}]}"));
        assertThat(poll(p, runtime()).statusCode()).isEqualTo(200);

        r = put.apply("{\"count\":11,\"mood\":\"x\",\"targetUrl\":\"https://hooks.example.com/orders\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        for (String want : List.of("config.baseUrl", "config.count", "config.mood")) assertThat(r.body()).contains(want);
        r = put.apply("{\"baseUrl\":\"https://erp.example.com\",\"count\":3,\"targetUrl\":\"https://hooks.example.com/orders\"}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("schemaChecked").asBoolean()).isTrue();
    }
}
