package io.flowcatalyst.platform.application.api;

import tools.jackson.databind.JsonNode;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.application.ClientConfigRepository;
import io.flowcatalyst.platform.oauthclient.ClientType;
import io.flowcatalyst.platform.oauthclient.OAuthClient;
import io.flowcatalyst.platform.oauthclient.OAuthClientRepository;
import io.flowcatalyst.platform.principal.PrincipalRepository;
import io.flowcatalyst.platform.role.Role;
import io.flowcatalyst.platform.role.RoleRepository;
import io.flowcatalyst.platform.seed.PlatformRoles;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountRepository;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.IAM_PRINCIPALS;
import static io.flowcatalyst.db.generated.Tables.IAM_ROLES;
import static io.flowcatalyst.db.generated.Tables.IAM_SERVICE_ACCOUNTS;
import static io.flowcatalyst.db.generated.Tables.TNT_CLIENTS;
import static org.assertj.core.api.Assertions.assertThat;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.platform.shared.auth.WriteGates;
import io.flowcatalyst.platform.shared.auth.WriteGates.Write;

/// The fourteen mounted `/api/applications*` routes end to end through
/// Javalin: the authenticator's test headers, the coarse permission / anchor
/// gates, route precedence between the literal and `{id}` paths, the lockfile
/// status codes and body shapes, and the error envelope.
@SuppressWarnings("deprecation")
class ApplicationApiTest {

    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);

    private static final String ANCHOR_PRINCIPAL = EntityType.PRINCIPAL.generate();
    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, ANCHOR_PRINCIPAL,
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};
    private static final String[] VIEWER = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, "cli_appapi_" + RUN,
            Authenticator.TEST_PERMISSIONS, "platform:admin:application:view"};
    private static final String[] WRITER = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, "cli_appapi_" + RUN,
            Authenticator.TEST_PERMISSIONS, "platform:admin:application:view,platform:admin:application:update"};

    private static final DSLContext DB = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
    private static final Optional<Encryption> ENCRYPTION = Optional.of(Encryption.withKey(Encryption.generateKey()));
    private static final OAuthClientRepository OAUTH_CLIENTS = new OAuthClientRepository(TestPg.dataSource(), new ApplicationRepository(TestPg.dataSource()));
    private static final ApplicationApi.State state = new ApplicationApi.State(new ApplicationRepository(TestPg.dataSource()),
            new ClientConfigRepository(TestPg.dataSource()), new RoleRepository(TestPg.dataSource()),
            new UnitOfWork(TestPg.dataSource(), new PlatformSink(Json.MAPPER)),
            new ServiceAccountRepository(TestPg.dataSource(), ENCRYPTION), new PrincipalRepository(TestPg.dataSource()),
            OAUTH_CLIENTS, ENCRYPTION, new io.flowcatalyst.platform.function.FunctionRepository(TestPg.dataSource()),
            new io.flowcatalyst.platform.ingestion.IngestionRepository(TestPg.dataSource())::countByApplication);
    private static TestHttp http;

    /// The seeded `platform:application-service` role's permissions: what a
    /// caller must hold to provision (the role ceiling, Go F8 `8b1cb0f`).
    private static final List<String> APPLICATION_SERVICE_PERMISSIONS = PlatformRoles.all().stream()
            .filter(r -> r.name().equals("platform:application-service")).findFirst().orElseThrow().permissions();

    @BeforeAll
    static void start() {
        // The role every provisioned account is given, as the seeder installs it
        // (this class's database is migrated, not seeded).
        state.uow().inTransaction(tx -> {
            new RoleRepository(TestPg.dataSource()).persist(
                    Role.create("platform", "application-service", "Application Service Account")
                            .withPermissions(APPLICATION_SERVICE_PERMISSIONS), tx.dbTx());
            return null;
        });
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            ApplicationApi.register(routes, state);
        });
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    private static JsonNode json(HttpResponse<String> r) {
        try {
            return Json.MAPPER.readTree(r.body());
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + r.body(), e);
        }
    }

    private static String code(String tag) {
        return "appapi-" + tag + "-" + RUN;
    }

    private static String create(String code, String name, String extraJson) {
        var r = http.post("/api/applications", "{\"code\":\"" + code + "\",\"name\":\"" + name + "\"" + extraJson + "}", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        var id = json(r).get("id").asText();
        assertThat(id).startsWith("app_");
        return id;
    }

    private static String client(String name) {
        String id = EntityType.CLIENT.generate();
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        DB.insertInto(TNT_CLIENTS).set(TNT_CLIENTS.ID, id).set(TNT_CLIENTS.NAME, name).set(TNT_CLIENTS.IDENTIFIER, name + "-" + RUN)
                .set(TNT_CLIENTS.STATUS, "ACTIVE").set(TNT_CLIENTS.CREATED_AT, now).set(TNT_CLIENTS.UPDATED_AT, now).execute();
        return id;
    }

    // ── Happy paths ────────────────────────────────────────────────────────

    @Test
    void createThenReadByIdByCodeAndInList() {
        String code = code("crud");
        String id = create(code, "Orders", ",\"description\":\"desc\",\"website\":\"https://o\",\"type\":\"INTEGRATION\"");

        // POST body is exactly the CreatedResponse envelope.
        var created = http.post("/api/applications", "{\"code\":\"" + code("crud2") + "\",\"name\":\"Two\"}", ANCHOR);
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.body()).matches("\\{\"id\":\"app_[0-9A-Z]{13}\"}\n");

        // GET by id: the ApplicationResponse shape.
        var get = http.get("/api/applications/" + id, ANCHOR);
        assertThat(get.statusCode()).isEqualTo(200);
        var app = json(get);
        assertThat(app.get("id").asText()).isEqualTo(id);
        assertThat(app.get("type").asText()).isEqualTo("INTEGRATION");
        assertThat(app.get("code").asText()).isEqualTo(code);
        assertThat(app.get("name").asText()).isEqualTo("Orders");
        assertThat(app.get("description").asText()).isEqualTo("desc");
        assertThat(app.get("website").asText()).isEqualTo("https://o");
        assertThat(app.get("active").asBoolean()).isTrue();
        assertThat(app.get("hasLoginClient").asBoolean()).as("no login client provisioned yet").isFalse();
        assertThat(app.has("iconUrl")).as("null optionals omitted").isFalse();
        assertThat(app.has("serviceAccountId")).isFalse();
        assertThat(app.get("createdAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z");
        assertThat(app.propertyNames()).containsExactly("id", "type", "code", "name", "description", "website",
                "active", "hasLoginClient", "createdAt", "updatedAt");

        // GET by code — the literal path wins over `{id}`.
        var byCode = http.get("/api/applications/by-code/" + code, ANCHOR);
        assertThat(byCode.statusCode()).isEqualTo(200);
        assertThat(json(byCode).get("id").asText()).isEqualTo(id);

        // List: {"applications": [...], "total": n}, ordered by code; type filter.
        var list = http.get("/api/applications?type=INTEGRATION", ANCHOR);
        assertThat(list.statusCode()).isEqualTo(200);
        var body = json(list);
        assertThat(body.propertyNames()).containsExactly("applications", "total");
        assertThat(body.get("applications")).extracting(n -> n.get("id").asText()).contains(id);
        assertThat(body.get("applications")).extracting(n -> n.get("type").asText()).containsOnly("INTEGRATION");
        assertThat(body.get("total").asInt()).isEqualTo(body.get("applications").size());

        // A CLIENT-scoped viewer can read applications (platform-level, view permission only).
        var viewerList = http.get("/api/applications", VIEWER);
        assertThat(viewerList.statusCode()).isEqualTo(200);
        assertThat(json(viewerList).get("applications")).extracting(n -> n.get("id").asText()).contains(id);
    }

    @Test
    void updateReturns204AndPatchesOnlyTheSuppliedFields() {
        String id = create(code("upd"), "Before", ",\"description\":\"keep\"");
        var put = http.put("/api/applications/" + id, "{\"name\":\"After\",\"iconUrl\":\"https://i\"}", ANCHOR);
        assertThat(put.statusCode()).isEqualTo(204);
        assertThat(put.body()).isEmpty();

        var app = json(http.get("/api/applications/" + id, ANCHOR));
        assertThat(app.get("name").asText()).isEqualTo("After");
        assertThat(app.get("description").asText()).isEqualTo("keep");
        assertThat(app.get("iconUrl").asText()).isEqualTo("https://i");

        var bad = http.put("/api/applications/" + id, "{\"name\":\" \"}", ANCHOR);
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(json(bad).get("error").asText()).isEqualTo("NAME_REQUIRED");
    }

    /// The type changes on update (spec §3.1, Go d061e387): either way while it
    /// owns no ingestion; an unknown name is 400 `APPLICATION_TYPE_INVALID`; an
    /// integration that owns an ingestion stays one (409 `APPLICATION_TYPE_IN_USE`).
    @Test
    void theTypeChangesOnUpdateUnlessAnIngestionNeedsIt() {
        String id = create(code("type"), "Typed", "");
        assertThat(json(http.get("/api/applications/" + id, ANCHOR)).get("type").asText()).isEqualTo("APPLICATION");
        assertThat(http.put("/api/applications/" + id, "{\"type\":\"INTEGRATION\"}", ANCHOR).statusCode()).isEqualTo(204);
        assertThat(json(http.get("/api/applications/" + id, ANCHOR)).get("type").asText()).isEqualTo("INTEGRATION");
        var bad = http.put("/api/applications/" + id, "{\"type\":\"OTHER\"}", ANCHOR);
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(json(bad).get("error").asText()).isEqualTo("APPLICATION_TYPE_INVALID");

        String clientId = client("typed");
        DB.execute("INSERT INTO ing_ingestions (id, application_id, client_id, code, name, active, version, latest_version, source, split, "
                + "target, keep_failed_payloads, created_at, updated_at) VALUES (?, ?, ?, 'typed', 'Typed', true, 0, 0, "
                + "'{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}'::jsonb, '{\"kind\":\"none\"}'::jsonb, "
                + "'{\"code\":\"a:b:c:d\",\"batchSize\":1}'::jsonb, false, now(), now())", EntityType.INGESTION.generate(), id, clientId);
        var inUse = http.put("/api/applications/" + id, "{\"type\":\"APPLICATION\"}", ANCHOR);
        assertThat(inUse.statusCode()).as(inUse.body()).isEqualTo(409);
        assertThat(json(inUse).get("error").asText()).isEqualTo("APPLICATION_TYPE_IN_USE");
        assertThat(json(http.get("/api/applications/" + id, ANCHOR)).get("type").asText()).isEqualTo("INTEGRATION");
    }

    @Test
    void activateAndDeactivateReturnTheRefreshedApplication() {
        String id = create(code("flag"), "Flag", "");
        var off = http.post("/api/applications/" + id + "/deactivate", null, ANCHOR);
        assertThat(off.statusCode()).as(off.body()).isEqualTo(200);
        assertThat(json(off).get("id").asText()).isEqualTo(id);
        assertThat(json(off).get("active").asBoolean()).isFalse();

        var inactive = http.get("/api/applications?active=false", ANCHOR);
        assertThat(json(inactive).get("applications")).extracting(n -> n.get("id").asText()).contains(id);
        var active = http.get("/api/applications?active=true", ANCHOR);
        assertThat(json(active).get("applications")).extracting(n -> n.get("id").asText()).doesNotContain(id);

        var on = http.post("/api/applications/" + id + "/activate", null, ANCHOR);
        assertThat(on.statusCode()).isEqualTo(200);
        assertThat(json(on).get("active").asBoolean()).isTrue();

        var missing = http.post("/api/applications/app_doesnotexist1/activate", null, ANCHOR);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing).get("error").asText()).isEqualTo("Application_NOT_FOUND");
    }

    @Test
    void deleteReturns204ThenGetIs404Envelope() {
        String code = code("del");
        String id = create(code, "Doomed", "");
        var active = http.delete("/api/applications/" + id, ANCHOR);
        assertThat(active.statusCode()).as("an active application is refused (bug 14)").isEqualTo(409);
        assertThat(json(active).get("error").asString()).isEqualTo("APPLICATION_ACTIVE");
        assertThat(http.post("/api/applications/" + id + "/deactivate", null, ANCHOR).statusCode()).isEqualTo(200);
        var del = http.delete("/api/applications/" + id, ANCHOR);
        assertThat(del.statusCode()).isEqualTo(204);

        var get = http.get("/api/applications/" + id, ANCHOR);
        assertThat(get.statusCode()).isEqualTo(404);
        assertThat(get.body()).isEqualTo("{\"error\":\"Application_NOT_FOUND\",\"message\":\"Application not found: " + id + "\"}\n");

        var byCode = http.get("/api/applications/by-code/" + code, ANCHOR);
        assertThat(byCode.statusCode()).isEqualTo(404);
        assertThat(json(byCode).get("message").asText()).isEqualTo("Application not found: " + code);

        var again = http.delete("/api/applications/" + id, ANCHOR);
        assertThat(again.statusCode()).isEqualTo(404);
    }

    @Test
    void clientConfigsAreEnabledDisabledListedAndFetched() {
        String id = create(code("cfg"), "Configurable", "");
        String clientId = client("cfg-" + RUN);

        var none = http.get("/api/applications/" + id + "/clients", ANCHOR);
        assertThat(none.statusCode()).isEqualTo(200);
        assertThat(none.body()).isEqualTo("{\"items\":[]}\n");
        var missing = http.get("/api/applications/" + id + "/clients/" + clientId, ANCHOR);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing).get("error").asText()).isEqualTo("ClientConfig_NOT_FOUND");
        assertThat(json(missing).get("message").asText()).isEqualTo("ClientConfig not found: " + id + ":" + clientId);

        var enable = http.post("/api/applications/" + id + "/clients/" + clientId + "/enable", null, ANCHOR);
        assertThat(enable.statusCode()).as(enable.body()).isEqualTo(204);

        var one = json(http.get("/api/applications/" + id + "/clients/" + clientId, ANCHOR));
        assertThat(one.get("id").asText()).startsWith("apc_");
        assertThat(one.get("applicationId").asText()).isEqualTo(id);
        assertThat(one.get("clientId").asText()).isEqualTo(clientId);
        assertThat(one.get("enabled").asBoolean()).isTrue();
        assertThat(one.propertyNames()).containsExactly("id", "applicationId", "clientId", "enabled", "createdAt", "updatedAt");

        var disable = http.post("/api/applications/" + id + "/clients/" + clientId + "/disable", null, ANCHOR);
        assertThat(disable.statusCode()).isEqualTo(204);
        var items = json(http.get("/api/applications/" + id + "/clients", ANCHOR)).get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("enabled").asBoolean()).isFalse();

        var unknownClient = http.post("/api/applications/" + id + "/clients/clt_doesnotexist1/enable", null, ANCHOR);
        assertThat(unknownClient.statusCode()).isEqualTo(404);
        assertThat(json(unknownClient).get("error").asText()).isEqualTo("Client_NOT_FOUND");
    }

    @Test
    void serviceAccountIsAttachedOnce() {
        String id = create(code("sa"), "With SA", "");
        String saId = EntityType.SERVICE_ACCOUNT.generate();
        String principalId = EntityType.SERVICE_ACCOUNT.generate();
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        DB.insertInto(IAM_PRINCIPALS).set(IAM_PRINCIPALS.ID, principalId).set(IAM_PRINCIPALS.TYPE, "SERVICE")
                .set(IAM_PRINCIPALS.NAME, "sa").set(IAM_PRINCIPALS.ACTIVE, true).set(IAM_PRINCIPALS.SERVICE_ACCOUNT_ID, saId)
                .set(IAM_PRINCIPALS.CREATED_AT, now).set(IAM_PRINCIPALS.UPDATED_AT, now).execute();

        var body = "{\"serviceAccountId\":\"" + saId + "\",\"serviceAccountCode\":\"app:x\"}";
        var attach = http.post("/api/applications/" + id + "/service-account", body, ANCHOR);
        assertThat(attach.statusCode()).as(attach.body()).isEqualTo(204);
        assertThat(json(http.get("/api/applications/" + id, ANCHOR)).get("serviceAccountId").asText()).isEqualTo(principalId);

        var again = http.post("/api/applications/" + id + "/service-account", body, ANCHOR);
        assertThat(again.statusCode()).as("business rule → 409").isEqualTo(409);
        assertThat(json(again).get("error").asText()).isEqualTo("APPLICATION_HAS_SERVICE_ACCOUNT");
    }

    // ── Provisioning (spec §10) ────────────────────────────────────────────

    @Test
    void provisionServiceAccountMintsWorkingCredentialsOnceThenRefusesASecondProvision() {
        String id = create(code("prov"), "Provisioned Co", "");

        var r = http.post("/api/applications/" + id + "/provision-service-account", null, ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        var body = json(r);
        assertThat(body.get("message").asText()).isEqualTo("Service account provisioned");
        var sa = body.get("serviceAccount");
        assertThat(sa.get("principalId").asText()).startsWith("prn_");
        assertThat(sa.get("name").asText()).isEqualTo("Provisioned Co Service Account");
        var oauth = sa.get("oauthClient");
        assertThat(oauth.get("id").asText()).startsWith("oac_");
        assertThat(oauth.get("clientId").asText()).startsWith("oac_");
        String secret = oauth.get("clientSecret").asText();
        assertThat(secret).isNotBlank();

        // The application row now points at the principal, and the stored secret ref
        // really decrypts to the plaintext just handed out — proves the credential
        // works, not merely that some string was returned (CLAUDE.md testing policy).
        var app = json(http.get("/api/applications/" + id, ANCHOR));
        assertThat(app.get("serviceAccountId").asText()).isEqualTo(sa.get("principalId").asText());
        OAuthClient oc = OAUTH_CLIENTS.findById(oauth.get("id").asText()).orElseThrow();
        assertThat(oc.acceptsSecret(secret, Instant.now(), ApplicationApiTest::matches))
                .as("the disclosed plaintext round-trips through the stored ciphertext").isTrue();

        int saBefore = countServiceAccountsForApp(id);
        int principalsBefore = countPrincipalsForApp(id);
        int oauthBefore = countOAuthClientsForApp(id);

        var second = http.post("/api/applications/" + id + "/provision-service-account", null, ANCHOR);
        assertThat(second.statusCode()).as(second.body()).isEqualTo(409);
        assertThat(json(second).get("error").asText()).isEqualTo("ALREADY_PROVISIONED");
        assertThat(countServiceAccountsForApp(id)).as("no duplicate service account row").isEqualTo(saBefore);
        assertThat(countPrincipalsForApp(id)).as("no duplicate principal row").isEqualTo(principalsBefore);
        assertThat(countOAuthClientsForApp(id)).as("no duplicate oauth client row").isEqualTo(oauthBefore);
    }

    /// Go F8 (`8b1cb0f`): the gate holder must also hold the platform
    /// permissions of `platform:application-service`, the role the provisioned
    /// account is given, or it could hand itself that authority by taking the
    /// client secret: 403 `ROLE_ABOVE_CALLER` naming the role, nothing
    /// provisioned. Holding them (or the wildcard) provisions.
    @Test
    void provisionServiceAccountIsBoundedByTheApplicationServiceRole() {
        String id = create(code("provceil"), "Provision Ceiling", "");
        String gate = "platform:admin:application:view,platform:admin:application:update,platform:iam:service-account:create";

        var refused = http.post("/api/applications/" + id + "/provision-service-account", null, anchorWith(gate));
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(403);
        assertThat(json(refused).get("error").asText()).isEqualTo("ROLE_ABOVE_CALLER");
        assertThat(json(refused).get("message").asText()).isEqualTo(
                "You may only assign or remove roles whose permissions you hold yourself: platform:application-service");
        assertThat(countServiceAccountsForApp(id)).as("no service account").isZero();
        assertThat(countPrincipalsForApp(id)).as("no principal").isZero();
        assertThat(countOAuthClientsForApp(id)).as("no OAuth client").isZero();
        var app = json(http.get("/api/applications/" + id, ANCHOR));
        assertThat(app.path("serviceAccountId").isMissingNode() || app.path("serviceAccountId").isNull()).isTrue();

        // Lacking just one of the role's permissions is enough to refuse.
        var oneShort = http.post("/api/applications/" + id + "/provision-service-account", null,
                anchorWith(gate + "," + String.join(",", APPLICATION_SERVICE_PERMISSIONS.subList(1, APPLICATION_SERVICE_PERMISSIONS.size()))));
        assertThat(oneShort.statusCode()).as(oneShort.body()).isEqualTo(403);

        var r = http.post("/api/applications/" + id + "/provision-service-account", null,
                anchorWith(gate + "," + String.join(",", APPLICATION_SERVICE_PERMISSIONS)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(countServiceAccountsForApp(id)).isEqualTo(1);
    }

    @Test
    void provisionServiceAccountIsAnchorOnly() {
        String id = create(code("provanchor"), "Anchor Only", "");
        var r = http.post("/api/applications/" + id + "/provision-service-account", null, WRITER);
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(json(r).get("error").asText()).isEqualTo("ANCHOR_REQUIRED");
    }

    @Test
    void provisionLoginClientValidatesCreatesAndFlipsHasLoginClient() {
        String id = create(code("login"), "Login App", "");

        var noUris = http.post("/api/applications/" + id + "/provision-login-client", "{\"redirectUris\":[]}", ANCHOR);
        assertThat(noUris.statusCode()).isEqualTo(400);
        assertThat(json(noUris).get("error").asText()).isEqualTo("REDIRECT_URIS_REQUIRED");

        var missing = http.post("/api/applications/app_doesnotexist1/provision-login-client",
                "{\"redirectUris\":[\"https://a.example/cb\"]}", ANCHOR);
        assertThat(missing.statusCode()).isEqualTo(404);

        var forbidden = http.post("/api/applications/" + id + "/provision-login-client",
                "{\"redirectUris\":[\"https://a.example/cb\"]}", WRITER);
        assertThat(forbidden.statusCode()).isEqualTo(403);
        assertThat(json(forbidden).get("error").asText()).isEqualTo("ANCHOR_REQUIRED");

        assertThat(json(http.get("/api/applications/" + id, ANCHOR)).get("hasLoginClient").asBoolean())
                .as("nothing provisioned yet").isFalse();

        var pub = http.post("/api/applications/" + id + "/provision-login-client",
                "{\"redirectUris\":[\"https://a.example/cb\"]}", ANCHOR);
        assertThat(pub.statusCode()).as(pub.body()).isEqualTo(201);
        var pubBody = json(pub);
        assertThat(pubBody.get("message").asText()).isEqualTo("Login client provisioned");
        var pubClient = pubBody.get("loginClient");
        assertThat(pubClient.get("clientType").asText()).isEqualTo("PUBLIC");
        assertThat(pubClient.get("redirectUris")).extracting(JsonNode::asText).containsExactly("https://a.example/cb");
        assertThat(pubClient.get("oauthClient").has("clientSecret")).as("PUBLIC carries no secret").isFalse();

        // Assert the persisted row, not just the echoed response — a mutant that always
        // creates a CONFIDENTIAL client would still echo "PUBLIC" back if the response
        // were built from the request instead of the saved aggregate.
        OAuthClient pubOc = OAUTH_CLIENTS.findById(pubClient.get("oauthClient").get("id").asText()).orElseThrow();
        assertThat(pubOc.clientType()).isEqualTo(ClientType.PUBLIC);
        assertThat(pubOc.pkceRequired()).as("PKCE required for PUBLIC").isTrue();
        assertThat(pubOc.secretRef()).isNull();

        assertThat(json(http.get("/api/applications/" + id, ANCHOR)).get("hasLoginClient").asBoolean())
                .as("an authorization_code client now exists for this application").isTrue();

        var conf = http.post("/api/applications/" + id + "/provision-login-client",
                "{\"redirectUris\":[\"https://b.example/cb\"],\"clientType\":\"CONFIDENTIAL\"}", ANCHOR);
        assertThat(conf.statusCode()).as(conf.body()).isEqualTo(201);
        var confClient = json(conf).get("loginClient");
        assertThat(confClient.get("clientType").asText()).isEqualTo("CONFIDENTIAL");
        String confSecret = confClient.get("oauthClient").get("clientSecret").asText();
        assertThat(confSecret).isNotBlank();
        OAuthClient confOc = OAUTH_CLIENTS.findById(confClient.get("oauthClient").get("id").asText()).orElseThrow();
        assertThat(confOc.clientType()).isEqualTo(ClientType.CONFIDENTIAL);
        assertThat(confOc.acceptsSecret(confSecret, Instant.now(), ApplicationApiTest::matches))
                .as("the disclosed plaintext round-trips through the stored ciphertext").isTrue();
    }

    private static boolean matches(String ref, String provided) {
        return ENCRYPTION.get().verifySecret(ref, provided) instanceof Encryption.SecretVerification.Matched;
    }

    private static int countServiceAccountsForApp(String applicationId) {
        return DB.fetchCount(IAM_SERVICE_ACCOUNTS, IAM_SERVICE_ACCOUNTS.APPLICATION_ID.eq(applicationId));
    }

    private static int countPrincipalsForApp(String applicationId) {
        return DB.fetchCount(DB.selectFrom(IAM_PRINCIPALS).where(IAM_PRINCIPALS.SERVICE_ACCOUNT_ID.in(
                DB.select(IAM_SERVICE_ACCOUNTS.ID).from(IAM_SERVICE_ACCOUNTS).where(IAM_SERVICE_ACCOUNTS.APPLICATION_ID.eq(applicationId)))));
    }

    private static int countOAuthClientsForApp(String applicationId) {
        return DB.fetchCount(io.flowcatalyst.db.generated.Tables.OAUTH_CLIENT_APPLICATION_IDS,
                io.flowcatalyst.db.generated.Tables.OAUTH_CLIENT_APPLICATION_IDS.APPLICATION_ID.eq(applicationId));
    }

    @Test
    void rolesListingReturnsRoleNamesForTheApplication() {
        String id = create(code("roles"), "With roles", "");
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        for (String name : new String[]{"zeta", "alpha"}) {
            DB.insertInto(IAM_ROLES).set(IAM_ROLES.ID, EntityType.ROLE.generate()).set(IAM_ROLES.APPLICATION_ID, id)
                    .set(IAM_ROLES.APPLICATION_CODE, code("roles")).set(IAM_ROLES.NAME, code("roles") + ":" + name)
                    .set(IAM_ROLES.DISPLAY_NAME, name).set(IAM_ROLES.SOURCE, "SDK").set(IAM_ROLES.CLIENT_MANAGED, false)
                    .set(IAM_ROLES.CREATED_AT, now).set(IAM_ROLES.UPDATED_AT, now).execute();
        }
        var r = http.get("/api/applications/by-id/" + id + "/roles", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("roles")).extracting(JsonNode::asText)
                .containsExactly(code("roles") + ":alpha", code("roles") + ":zeta");

        var empty = http.get("/api/applications/by-id/app_doesnotexist1/roles", ANCHOR);
        assertThat(empty.statusCode()).isEqualTo(200);
        assertThat(empty.body()).isEqualTo("{\"roles\":[]}\n");
    }

    // ── Negative paths ─────────────────────────────────────────────────────

    @Test
    void missingPermissionOrPrincipalIs403Envelope() {
        var r = http.post("/api/applications", "{\"code\":\"" + code("perm") + "\",\"name\":\"X\"}", VIEWER);
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(json(r).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
        assertThat(json(r).get("message").asText()).contains("platform:admin:application:create");

        var del = http.delete("/api/applications/app_whatever", WRITER);
        assertThat(del.statusCode()).as("update permission is not delete").isEqualTo(403);
        assertThat(json(del).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");

        var anon = http.get("/api/applications");
        assertThat(anon.statusCode()).isEqualTo(403);
        assertThat(json(anon).get("error").asText()).isEqualTo("UNAUTHENTICATED");
    }

    @Test
    void anchorOnlyRoutesRefuseAClientScopedWriter() {
        String id = create(code("anchor"), "Anchor only", "");
        // /service-account's AttachServiceAccountRequest is schema-required on both fields
        // (request-schema-validation.md); {} would 400 VALIDATION before ever reaching the
        // handler's anchor gate this test means to exercise, so it needs a schema-valid body.
        // The enable/disable routes take no request body at all.
        for (String path : new String[]{"/service-account", "/clients/clt_x/enable", "/clients/clt_x/disable"}) {
            String body = path.equals("/service-account") ? "{\"serviceAccountId\":\"x\",\"serviceAccountCode\":\"x\"}" : "{}";
            var r = http.post("/api/applications/" + id + path, body, WRITER);
            assertThat(r.statusCode()).as(path).isEqualTo(403);
            assertThat(json(r).get("error").asText()).as(path).isEqualTo("ANCHOR_REQUIRED");
        }
        var put = http.put("/api/applications/" + id, "{\"name\":\"Writer may update\"}", WRITER);
        assertThat(put.statusCode()).as("any write permission passes the write gate").isEqualTo(204);
    }

    /// Security-fixes S1.2: the tier is reach, the permission authority. An
    /// anchor holding every application permission EXCEPT the one a route
    /// needs is refused with `PERMISSION_REQUIRED` — and nothing happened
    /// (no client-config enabled, no service account or login client, no
    /// attachment); each route's specific code(s) admit it.
    @Test
    void anchorOnlyRoutesAlsoNeedTheirPermission() {
        String id = create(code("s12"), "S12", "");
        String clientId = client("s12-" + RUN);
        String[] noAppWrite = anchorWith("platform:admin:application:view,platform:admin:application:create,"
                + "platform:admin:application:delete,platform:iam:service-account:create,platform:auth:oauth-client:create");

        var enable = http.post("/api/applications/" + id + "/clients/" + clientId + "/enable", null, noAppWrite);
        assertThat(enable.statusCode()).as(enable.body()).isEqualTo(403);
        assertThat(json(enable).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
        assertThat(http.get("/api/applications/" + id + "/clients/" + clientId, ANCHOR).statusCode()).as("not enabled").isEqualTo(404);

        var provisionSa = http.post("/api/applications/" + id + "/provision-service-account", null, noAppWrite);
        assertThat(provisionSa.statusCode()).as(provisionSa.body()).isEqualTo(403);
        var provisionLogin = http.post("/api/applications/" + id + "/provision-login-client",
                "{\"redirectUris\":[\"https://s12.example/cb\"]}", noAppWrite);
        assertThat(provisionLogin.statusCode()).as(provisionLogin.body()).isEqualTo(403);
        var attach = http.post("/api/applications/" + id + "/service-account",
                "{\"serviceAccountId\":\"x\",\"serviceAccountCode\":\"x\"}", noAppWrite);
        assertThat(attach.statusCode()).as(attach.body()).isEqualTo(403);
        var app = json(http.get("/api/applications/" + id, ANCHOR));
        assertThat(app.path("serviceAccountId").isMissingNode() || app.path("serviceAccountId").isNull())
                .as("no service account provisioned or attached").isTrue();
        assertThat(app.get("hasLoginClient").asBoolean()).as("no login client").isFalse();

        // A service account needs SERVICE_ACCOUNT_CREATE on top of APPLICATION_UPDATE.
        var saWithoutSaCreate = http.post("/api/applications/" + id + "/provision-service-account", null,
                anchorWith("platform:admin:application:update"));
        assertThat(saWithoutSaCreate.statusCode()).isEqualTo(403);
        // ...and a login client needs OAUTH_CLIENT_CREATE on top of APPLICATION_UPDATE.
        var loginWithoutOAuthCreate = http.post("/api/applications/" + id + "/provision-login-client",
                "{\"redirectUris\":[\"https://s12.example/cb\"]}", anchorWith("platform:admin:application:update"));
        assertThat(loginWithoutOAuthCreate.statusCode()).isEqualTo(403);
        assertThat(json(http.get("/api/applications/" + id, ANCHOR)).get("hasLoginClient").asBoolean()).isFalse();

        assertThat(http.post("/api/applications/" + id + "/clients/" + clientId + "/enable", null,
                anchorWith("platform:admin:application:enable-client")).statusCode()).isEqualTo(204);
        var disableRefused = http.post("/api/applications/" + id + "/clients/" + clientId + "/disable", null,
                anchorWith("platform:admin:application:enable-client"));
        assertThat(disableRefused.statusCode()).as("enable-client does not grant disable").isEqualTo(403);
        assertThat(http.post("/api/applications/" + id + "/clients/" + clientId + "/disable", null,
                anchorWith("platform:admin:application:disable-client")).statusCode()).isEqualTo(204);
        assertThat(http.post("/api/applications/" + id + "/provision-service-account", null,
                anchorWith("platform:admin:application:update,platform:iam:service-account:create,"
                        + String.join(",", APPLICATION_SERVICE_PERMISSIONS))).statusCode()).isEqualTo(201);
        assertThat(http.post("/api/applications/" + id + "/provision-login-client", "{\"redirectUris\":[\"https://s12.example/cb\"]}",
                anchorWith("platform:admin:application:update,platform:auth:oauth-client:create")).statusCode()).isEqualTo(201);
    }

    private static String[] anchorWith(String permissions) {
        return new String[] {
                Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
                Authenticator.TEST_SCOPE, "ANCHOR",
                Authenticator.TEST_PERMISSIONS, permissions};
    }

    @Test
    void validationConflictAndMalformedJsonAreEnvelopes() {
        var bad = http.post("/api/applications", "{\"code\":\"1bad\",\"name\":\"X\"}", ANCHOR);
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(json(bad).get("error").asText()).isEqualTo("INVALID_CODE_FORMAT");
        assertThat(json(bad).get("message").asText())
                .isEqualTo("code must start with a lowercase letter and contain only lowercase alphanumerics, hyphens, and underscores");

        // name is schema-required too (request-schema-validation.md) — sent as "" rather than
        // omitted so the request clears schema validation and reaches the domain check.
        var noName = http.post("/api/applications", "{\"code\":\"" + code("noname") + "\",\"name\":\"\"}", ANCHOR);
        assertThat(noName.statusCode()).isEqualTo(400);
        assertThat(json(noName).get("error").asText()).isEqualTo("NAME_REQUIRED");

        create(code("dup"), "X", "");
        var dup = http.post("/api/applications", "{\"code\":\"" + code("DUP").toUpperCase(Locale.ROOT) + "\",\"name\":\"X\"}", ANCHOR);
        assertThat(dup.statusCode()).as("normalised before the uniqueness check").isEqualTo(409);
        assertThat(json(dup).get("error").asText()).isEqualTo("CODE_EXISTS");

        var malformed = http.post("/api/applications", "{not json", ANCHOR);
        assertThat(malformed.statusCode()).isEqualTo(400);
        assertThat(json(malformed).get("error").asText()).isEqualTo("INVALID_JSON");
    }

    // ── Per-operation permission ───────────────────────────────────────────

    /// Each write needs the permission for its operation, never any of
    /// create/update/delete: create needs create; update, activate and
    /// deactivate need update; delete needs delete (bug 13).
    @Test
    void eachWriteNeedsTheOperationsPermission() {
        String p = "/api/applications/app_gate000000001";
        String g = "gate" + Long.toString(System.nanoTime(), 36);
        WriteGates.assertEachWriteNeedsItsPermission(http, List.of(
                        Write.of("create", "POST", "/api/applications", "{\"code\":\"" + g + "\",\"name\":\"G\"}", Permission.APPLICATION_CREATE),
                        Write.of("update", "PUT", p, "{}", Permission.APPLICATION_UPDATE),
                        Write.of("activate", "POST", p + "/activate", null, Permission.APPLICATION_UPDATE),
                        Write.of("deactivate", "POST", p + "/deactivate", null, Permission.APPLICATION_UPDATE),
                        Write.of("delete", "DELETE", p, null, Permission.APPLICATION_DELETE)),
                Permission.APPLICATION_CREATE, Permission.APPLICATION_UPDATE, Permission.APPLICATION_DELETE);
    }
}
