package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchpool.DispatchPool;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionRuntime;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.IngestionTrace;
import io.flowcatalyst.platform.ingestion.operations.IngestionServices;
import io.flowcatalyst.platform.serviceaccount.ServiceAccount;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.openapi.Lockfile;
import io.flowcatalyst.platform.shared.openapi.SchemaValidation;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// The runtime API and the operator routes over HTTP for slice 5b's tests
/// (the jobs and secret calls, test connection), as the server mounts them:
/// the lockfile's request validation, the test authenticator, the error
/// envelope. One per test class, with the payload service and the secret
/// references the class needs; the time the runtime API decides as of is
/// [#now] (`null`: the database's clock).
final class RuntimeApiHarness implements AutoCloseable {

    static final String BASE = "/api/ingestion-runtime/v1";
    static final String RUNTIME = "platform:ingestion:runtime:operate";
    static final String P = "platform:ingestion:ingestion:";
    static final String SFTP = "{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
            + "\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}";
    static final String SQS = "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders\"}";
    static final Lockfile LOCK = Lockfile.load(Json.MAPPER);

    final AtomicReference<Instant> now = new AtomicReference<>();
    final IngestionServices services;
    final TestHttp http;

    RuntimeApiHarness(PayloadService payloads, IngestionRuntimeSettings settings, SecretReferences references) {
        this(payloads, settings, references, java.time.Clock.systemUTC(), IngestionTrace.Settings.defaults());
    }

    /// With the operations' clock `clock` and the trace settings `trace`.
    RuntimeApiHarness(PayloadService payloads, IngestionRuntimeSettings settings, SecretReferences references, java.time.Clock clock,
                      IngestionTrace.Settings trace) {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        this.services = IngestionTestKit.services(references, clock);
        var state = new IngestionApi.State(services, IngestionTestKit.RUNTIME_KINDS, IngestionTestKit.APPS,
                IngestionTestKit.CLIENTS, new AuditLogRepository(IngestionTestKit.DS), IngestionTestKit.UOW);
        var runtime = new IngestionRuntimeApi.State(
                new IngestionRuntimeRepository(IngestionTestKit.DS, IngestionTestKit.REPO, IngestionTestKit.CONFIGS),
                services, settings, IngestionTestKit.UOW, () -> now.get() == null ? AsOf.database() : AsOf.at(now.get()),
                new DispatchJobLifecycle(IngestionTestKit.DS, payloads), new EventRepository(IngestionTestKit.DS, payloads),
                IngestionTestKit.CONNECTIONS, new AuditLogRepository(IngestionTestKit.DS));
        this.http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before(SchemaValidation.build(LOCK));
            IngestionApi.register(routes, state, trace);
            IngestionRuntimeApi.register(routes, runtime);
        });
    }

    RuntimeApiHarness() {
        this(PayloadService.none(), IngestionRuntimeSettings.defaults(), SecretReferences.disabled());
    }

    @Override
    public void close() {
        http.close();
    }

    /// What runtimes wrote and what tests left running: gone, so the next test's
    /// polls (which reach every client) see only their own.
    void forget() {
        for (String table : List.of("ing_runtimes", "ing_leases", "ing_route_states", "ing_kind_requirements", "ing_state",
                "ing_exchange_metrics", "ing_failures", "ing_test_requests", "ing_trace_windows", "ing_trace_log")) {
            sql("DELETE FROM " + table);
        }
        sql("UPDATE ing_ingestions SET active = false");
        now.set(null);
    }

    // ── principals ─────────────────────────────────────────────────────────

    record Who(String id, String type, String scope, List<String> clients, boolean allApps, List<String> apps, List<String> perms) {
        String[] headers() {
            List<String> h = new ArrayList<>(List.of(Authenticator.TEST_PRINCIPAL, id, Authenticator.TEST_SCOPE, scope,
                    Authenticator.TEST_PERMISSIONS, String.join(",", perms), Authenticator.TEST_ALL_APPLICATIONS, Boolean.toString(allApps)));
            if (!clients.isEmpty()) h.addAll(List.of(Authenticator.TEST_CLIENTS, String.join(",", clients)));
            if (!apps.isEmpty()) h.addAll(List.of(Authenticator.TEST_APPLICATIONS, String.join(",", apps)));
            if (type != null) h.addAll(List.of(Authenticator.TEST_PRINCIPAL_TYPE, type));
            return h.toArray(String[]::new);
        }

        /// The same principal at client tier, linked to `client`.
        Who atClient(String client) {
            return new Who(id, type, "CLIENT", List.of(client), allApps, apps, perms);
        }

        /// The same principal bound to the application `appId`.
        Who boundTo(String appId) {
            return new Who(id, type, scope, clients, false, List.of(appId), perms);
        }
    }

    /// A runtime's service account: anchor tier, bound to no application, the runtime permission.
    static Who runtime() {
        return new Who("prn_runtime000001", "SERVICE", "ANCHOR", List.of(), true, List.of(), List.of(RUNTIME));
    }

    /// An anchor-tier person with these permissions.
    static Who anchor(String... perms) {
        return new Who("prn_operator00001", null, "ANCHOR", List.of(), true, List.of(), List.of(perms));
    }

    /// An anchor-tier service account with these permissions (not a runtime unless it holds the permission).
    static Who service(String... perms) {
        return new Who("prn_service000001", "SERVICE", "ANCHOR", List.of(), true, List.of(), List.of(perms));
    }

    // ── requests ───────────────────────────────────────────────────────────

    HttpResponse<String> send(String method, String path, JsonNode body, Who who) {
        return http.send(method, path, body == null ? null : Json.write(body), who.headers());
    }

    static JsonNode json(HttpResponse<String> r) {
        return r.body() == null || r.body().isEmpty() ? Json.MAPPER.nullNode() : Json.MAPPER.readTree(r.body());
    }

    static String error(HttpResponse<String> r) {
        JsonNode e = json(r).get("error");
        return e == null ? null : e.asString();
    }

    static ObjectNode obj(String json) {
        return (ObjectNode) Json.MAPPER.readTree(json);
    }

    /// A poll by `runtime` (the baseline built-in kinds, and `kinds` reported); its answer, which must be 200.
    JsonNode poll(String runtime, String... kinds) {
        ObjectNode b = Json.MAPPER.createObjectNode().put("runtimeId", runtime).put("contractVersion", IngestionRuntime.CONTRACT_VERSION);
        if (kinds.length > 0) {
            ArrayNode k = b.putArray("kinds");
            for (String kind : kinds) k.add(obj(kind));
        }
        var r = send("POST", BASE + "/poll", b, runtime());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        conforms(json(r), "PollResponse");
        return json(r);
    }

    /// The ids of the ingestions a poll listed.
    static List<String> listed(JsonNode poll) {
        List<String> out = new ArrayList<>();
        poll.get("ingestions").forEach(i -> out.add(i.get("id").asString()));
        return out;
    }

    static String jobsPath(String id, String runtime) {
        return BASE + "/ingestions/" + id + "/jobs?runtimeId=" + runtime;
    }

    static String secretPath(String id, String name, String runtime) {
        return BASE + "/ingestions/" + id + "/secrets/" + name + "?runtimeId=" + runtime;
    }

    /// `{"records": [{"payload": "{\"n\":k}", "externalId": "<prefix>-k"}, ...]}`.
    static ObjectNode records(int n, String prefix) {
        ObjectNode b = Json.MAPPER.createObjectNode();
        ArrayNode a = b.putArray("records");
        for (int k = 0; k < n; k++) a.addObject().put("payload", "{\"n\":" + k + "}").put("externalId", prefix + "-" + k);
        return b;
    }

    /// `{"records": [...]}` of these records.
    static ObjectNode body(ObjectNode... records) {
        ObjectNode b = Json.MAPPER.createObjectNode();
        ArrayNode a = b.putArray("records");
        for (ObjectNode r : records) a.add(r);
        return b;
    }

    static ObjectNode rec(String payload) {
        return Json.MAPPER.createObjectNode().put("payload", payload);
    }

    // ── the answer's shape ─────────────────────────────────────────────────

    static void conforms(JsonNode body, String name) {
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

    // ── the environment ────────────────────────────────────────────────────

    /// An integration application and a client, and the records a target resolves: a pool
    /// of no client, a signing service account of the application, and a shared
    /// connection fronting another account (Go `makeTargets`).
    record Env(Application app, Client client, DispatchPool pool, ServiceAccount account, Connection connection) {

        String target(String extra) {
            return "{\"code\":\"" + app.code() + ":orders:order:received\",\"targetUrl\":\"https://hooks.example.com/orders\","
                    + "\"pool\":\"" + pool.code() + "\",\"mode\":\"NEXT_ON_ERROR\",\"batchSize\":100" + extra + "}";
        }

        String viaConnection() {
            return target(",\"connection\":\"" + connection.code() + "\"");
        }

        String viaAccount() {
            return target(",\"serviceAccount\":\"" + account.code() + "\"");
        }

        String eventTarget(String code, String extra) {
            return "{\"kind\":\"EVENT\",\"code\":\"" + code + "\",\"batchSize\":100" + extra + "}";
        }

        /// Stores the event type an EVENT target names; its code.
        String eventType() {
            String code = app.code() + ":orders:order:received";
            IngestionTestKit.eventType(code);
            return code;
        }

        Ingestion save(String code, String source, String target, boolean live) {
            return save(code, source, target, live, false);
        }

        Ingestion save(String code, String source, String target, boolean live, boolean keep) {
            Definition def = Definition.parse("{\"name\":\"Orders\"," + (keep ? "\"keepFailedPayloads\":true," : "") + "\"source\":"
                    + source + ",\"split\":{\"kind\":\"none\"},\"target\":" + target + "}")
                    .orElseThrow(e -> new IllegalStateException(e.message()));
            Ingestion i = Ingestion.create(app.id(), client.id(), code, def, live, null, null, Instant.now());
            IngestionTestKit.save(i);
            return IngestionTestKit.find(i.id());
        }

        void pause(String id) {
            IngestionTestKit.save(IngestionTestKit.find(id).pause(Instant.now()));
        }

        void suspendClient() {
            Client off = client.suspend("test");
            IngestionTestKit.tx(t -> IngestionTestKit.CLIENTS.persist(off, t));
        }

        String source() {
            return "ingestion:" + app.code() + ":";
        }
    }

    static Env env() {
        Application app = IngestionTestKit.integration("ing5b");
        Client client = IngestionTestKit.client("Acme");
        DispatchPool pool = IngestionTestKit.pool("pool-" + unique(), null);
        ServiceAccount account = IngestionTestKit.account("sa-" + unique(), app.id(), List.of());
        Connection connection = IngestionTestKit.connection("conn-" + unique(), null, null);
        return new Env(app, client, pool, account, connection);
    }
}
