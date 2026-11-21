package io.flowcatalyst.platform.ingestion.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.operations.IngestionServices;
import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.openapi.Lockfile;
import io.flowcatalyst.platform.shared.openapi.SchemaValidation;
import io.flowcatalyst.platform.shared.secretref.FakeSecretStores;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// The routes of an ingestion's config entry and of the secrets it binds
/// (`docs/spec/ingestion.md` §11.7): Go `api/config_pg_test.go`,
/// `api/config_secrets_pg_test.go`, `api/ready_pg_test.go` and the tests of
/// `runtimeapi/config_pg_test.go` that need no runtime call, test for test,
/// behind the lockfile's request validation as the server mounts them, every
/// answer checked against the lockfile's schema. Beyond Go: the permission
/// matrix and reach of the four routes, an application's service account
/// confined to its own application's and client's entries and secrets, every
/// status and transition as a table, secret references, and that no answer,
/// event, audit row or log line carries a secret's value.
class IngestionConfigApiTest {

    private static final String P = "platform:ingestion:ingestion:";
    private static final String VIEW = P + "view";
    private static final String CREATE = P + "create";
    private static final String UPDATE = P + "update";
    private static final String DELETE = P + "delete";
    private static final String PROMOTE = P + "promote";
    private static final String IDENTITY = P + "runtime-identity";
    private static final String BIND = P + "bind-secrets";
    private static final List<String> ADMIN = List.of(VIEW, CREATE, UPDATE, DELETE, PROMOTE, IDENTITY, BIND);
    /// An operator: everything but bind-secrets and runtime-identity, which a test grants on purpose.
    private static final List<String> OPERATOR = List.of(VIEW, CREATE, UPDATE, PROMOTE);
    private static final String PRINCIPAL = "prn_ingcfgtest001";
    private static final String PASSWORD = "Zk9-never-in-a-response-Zk9";
    private static final String KNOWN_HOST = "sftp.vendor.example ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIExample";

    private static final Lockfile LOCK = Lockfile.load(Json.MAPPER);
    private static final FakeSecretStores AWS = new FakeSecretStores();
    private static final SecretReferences REFS = new SecretReferences(SecretReferenceConfig.allowing("aws-sm://prod/{app}/{client}/"),
            AWS, Clock.systemUTC());
    private static TestHttp http;
    private static TestHttp noKey;

    @BeforeAll
    static void start() {
        http = server(IngestionTestKit.services(REFS));
        var unkeyed = new PlatformConfigRepository(IngestionTestKit.DS, Optional.empty());
        var s = IngestionTestKit.services(REFS);
        noKey = server(new IngestionServices(s.repo(), s.failures(), s.resolver(), s.kinds(), s.configs(),
                new PlatformConfigRules(unkeyed, new ClientRepository(IngestionTestKit.DS), Optional.of(new AuditLogRepository(IngestionTestKit.DS)),
                        Clock.systemUTC(), REFS), s.clock()));
    }

    private static TestHttp server(IngestionServices services) {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var state = new IngestionApi.State(services, IngestionTestKit.RUNTIME_KINDS, IngestionTestKit.APPS,
                IngestionTestKit.CLIENTS, new AuditLogRepository(IngestionTestKit.DS), IngestionTestKit.UOW);
        return TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before(SchemaValidation.build(LOCK));
            IngestionApi.register(routes, state);
        });
    }

    @AfterAll
    static void stop() {
        http.close();
        noKey.close();
    }

    // ── principals ─────────────────────────────────────────────────────────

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
    }

    private static Who anchor(List<String> perms) {
        return new Who("ANCHOR", List.of(), null, null, perms);
    }

    private static Who anchor(String... perms) {
        return anchor(List.of(perms));
    }

    private static List<String> plus(List<String> perms, String... more) {
        var out = new ArrayList<>(perms);
        out.addAll(List.of(more));
        return out;
    }

    private static List<String> without(List<String> perms, String drop) {
        return perms.stream().filter(p -> !p.equals(drop)).toList();
    }

    // ── the environment ────────────────────────────────────────────────────

    private record Env(Application appA, Application appB, Client clientA, Client clientB, String pool) {

        /// A create body whose source is `source` and whose target leaves the URL to the entry unless `url`.
        ObjectNode body(Application app, Client client, String code, String source, boolean url) {
            ObjectNode b = Json.MAPPER.createObjectNode();
            b.put("application", app.code()).put("client", client.identifier()).put("code", code).put("name", "Orders " + code);
            b.set("source", obj(source));
            b.set("split", obj("{\"kind\":\"none\"}"));
            b.set("target", obj("{\"code\":\"" + app.code() + ":orders:order:received\"," + (url ? "\"targetUrl\":\"https://hooks.example.com/orders\"," : "")
                    + "\"pool\":\"" + pool + "\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}"));
            return b;
        }

        /// An ingestion of application A at client A made by an administrator; its id.
        String create(String code, String source, boolean url) {
            return create(appA, clientA, code, source, url);
        }

        String create(Application app, Client client, String code, String source, boolean url) {
            var r = post("/api/ingestions", body(app, client, code, source, url), anchor(ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
            return json(r).get("id").asString();
        }
    }

    private static Env env() {
        String pool = "pool-" + unique();
        IngestionTestKit.pool(pool, null);
        return new Env(IngestionTestKit.integration("cfga"), IngestionTestKit.integration("cfgb"),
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

    private static String configPath(String id) {
        return "/api/ingestions/" + id + "/config";
    }

    /// `{"value": value}` with optional `secrets` / `secretFields`.
    private static ObjectNode write(String value) {
        ObjectNode b = Json.MAPPER.createObjectNode();
        b.set("value", obj(value));
        return b;
    }

    private static ObjectNode write(String value, String secretsField, String name, String secret) {
        ObjectNode b = write(value);
        b.set(secretsField, Json.MAPPER.createObjectNode().put(name, secret));
        return b;
    }

    private static HttpResponse<String> putConfig(String id, String value, Who who) {
        return put(configPath(id), write(value), who);
    }

    private static String sftpEntry(String host, String secret) {
        return "{\"host\":\"" + host + "\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\",\"credential\":{\"name\":\"" + secret
                + "\"},\"every\":\"PT5M\",\"knownHosts\":\"" + host + " ssh-ed25519 AAAA\",\"targetUrl\":\"https://hooks.example.com/orders\"}";
    }

    /// The SFTP value of `config_secrets_pg_test.go`: no delivery URL (the definition gives one), the credential as given.
    private static String vendorEntry(String credential) {
        return "{\"host\":\"sftp.vendor.example\",\"port\":22,\"directory\":\"/out\",\"username\":\"svc\",\"knownHosts\":\"" + KNOWN_HOST
                + "\",\"every\":\"PT5M\"" + (credential == null ? "" : ",\"credential\":" + credential) + "}";
    }

    private static long valueRows(String value) {
        return count("SELECT count(*) FROM msg_events e WHERE e::text LIKE ?", "%" + value + "%")
                + count("SELECT count(*) FROM aud_logs a WHERE a::text LIKE ?", "%" + value + "%");
    }

    private static Optional<PlatformConfig> secretRow(Env e, String name) {
        return IngestionTestKit.PLATFORM_CONFIGS.findByCoordinate(ConfigCoordinate.of(e.appA().code(), "secrets", name, e.clientA().id()));
    }

    private static String plaintext(PlatformConfig c) {
        return switch (IngestionTestKit.PLATFORM_CONFIGS.readSecret(c)) {
            case PlatformConfigRepository.SecretRead.Plaintext(var v, var current) -> v;
            case PlatformConfigRepository.SecretRead.NoKey _, PlatformConfigRepository.SecretRead.Unreadable _ ->
                    throw new AssertionError("secret does not read");
        };
    }

    private static long entryRows(Application app) {
        return count("SELECT count(*) FROM app_platform_configs WHERE application_code = ? AND section = 'ingest'", app.code());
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
            if (!k.equals("value")) conformsTo(value.get(k), props.get(k), where + "." + k);
        }
        for (JsonNode req : schema.path("required")) {
            assertThat(value.has(req.asString())).as(where + " requires " + req.asString()).isTrue();
        }
    }

    // ── permissions and reach ──────────────────────────────────────────────

    /// Each route needs its permission: refused without it (anchor scope
    /// alone grants nothing), not refused with it.
    @Test
    void permissionMatrix() {
        Env e = env();
        String id = e.create("cfg-matrix-" + unique(), "{\"kind\":\"sqs\",\"config\":\"k-" + unique() + "\"}", true);
        ObjectNode value = write("{\"region\":\"eu-west-1\",\"queue\":\"q\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\",\"secretAccessKey\":{\"name\":\"s\"}}}");
        record Route(String name, String method, String path, JsonNode body, String perm, List<String> also) {
        }
        List<Route> routes = List.of(
                new Route("get config", "GET", configPath(id), null, VIEW, List.of()),
                new Route("set config", "PUT", configPath(id), value, UPDATE, List.of(BIND)),
                new Route("list secrets", "GET", "/api/ingestions/" + id + "/secrets", null, VIEW, List.of()),
                new Route("delete config", "DELETE", configPath(id), null, UPDATE, List.of()));
        for (Route rt : routes) {
            var r = send(rt.method(), rt.path(), rt.body(), anchor(without(ADMIN, rt.perm())));
            assertThat(r.statusCode()).as(rt.name() + " without " + rt.perm() + ": " + r.body()).isEqualTo(403);
            assertThat(error(r)).isEqualTo("PERMISSION_REQUIRED");
            assertThat(json(r).get("message").asString()).isEqualTo("permission required: " + rt.perm());
            assertThat(send(rt.method(), rt.path(), rt.body(), anchor()).statusCode()).as(rt.name() + ": no permission").isEqualTo(403);
            r = send(rt.method(), rt.path(), rt.body(), anchor(plus(rt.also(), rt.perm())));
            assertThat(r.statusCode()).as(rt.name() + " with " + rt.perm() + ": " + r.body()).isEqualTo(200);
        }
        assertThat(entryRows(e.appA())).as("the delete removed what the put wrote").isZero();
    }

    /// Below anchor tier only the caller's own clients' entries; an
    /// application's service account only its own application's, even at
    /// anchor tier. Neither can read, write or delete another's entry, nor
    /// read the secrets it binds; and what an account writes lands at its
    /// ingestion's own application and client, never elsewhere.
    @Test
    void reachOfTheEntryRoutes() {
        Env e = env();
        String key = "k-" + unique();
        String sqs = "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}";
        String mine = e.create(e.appA(), e.clientA(), "mine-" + unique(), sqs, true);
        String otherClient = e.create(e.appA(), e.clientB(), "theirs-" + unique(), sqs, true);
        String otherApp = e.create(e.appB(), e.clientA(), "other-app-" + unique(), sqs, true);
        String value = "{\"region\":\"eu-west-1\",\"queue\":\"q\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\",\"secretAccessKey\":{\"name\":\"acc-secret\"}}}";

        Who tenant = new Who("CLIENT", List.of(e.clientA().id()), null, null, ADMIN);
        Who account = new Who("ANCHOR", List.of(), List.of(e.appA().id()), "SERVICE", ADMIN);
        for (Who who : List.of(tenant, account)) {
            String outOfReach = who == tenant ? otherClient : otherApp;
            for (String[] c : new String[][] {{"GET", configPath(outOfReach)}, {"PUT", configPath(outOfReach)}, {"DELETE", configPath(outOfReach)},
                    {"GET", "/api/ingestions/" + outOfReach + "/secrets"}}) {
                var r = send(c[0], c[1], c[0].equals("PUT") ? write(value, "secrets", "acc-secret", PASSWORD) : null, who);
                assertThat(r.statusCode()).as(who.scope() + " " + c[0] + " " + c[1] + ": " + r.body()).isEqualTo(403);
                assertThat(error(r)).isEqualTo("SCOPE_FORBIDDEN");
            }
        }
        assertThat(entryRows(e.appB())).as("nothing was written for the application out of reach").isZero();
        assertThat(count("SELECT count(*) FROM app_platform_configs WHERE section = 'secrets' AND client_id = ?", e.clientB().id()))
                .as("nor any secret at the client out of reach").isZero();

        var r = put(configPath(mine), write(value, "secrets", "acc-secret", PASSWORD), account);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(secretRow(e, "acc-secret")).isPresent();
        assertThat(count("SELECT count(*) FROM app_platform_configs WHERE property = 'acc-secret' AND section = 'secrets' "
                + "AND (application_code <> ? OR client_id <> ?)", e.appA().code(), e.clientA().id()))
                .as("the secret is the ingestion's application's, at its client").isZero();
        assertThat(get(configPath(mine), tenant).statusCode()).isEqualTo(200);
    }

    /// A secret reference is held to the allow-list for the ingestion's own
    /// application and client: one that points at another application's or
    /// client's secrets is refused, naming the secret and never the value; a
    /// scheme the platform does not resolve is refused before anything is read.
    @Test
    void secretReferencesAreHeldToTheIngestionsOwnApplicationAndClient() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("ref-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        String own = "aws-sm://prod/" + e.appA().code() + "/" + e.clientA().id() + "/vendor#password";
        var r = put(configPath(id), write(vendorEntry(null), "secretFields", "credential", own), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(plaintext(secretRow(e, key + "-credential").orElseThrow())).as("a reference is stored, sealed, as the secret").isEqualTo(own);
        assertThat(r.body()).doesNotContain("aws-sm://");

        for (String foreign : List.of("aws-sm://prod/" + e.appB().code() + "/" + e.clientA().id() + "/vendor#password",
                "aws-sm://prod/" + e.appA().code() + "/" + e.clientB().id() + "/vendor#password")) {
            r = put(configPath(id), write(vendorEntry(null), "secretFields", "credential", foreign), anchor(ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
            assertThat(error(r)).isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
            assertThat(json(r).get("message").asString()).startsWith("secretFields: credential: ");
        }
        r = put(configPath(id), write(vendorEntry(null), "secrets", "x", "vault://secret/x"), anchor(ADMIN));
        assertThat(error(r)).isEqualTo("SECRET_REFERENCE_UNSUPPORTED");
        assertThat(json(r).get("message").asString()).startsWith("secrets: x: ");
        r = put(configPath("ing_nosuchid00000"), write(vendorEntry(null), "secrets", "x", "vault://secret/x"), anchor(ADMIN));
        assertThat(error(r)).as("the value is refused before the ingestion is read").isEqualTo("SECRET_REFERENCE_UNSUPPORTED");
        assertThat(plaintext(secretRow(e, key + "-credential").orElseThrow())).as("a refused write changed nothing").isEqualTo(own);
    }

    // ── Go api/config_pg_test.go ───────────────────────────────────────────

    @Test
    void configValueIsShownOnlyToWhoCanUpdate() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("cfg-" + unique(), "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", true);
        var put = put(configPath(id), write("{\"region\":\"eu-west-1\",\"queue\":\"q-secret-name\"}"), anchor(ADMIN));
        assertThat(put.statusCode()).as(put.body()).isEqualTo(200);
        assertThat(json(put).get("value").isObject()).as("the writer is answered with the value").isTrue();
        conforms(json(put), "IngestionConfigWritten");

        var editor = get(configPath(id), anchor(ADMIN));
        assertThat(editor.statusCode()).isEqualTo(200);
        assertThat(json(editor).get("status").asString()).isEqualTo("SET");
        assertThat(editor.body()).contains("q-secret-name");
        assertThat(json(editor).has("valueHidden")).isFalse();
        conforms(json(editor), "IngestionConfigResponse");

        var viewer = get(configPath(id), anchor(VIEW));
        assertThat(viewer.statusCode()).isEqualTo(200);
        assertThat(json(viewer).get("status").asString()).isEqualTo("SET");
        assertThat(json(viewer).get("key").asString()).isEqualTo(key);
        assertThat(json(viewer).get("valueHidden").asBoolean()).isTrue();
        assertThat(json(viewer).has("value")).isFalse();
        assertThat(json(viewer).has("secrets")).isFalse();
        assertThat(viewer.body()).doesNotContain("q-secret-name");
        conforms(json(viewer), "IngestionConfigResponse");
    }

    /// Nothing else a viewer reads (the ingestion, the list, its secrets)
    /// quotes the entry: not its settings, its delivery URL, nor the secret
    /// names it binds; not even the warnings its effective definition has.
    @Test
    void entryContentIsNotInAnyOtherViewersAnswer() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("cfg-" + unique(), "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", false);
        var put = put(configPath(id), write("{\"region\":\"eu-west-1\",\"queue\":\"q-vendor-queue\",\"credential\":{\"accessKeyId\":\"AKIAVENDORKEY\","
                + "\"secretAccessKey\":{\"name\":\"vendor-sqs-secret\"}},\"targetUrl\":\"https://vendor-hook.example.com/in\"}"), anchor(ADMIN));
        assertThat(put.statusCode()).as(put.body()).isEqualTo(200);
        List<String> withheld = List.of("q-vendor-queue", "AKIAVENDORKEY", "vendor-sqs-secret", "vendor-hook.example.com");
        List<String> paths = List.of("/api/ingestions/" + id, "/api/ingestions/" + id + "/secrets", "/api/ingestions?applicationCode=" + e.appA().code());
        for (String path : paths) {
            var got = get(path, anchor(ADMIN));
            assertThat(got.statusCode()).as(got.body()).isEqualTo(200);
            if (path.equals(paths.get(1))) assertThat(got.body()).as("the editor reads the names").contains("vendor-sqs-secret");
        }
        for (String path : paths) {
            var got = get(path, anchor(VIEW));
            assertThat(got.statusCode()).as(got.body()).isEqualTo(200);
            for (String w : withheld) assertThat(got.body()).as(path).doesNotContain(w);
        }
        var config = get(configPath(id), anchor(VIEW));
        assertThat(json(config).has("secrets")).as("the secret settings are withheld from a viewer").isFalse();
        for (String w : withheld) assertThat(config.body()).doesNotContain(w);
        assertThat(json(get(configPath(id), anchor(ADMIN))).get("secrets").toString()).contains("vendor-sqs-secret");
        var secrets = get(paths.get(1), anchor(VIEW));
        assertThat(json(secrets).get("namesHidden").asBoolean()).isTrue();
        assertThat(json(secrets).get("secrets")).isEmpty();
        conforms(json(secrets), "IngestionSecretListResponse");
        assertThat(json(get(paths.getFirst(), anchor(VIEW))).get("config").get("status").asString()).as("the status is still told").isEqualTo("SET");

        // The warnings of the effective definition describe the entry: the editor reads them, a viewer does not.
        String sftpKey = "feed-" + unique();
        String sftp = e.create("cfg-sftp-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + sftpKey + "\"}", true);
        assertThat(put(configPath(sftp), write(vendorEntry("{\"name\":\"vendor-pass\"}").replace(",\"knownHosts\":\"" + KNOWN_HOST + "\"", "")),
                anchor(ADMIN)).statusCode()).isEqualTo(200);
        assertThat(json(get("/api/ingestions/" + sftp, anchor(ADMIN))).get("warnings").toString()).contains("knownHosts");
        assertThat(json(get("/api/ingestions/" + sftp, anchor(VIEW))).has("warnings")).isFalse();
        assertThat(json(get("/api/ingestions/" + sftp, anchor(VIEW))).get("config").get("status").asString()).isEqualTo("SET");
    }

    // ── Go api/config_secrets_pg_test.go ───────────────────────────────────

    @Test
    void configWritesTheEntryAndItsSecretsInOneStep() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("sec-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        // An author without bind-secrets: the value is theirs, so the name is too.
        var put = put(configPath(id), write(vendorEntry(null), "secretFields", "credential", PASSWORD), anchor(VIEW, UPDATE));
        assertThat(put.statusCode()).as(put.body()).isEqualTo(200);
        String name = key + "-credential";
        assertThat(put.body()).contains(name).doesNotContain(PASSWORD);
        PlatformConfig row = secretRow(e, name).orElseThrow();
        assertThat(row.isSecret()).isTrue();
        assertThat(row.value()).as("stored encrypted").doesNotContain(PASSWORD).startsWith(PlatformConfig.ENCRYPTED_PREFIX);
        assertThat(plaintext(row)).isEqualTo(PASSWORD);
        JsonNode secrets = json(put).get("secrets");
        assertThat(secrets).hasSize(1);
        assertThat(secrets.get(0).get("field").asString()).isEqualTo("credential");
        assertThat(secrets.get(0).get("name").asString()).isEqualTo(name);
        assertThat(secrets.get(0).get("set").asBoolean()).isTrue();
        assertThat(secrets.get(0).get("updatedAt").asString()).matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ");
        conforms(json(put), "IngestionConfigWritten");
        var got = get(configPath(id), anchor(VIEW, UPDATE));
        assertThat(got.body()).doesNotContain(PASSWORD).contains("\"set\":true");

        // Neither audit rows nor events hold the value; the secret's own event names it.
        assertThat(valueRows(PASSWORD)).isZero();
        assertThat(count("SELECT count(*) FROM msg_events WHERE type = 'platform:admin:platform-config:property-set' AND data::text LIKE ?",
                "%" + name + "%")).isEqualTo(1);

        // Rotating: the name the entry has is kept (an existing entry's own name wins over a derived one).
        var again = put(configPath(id), write(vendorEntry("{\"name\":\"" + name + "\"}"), "secrets", name, "rotated-" + PASSWORD), anchor(VIEW, UPDATE));
        assertThat(again.statusCode()).as(again.body()).isEqualTo(200);
        assertThat(plaintext(secretRow(e, name).orElseThrow())).isEqualTo("rotated-" + PASSWORD);
        assertThat(valueRows("rotated-")).isZero();
    }

    /// A secret is set only by a SECRET value at the client: a PLAIN value under its name is not one.
    @Test
    void aPlainValueUnderASecretsNameIsNotSet() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("plain-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        String name = "plain-named-" + unique();
        IngestionTestKit.sql("INSERT INTO app_platform_configs (id, application_code, section, property, scope, client_id, value_type, value, "
                + "created_at, updated_at) VALUES (?, ?, 'secrets', ?, 'CLIENT', ?, 'PLAIN', 'not-a-secret', now(), now())",
                io.flowcatalyst.platform.shared.tsid.EntityType.PLATFORM_CONFIG.generate(), e.appA().code(), name, e.clientA().id());
        var r = put(configPath(id), write(vendorEntry("{\"name\":\"" + name + "\"}")), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("secrets").toString()).isEqualTo("[{\"field\":\"credential\",\"name\":\"" + name + "\",\"set\":false}]");
        assertThat(r.body()).doesNotContain("not-a-secret");
    }

    @Test
    void configKeepsTheNameAnEntryAlreadyHas() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("sec-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        String kept = "old-vendor-pass-" + unique();
        assertThat(put(configPath(id), write(vendorEntry("{\"name\":\"" + kept + "\"}")), anchor(ADMIN)).statusCode()).isEqualTo(200);
        // secretFields on an entry that names a secret writes the value under that name.
        var r = put(configPath(id), write(vendorEntry(null), "secretFields", "credential", PASSWORD), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(secretRow(e, kept)).isPresent();
        assertThat(secretRow(e, key + "-credential")).isEmpty();
    }

    @Test
    void configRefusesWhatItCannotWriteAtomically() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("sec-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        // A name the value does not bind is refused, and nothing is written.
        var bad = put(configPath(id), write(vendorEntry("{\"name\":\"bound-" + key + "\"}"), "secrets", "unbound-" + key, PASSWORD), anchor(ADMIN));
        assertThat(bad.statusCode()).as(bad.body()).isEqualTo(400);
        assertThat(bad.body()).contains("not a secret this entry uses").doesNotContain(PASSWORD);
        assertThat(secretRow(e, "unbound-" + key)).isEmpty();
        assertThat(json(get(configPath(id), anchor(ADMIN))).get("status").asString()).as("the entry was not written either").isEqualTo("MISSING");

        // An entry that fails validation writes no secret.
        bad = put(configPath(id), write(vendorEntry(null).replace("\"host\":\"sftp.vendor.example\",", ""), "secretFields", "credential", PASSWORD),
                anchor(ADMIN));
        assertThat(bad.statusCode()).as(bad.body()).isEqualTo(400);
        assertThat(secretRow(e, key + "-credential")).isEmpty();

        // The mask is not a value, nor is nothing.
        bad = put(configPath(id), write(vendorEntry(null), "secretFields", "credential", "***"), anchor(ADMIN));
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(error(bad)).isEqualTo("SECRET_VALUE_MASKED");
        bad = put(configPath(id), write(vendorEntry(null), "secretFields", "credential", " "), anchor(ADMIN));
        assertThat(error(bad)).isEqualTo("SECRET_VALUE_REQUIRED");
        assertThat(json(bad).get("message").asString()).isEqualTo("secretFields: credential: a secret's value is required");
    }

    /// A value supplied with the name is the author's own; a name without a
    /// value, or one that already has someone else's value, still needs bind-secrets.
    @Test
    void configBindSecretsRuleWithSuppliedValues() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("sec-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        String second = e.create("sec-" + unique(), "{\"kind\":\"sftp\",\"config\":\"feed-" + unique() + "\"}", true);
        Who author = anchor(VIEW, UPDATE);
        var named = put(configPath(id), write(vendorEntry("{\"name\":\"mine-" + key + "\"}")), author);
        assertThat(named.statusCode()).as("a name without its value: " + named.body()).isEqualTo(403);
        assertThat(error(named)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        var ok = put(configPath(id), write(vendorEntry("{\"name\":\"mine-" + key + "\"}"), "secrets", "mine-" + key, PASSWORD), author);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        // A secret that already has a value, bound by nothing here: replacing it is not the author's to do.
        String other = "someone-elses-" + unique();
        IngestionTestKit.secret(e.appA().code(), e.clientA().id(), other, "s3cret-value");
        var steal = put(configPath(second), write(vendorEntry("{\"name\":\"" + other + "\"}"), "secrets", other, PASSWORD), author);
        assertThat(steal.statusCode()).as(steal.body()).isEqualTo(403);
        assertThat(error(steal)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(plaintext(secretRow(e, other).orElseThrow())).as("the other's secret is untouched").isEqualTo("s3cret-value");
    }

    /// The command's own checks, made before the ingestion is read (Go's
    /// Validate): a secret's name and a setting's path, the mask; and a name
    /// given two values, once the platform has named the secrets.
    @Test
    void theWritesOwnChecks() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("own-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        var r = put(configPath(id), write(vendorEntry(null), "secrets", "Bad Name", PASSWORD), anchor(ADMIN));
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_INVALID");
        assertThat(json(r).get("message").asString()).isEqualTo("secrets: Bad Name is not a secret name (lowercase letters, digits and '-')");
        r = put(configPath(id), write(vendorEntry(null), "secretFields", "auth..password", PASSWORD), anchor(ADMIN));
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_INVALID");
        assertThat(json(r).get("message").asString())
                .isEqualTo("secretFields: auth..password is not the path of a setting, such as password or auth.clientSecret");
        for (String path : List.of(configPath("ing_nosuchid00000"), configPath(id))) {
            r = put(path, write(vendorEntry(null), "secretFields", "credential", "***"), anchor(ADMIN));
            assertThat(error(r)).as("the mask is refused before the ingestion is read: " + path).isEqualTo("SECRET_VALUE_MASKED");
            assertThat(json(r).get("message").asString()).startsWith("secretFields: credential: ");
        }
        ObjectNode both = write(vendorEntry(null), "secretFields", "credential", PASSWORD);
        both.set("secrets", Json.MAPPER.createObjectNode().put(key + "-credential", "another-value"));
        r = put(configPath(id), both, anchor(ADMIN));
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_INVALID");
        assertThat(json(r).get("message").asString()).isEqualTo("secrets: " + key + "-credential is given two different values");
        assertThat(r.body()).doesNotContain(PASSWORD).doesNotContain("another-value");
        both.set("secrets", Json.MAPPER.createObjectNode().put(key + "-credential", PASSWORD));
        assertThat(put(configPath(id), both, anchor(ADMIN)).statusCode()).as("the same value twice is one").isEqualTo(200);
        assertThat(json(put(configPath(id), Json.MAPPER.createObjectNode().put("x", 1), anchor(ADMIN))).get("error").asString())
                .as("the lockfile requires value").isEqualTo("VALIDATION");
    }

    /// Rotating a secret an ingestion of the entry binds now is the author's
    /// own, even when the write points it at a new host: no bind-secrets.
    @Test
    void rotatingABoundSecretIsTheAuthorsOwn() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("rot-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        String name = "bound-" + unique();
        assertThat(put(configPath(id), write(vendorEntry("{\"name\":\"" + name + "\"}"), "secrets", name, PASSWORD), anchor(ADMIN)).statusCode())
                .isEqualTo(200);
        String elsewhere = vendorEntry("{\"name\":\"" + name + "\"}").replace("sftp.vendor.example", "sftp2.vendor.example");
        var r = put(configPath(id), write(elsewhere), anchor(VIEW, UPDATE));
        assertThat(r.statusCode()).as("a bound secret pointed elsewhere without its value: " + r.body()).isEqualTo(403);
        r = put(configPath(id), write(elsewhere, "secrets", name, "rotated-" + PASSWORD), anchor(VIEW, UPDATE));
        assertThat(r.statusCode()).as("with its value: " + r.body()).isEqualTo(200);
    }

    /// Without an encryption key a secret is not stored: 400, and neither the entry nor the secret is written.
    @Test
    void aSecretIsNeverStoredWithoutAKey() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("sec-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        var r = noKey.put(configPath(id), Json.write(write(vendorEntry(null), "secretFields", "credential", PASSWORD)), anchor(ADMIN).headers());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("ENCRYPTION_NOT_CONFIGURED");
        assertThat(entryRows(e.appA())).isZero();
        assertThat(secretRow(e, key + "-credential")).isEmpty();
    }

    /// No log line of a write with secrets, its refusal or a read carries a secret's value.
    @Test
    void noLogLineCarriesASecretValue() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("log-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        String secret = "never-logged-" + unique();
        var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        var fc = (Logger) LoggerFactory.getLogger("io.flowcatalyst");
        Level rootLevel = root.getLevel();
        Level fcLevel = fc.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.TRACE);
        fc.setLevel(Level.TRACE);
        try {
            assertThat(put(configPath(id), write(vendorEntry(null), "secretFields", "credential", secret), anchor(ADMIN)).statusCode()).isEqualTo(200);
            assertThat(put(configPath(id), write(vendorEntry(null), "secrets", "unbound", secret), anchor(ADMIN)).statusCode()).isEqualTo(400);
            assertThat(get(configPath(id), anchor(ADMIN)).statusCode()).isEqualTo(200);
            assertThat(post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN)).statusCode()).isEqualTo(200);
        } finally {
            root.detachAppender(appender);
            root.setLevel(rootLevel);
            fc.setLevel(fcLevel);
        }
        assertThat(appender.list).isNotEmpty();
        for (var ev : appender.list) {
            assertThat(ev.getFormattedMessage()).doesNotContain(secret);
            if (ev.getKeyValuePairs() != null) ev.getKeyValuePairs().forEach(kv -> assertThat(String.valueOf(kv.value)).doesNotContain(secret));
            ev.getMDCPropertyMap().values().forEach(v -> assertThat(v).doesNotContain(secret));
            for (IThrowableProxy t = ev.getThrowableProxy(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain(secret);
            }
        }
        assertThat(valueRows(secret)).isZero();
    }

    // ── Go api/ready_pg_test.go ────────────────────────────────────────────

    /// Resuming checks the environment is set up: the entry the source names,
    /// then the secrets it binds, at the ingestion's client.
    @Test
    void resumeChecksReadiness() {
        Env e = env();
        String key = "feed-" + unique();
        String id = e.create("rdy-" + unique(), "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", true);
        assertThat(post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN)).statusCode()).isEqualTo(200);

        var r = post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_NOT_SET");
        assertThat(r.body()).contains(key);
        assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).get("status").asString()).isEqualTo("PAUSED");

        var put = put(configPath(id), write("{\"region\":\"eu-west-1\",\"queue\":\"q-ready\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\","
                + "\"secretAccessKey\":{\"name\":\"feed-sqs-secret\"}}}"), anchor(ADMIN));
        assertThat(put.statusCode()).as(put.body()).isEqualTo(200);
        r = post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_SECRET_MISSING");
        assertThat(json(r).get("message").asString()).isEqualTo("the secrets the ingestion binds are not set for client " + e.clientA().id()
                + ": feed-sqs-secret; set each on the platform config page (application " + e.appA().code() + ", section secrets, client "
                + e.clientA().id() + ", type SECRET) before resuming");
        assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).get("status").asString()).isEqualTo("PAUSED");

        IngestionTestKit.secret(e.appA().code(), e.clientA().id(), "feed-sqs-secret", "s3cret-value");
        r = post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("status").asString()).isEqualTo("ACTIVE");
        assertThat(r.body()).doesNotContain("s3cret-value");
        assertThat(post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN)).statusCode()).as("pausing is not checked").isEqualTo(200);
    }

    /// An extension kind a live runtime reports names secrets only in the
    /// settings its schema types SECRET: resuming checks those, and the
    /// secrets list shows those.
    @Test
    void resumeChecksOnlyTheSecretsAReportedKindDeclares() {
        Env e = env();
        String kind = "telem-" + unique();
        String rt = "rt-" + kind;
        IngestionTestKit.runtime(rt, "[{\"kind\":\"" + kind + "\",\"description\":\"A telematics feed\",\"settings\":["
                + "{\"name\":\"apiUrl\",\"type\":\"URL\",\"required\":true},{\"name\":\"username\",\"type\":\"TEXT\",\"required\":true},"
                + "{\"name\":\"every\",\"type\":\"DURATION\",\"required\":false},{\"name\":\"password\",\"type\":\"SECRET\",\"required\":true}]}]",
                null, Instant.now(), null);
        try {
            String id = e.create("tlm-" + unique(), "{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"config\":\"telem-" + unique() + "\"}", true);
            assertThat(post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN)).statusCode()).isEqualTo(200);
            var put = put(configPath(id), write("{\"apiUrl\":\"https://api.example.com\",\"username\":\"someone@example.com\",\"every\":\"PT1M\","
                    + "\"password\":\"telem-password\"}"), anchor(ADMIN));
            assertThat(put.statusCode()).as(put.body()).isEqualTo(200);
            assertThat(json(put).get("schemaChecked").asBoolean()).isTrue();
            assertThat(json(put).get("secrets").toString()).isEqualTo("[{\"field\":\"password\",\"name\":\"telem-password\",\"set\":false}]");

            var r = post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
            assertThat(error(r)).isEqualTo("INGESTION_SECRET_MISSING");
            assertThat(r.body()).contains("telem-password");
            for (String notSecret : List.of("api.example.com", "someone@example.com", "PT1M")) assertThat(r.body()).doesNotContain(notSecret);

            IngestionTestKit.secret(e.appA().code(), e.clientA().id(), "telem-password", "v");
            assertThat(post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN)).statusCode()).isEqualTo(200);
            var listed = get("/api/ingestions/" + id + "/secrets", anchor(ADMIN));
            assertThat(listed.statusCode()).isEqualTo(200);
            assertThat(json(listed).get("secrets")).hasSize(1);
            assertThat(json(listed).get("secrets").get(0).get("name").asString()).isEqualTo("telem-password");
            assertThat(json(listed).get("secrets").get(0).get("bound").asBoolean()).isTrue();
            assertThat(json(listed).get("secrets").get(0).get("fetches")).isEmpty();
            conforms(json(listed), "IngestionSecretListResponse");
        } finally {
            IngestionTestKit.deleteRuntime(rt);
        }
    }

    @Test
    void resumeInlineSourceIsNotChecked() {
        Env e = env();
        String id = e.create("inl-" + unique(), "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\","
                + "\"secretAccessKey\":{\"name\":\"inline-secret\"}}}", true);
        assertThat(post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN)).statusCode()).isEqualTo(200);
        assertThat(post("/api/ingestions/" + id + "/resume", null, anchor(ADMIN)).statusCode()).isEqualTo(200);
    }

    // ── Go runtimeapi/config_pg_test.go, the parts with no runtime call ────

    /// A definition that names an entry that does not exist yet is saved,
    /// with a CONFIG_MISSING warning; every answer that saves says so.
    @Test
    void saveWithMissingEntryIsSavedWithAWarning() {
        Env e = env();
        var r = post("/api/ingestions", e.body(e.appA(), e.clientA(), "feed-" + unique(), "{\"kind\":\"sftp\",\"config\":\"vendor\"}", false),
                anchor(OPERATOR));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        String id = json(r).get("id").asString();
        assertThat(json(r).get("config").get("status").asString()).isEqualTo("MISSING");
        assertThat(json(r).get("config").get("key").asString()).isEqualTo("vendor");
        assertThat(json(r).get("warnings")).hasSize(1);
        assertThat(json(r).get("warnings").get(0).asString()).startsWith("CONFIG_MISSING: ");
        assertThat(json(r).get("source").toString()).as("the stored definition is the reference").isEqualTo("{\"kind\":\"sftp\",\"config\":\"vendor\"}");

        ObjectNode upd = e.body(e.appA(), e.clientA(), "x", "{\"kind\":\"sftp\",\"config\":true}", false);
        upd.remove(List.of("application", "client", "code"));
        upd.put("expectedVersion", 1);
        r = put("/api/ingestions/" + id, upd, anchor(OPERATOR));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("warnings").toString()).contains("CONFIG_MISSING");
        assertThat(json(r).get("save").get("outcome").asString()).isEqualTo("SAVED");

        ObjectNode ver = e.body(e.appA(), e.clientA(), "x", "{\"kind\":\"sftp\",\"config\":\"another\"}", false);
        ver.remove(List.of("application", "client", "code"));
        r = post("/api/ingestions/" + id + "/versions", ver, anchor(OPERATOR));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("warnings").toString()).contains("CONFIG_MISSING");
        assertThat(json(get("/api/ingestions/" + id, anchor(OPERATOR))).get("config").get("status").asString()).isEqualTo("MISSING");
    }

    /// The entry is written after the same check a save makes of the
    /// effective definition: pointing a secret at a new host needs bind-secrets.
    @Test
    void putNeedsBindSecretsToPointASecretSomewhereNew() {
        Env e = env();
        String id = e.create("feed-" + unique(), "{\"kind\":\"sftp\",\"config\":\"vendor\"}", false);
        var r = putConfig(id, sftpEntry("sftp.example.com", "sftp-password"), anchor(OPERATOR));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(entryRows(e.appA())).as("nothing was written").isZero();

        r = putConfig(id, sftpEntry("sftp.example.com", "sftp-password"), anchor(plus(OPERATOR, BIND)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("status").asString()).isEqualTo("SET");
        assertThat(json(r).get("key").asString()).isEqualTo("vendor");
        assertThat(json(r).get("schemaChecked").asBoolean()).isTrue();
        assertThat(json(r).get("ingestions").toString()).isEqualTo("[\"" + json(get("/api/ingestions/" + id, anchor(ADMIN))).get("code").asString() + "\"]");
        assertThat(json(r).get("value").get("host").asString()).isEqualTo("sftp.example.com");

        // Another host for the same secret: new again.
        r = putConfig(id, sftpEntry("other.example.com", "sftp-password"), anchor(OPERATOR));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(json(get(configPath(id), anchor(ADMIN))).get("value").get("host").asString()).as("the refused write changed nothing")
                .isEqualTo("sftp.example.com");
        assertThat(putConfig(id, sftpEntry("other.example.com", "sftp-password"), anchor(plus(OPERATOR, BIND))).statusCode()).isEqualTo(200);

        // A change that points nothing new needs no more than update.
        String changed = sftpEntry("other.example.com", "sftp-password").replace("\"every\":\"PT5M\"", "\"every\":\"PT10M\"");
        assertThat(putConfig(id, changed, anchor(OPERATOR)).statusCode()).isEqualTo(200);

        // Without update it is refused outright.
        assertThat(putConfig(id, changed, anchor(VIEW)).statusCode()).isEqualTo(403);
        assertThat(send("DELETE", configPath(id), null, anchor(VIEW)).statusCode()).isEqualTo(403);
    }

    /// An entry is shared by every ingestion of the application and client
    /// that names its key, so a value must suit each: the check names the one
    /// it does not suit, and nothing is written.
    @Test
    void putIsCheckedAgainstEveryIngestionNamingTheKey() {
        Env e = env();
        String key = "vendor-" + unique();
        String a = e.create("feed-a-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", false);
        String b = e.create("feed-b-" + unique(), "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", false);
        String queueCode = "queue-c-" + unique();
        String queue = e.create(queueCode, "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", false);

        var r = putConfig(a, sftpEntry("sftp.example.com", "sftp-password"), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(r.body()).as("the problem names the ingestion").contains(queueCode);
        assertThat(json(get(configPath(a), anchor(ADMIN))).get("status").asString()).as("nothing was written").isEqualTo("MISSING");

        // Remove the sqs ingestion from the key (a new version of it names another).
        ObjectNode other = e.body(e.appA(), e.clientA(), "x", "{\"kind\":\"sqs\",\"config\":\"queue-key\"}", false);
        other.remove(List.of("application", "client", "code"));
        other.put("expectedVersion", 1);
        assertThat(put("/api/ingestions/" + queue, other, anchor(ADMIN)).statusCode()).isEqualTo(200);

        r = putConfig(a, sftpEntry("sftp.example.com", "sftp-password"), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("ingestions")).as("every ingestion that names the key was checked").hasSize(2);
        assertThat(json(get(configPath(b), anchor(ADMIN))).get("status").asString()).isEqualTo("SET");
        assertThat(json(get("/api/ingestions/" + b, anchor(ADMIN))).get("config").get("status").asString()).isEqualTo("SET");

        r = putConfig(b, "{\"host\":\"sftp.example.com\",\"port\":0,\"targetUrl\":\"https://hooks.example.com/orders\"}", anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
    }

    /// An ingestion's settings are inline or in an entry, never both, and the
    /// endpoints say so for one that holds them inline.
    @Test
    void inlineIngestionHasNoEntry() {
        Env e = env();
        String id = e.create("inline-" + unique(), "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", true);
        var r = get(configPath(id), anchor(ADMIN));
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body().strip()).isEqualTo("{\"status\":\"INLINE\",\"schemaChecked\":false}");
        assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).get("config").get("status").asString()).isEqualTo("INLINE");
        r = putConfig(id, "{\"region\":\"eu-west-1\",\"queue\":\"q\"}", anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_NOT_NAMED");
        assertThat(send("DELETE", configPath(id), null, anchor(ADMIN)).statusCode()).isEqualTo(400);
        r = post("/api/ingestions", e.body(e.appA(), e.clientA(), "both-" + unique(),
                "{\"kind\":\"sqs\",\"config\":\"k\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", true), anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(r.body()).contains("source.config");
    }

    /// Deleting the entry makes every ingestion that names it wait for it again.
    @Test
    void deleteMakesTheNamingIngestionsMissing() {
        Env e = env();
        String key = "shared-" + unique();
        String codeA = "feed-a-" + unique();
        String codeB = "feed-b-" + unique();
        String a = e.create(codeA, "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", false);
        String b = e.create(codeB, "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", false);
        assertThat(putConfig(a, "{\"region\":\"eu-west-1\",\"queue\":\"q\",\"targetUrl\":\"https://hooks.example.com/x\"}", anchor(ADMIN)).statusCode())
                .isEqualTo(200);
        var r = send("DELETE", configPath(b), null, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("key").asString()).isEqualTo(key);
        assertThat(json(r).get("ingestions")).extracting(JsonNode::asString).as("every ingestion naming it, in id order")
                .containsExactlyElementsOf(a.compareTo(b) < 0 ? List.of(codeA, codeB) : List.of(codeB, codeA));
        conforms(json(r), "IngestionConfigDeletedResponse");
        assertThat(json(get("/api/ingestions/" + a, anchor(ADMIN))).get("config").get("status").asString()).isEqualTo("MISSING");
        r = send("DELETE", configPath(b), null, anchor(ADMIN));
        assertThat(r.statusCode()).as("nothing left to delete").isEqualTo(404);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_NOT_FOUND");
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = 'platform:ingestion:ingestion:config-deleted'",
                "platform.ingestion." + b)).isEqualTo(1);
    }

    /// The write is audited on the ingestion and emits config-set; the value is in neither.
    @Test
    void putIsAuditedOnTheIngestionAndEmitsAnEvent() {
        Env e = env();
        String id = e.create("feed-" + unique(), "{\"kind\":\"sftp\",\"config\":\"vendor\"}", false);
        assertThat(putConfig(id, sftpEntry("sftp.example.com", "sftp-password"), anchor(ADMIN)).statusCode()).isEqualTo(200);
        String subject = "platform.ingestion." + id;
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = 'platform:ingestion:ingestion:config-set'", subject)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = 'platform:ingestion:ingestion:config-set' "
                + "AND data->>'key' = 'vendor' AND data->'settings' @> '[\"host\", \"knownHosts\", \"targetUrl\"]'::jsonb "
                + "AND NOT data::text LIKE '%sftp.example.com%' AND NOT jsonb_exists(data, 'secretsSet')", subject))
                .as("the event names the settings, not their values").isEqualTo(1);
        var r = get("/api/ingestions/" + id + "/history", anchor(ADMIN));
        boolean found = false;
        for (JsonNode entry : json(r).get("entries")) {
            if (entry.get("operation").asString().contains("SetConfigCommand")) {
                found = true;
                assertThat(entry.path("details").toString()).as("the audit row does not keep the value").doesNotContain("sftp.example.com");
            }
        }
        assertThat(found).as(r.body()).isTrue();
        assertThat(count("SELECT count(*) FROM ing_versions WHERE ingestion_id = ? AND version > 1", id)).as("an entry is not a version").isZero();
    }

    /// Making a draft live is judged against the version live at that moment:
    /// a draft whose effective source points secrets somewhere new needs
    /// bind-secrets of whoever makes it live.
    @Test
    void makeLiveIsJudgedOnTheEffectiveSourceAgainstWhatIsLiveNow() {
        Env e = env();
        String code = "feed-" + unique();
        String id = e.create(code, "{\"kind\":\"sftp\",\"config\":\"vendor\"}", false);
        assertThat(putConfig(id, sftpEntry("sftp.example.com", "sftp-password"), anchor(ADMIN)).statusCode()).isEqualTo(200);
        String helper = e.create("helper-" + unique(), "{\"kind\":\"sftp\",\"config\":\"vendor-2\"}", false);
        assertThat(putConfig(helper, sftpEntry("elsewhere.example.com", "sftp-password"), anchor(ADMIN)).statusCode()).isEqualTo(200);
        ObjectNode draft = e.body(e.appA(), e.clientA(), "x", "{\"kind\":\"sftp\",\"config\":\"vendor-2\"}", false);
        draft.remove(List.of("application", "client", "code"));
        draft.put("live", false);
        var r = post("/api/ingestions/" + id + "/versions", draft, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        int version = json(r).get("version").asInt();
        String live = "/api/ingestions/" + id + "/versions/" + version + "/live";
        r = post(live, null, anchor(VIEW, PROMOTE));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).get("version").asInt()).as("still the first version").isEqualTo(1);
        r = post(live, null, anchor(VIEW, PROMOTE, BIND));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("version").asInt()).isEqualTo(version);
    }

    /// An extension kind's value is checked against the field list a live
    /// runtime reports for it; with none reporting the kind it is stored with a warning.
    @Test
    void extensionKindSchemaIsCheckedWhileARuntimeReportsIt() {
        Env e = env();
        String kind = "acme-" + unique();
        String code = "erp-" + unique();
        String id = e.create(code, "{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"config\":\"erp\"}", false);
        var r = putConfig(id, "{\"baseUrl\":\"https://erp.example.com\",\"count\":\"not a number\",\"targetUrl\":\"https://hooks.example.com/orders\"}",
                anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("schemaChecked").asBoolean()).isFalse();
        assertThat(json(r).get("warnings").get(0).asString()).isEqualTo("SCHEMA_UNCHECKED: no live runtime reports the settings of " + kind
                + ", so the value was not checked against them; the runtime checks it before it builds the route");

        String rt = "rt-" + kind;
        IngestionTestKit.runtime(rt, "[{\"kind\":\"" + kind + "\",\"description\":\"ERP\",\"settings\":["
                + "{\"name\":\"baseUrl\",\"label\":\"Base URL\",\"type\":\"URL\",\"required\":true},"
                + "{\"name\":\"count\",\"label\":\"Count\",\"type\":\"INTEGER\",\"min\":\"1\",\"max\":\"10\"},"
                + "{\"name\":\"mode\",\"label\":\"Mode\",\"type\":\"CHOICE\",\"choices\":[\"fast\",\"slow\"],\"defaultValue\":\"fast\"}]}]",
                null, Instant.now(), null);
        try {
            assertThat(json(get(configPath(id), anchor(ADMIN))).get("schemaChecked").asBoolean()).isTrue();
            r = putConfig(id, "{\"count\":11,\"mood\":\"x\",\"targetUrl\":\"https://hooks.example.com/orders\"}", anchor(ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
            for (String want : List.of("config.baseUrl", "config.count", "config.mood")) assertThat(r.body()).contains(want);
            assertThat(r.body()).contains("ingestion " + code);
            r = putConfig(id, "{\"baseUrl\":\"https://erp.example.com\",\"count\":3,\"mode\":\"slow\",\"targetUrl\":\"https://hooks.example.com/orders\"}",
                    anchor(ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            assertThat(json(r).get("schemaChecked").asBoolean()).isTrue();
            assertThat(json(r).has("warnings")).isFalse();
        } finally {
            IngestionTestKit.deleteRuntime(rt);
        }
    }

    /// A set owns its ingestions' definitions, not the environment's values.
    @Test
    void putWorksOnAnIngestionASetOwns() {
        Env e = env();
        String id = e.create("owned-" + unique(), "{\"kind\":\"sftp\",\"config\":\"vendor\"}", false);
        String set = io.flowcatalyst.platform.shared.tsid.EntityType.INGESTION_SET.generate();
        IngestionTestKit.sql("INSERT INTO ing_sets (id, name, created_at, updated_at) VALUES (?, ?, now(), now())", set, "owner-" + unique());
        IngestionTestKit.sql("UPDATE ing_ingestions SET managed_by = ? WHERE id = ?", set, id);
        ObjectNode upd = e.body(e.appA(), e.clientA(), "x", "{\"kind\":\"sftp\",\"config\":\"other\"}", false);
        upd.remove(List.of("application", "client", "code"));
        upd.put("expectedVersion", 1);
        var r = put("/api/ingestions/" + id, upd, anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_SET_OWNED");
        assertThat(putConfig(id, sftpEntry("sftp.example.com", "sftp-password"), anchor(ADMIN)).statusCode()).isEqualTo(200);
        assertThat(send("DELETE", configPath(id), null, anchor(ADMIN)).statusCode()).isEqualTo(200);
    }

    // ── statuses and transitions ───────────────────────────────────────────

    /// Every status of an entry and every transition between them, through
    /// the routes, as a table: each step's answer and the status after it.
    @Test
    void everyStatusAndTransition() {
        Env e = env();
        String key = "t-" + unique();
        String sqsRef = "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}";
        String id = e.create("trans-" + unique(), "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", true);
        String valid = "{\"region\":\"eu-west-1\",\"queue\":\"q\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\",\"secretAccessKey\":{\"name\":\"t-secret\"}}}";
        String resume = "/api/ingestions/" + id + "/resume";
        java.util.function.Function<String, java.util.function.Supplier<HttpResponse<String>>> update = source -> () -> {
            ObjectNode b = e.body(e.appA(), e.clientA(), "x", source, true);
            b.remove(List.of("application", "client", "code"));
            b.put("expectedVersion", json(get("/api/ingestions/" + id, anchor(ADMIN))).get("version").asInt());
            return put("/api/ingestions/" + id, b, anchor(ADMIN));
        };
        java.util.function.Function<String, java.util.function.Supplier<HttpResponse<String>>> saveVersion = name -> () -> {
            ObjectNode b = e.body(e.appA(), e.clientA(), "x", sqsRef, true);
            b.remove(List.of("application", "client", "code"));
            b.put("name", name);
            return post("/api/ingestions/" + id + "/versions", b, anchor(ADMIN));
        };
        record Step(String name, boolean pausedFirst, java.util.function.Supplier<HttpResponse<String>> act, int status, String code, String after) {
        }
        List<Step> steps = List.of(
                new Step("INLINE: write refused", false, () -> putConfig(id, valid, anchor(ADMIN)), 400, "INGESTION_CONFIG_NOT_NAMED", "INLINE"),
                new Step("INLINE: delete refused", false, () -> send("DELETE", configPath(id), null, anchor(ADMIN)), 400, "INGESTION_CONFIG_NOT_NAMED", "INLINE"),
                new Step("INLINE: resume", true, () -> post(resume, null, anchor(ADMIN)), 200, null, "INLINE"),
                new Step("INLINE -> MISSING: name an entry", false, update.apply(sqsRef), 200, null, "MISSING"),
                new Step("MISSING: resume refused", true, () -> post(resume, null, anchor(ADMIN)), 409, "INGESTION_CONFIG_NOT_SET", "MISSING"),
                new Step("MISSING: delete refused", false, () -> send("DELETE", configPath(id), null, anchor(ADMIN)), 404, "INGESTION_CONFIG_NOT_FOUND", "MISSING"),
                new Step("MISSING: an invalid value refused", false, () -> putConfig(id, "{\"region\":\"eu-west-1\"}", anchor(ADMIN)), 400,
                        "INGESTION_INVALID", "MISSING"),
                new Step("MISSING -> SET", false, () -> putConfig(id, valid, anchor(ADMIN)), 200, null, "SET"),
                new Step("SET: resume refused, its secret missing", true, () -> post(resume, null, anchor(ADMIN)), 409, "INGESTION_SECRET_MISSING", "SET"),
                new Step("SET: an invalid value refused", false, () -> putConfig(id, "{\"region\":\"eu-west-1\"}", anchor(ADMIN)), 400,
                        "INGESTION_INVALID", "SET"),
                new Step("SET -> SET: rewritten with its secret", false, () -> put(configPath(id), write(valid, "secrets", "t-secret", PASSWORD),
                        anchor(ADMIN)), 200, null, "SET"),
                new Step("SET: resume", true, () -> post(resume, null, anchor(ADMIN)), 200, null, "SET"),
                new Step("SET -> INVALID: the entry changed beneath it", false, () -> {
                    IngestionTestKit.entry(e.appA().code(), e.clientA().id(), key, "{\"region\":\"eu-west-1\"}");
                    return get(configPath(id), anchor(ADMIN));
                }, 200, null, "INVALID"),
                new Step("INVALID: resume refused", true, () -> post(resume, null, anchor(ADMIN)), 409, "INGESTION_CONFIG_NOT_SET", "INVALID"),
                new Step("INVALID: a version naming it refused", false, saveVersion.apply("Renamed"), 400, "INGESTION_INVALID", "INVALID"),
                new Step("INVALID -> SET", false, () -> putConfig(id, valid, anchor(ADMIN)), 200, null, "SET"),
                new Step("INVALID -> MISSING: delete", false, () -> {
                    IngestionTestKit.entry(e.appA().code(), e.clientA().id(), key, "nope");
                    return send("DELETE", configPath(id), null, anchor(ADMIN));
                }, 200, null, "MISSING"),
                new Step("SET -> INLINE: the settings inline again", false, () -> {
                    assertThat(putConfig(id, valid, anchor(ADMIN)).statusCode()).isEqualTo(200);
                    return update.apply("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q2\"}").get();
                }, 200, null, "INLINE"));
        for (Step s : steps) {
            if (s.pausedFirst()) assertThat(post("/api/ingestions/" + id + "/pause", null, anchor(ADMIN)).statusCode()).isEqualTo(200);
            HttpResponse<String> r = s.act().get();
            assertThat(r.statusCode()).as(s.name() + ": " + r.body()).isEqualTo(s.status());
            if (s.code() != null) assertThat(error(r)).as(s.name()).isEqualTo(s.code());
            var now = get(configPath(id), anchor(ADMIN));
            assertThat(json(now).get("status").asString()).as(s.name() + " leaves the entry " + s.after()).isEqualTo(s.after());
            assertThat(json(get("/api/ingestions/" + id, anchor(ADMIN))).get("config").get("status").asString()).as(s.name()).isEqualTo(s.after());
            if (s.after().equals("INVALID")) assertThat(json(now).get("problems")).as(s.name()).isNotEmpty();
            conforms(json(now), "IngestionConfigResponse");
        }
    }


    /// A save whose source names an entry that is there but invalid is
    /// refused with the entry's problems (slice 2's surviving P22).
    @Test
    void aSaveNamingAnInvalidEntryIsRefused() {
        Env e = env();
        String key = "bad-" + unique();
        IngestionTestKit.entry(e.appA().code(), e.clientA().id(), key, "{\"region\":\"eu-west-1\",\"bogus\":1}");
        var r = post("/api/ingestions", e.body(e.appA(), e.clientA(), "bad-" + unique(), "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", true),
                anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(json(r).get("message").asString()).isEqualTo("config (config entry " + key + ") settings has an unknown field \"bogus\"");
        // An entry of another client with the same key is not this one's: a save there is a CONFIG_MISSING warning.
        r = post("/api/ingestions", e.body(e.appA(), e.clientB(), "ok-" + unique(), "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", true),
                anchor(ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(r).get("config").get("status").asString()).isEqualTo("MISSING");
    }

    /// A save over a live version whose entry is set is judged against the
    /// effective live definition: the same effective source needs no
    /// bind-secrets; while the live entry is missing it is judged as a first save.
    @Test
    void aSaveIsJudgedAgainstTheEffectiveLiveDefinition() {
        Env e = env();
        String key = "live-" + unique();
        String code = "jl-" + unique();
        String id = e.create(code, "{\"kind\":\"sftp\",\"config\":\"" + key + "\"}", true);
        ObjectNode inlineSame = e.body(e.appA(), e.clientA(), "x", "{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\","
                + "\"username\":\"feed\",\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}", true);
        inlineSame.remove(List.of("application", "client", "code"));
        inlineSame.put("expectedVersion", 1);
        var r = put("/api/ingestions/" + id, inlineSame, anchor(OPERATOR));
        assertThat(r.statusCode()).as("the live entry is missing: a first save, which binds a secret: " + r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(putConfig(id, sftpEntry("sftp.example.com", "sftp-password").replace(",\"targetUrl\":\"https://hooks.example.com/orders\"", ""),
                anchor(ADMIN)).statusCode()).isEqualTo(200);
        r = put("/api/ingestions/" + id, inlineSame, anchor(OPERATOR));
        assertThat(r.statusCode()).as("the same effective source as live: " + r.body()).isEqualTo(200);
    }
}
