package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.openapi.Lockfile;
import io.flowcatalyst.platform.shared.openapi.SchemaValidation;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// The ingestion routes end to end (`docs/spec/ingestion.md` §8.12): Go
/// `api/api_pg_test.go`, `api/hardening_pg_test.go` and `api/client_ref_test.go`
/// test for test (the definition-file, test-connection and set routes are later
/// slices'), behind the lockfile's request validation as the server mounts it,
/// with every answer checked field for field against the lockfile's schema.
class IngestionApiTest {

    private static final String P = "platform:ingestion:ingestion:";
    private static final String VIEW = P + "view";
    private static final String CREATE = P + "create";
    private static final String UPDATE = P + "update";
    private static final String DELETE = P + "delete";
    private static final String PROMOTE = P + "promote";
    private static final String ROUTE = P + "route";
    private static final String IDENTITY = P + "runtime-identity";
    private static final String SECRETS = P + "bind-secrets";
    private static final String TEST = P + "test";
    /// The grants the routes check, route aside: the ingestion administrator's.
    private static final List<String> ADMIN = List.of(VIEW, CREATE, UPDATE, DELETE, PROMOTE, IDENTITY, SECRETS);
    private static final String PRINCIPAL = "prn_ingtester0001";

    private static final Lockfile LOCK = Lockfile.load(Json.MAPPER);
    private static TestHttp http;

    @BeforeAll
    static void start() {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var state = new IngestionApi.State(IngestionTestKit.services(), IngestionTestKit.RUNTIME_KINDS, IngestionTestKit.APPS,
                IngestionTestKit.CLIENTS, new AuditLogRepository(IngestionTestKit.DS), IngestionTestKit.UOW);
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before(SchemaValidation.build(LOCK));
            IngestionApi.register(routes, state);
        });
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    // ── principals: scope is reach, a permission is authority ──────────────

    private record Who(String scope, List<String> clients, List<String> apps, String type, List<String> perms) {
        String[] headers() {
            List<String> h = new ArrayList<>(List.of(Authenticator.TEST_PRINCIPAL, PRINCIPAL, Authenticator.TEST_SCOPE, scope,
                    Authenticator.TEST_PERMISSIONS, String.join(",", perms)));
            if (!clients.isEmpty()) h.addAll(List.of(Authenticator.TEST_CLIENTS, String.join(",", clients)));
            if (apps == null) {
                h.addAll(List.of(Authenticator.TEST_ALL_APPLICATIONS, "true"));
            } else {
                h.addAll(List.of(Authenticator.TEST_ALL_APPLICATIONS, "false"));
                if (!apps.isEmpty()) h.addAll(List.of(Authenticator.TEST_APPLICATIONS, String.join(",", apps)));
            }
            if (type != null) h.addAll(List.of(Authenticator.TEST_PRINCIPAL_TYPE, type));
            return h.toArray(String[]::new);
        }

        Who as(String principalType) {
            return new Who(scope, clients, apps, principalType, perms);
        }
    }

    private static Who anchor(List<String> perms) {
        return new Who("ANCHOR", List.of(), null, null, perms);
    }

    private static Who anchor(String... perms) {
        return anchor(List.of(perms));
    }

    private static Who clientTier(List<String> clients, List<String> perms) {
        return new Who("CLIENT", clients, null, null, perms);
    }

    /// An application's service account: anchor tier, bound to some applications.
    private static Who appScoped(List<String> apps, List<String> perms) {
        return new Who("ANCHOR", List.of(), apps, "SERVICE", perms);
    }

    private static List<String> without(List<String> perms, String drop) {
        return perms.stream().filter(p -> !p.equals(drop)).toList();
    }

    private static List<String> plus(List<String> perms, String... more) {
        var out = new ArrayList<>(perms);
        out.addAll(List.of(more));
        return out;
    }

    // ── the environment: two integrations, two clients, a pool ─────────────

    private record Env(Application appA, Application appB, Client clientA, Client clientB, String pool) {

        /// A create body for an SQS ingestion of the application and client (an id or identifier).
        ObjectNode body(Application app, String clientRef, String code) {
            ObjectNode b = Json.MAPPER.createObjectNode();
            b.put("application", app.code()).put("client", clientRef).put("code", code).put("name", "Orders " + code);
            b.set("source", obj("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q-" + code + "\"}"));
            b.set("split", obj("{\"kind\":\"none\"}"));
            b.set("target", obj("{\"code\":\"" + app.code() + ":orders:order:received\",\"targetUrl\":\"https://hooks.example.com/orders\","
                    + "\"pool\":\"" + pool + "\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}"));
            return b;
        }

        /// An update or saved version's body: a create body without its identity.
        ObjectNode definitionOf(String code, String queue) {
            ObjectNode b = body(appA, "", code);
            b.remove(List.of("application", "client", "code"));
            b.set("source", obj("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"" + queue + "\"}"));
            return b;
        }

        /// An ingestion made by an administrator; its id.
        String create(String code) {
            var r = post("/api/ingestions", body(appA, clientA.identifier(), code), anchor(ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
            return json(r).get("id").asString();
        }
    }

    private static Env env() {
        String pool = "pool-" + unique();
        IngestionTestKit.pool(pool, null);
        return new Env(IngestionTestKit.integration("inga"), IngestionTestKit.integration("ingb"),
                IngestionTestKit.client("Acme"), IngestionTestKit.client("Beta"), pool);
    }

    private static ObjectNode obj(String json) {
        return (ObjectNode) Json.MAPPER.readTree(json);
    }

    private static HttpResponse<String> get(String path, Who who) {
        return http.get(path, who.headers());
    }

    private static HttpResponse<String> post(String path, JsonNode body, Who who) {
        return http.post(path, body == null ? null : Json.write(body), who.headers());
    }

    private static HttpResponse<String> put(String path, JsonNode body, Who who) {
        return http.put(path, Json.write(body), who.headers());
    }

    private static HttpResponse<String> delete(String path, Who who) {
        return http.delete(path, who.headers());
    }

    private static HttpResponse<String> send(String method, String path, JsonNode body, Who who) {
        return http.send(method, path, body == null ? null : Json.write(body), who.headers());
    }

    private static JsonNode json(HttpResponse<String> r) {
        return Json.MAPPER.readTree(r.body());
    }

    private static String error(HttpResponse<String> r) {
        JsonNode e = json(r).get("error");
        return e == null ? null : e.asString();
    }

    private static List<String> ids(JsonNode list) {
        List<String> out = new ArrayList<>();
        list.forEach(n -> out.add(n.get("id").asString()));
        return out;
    }

    private static long auditRows(String id) {
        return count("SELECT count(*) FROM aud_logs WHERE entity_type = 'Ingestion' AND entity_id = ?", id);
    }

    private static long eventRows(String id) {
        return count("SELECT count(*) FROM msg_events WHERE subject = ?", "platform.ingestion." + id);
    }

    private static long versions(String id) {
        return count("SELECT count(*) FROM ing_versions WHERE ingestion_id = ?", id);
    }

    private static String outcome(HttpResponse<String> r) {
        JsonNode s = json(r).get("save");
        return s == null ? null : s.get("outcome").asString();
    }

    // ── the answer's shape ─────────────────────────────────────────────────

    /// Every field of `body` is a property of the lockfile's schema `name`, and
    /// every required one is there, recursively through `$ref`s and arrays: the
    /// answer is Go's field for field.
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
                if (schema.path("additionalProperties").asBoolean(false)) continue;
                throw new AssertionError(where + ": field " + k + " is not in the lockfile's schema " + allowed);
            }
            conformsTo(value.get(k), props.get(k), where + "." + k);
        }
        for (JsonNode req : schema.path("required")) {
            assertThat(value.has(req.asString())).as(where + " requires " + req.asString()).isTrue();
        }
    }

    // ── Go TestPermissionMatrix ────────────────────────────────────────────

    private record RouteCase(String name, String method, String path, JsonNode body, String perm, List<String> also) {
    }

    /// Each route needs its permission: refused without it, whatever the
    /// scope (anchor scope alone grants nothing), and not refused with it.
    @Test
    void permissionMatrix() {
        Env e = env();
        String id = e.create("matrix-" + unique());
        ObjectNode update = e.definitionOf("c", "q-matrix");
        update.put("expectedVersion", 1);
        String failure = IngestionTestKit.failure(id, "payload", "one record", Instant.now());
        List<RouteCase> routes = List.of(
                new RouteCase("list", "GET", "/api/ingestions", null, VIEW, List.of()),
                new RouteCase("get", "GET", "/api/ingestions/" + id, null, VIEW, List.of()),
                new RouteCase("create", "POST", "/api/ingestions", e.body(e.appA(), e.clientA().identifier(), "m-" + unique()), CREATE,
                        List.of(PROMOTE, IDENTITY)),
                new RouteCase("update", "PUT", "/api/ingestions/" + id, update, UPDATE, List.of(PROMOTE, IDENTITY)),
                new RouteCase("pause", "POST", "/api/ingestions/" + id + "/pause", null, UPDATE, List.of()),
                new RouteCase("resume", "POST", "/api/ingestions/" + id + "/resume", null, UPDATE, List.of()),
                new RouteCase("save version", "POST", "/api/ingestions/" + id + "/versions", e.definitionOf("c", "q-save"), UPDATE, List.of(IDENTITY)),
                new RouteCase("list versions", "GET", "/api/ingestions/" + id + "/versions", null, VIEW, List.of()),
                new RouteCase("make live", "POST", "/api/ingestions/" + id + "/versions/1/live", null, PROMOTE, List.of(IDENTITY)),
                new RouteCase("definition", "GET", "/api/ingestions/" + id + "/definition", null, VIEW, List.of()),
                new RouteCase("history", "GET", "/api/ingestions/" + id + "/history", null, VIEW, List.of()),
                new RouteCase("failures", "GET", "/api/ingestions/" + id + "/failures", null, VIEW, List.of()),
                new RouteCase("dismiss", "POST", "/api/ingestions/" + id + "/failures/" + failure + "/dismiss", null, UPDATE, List.of()),
                new RouteCase("source kinds", "GET", "/api/ingestion-source-kinds", null, VIEW, List.of()),
                new RouteCase("delete", "DELETE", "/api/ingestions/" + id, null, DELETE, List.of()));
        assertThat(routes).extracting(RouteCase::method, RouteCase::path).hasSize(15);
        for (RouteCase rt : routes) {
            var r = send(rt.method(), rt.path(), rt.body(), anchor(without(ADMIN, rt.perm())));
            assertThat(r.statusCode()).as(rt.name() + " without " + rt.perm() + ": " + r.body()).isEqualTo(403);
            assertThat(error(r)).as(rt.name()).isEqualTo("PERMISSION_REQUIRED");
            assertThat(json(r).get("message").asString()).as(rt.name()).isEqualTo("permission required: " + rt.perm());

            assertThat(send(rt.method(), rt.path(), rt.body(), anchor()).statusCode())
                    .as(rt.name() + ": an anchor holding no permission is refused").isEqualTo(403);

            r = send(rt.method(), rt.path(), rt.body(), anchor(plus(rt.also(), rt.perm())));
            assertThat(r.statusCode()).as(rt.name() + " with " + rt.perm() + ": " + r.body()).isNotEqualTo(403).isLessThan(500);
        }

        // Saving a version live is also a promotion.
        String other = e.create("matrix-live-" + unique());
        ObjectNode live = e.definitionOf("c", "q-live");
        live.put("live", true);
        var r = post("/api/ingestions/" + other + "/versions", live, anchor(UPDATE, IDENTITY));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(json(r).get("message").asString()).isEqualTo("permission required: " + PROMOTE);
        assertThat(post("/api/ingestions/" + other + "/versions", live, anchor(UPDATE, PROMOTE, IDENTITY)).statusCode()).isEqualTo(201);
    }

    // ── Go TestClientTierReach, TestApplicationScopedReach ─────────────────

    /// Below anchor tier a caller sees and changes only its own clients' ingestions.
    @Test
    void clientTierReach() {
        Env e = env();
        String mine = e.create("mine-" + unique());
        var r = post("/api/ingestions", e.body(e.appA(), e.clientB().id(), "theirs-" + unique()), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        String theirs = json(r).get("id").asString();

        Who caller = clientTier(List.of(e.clientA().id()), ADMIN);
        var list = get("/api/ingestions?applicationCode=" + e.appA().code(), caller);
        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        assertThat(ids(json(list).get("ingestions"))).as("only the caller's client").containsExactly(mine);

        assertThat(get("/api/ingestions/" + mine, caller).statusCode()).isEqualTo(200);
        for (String[] c : new String[][] {
                {"GET", "/api/ingestions/" + theirs}, {"POST", "/api/ingestions/" + theirs + "/pause"},
                {"DELETE", "/api/ingestions/" + theirs}, {"GET", "/api/ingestions/" + theirs + "/versions"},
                {"GET", "/api/ingestions/" + theirs + "/history"}, {"GET", "/api/ingestions/" + theirs + "/failures"},
                {"GET", "/api/ingestions/" + theirs + "/definition"}}) {
            var refused = send(c[0], c[1], null, caller);
            assertThat(refused.statusCode()).as(c[0] + " " + c[1] + ": " + refused.body()).isEqualTo(403);
            assertThat(error(refused)).isEqualTo("SCOPE_FORBIDDEN");
        }
        r = post("/api/ingestions", e.body(e.appA(), e.clientB().id(), "sneak-" + unique()), caller);
        assertThat(r.statusCode()).as("create under a client the caller does not reach: " + r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("SCOPE_FORBIDDEN");
        assertThat(post("/api/ingestions", e.body(e.appA(), e.clientA().identifier(), "ok-" + unique()), caller).statusCode()).isEqualTo(201);

        var other = get("/api/ingestions?clientId=" + e.clientB().id(), caller);
        assertThat(other.statusCode()).isEqualTo(200);
        assertThat(json(other).get("ingestions")).as("another client's filter is simply empty").isEmpty();
    }

    /// An application's service account reaches only its own application's
    /// ingestions, even at anchor tier.
    @Test
    void applicationScopedReach() {
        Env e = env();
        String inA = e.create("in-a-" + unique());
        var r = post("/api/ingestions", e.body(e.appB(), e.clientA().identifier(), "in-b-" + unique()), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        String inB = json(r).get("id").asString();

        Who caller = appScoped(List.of(e.appA().id()), ADMIN);
        var list = get("/api/ingestions?clientId=" + e.clientA().identifier(), caller);
        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        assertThat(ids(json(list).get("ingestions"))).containsExactly(inA);

        assertThat(get("/api/ingestions/" + inA, caller).statusCode()).isEqualTo(200);
        assertThat(get("/api/ingestions/" + inB, caller).statusCode()).isEqualTo(403);
        assertThat(get("/api/ingestions/" + inB + "/definition", caller).statusCode()).isEqualTo(403);
        assertThat(get("/api/ingestions/" + inA + "/definition", caller).statusCode()).isEqualTo(200);
        assertThat(post("/api/ingestions/" + inB + "/pause", null, caller).statusCode()).isEqualTo(403);
        assertThat(delete("/api/ingestions/" + inB, caller).statusCode()).isEqualTo(403);
        r = post("/api/ingestions", e.body(e.appB(), e.clientA().identifier(), "sneak-" + unique()), caller);
        assertThat(r.statusCode()).as("create under another application: " + r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("SCOPE_FORBIDDEN");
        assertThat(json(r).get("message").asString()).isEqualTo("no access to this ingestion's application");
        assertThat(post("/api/ingestions", e.body(e.appA(), e.clientA().identifier(), "ok-" + unique()), caller).statusCode()).isEqualTo(201);
        assertThat(get("/api/ingestions", appScoped(List.of(), ADMIN)).body()).as("bound to no application: reaches none")
                .contains("\"ingestions\":[]");
    }

    /// A not-found answers the same to anyone holding view: a missing id is
    /// 404, an existing one out of reach 403 (Go answers reach after the read).
    @Test
    void notFoundAndOutOfReach() {
        Env e = env();
        String id = e.create("nf-" + unique());
        var missing = get("/api/ingestions/ing_nosuchid00000", clientTier(List.of(e.clientB().id()), ADMIN));
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(error(missing)).isEqualTo("INGESTION_NOT_FOUND");
        assertThat(json(missing).get("message").asString()).isEqualTo("Ingestion not found: ing_nosuchid00000");
        assertThat(get("/api/ingestions/" + id, clientTier(List.of(e.clientB().id()), ADMIN)).statusCode()).isEqualTo(403);
        assertThat(get("/api/ingestions/ing_nosuchid00000", anchor()).statusCode()).as("the permission first").isEqualTo(403);
    }

    // ── Go TestClientReference, TestResolveClient ──────────────────────────

    /// The client by id or identifier (any case, padded), the same client
    /// either way; unknown 404 after the permission; blank 400.
    @Test
    void clientReference() {
        Env e = env();
        var byId = post("/api/ingestions", e.body(e.appA(), e.clientA().id(), "by-id-" + unique()), anchor(ADMIN));
        assertThat(byId.statusCode()).as(byId.body()).isEqualTo(201);
        var byName = post("/api/ingestions", e.body(e.appA(), "  " + e.clientA().identifier().toUpperCase() + " ", "by-name-" + unique()),
                anchor(ADMIN));
        assertThat(byName.statusCode()).as(byName.body()).isEqualTo(201);
        assertThat(json(byId).get("clientId").asString()).isEqualTo(e.clientA().id());
        assertThat(json(byName).get("clientId").asString()).isEqualTo(e.clientA().id());
        assertThat(json(byName).get("clientIdentifier").asString()).isEqualTo(e.clientA().identifier());

        for (String ref : List.of(e.clientA().id(), e.clientA().identifier())) {
            var r = get("/api/ingestions?clientId=" + ref, anchor(ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            assertThat(json(r).get("ingestions")).as("filter by " + ref).hasSize(2);
        }
        var unknown = post("/api/ingestions", e.body(e.appA(), "no-such-client", "x-" + unique()), anchor(ADMIN));
        assertThat(unknown.statusCode()).as(unknown.body()).isEqualTo(404);
        assertThat(error(unknown)).isEqualTo("CLIENT_NOT_FOUND");
        assertThat(json(unknown).get("message").asString()).isEqualTo("Client not found: no-such-client");
        assertThat(get("/api/ingestions?clientId=no-such-client", anchor(ADMIN)).statusCode()).isEqualTo(404);
        var blank = post("/api/ingestions", e.body(e.appA(), " ", "y-" + unique()), anchor(ADMIN));
        assertThat(blank.statusCode()).as("a blank reference is a 400, not a 404").isEqualTo(400);
        assertThat(error(blank)).isEqualTo("CLIENT_REQUIRED");
        assertThat(post("/api/ingestions", e.body(e.appA(), "no-such-client", "y"), anchor()).statusCode())
                .as("resolved only after the permission check").isEqualTo(403);
    }

    // ── Go TestCreateValidationAndConflicts, TestUpdate ────────────────────

    @Test
    void createValidationAndConflicts() {
        Env e = env();
        String code = "dup-" + unique();
        assertThat(post("/api/ingestions", e.body(e.appA(), e.clientA().identifier(), code), anchor(ADMIN)).statusCode()).isEqualTo(201);
        var dup = post("/api/ingestions", e.body(e.appA(), e.clientA().identifier(), code), anchor(ADMIN));
        assertThat(dup.statusCode()).as(dup.body()).isEqualTo(409);
        assertThat(error(dup)).isEqualTo("INGESTION_CODE_EXISTS");
        assertThat(post("/api/ingestions", e.body(e.appA(), e.clientB().identifier(), code), anchor(ADMIN)).statusCode())
                .as("the same code under another client is another ingestion").isEqualTo(201);

        var bad = post("/api/ingestions", e.body(e.appA(), e.clientA().identifier(), "Not Valid"), anchor(ADMIN));
        assertThat(bad.statusCode()).as(bad.body()).isEqualTo(400);
        assertThat(error(bad)).isEqualTo("INGESTION_INVALID");
        assertThat(json(bad).path("details").path("fields").get(0).get("field").asString()).isEqualTo("code");

        ObjectNode badTarget = e.body(e.appA(), e.clientA().identifier(), "bad-target-" + unique());
        ((ObjectNode) badTarget.get("target")).put("pool", "no-such-pool");
        var r = post("/api/ingestions", badTarget, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_TARGET_INVALID");

        Application plain = IngestionTestKit.application(ApplicationType.APPLICATION, "plain");
        r = post("/api/ingestions", e.body(plain, e.clientA().identifier(), "p-" + unique()), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_APPLICATION_INVALID");

        ObjectNode notLive = e.body(e.appA(), e.clientA().identifier(), "draft-" + unique());
        notLive.put("live", false);
        r = post("/api/ingestions", notLive, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("version").asInt()).as("created with live false: nothing runs yet").isZero();
        assertThat(json(r).get("latestVersion").asInt()).isEqualTo(1);
        assertThat(outcome(r)).isEqualTo("DRAFT");

        ObjectNode unknownTargetField = e.body(e.appA(), e.clientA().identifier(), "u-" + unique());
        ((ObjectNode) unknownTargetField.get("target")).put("bogus", 1);
        r = post("/api/ingestions", unknownTargetField, anchor(ADMIN));
        assertThat(r.statusCode()).as("the lockfile's Target takes no other field: " + r.body()).isEqualTo(400);
        ObjectNode unknownSourceField = e.body(e.appA(), e.clientA().identifier(), "u-" + unique());
        ((ObjectNode) unknownSourceField.get("source")).put("bogus", 1);
        r = post("/api/ingestions", unknownSourceField, anchor(ADMIN));
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(json(r).get("message").asString()).contains("unknown field \"bogus\"");
        ObjectNode noSource = e.body(e.appA(), e.clientA().identifier(), "u-" + unique());
        noSource.remove("source");
        assertThat(error(post("/api/ingestions", noSource, anchor(ADMIN)))).as("the lockfile requires source").isEqualTo("VALIDATION");

        assertThat(get("/api/ingestions/ing_nosuchid00000", anchor(ADMIN)).statusCode()).isEqualTo(404);
    }

    /// An update that changes nothing answers 200 and writes nothing; a real
    /// change saves and promotes; the caller still holding the old version
    /// loses; a definition that does not parse is refused whole.
    @Test
    void update() {
        Env e = env();
        String code = "upd-" + unique();
        String id = e.create(code);
        var baseline = get("/api/ingestions/" + id, anchor(ADMIN));
        assertThat(json(baseline).get("version").asInt()).isEqualTo(1);
        long audits = auditRows(id);
        long events = eventRows(id);
        assertThat(audits).isEqualTo(1);
        assertThat(events).isEqualTo(1);

        ObjectNode same = e.definitionOf(code, "q-" + code);
        same.put("name", "Orders " + code).put("expectedVersion", 1);
        var r = put("/api/ingestions/" + id, same, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("version").asInt()).isEqualTo(1);
        assertThat(json(r).get("latestVersion").asInt()).isEqualTo(1);
        assertThat(outcome(r)).isEqualTo("UNCHANGED");
        assertThat(auditRows(id)).as("a no-op update writes no audit row").isEqualTo(audits);
        assertThat(eventRows(id)).as("a no-op update emits no event").isEqualTo(events);
        assertThat(versions(id)).isEqualTo(1);

        // The same definition written another way (the default target kind spelled out) is
        // the same definition: UNCHANGED, though its JSON, and so its digest, differ.
        ObjectNode spelled = same.deepCopy();
        ((ObjectNode) spelled.get("target")).put("kind", "DISPATCH_JOB");
        r = put("/api/ingestions/" + id, spelled, anchor(ADMIN));
        assertThat(outcome(r)).isEqualTo("UNCHANGED");
        assertThat(versions(id)).isEqualTo(1);
        assertThat(auditRows(id)).isEqualTo(audits);

        ObjectNode changed = e.definitionOf(code, "q-changed");
        changed.put("expectedVersion", 1);
        r = put("/api/ingestions/" + id, changed, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("version").asInt()).isEqualTo(2);
        assertThat(json(r).get("latestVersion").asInt()).isEqualTo(2);
        assertThat(json(r).get("save").get("message").asString()).isEqualTo("Saved as version 2 and made live.");
        assertThat(auditRows(id)).isEqualTo(audits + 1);
        assertThat(eventRows(id)).isEqualTo(events + 1);
        assertThat(versions(id)).isEqualTo(2);
        conforms(json(r), "IngestionResponse");

        ObjectNode stale = e.definitionOf(code, "q-stale");
        stale.put("expectedVersion", 1);
        r = put("/api/ingestions/" + id, stale, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_VERSION_CONFLICT");
        assertThat(auditRows(id)).isEqualTo(audits + 1);

        ObjectNode broken = e.definitionOf(code, "q-x");
        broken.put("expectedVersion", 2);
        broken.set("source", obj("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\",\"bogus\":1}"));
        assertThat(put("/api/ingestions/" + id, broken, anchor(ADMIN)).statusCode()).isEqualTo(400);
    }

    // ── Go TestVersionsPauseAndDelete, TestSetOwnedIsReadOnly ──────────────

    @Test
    void versionsPauseAndDelete() {
        Env e = env();
        String code = "ver-" + unique();
        String id = e.create(code);

        ObjectNode saved = e.definitionOf(code, "q-two");
        saved.put("note", "try the second queue");
        var r = post("/api/ingestions/" + id + "/versions", saved, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("version").asInt()).isEqualTo(2);
        assertThat(json(r).get("live").asBoolean()).isFalse();
        assertThat(json(r).get("draft").asBoolean()).isTrue();
        assertThat(json(r).get("note").asString()).isEqualTo("try the second queue");
        assertThat(json(r).get("createdBy").asString()).isEqualTo(PRINCIPAL);
        assertThat(json(r).get("digest").asString()).hasSize(64);
        conforms(json(r), "IngestionVersionResponse");
        assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).get("version").asInt())
                .as("a saved version is not run until it is live").isEqualTo(1);

        var list = get("/api/ingestions/" + id + "/versions", anchor(ADMIN));
        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        JsonNode vs = json(list).get("versions");
        assertThat(vs).hasSize(2);
        assertThat(vs.get(0).get("version").asInt()).as("newest first").isEqualTo(2);
        assertThat(vs.get(0).get("live").asBoolean()).isFalse();
        assertThat(vs.get(1).get("live").asBoolean()).isTrue();
        assertThat(vs.get(1).get("draft").asBoolean()).as("the live version is no draft").isFalse();
        conforms(json(list), "IngestionVersionListResponse");

        r = post("/api/ingestions/" + id + "/versions/2/live", null, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("version").asInt()).isEqualTo(2);
        var nine = post("/api/ingestions/" + id + "/versions/9/live", null, anchor(ADMIN));
        assertThat(nine.statusCode()).isEqualTo(404);
        assertThat(error(nine)).isEqualTo("INGESTION_VERSION_NOT_FOUND");
        assertThat(error(post("/api/ingestions/" + id + "/versions/0/live", null, anchor(ADMIN))))
                .as("the lockfile's minimum version is 1").isEqualTo("VALIDATION");
        assertThat(json(post("/api/ingestions/" + id + "/versions/1/live", null, anchor(ADMIN))).get("version").asInt())
                .as("the pointer moves back").isEqualTo(1);

        r = post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("status").asString()).isEqualTo("PAUSED");
        assertThat(json(r).get("version").asInt()).as("pausing changes no version").isEqualTo(1);
        assertThat(json(post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN))).get("status").asString()).isEqualTo("ACTIVE");

        var gone = delete("/api/ingestions/" + id, anchor(ADMIN));
        assertThat(gone.statusCode()).isEqualTo(204);
        assertThat(gone.body()).isEmpty();
        assertThat(get("/api/ingestions/" + id, anchor(ADMIN)).statusCode()).isEqualTo(404);
        assertThat(versions(id)).isZero();
    }

    /// A set owns the ingestions it applied: their definitions are read-only
    /// until it is released. Pausing is operational and still allowed.
    @Test
    void setOwnedIsReadOnly() {
        Env e = env();
        String code = "owned-" + unique();
        String id = e.create(code);
        String setId = "ins_" + unique();
        sql("INSERT INTO ing_sets (id, name, created_at, updated_at) VALUES (?, ?, now(), now())", setId, "set-" + unique());
        sql("UPDATE ing_ingestions SET managed_by = ? WHERE id = ?", setId, id);
        ObjectNode upd = e.definitionOf(code, "q-new");
        upd.put("expectedVersion", 1);
        for (Object[] c : new Object[][] {
                {"PUT", "/api/ingestions/" + id, upd}, {"POST", "/api/ingestions/" + id + "/versions", e.definitionOf(code, "q-v")},
                {"POST", "/api/ingestions/" + id + "/versions/1/live", null}, {"DELETE", "/api/ingestions/" + id, null}}) {
            var r = send((String) c[0], (String) c[1], (JsonNode) c[2], anchor(ADMIN));
            assertThat(r.statusCode()).as(c[0] + " " + c[1] + ": " + r.body()).isEqualTo(409);
            assertThat(error(r)).isEqualTo("INGESTION_SET_OWNED");
        }
        var paused = post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN));
        assertThat(json(paused).get("status").asString()).isEqualTo("PAUSED");
        assertThat(json(paused).get("managedBy").asString()).isEqualTo(setId);
    }

    // ── Go TestKindRequiredPermission ──────────────────────────────────────

    private static ObjectNode custom(Env e, String code, String kind, String yaml) {
        ObjectNode b = e.body(e.appA(), e.clientA().identifier(), code);
        b.set("source", obj("{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"settings\":{\"yaml\":\"" + yaml + "\"}}"));
        return b;
    }

    /// camel-route always needs route; a kind a live runtime reports needs
    /// what it declares; the source kinds list the seven built-ins and the
    /// live runtimes' kinds.
    @Test
    void kindRequiredPermission() {
        Env e = env();
        String code = "camel-" + unique();
        var r = post("/api/ingestions", custom(e, code, "camel-route", "- from: direct:x"), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_KIND_PERMISSION_REQUIRED");
        r = post("/api/ingestions", custom(e, code, "camel-route", "- from: direct:x"), anchor(plus(ADMIN, ROUTE)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        String routeId = json(r).get("id").asString();

        ObjectNode upd = custom(e, code, "camel-route", "- from: direct:y");
        upd.remove(List.of("application", "client", "code"));
        upd.put("expectedVersion", 1);
        assertThat(put("/api/ingestions/" + routeId, upd, anchor(ADMIN)).statusCode()).as("changing it needs route too").isEqualTo(403);
        String plain = e.create("plain-" + unique());
        ObjectNode toRoute = e.definitionOf("c", "q");
        toRoute.set("source", upd.get("source"));
        toRoute.put("expectedVersion", 1);
        assertThat(put("/api/ingestions/" + plain, toRoute, anchor(ADMIN)).statusCode()).as("so does turning one into one").isEqualTo(403);
        assertThat(delete("/api/ingestions/" + routeId, anchor(ADMIN)).statusCode()).as("removing one needs only delete").isEqualTo(204);

        String kind = "mix-" + unique();
        String need = "platform:ingestion:ingestion:mix";
        String runtimeId = "rt-" + kind;
        IngestionTestKit.runtime(runtimeId, "[{\"kind\":\"" + kind + "\",\"description\":\"A telematics feed\",\"requiredPermission\":\"" + need
                + "\",\"settings\":{\"fields\":[]}},{\"kind\":\"sftp\",\"description\":\"a runtime's own sftp\"}]", "[]", Instant.now(), null);
        try {
            assertThat(post("/api/ingestions", custom(e, "mix-a-" + unique(), kind, "x"), anchor(ADMIN)).statusCode()).isEqualTo(403);
            assertThat(post("/api/ingestions", custom(e, "mix-b-" + unique(), kind, "x"), anchor(plus(ADMIN, need))).statusCode()).isEqualTo(201);

            var listed = get("/api/ingestion-source-kinds", anchor(ADMIN));
            assertThat(listed.statusCode()).as(listed.body()).isEqualTo(200);
            conforms(json(listed), "IngestionSourceKindListResponse");
            JsonNode found = null;
            int builtIn = 0;
            for (JsonNode k : json(listed).get("kinds")) {
                if (k.get("kind").asString().equals(kind)) found = k;
                if (k.get("builtIn").asBoolean()) builtIn++;
            }
            assertThat(found).as("a kind a live runtime reports is listed").isNotNull();
            assertThat(found.get("requiredPermission").asString()).isEqualTo(need);
            assertThat(found.get("description").asString()).isEqualTo("A telematics feed");
            assertThat(found.get("singleOwner").asBoolean()).isTrue();
            assertThat(found.get("builtIn").asBoolean()).isFalse();
            assertThat(found.get("settings").toString()).isEqualTo("{\"fields\":[]}");
            assertThat(builtIn).isEqualTo(7);
            assertThat(json(listed).get("kinds")).filteredOn(k -> k.get("kind").asString().equals("sftp"))
                    .as("a runtime cannot redefine a platform kind").hasSize(1)
                    .allSatisfy(k -> assertThat(k.has("description")).isFalse());
            List<String> first = new ArrayList<>();
            json(listed).get("kinds").forEach(k -> first.add(k.get("kind").asString() + "/" + k.get("singleOwner").asBoolean()));
            assertThat(first.subList(0, 7)).containsExactly("http/false", "sftp/true", "s3/true", "sqs/false", "rabbitmq/false",
                    "database-poll/true", "api-poll/true");

            IngestionTestKit.runtime(runtimeId, "[{\"kind\":\"" + kind + "\"}]", "[]", Instant.now().minusSeconds(3600), null);
            for (JsonNode k : json(get("/api/ingestion-source-kinds", anchor(ADMIN))).get("kinds")) {
                assertThat(k.get("kind").asString()).as("a runtime that has not polled for a while no longer reports it").isNotEqualTo(kind);
            }
        } finally {
            IngestionTestKit.deleteRuntime(runtimeId);
        }
    }

    // ── Go TestDefinitionHistoryAndFailures ────────────────────────────────

    @Test
    void historyAndFailures() {
        Env e = env();
        String code = "read-" + unique();
        String id = e.create(code);
        ObjectNode upd = e.definitionOf(code, "q-two");
        upd.put("expectedVersion", 1);
        assertThat(put("/api/ingestions/" + id, upd, anchor(ADMIN)).statusCode()).isEqualTo(200);

        var def = get("/api/ingestions/" + id + "/definition", anchor(ADMIN));
        assertThat(def.statusCode()).as(def.body()).isEqualTo(200);
        assertThat(def.headers().firstValue("Content-Type").orElse("")).isEqualTo("application/yaml");
        var files = io.flowcatalyst.platform.ingestion.IngestionFile.parseFiles(def.body());
        assertThat(files).isInstanceOf(io.flowcatalyst.sdk.result.Result.Ok.class);
        var file = ((io.flowcatalyst.sdk.result.Result.Ok<java.util.List<io.flowcatalyst.platform.ingestion.IngestionFile>, String>) files).value();
        assertThat(file).hasSize(1);
        assertThat(file.getFirst().application()).isEqualTo(e.appA().code());
        assertThat(file.getFirst().client()).as("a file names its client by identifier").isEqualTo(e.clientA().identifier());
        assertThat(file.getFirst().code()).isEqualTo(code);
        assertThat(file.getFirst().active()).as("the state it is in").isTrue();
        assertThat(file.getFirst().definition().source())
                .isEqualTo(new io.flowcatalyst.platform.ingestion.Source.Sqs("eu-west-1", "q-two", null));
        assertThat(def.body()).as("Go's file, byte for byte").isEqualTo("application: " + e.appA().code() + "\nclient: " + e.clientA().identifier()
                + "\ncode: " + code + "\nname: Orders " + code + "\nactive: true\nsource:\n  kind: sqs\n  region: eu-west-1\n  queue: q-two\n"
                + "split:\n  kind: none\ntarget:\n  code: " + e.appA().code() + ":orders:order:received\n  targetUrl: https://hooks.example.com/orders\n"
                + "  pool: " + e.pool() + "\n  mode: IMMEDIATE\n  batchSize: 100\n");
        String paused = e.create("paused-" + unique());
        assertThat(post("/api/ingestions/" + paused + "/pause", null, anchor(ADMIN)).statusCode()).isEqualTo(200);
        assertThat(get("/api/ingestions/" + paused + "/definition", anchor(ADMIN)).body()).contains("\nactive: false\n");
        assertThat(get("/api/ingestions/ing_nosuchid00000/definition", anchor(ADMIN)).statusCode()).isEqualTo(404);

        // An extension's source with no settings does not render (Go holds none as a missing
        // map, which its flat form cannot write): Go answers 500, and so does this port.
        ObjectNode bare = e.body(e.appA(), e.clientA().identifier(), "bare-" + unique());
        bare.set("source", obj("{\"kind\":\"custom\",\"type\":\"mix\"}"));
        var created = post("/api/ingestions", bare, anchor(ADMIN));
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        var refused = get("/api/ingestions/" + json(created).get("id").asString() + "/definition", anchor(ADMIN));
        assertThat(refused.statusCode()).isEqualTo(500);
        assertThat(error(refused)).isEqualTo("MARSHAL");
        assertThat(json(refused).get("message").asString()).isEqualTo("definition does not render");

        var h = get("/api/ingestions/" + id + "/history", anchor(ADMIN));
        assertThat(h.statusCode()).as(h.body()).isEqualTo(200);
        JsonNode entries = json(h).get("entries");
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).get("operation").asString()).as("newest first").isEqualTo("UpdateCommand");
        assertThat(entries.get(1).get("operation").asString()).isEqualTo("CreateCommand");
        assertThat(entries.get(1).get("principalId").asString()).isEqualTo(PRINCIPAL);
        assertThat(entries.get(1).get("details").get("code").asString()).isEqualTo(code);
        assertThat(json(h).get("hasMore").asBoolean()).isFalse();
        conforms(json(h), "IngestionHistoryResponse");
        var paged = get("/api/ingestions/" + id + "/history?limit=1", anchor(ADMIN));
        assertThat(json(paged).get("entries")).hasSize(1);
        assertThat(json(paged).get("hasMore").asBoolean()).isTrue();
        var next = get("/api/ingestions/" + id + "/history?limit=1&offset=1", anchor(ADMIN));
        assertThat(json(next).get("entries").get(0).get("operation").asString()).isEqualTo("CreateCommand");
        assertThat(json(next).get("hasMore").asBoolean()).isFalse();
        assertThat(error(get("/api/ingestions/" + id + "/history?limit=201", anchor(ADMIN)))).as("the lockfile's maximum").isEqualTo("VALIDATION");

        Instant base = Instant.now();
        for (int n = 1; n <= 3; n++) {
            IngestionTestKit.failure(id, "payload", "failure " + n, base.plusSeconds(n));
            sleep();
        }
        var first = get("/api/ingestions/" + id + "/failures?limit=2", anchor(ADMIN));
        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
        JsonNode failures = json(first).get("failures");
        assertThat(failures).hasSize(2);
        assertThat(failures.get(0).get("message").asString()).as("newest first").isEqualTo("failure 3");
        assertThat(json(first).get("hasMore").asBoolean()).isTrue();
        conforms(json(first), "IngestionFailureListResponse");
        String cursor = json(first).get("nextCursor").asString();
        var last = get("/api/ingestions/" + id + "/failures?limit=2&after=" + cursor, anchor(ADMIN));
        assertThat(json(last).get("failures")).hasSize(1);
        assertThat(json(last).get("failures").get(0).get("message").asString()).isEqualTo("failure 1");
        assertThat(json(last).get("hasMore").asBoolean()).isFalse();
        assertThat(json(last).has("nextCursor")).isFalse();
        assertThat(error(get("/api/ingestions/" + id + "/failures?category=other", anchor(ADMIN)))).isEqualTo("VALIDATION");
    }

    private static void sleep() {
        try {
            Thread.sleep(2); // TSIDs order failures; keep the ids apart
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── Go TestCreateEventTarget ───────────────────────────────────────────

    @Test
    void createEventTarget() {
        Env e = env();
        String typeCode = e.appA().code() + ":orders:order:received";
        IngestionTestKit.eventType(typeCode);
        var r = post("/api/ingestions", event(e, "evt-" + unique(), "{\"kind\":\"EVENT\",\"code\":\"" + typeCode
                + "\",\"batchSize\":100,\"wrapNonJson\":true}"), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        var got = get("/api/ingestions/" + json(r).get("id").asString(), anchor(ADMIN));
        JsonNode target = json(got).get("target");
        assertThat(target.get("kind").asString()).isEqualTo("EVENT");
        assertThat(target.get("wrapNonJson").asBoolean()).isTrue();
        assertThat(target.has("pool")).isFalse();

        r = post("/api/ingestions", event(e, "evt-" + unique(), "{\"kind\":\"EVENT\",\"code\":\"" + typeCode + "\",\"batchSize\":100}"), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(r.body()).contains("target.wrapNonJson").contains("set wrapNonJson to true");

        ObjectNode b = event(e, "evt-" + unique(), "{\"kind\":\"EVENT\",\"code\":\"" + typeCode + "\",\"batchSize\":100}");
        b.set("split", obj("{\"kind\":\"json\",\"arrayPath\":\"$\"}"));
        assertThat(post("/api/ingestions", b, anchor(ADMIN)).statusCode()).as("a JSON split knows its records").isEqualTo(201);

        r = post("/api/ingestions", event(e, "evt-" + unique(), "{\"kind\":\"EVENT\",\"code\":\"" + typeCode
                + "\",\"batchSize\":100,\"wrapNonJson\":true,\"pool\":\"" + e.pool() + "\"}"), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("target.pool");

        r = post("/api/ingestions", event(e, "evt-" + unique(), "{\"kind\":\"EVENT\",\"code\":\"" + e.appA().code()
                + ":orders:order:nope\",\"batchSize\":100,\"wrapNonJson\":true}"), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_TARGET_INVALID");
        assertThat(r.body()).contains("target.code");

        ObjectNode d = e.body(e.appA(), e.clientA().identifier(), "raw-" + unique());
        d.set("source", obj("{\"kind\":\"http\",\"auth\":{\"kind\":\"bearer\",\"token\":{\"name\":\"t\"}},"
                + "\"accept\":{\"contentTypes\":[\"application/xml\",\"text/xml\"],\"body\":\"XML\"}}"));
        ((ObjectNode) d.get("target")).put("dataOnly", true);
        r = post("/api/ingestions", d, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        got = get("/api/ingestions/" + json(r).get("id").asString(), anchor(ADMIN));
        assertThat(got.body()).contains("\"dataOnly\":true").contains("\"contentTypes\":[\"application/xml\",\"text/xml\"]")
                .contains("\"body\":\"XML\"");
    }

    private static ObjectNode event(Env e, String code, String target) {
        ObjectNode b = e.body(e.appA(), e.clientA().identifier(), code);
        b.set("target", obj(target));
        return b;
    }

    // ── Go hardening_pg_test.go ────────────────────────────────────────────

    /// A save without promote is a draft, never a refusal (owner ruling
    /// 2026-10-25); making a version live still needs promote.
    @Test
    void withoutPromoteASaveIsADraft() {
        Env e = env();
        Who author = anchor(without(ADMIN, PROMOTE));
        var r = post("/api/ingestions", e.body(e.appA(), e.clientA().identifier(), "live-" + unique()), author);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("version").asInt()).as("a draft: nothing live").isZero();
        assertThat(json(r).get("latestVersion").asInt()).isEqualTo(1);
        JsonNode save = json(r).get("save");
        assertThat(save.get("outcome").asString()).isEqualTo("DRAFT");
        assertThat(save.get("awaitingPromote").asBoolean()).isTrue();
        assertThat(save.get("message").asString()).contains("someone with promote makes it live");
        assertThat(save.get("version").asInt()).as("the create's outcome names the live version, 0 for a draft, as Go answers").isZero();
        conforms(json(r), "IngestionResponse");
        ObjectNode explicit = e.body(e.appA(), e.clientA().identifier(), "live-" + unique());
        explicit.put("live", true);
        r = post("/api/ingestions", explicit, author);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("version").asInt()).as("live: true without promote is a draft too").isZero();
        String id = json(r).get("id").asString();
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'CreateCommand' "
                + "AND (operation_json->>'live')::boolean = false", id)).as("the audit row records the draft").isEqualTo(1);

        ObjectNode upd = e.definitionOf("c", "q-upd");
        upd.put("expectedVersion", 0);
        r = put("/api/ingestions/" + id, upd, author);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("version").asInt()).isZero();
        assertThat(json(r).get("latestVersion").asInt()).isEqualTo(2);
        assertThat(outcome(r)).isEqualTo("DRAFT");

        ObjectNode saved = e.definitionOf("c", "q-saved");
        r = post("/api/ingestions/" + id + "/versions", saved, author);
        assertThat(r.statusCode()).as("a version that is not live needs no promote: " + r.body()).isEqualTo(201);
        assertThat(json(r).get("draft").asBoolean()).isTrue();
        saved.put("live", true);
        assertThat(post("/api/ingestions/" + id + "/versions", saved, author).statusCode()).isEqualTo(403);
        assertThat(post("/api/ingestions/" + id + "/versions/2/live", null, author).statusCode()).isEqualTo(403);

        r = put("/api/ingestions/" + id, upd, anchor(ADMIN));
        assertThat(r.statusCode()).as("with promote: " + r.body()).isEqualTo(200);
        assertThat(outcome(r)).as("version 2 already said it").isEqualTo("MADE_LIVE");
        assertThat(json(r).get("version").asInt()).isEqualTo(2);
    }

    /// Saves are deduplicated by digest, with promote and without.
    @Test
    void savesAreDeduplicatedByDigest() {
        Env e = env();
        String code = "dedupe-" + unique();
        String id = e.create(code);
        String liveQueue = "q-" + code;
        Who drafter = anchor(without(ADMIN, PROMOTE));
        java.util.function.BiFunction<String, Integer, HttpResponse<String>> update = (queue, expected) -> {
            ObjectNode b = e.definitionOf(code, queue);
            b.put("expectedVersion", expected);
            return put("/api/ingestions/" + id, b, drafter);
        };

        long audits = auditRows(id);
        var r = update.apply(liveQueue, 1);
        assertThat(outcome(r)).as("the live version's definition").isEqualTo("UNCHANGED");
        assertThat(auditRows(id)).as("nothing written").isEqualTo(audits);
        r = update.apply("q-draft", 1);
        assertThat(outcome(r)).isEqualTo("DRAFT");
        assertThat(json(r).get("save").get("version").asInt()).isEqualTo(2);
        assertThat(json(r).get("version").asInt()).as("the live version stays").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'SaveVersionCommand'", id))
                .as("the update is recorded as the draft it saved").isEqualTo(1);
        audits = auditRows(id);
        r = update.apply("q-draft", 1);
        assertThat(outcome(r)).as("a draft already says it").isEqualTo("DRAFT_EXISTS");
        assertThat(versions(id)).as("no duplicate").isEqualTo(2);
        assertThat(auditRows(id)).isEqualTo(audits);
        assertThat(count("SELECT count(*) FROM ing_versions WHERE ingestion_id = ? AND (definition_digest IS NULL OR length(definition_digest) <> 64)", id))
                .isZero();

        Who admin = anchor(ADMIN);
        java.util.function.BiFunction<String, Integer, HttpResponse<String>> promote = (queue, expected) -> {
            ObjectNode b = e.definitionOf(code, queue);
            b.put("expectedVersion", expected);
            return put("/api/ingestions/" + id, b, admin);
        };
        assertThat(outcome(promote.apply(liveQueue, 1))).isEqualTo("UNCHANGED");
        r = promote.apply("q-draft", 1);
        assertThat(outcome(r)).as("the draft that says it is made live").isEqualTo("MADE_LIVE");
        assertThat(json(r).get("version").asInt()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'MakeVersionLiveCommand'", id)).isEqualTo(1);
        r = promote.apply("q-new", 2);
        assertThat(outcome(r)).isEqualTo("SAVED");
        assertThat(json(r).get("version").asInt()).isEqualTo(3);
        r = promote.apply(liveQueue, 3);
        assertThat(outcome(r)).as("going back to version 1's definition").isEqualTo("MADE_LIVE");
        assertThat(json(r).get("version").asInt()).isEqualTo(1);
        assertThat(versions(id)).isEqualTo(3);
        r = post("/api/ingestions/" + id + "/versions", e.definitionOf(code, "q-new"), admin);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("version").asInt()).isEqualTo(3);
        assertThat(json(r).get("save").get("outcome").asString()).isEqualTo("DRAFT_EXISTS");
        assertThat(versions(id)).isEqualTo(3);
    }

    /// The route permission counts only at anchor tier (R2), and only for a
    /// pipeline or an administrator (2026-10-25).
    @Test
    void routesAreWrittenByAPipelineOrAnAdministratorAtAnchorTier() {
        Env e = env();
        var r = post("/api/ingestions", custom(e, "route-" + unique(), "camel-route", "- from: direct:x"),
                clientTier(List.of(e.clientA().id()), plus(ADMIN, ROUTE)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_ROUTE_ANCHOR_REQUIRED");

        List<String> routeAuthor = List.of(VIEW, CREATE, UPDATE, ROUTE, SECRETS);
        r = post("/api/ingestions", custom(e, "route-" + unique(), "camel-route", "- from: direct:x"), anchor(routeAuthor).as("USER"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_ROUTE_PIPELINE_REQUIRED");

        r = post("/api/ingestions", custom(e, "route-" + unique(), "camel-route", "- from: direct:x"), anchor(routeAuthor).as("SERVICE"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("version").asInt()).as("a pipeline's route is a draft an administrator makes live").isZero();
        String id = json(r).get("id").asString();
        ObjectNode upd = custom(e, "ignored", "camel-route", "- from: direct:y");
        upd.remove(List.of("application", "client", "code"));
        upd.put("expectedVersion", 0);
        r = put("/api/ingestions/" + id, upd, anchor(routeAuthor).as("SERVICE"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(outcome(r)).isEqualTo("DRAFT");

        r = put("/api/ingestions/" + id, upd, anchor(VIEW, UPDATE, TEST).as("USER"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).as("an operator cannot change a route").isEqualTo("INGESTION_KIND_PERMISSION_REQUIRED");

        r = put("/api/ingestions/" + id, upd, anchor(plus(ADMIN, ROUTE)).as("USER"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(outcome(r)).as("the administrator makes the pipeline's draft live").isEqualTo("MADE_LIVE");
    }

    /// R4a: an SQS or S3 source read with the runtime fleet's own identity.
    @Test
    void runtimeIdentityPermission() {
        Env e = env();
        Who noIdentity = anchor(without(ADMIN, IDENTITY));
        var r = post("/api/ingestions", e.body(e.appA(), e.clientA().identifier(), "own-identity-" + unique()), noIdentity);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");
        ObjectNode keyed = e.body(e.appA(), e.clientA().identifier(), "keyed-" + unique());
        keyed.set("source", obj("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q-keyed\","
                + "\"credential\":{\"accessKeyId\":\"AKIAORDERS\",\"secretAccessKey\":{\"name\":\"aws-key\"}}}"));
        assertThat(post("/api/ingestions", keyed, noIdentity).statusCode()).isEqualTo(201);

        String id = e.create("ident-" + unique());
        ObjectNode same = e.definitionOf("c", "ignored");
        same.set("source", json(get("/api/ingestions/" + id, anchor(ADMIN))).get("source"));
        same.put("name", "Renamed").put("expectedVersion", 1);
        assertThat(put("/api/ingestions/" + id, same, noIdentity).statusCode()).as("an unchanged source needs no more").isEqualTo(200);
        ObjectNode other = e.definitionOf("c", "q-elsewhere");
        other.put("expectedVersion", 2);
        assertThat(error(put("/api/ingestions/" + id, other, noIdentity))).isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");
    }

    /// R4d: naming secrets and pointing them somewhere new.
    @Test
    void bindSecretsPermission() {
        Env e = env();
        java.util.function.Function<String[], ObjectNode> sftp = a -> {
            ObjectNode b = e.body(e.appA(), e.clientA().identifier(), a[0]);
            b.set("source", obj("{\"kind\":\"sftp\",\"host\":\"" + a[1] + "\",\"port\":22,\"directory\":\"" + a[3]
                    + "\",\"username\":\"feed\",\"credential\":{\"name\":\"" + a[2] + "\"},\"every\":\"PT5M\"}"));
            return b;
        };
        Who noSecrets = anchor(without(ADMIN, SECRETS));
        var r = post("/api/ingestions", sftp.apply(new String[] {"s-" + unique(), "sftp.example.com", "sftp-password", "/in"}), noSecrets);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        String code = "s-" + unique();
        r = post("/api/ingestions", sftp.apply(new String[] {code, "sftp.example.com", "sftp-password", "/in"}), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        String id = json(r).get("id").asString();
        assertThat(json(r).get("warnings").get(0).asString()).as("an sftp source that checks no host key")
                .startsWith("source.knownHosts is empty");
        java.util.function.Function<Object[], HttpResponse<String>> change = a -> {
            ObjectNode b = sftp.apply(new String[] {code, (String) a[0], (String) a[1], "/in/v2"});
            b.remove(List.of("application", "client", "code"));
            b.put("expectedVersion", (Integer) a[2]);
            return put("/api/ingestions/" + id, b, noSecrets);
        };
        assertThat(change.apply(new Object[] {"sftp.example.com", "sftp-password", 1}).statusCode()).as("same host and secret").isEqualTo(200);
        assertThat(error(change.apply(new Object[] {"files.evil.example", "sftp-password", 2}))).as("another host")
                .isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(error(change.apply(new Object[] {"sftp.example.com", "payroll-password", 2}))).as("another secret")
                .isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
    }

    /// R4b at save: a loopback, link-local or metadata source address is
    /// refused at its field (the test-connection half is the runtime slice's).
    @Test
    void sourceAddressGuard() {
        Env e = env();
        ObjectNode loop = e.body(e.appA(), e.clientA().identifier(), "loop-" + unique());
        loop.set("source", obj("{\"kind\":\"sftp\",\"host\":\"169.254.169.254\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
                + "\"credential\":{\"name\":\"pw\"},\"every\":\"PT5M\"}"));
        var r = post("/api/ingestions", loop, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(r.body()).contains("source.host");
    }

    /// A failure is dismissable: the update permission and the ingestion's
    /// reach, once, with an event and an audit row in the ingestion's history.
    /// An undismissed rejected failure is a notice the list and the ingestion show.
    @Test
    void dismissFailure() {
        Env e = env();
        String id = e.create("dis-" + unique());
        Instant base = Instant.now();
        IngestionTestKit.failure(id, "payload", "one record", base);
        sleep();
        IngestionTestKit.failure(id, "rejected", "first refusal", base.plusSeconds(1));
        sleep();
        String latest = IngestionTestKit.failure(id, "rejected", "target pool suspended", base.plusSeconds(2));

        var got = get("/api/ingestions/" + id, anchor(ADMIN));
        assertThat(json(got).get("notices").asInt()).isEqualTo(2);
        assertThat(json(got).get("latestNotice").asString()).isEqualTo("target pool suspended");
        assertThat(json(got).has("latestNoticeAt")).isTrue();
        conforms(json(got), "IngestionResponse");
        var list = get("/api/ingestions?applicationCode=" + e.appA().code(), anchor(ADMIN));
        boolean found = false;
        for (JsonNode it : json(list).get("ingestions")) {
            if (it.get("id").asString().equals(id)) {
                found = true;
                assertThat(it.get("notices").asInt()).isEqualTo(2);
            }
        }
        assertThat(found).isTrue();
        conforms(json(list), "IngestionListResponse");

        String path = "/api/ingestions/" + id + "/failures/" + latest + "/dismiss";
        assertThat(post(path, null, anchor(VIEW)).statusCode()).as("update is needed").isEqualTo(403);
        assertThat(post(path, null, clientTier(List.of(e.clientB().id()), ADMIN)).statusCode()).as("reach is needed").isEqualTo(403);

        long audits = auditRows(id);
        long events = eventRows(id);
        var r = post(path, null, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("dismissedAt").asString()).isNotEmpty();
        assertThat(json(r).get("dismissedBy").asString()).isEqualTo(PRINCIPAL);
        assertThat(json(r).get("category").asString()).isEqualTo("rejected");
        conforms(json(r), "IngestionFailureResponse");
        assertThat(auditRows(id)).as("in the ingestion's history").isEqualTo(audits + 1);
        assertThat(eventRows(id)).isEqualTo(events + 1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = 'platform:ingestion:ingestion:failure-dismissed'",
                "platform.ingestion." + id)).isEqualTo(1);
        r = post(path, null, anchor(ADMIN));
        assertThat(r.statusCode()).as("dismissing again answers it as it is").isEqualTo(200);
        assertThat(auditRows(id)).as("and writes nothing").isEqualTo(audits + 1);

        got = get("/api/ingestions/" + id, anchor(ADMIN));
        assertThat(json(got).get("notices").asInt()).isEqualTo(1);
        assertThat(json(got).get("latestNotice").asString()).isEqualTo("first refusal");
        var open = get("/api/ingestions/" + id + "/failures?undismissed=true&category=rejected", anchor(ADMIN));
        assertThat(json(open).get("failures")).hasSize(1);
        assertThat(json(open).get("failures").get(0).get("message").asString()).isEqualTo("first refusal");
        assertThat(json(get("/api/ingestions/" + id + "/failures", anchor(ADMIN))).get("failures"))
                .as("a dismissed failure is still listed").hasSize(3);

        assertThat(post("/api/ingestions/" + id + "/failures/" + EntityType.INGESTION_FAILURE.generate() + "/dismiss", null,
                anchor(ADMIN)).statusCode()).isEqualTo(404);
        String other = e.create("other-" + unique());
        assertThat(post("/api/ingestions/" + other + "/failures/" + latest + "/dismiss", null, anchor(ADMIN)).statusCode())
                .as("a failure is dismissed through its own ingestion").isEqualTo(404);
    }

    // ── what an ingestion's answer says ────────────────────────────────────

    /// The answer of a running ingestion no live runtime carries says so; a
    /// paused one, and one only drafted, say nothing; a live runtime that
    /// carries the kind clears it. The config of inline settings is INLINE;
    /// a source that names an entry is MISSING with its warning (no entry is
    /// read in this build), shown as the reference to a caller who cannot update.
    @Test
    void whatTheAnswerSaysOfRuntimesAndSettings() {
        Env e = env();
        String id = e.create("notice-" + unique());
        JsonNode got = json(get("/api/ingestions/" + id, anchor(ADMIN)));
        assertThat(got.get("runtimeNotice").asString()).isEqualTo("no runtime carries this kind");
        assertThat(got.get("config").get("status").asString()).isEqualTo("INLINE");
        assertThat(got.get("config").has("key")).isFalse();
        assertThat(got.get("config").has("problems")).as("Go omits an empty problems list").isFalse();
        assertThat(got.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(got.get("applicationCode").asString()).isEqualTo(e.appA().code());
        assertThat(got.get("clientIdentifier").asString()).isEqualTo(e.clientA().identifier());
        assertThat(got.get("notices").asInt()).isZero();
        assertThat(got.has("save")).as("save answers a create or update only").isFalse();
        assertThat(got.has("keepFailedPayloads")).isFalse();
        conforms(got, "IngestionResponse");
        String runtimeId = "rt-" + unique();
        IngestionTestKit.runtime(runtimeId, "[]", "[\"sqs\"]", Instant.now(), null);
        try {
            assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).has("runtimeNotice")).as("a live runtime carries sqs").isFalse();
        } finally {
            IngestionTestKit.deleteRuntime(runtimeId);
        }
        post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN));
        assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).has("runtimeNotice")).as("paused runs nowhere by design").isFalse();

        ObjectNode ref = e.body(e.appA(), e.clientA().identifier(), "ref-" + unique());
        ref.set("source", obj("{\"kind\":\"sftp\",\"config\":true}"));
        ((ObjectNode) ref.get("target")).remove("targetUrl");
        var r = post("/api/ingestions", ref, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        JsonNode made = json(r);
        assertThat(made.get("config").get("status").asString()).isEqualTo("MISSING");
        assertThat(made.get("config").get("key").asString()).isEqualTo(ref.get("code").asString());
        assertThat(made.get("warnings").get(0).asString()).startsWith("CONFIG_MISSING: ");
        var resumed = post("/api/ingestions/" + made.get("id").asString() + "/pause", null, anchor(ADMIN));
        assertThat(resumed.statusCode()).isEqualTo(200);
        var refused = post("/api/ingestions/" + made.get("id").asString() + "/resume", null, anchor(ADMIN));
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
        assertThat(error(refused)).isEqualTo("INGESTION_CONFIG_NOT_SET");
        JsonNode viewed = json(get("/api/ingestions/" + made.get("id").asString(), anchor(VIEW)));
        assertThat(viewed.get("config").get("status").asString()).isEqualTo("MISSING");
        assertThat(viewed.get("source").toString()).isEqualTo("{\"kind\":\"sftp\",\"config\":true}");
    }

    /// The list's filters, page and status (Go `TestRepository_ListFilters`
    /// over HTTP: the repository's own are slice 1's).
    @Test
    void listFiltersAndPages() {
        Env e = env();
        String a = e.create("la-" + unique());
        String b = e.create("lb-" + unique());
        post("/api/ingestions/" + b + "/pause", null, anchor(ADMIN));
        var paused = json(get("/api/ingestions?applicationCode=" + e.appA().code() + "&status=PAUSED", anchor(ADMIN)));
        assertThat(ids(paused.get("ingestions"))).containsExactly(b);
        assertThat(error(get("/api/ingestions?status=STOPPED", anchor(ADMIN)))).as("the lockfile's enum").isEqualTo("VALIDATION");
        var page = json(get("/api/ingestions?applicationCode=" + e.appA().code() + "&limit=1", anchor(ADMIN)));
        assertThat(ids(page.get("ingestions"))).containsExactly(a);
        assertThat(page.get("hasMore").asBoolean()).isTrue();
        var rest = json(get("/api/ingestions?applicationCode=" + e.appA().code() + "&limit=1&after=" + page.get("nextCursor").asString(),
                anchor(ADMIN)));
        assertThat(ids(rest.get("ingestions"))).containsExactly(b);
        var byKind = json(get("/api/ingestions?applicationCode=" + e.appA().code() + "&kind=sqs&q=LA-", anchor(ADMIN)));
        assertThat(ids(byKind.get("ingestions"))).containsExactly(a);
    }

    /// The `type` of an application on update (Go `application_type_pg_test.go`,
    /// over the operation: `ApplicationTypeGuardTest`). Here only that the
    /// counter the guard reads is this repository's.
    @Test
    void theRepositoryCountsAnApplicationsIngestions() {
        Env e = env();
        e.create("count-" + unique());
        assertThat(IngestionTestKit.REPO.countByApplication(e.appA().id())).isEqualTo(1);
        assertThat(IngestionTestKit.REPO.countByApplication(e.appB().id())).isZero();
    }
}
