package io.flowcatalyst.platform.platformconfig.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.JsonNode;
import io.flowcatalyst.platform.platformconfig.ConfigFixtures;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.testpg.TestPg;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/// The platform-config routes end to end through Javalin (`docs/spec/platformconfig.md` §3,
/// §4; `config-permissions.md` §A): the permission gates (`CONFIG_VIEW` / `CONFIG_MANAGE`,
/// never anchor scope), a `SECRET` masked in every answer for every caller, the audited reveal
/// with `Cache-Control: no-store`, the client named by id or identifier, the lockfile status
/// codes and body shapes, the error envelope, and that the three access-grant routes withdrawn
/// by `config-permissions.md` §A.3 answer 404.
@SuppressWarnings("deprecation")
class PlatformConfigApiTest {

    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
    private static final String APP = "pcapi" + RUN;
    private static final String APP_ID = ConfigFixtures.application(APP);
    private static final String CLIENT_IDENT = "pcapi-client-" + RUN;
    private static final String CLIENT = ConfigFixtures.client(CLIENT_IDENT);

    private static final String CONFIG_VIEW = "platform:admin:config:view";
    private static final String CONFIG_MANAGE = "platform:admin:config:manage";
    private static final String CONFIG_REVEAL = "platform:admin:config:reveal";

    /// Holds every permission (wildcard) — the general-purpose setup/happy-path principal.
    private static final String[] ADMIN = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};
    /// Holds `CONFIG_VIEW` only, below anchor tier — reads succeed, writes refused, secrets masked.
    private static final String[] VIEWER = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT,
            Authenticator.TEST_PERMISSIONS, CONFIG_VIEW};
    /// Holds `CONFIG_VIEW` and `CONFIG_MANAGE` at anchor tier — the seeded `platform:admin`
    /// shape (`config-permissions.md` §A.4): every route but the reveal succeeds.
    private static final String[] MANAGER = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, CONFIG_VIEW + "," + CONFIG_MANAGE};
    /// The seeded `platform:config-secrets-admin` shape: view, manage and reveal, at anchor tier.
    private static final String[] REVEALER = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, CONFIG_VIEW + "," + CONFIG_MANAGE + "," + CONFIG_REVEAL};
    /// Holds no permission at all.
    private static final String[] NOBODY = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT};
    /// An ANCHOR-scoped principal holding every permission EXCEPT the config
    /// family (spec §A.2: "Anchor no longer passes by being anchor"). Pins the
    /// withdrawal of the old `ac.isAnchor() ||` bypass.
    private static final String[] ANCHOR_NO_CONFIG_PERMS = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:messaging:event-type:view"};

    private static final PlatformConfigApi.State state = new PlatformConfigApi.State(
            ConfigFixtures.rules(Optional.of(ConfigFixtures.freshKey())), ConfigFixtures.UOW);
    private static TestHttp http;

    @BeforeAll
    static void start() {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            PlatformConfigApi.register(routes, state);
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

    private static String property(String section, String property) {
        return property(APP, section, property);
    }

    private static String property(String app, String section, String property) {
        return "/api/config/" + app + "/" + section + "/" + property;
    }

    private static String secretOf(String section, String property) {
        return property(section, property) + "/secret";
    }

    private static int revealAudits(String configId) {
        return ConfigFixtures.DB.fetchCount(ConfigFixtures.DB.selectFrom(io.flowcatalyst.db.generated.Tables.AUD_LOGS)
                .where(io.flowcatalyst.db.generated.Tables.AUD_LOGS.ENTITY_ID.eq(configId)
                        .and(io.flowcatalyst.db.generated.Tables.AUD_LOGS.OPERATION.eq("SECRET_REVEALED"))));
    }

    // ── Happy paths ────────────────────────────────────────────────────────

    @Test
    void setThenGetThenList() {
        var set = http.put(property("smtp", "host"), "{\"value\":\"mail.example.com\",\"description\":\"relay\"}", MANAGER);
        assertThat(set.statusCode()).as(set.body()).isEqualTo(200);
        var c = json(set);
        assertThat(c.get("id").asText()).startsWith("pcf_");
        assertThat(c.get("applicationCode").asText()).isEqualTo(APP);
        assertThat(c.get("section").asText()).isEqualTo("smtp");
        assertThat(c.get("property").asText()).isEqualTo("host");
        assertThat(c.get("scope").asText()).isEqualTo("GLOBAL");
        assertThat(c.has("clientId")).as("null clientId omitted").isFalse();
        assertThat(c.has("clientIdentifier")).as("null clientIdentifier omitted").isFalse();
        assertThat(c.get("valueType").asText()).isEqualTo("PLAIN");
        assertThat(c.get("value").asText()).isEqualTo("mail.example.com");
        assertThat(c.get("description").asText()).isEqualTo("relay");
        assertThat(c.get("createdAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z");
        assertThat(c.get("updatedAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z");

        var get = http.get(property("smtp", "host"), ADMIN);
        assertThat(get.statusCode()).isEqualTo(200);
        assertThat(json(get).get("id").asText()).isEqualTo(c.get("id").asText());

        // A second set on the same coordinate keeps the id.
        var again = http.put(property("smtp", "host"), "{\"value\":\"mail2.example.com\"}", MANAGER);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(json(again).get("id").asText()).isEqualTo(c.get("id").asText());
        assertThat(json(again).get("value").asText()).isEqualTo("mail2.example.com");
        assertThat(json(again).has("description")).as("absent description clears").isFalse();

        var list = http.get("/api/platform-config/" + APP, ADMIN);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(json(list).get("items")).anySatisfy(item -> assertThat(item.get("id").asText()).isEqualTo(c.get("id").asText()));
    }

    /// The client is named by its id or its identifier (any case) and stored as the id (Go
    /// 446306f1); the query parameter wins over the body's clientId.
    @Test
    void clientIdQueryParameterAddressesTheClientScopedValue() {
        var global = http.put(property("ui", "colour"), "{\"value\":\"blue\"}", MANAGER);
        assertThat(global.statusCode()).isEqualTo(200);
        var client = http.put(property("ui", "colour") + "?clientId=" + CLIENT, "{\"value\":\"red\"}", MANAGER);
        assertThat(client.statusCode()).as(client.body()).isEqualTo(200);
        assertThat(json(client).get("scope").asText()).isEqualTo("CLIENT");
        assertThat(json(client).get("clientId").asText()).isEqualTo(CLIENT);
        assertThat(json(client).get("id").asText()).isNotEqualTo(json(global).get("id").asText());

        assertThat(json(http.get(property("ui", "colour"), ADMIN)).get("value").asText()).isEqualTo("blue");
        assertThat(json(http.get(property("ui", "colour") + "?clientId=" + CLIENT, ADMIN)).get("value").asText()).isEqualTo("red");
        // An empty query value is "absent".
        assertThat(json(http.get(property("ui", "colour") + "?clientId=", ADMIN)).get("value").asText()).isEqualTo("blue");

        // The identifier, in another case, names the same value (one scope however the client is named).
        var byIdent = http.put(property("ui", "colour") + "?clientId=" + CLIENT_IDENT.toUpperCase(Locale.ROOT), "{\"value\":\"green\"}", MANAGER);
        assertThat(byIdent.statusCode()).as(byIdent.body()).isEqualTo(200);
        assertThat(json(byIdent).get("id").asText()).as("mutant: the identifier stored verbatim").isEqualTo(json(client).get("id").asText());
        assertThat(json(byIdent).get("clientId").asText()).isEqualTo(CLIENT);
        assertThat(json(http.get(property("ui", "colour") + "?clientId=" + CLIENT_IDENT, ADMIN)).get("value").asText()).isEqualTo("green");

        // The query parameter wins over the body's clientId; a body clientId is used when the query is absent.
        var bodyClient = http.put(property("ui", "font"), "{\"value\":\"serif\",\"clientId\":\"" + CLIENT_IDENT + "\"}", MANAGER);
        assertThat(bodyClient.statusCode()).isEqualTo(200);
        assertThat(json(http.get(property("ui", "font") + "?clientId=" + CLIENT, ADMIN)).get("value").asText()).isEqualTo("serif");
        assertThat(http.get(property("ui", "font"), ADMIN).statusCode()).as("no global value was written").isEqualTo(404);
    }

    @Test
    void deleteIsIdempotent() {
        var set = http.put(property("tmp", "gone"), "{\"value\":\"x\"}", MANAGER);
        assertThat(set.statusCode()).isEqualTo(200);

        var del = http.delete(property("tmp", "gone"), MANAGER);
        assertThat(del.statusCode()).isEqualTo(204);
        assertThat(del.body()).isEmpty();
        var get = http.get(property("tmp", "gone"), ADMIN);
        assertThat(get.statusCode()).isEqualTo(404);
        assertThat(json(get).get("error").asText()).isEqualTo("Config_NOT_FOUND");
        assertThat(json(get).get("message").asText()).isEqualTo("Config not found: " + APP + "/tmp/gone");

        assertThat(http.delete(property("tmp", "gone"), MANAGER).statusCode()).as("absent coordinate is still 204").isEqualTo(204);
    }

    /// Go `TestListProperties_NamesTheClientIdentifier` (cf92869f): a client row names the client
    /// both ways; the global row names none. Mutant: the identifier lookup dropped.
    @Test
    void listRowsNameTheClientIdentifier() {
        assertThat(http.put(property("ident", "p"), "{\"value\":\"g\"}", MANAGER).statusCode()).isEqualTo(200);
        assertThat(http.put(property("ident", "p") + "?clientId=" + CLIENT_IDENT, "{\"value\":\"c\"}", MANAGER).statusCode()).isEqualTo(200);
        var items = json(http.get("/api/platform-config/" + APP, ADMIN)).get("items");
        var rows = new ArrayList<JsonNode>();
        items.forEach(i -> {
            if (i.get("section").asText().equals("ident")) rows.add(i);
        });
        assertThat(rows).hasSize(2).anySatisfy(r -> {
            assertThat(r.get("clientId").asText()).isEqualTo(CLIENT);
            assertThat(r.get("clientIdentifier").asText()).isEqualTo(CLIENT_IDENT);
        }).anySatisfy(r -> {
            assertThat(r.has("clientId")).isFalse();
            assertThat(r.has("clientIdentifier")).isFalse();
        });
    }

    // ── Permission gates ───────────────────────────────────────────────────

    /// `config-permissions.md` §A.5 test 1: a non-anchor role with `view` reads any app's
    /// global property — no per-application restriction (spec §A.2) — without it, 403.
    @Test
    void nonAnchorWithViewReadsAnyApplicationsPropertyWithoutItIsRefused() {
        String otherApp = "pcapi-other" + RUN;
        ConfigFixtures.application(otherApp);
        assertThat(http.put(property(otherApp, "smtp", "host"), "{\"value\":\"x\"}", MANAGER).statusCode()).isEqualTo(200);
        http.put(property("smtp", "reader-check"), "{\"value\":\"y\"}", MANAGER);

        var ownApp = http.get(property("smtp", "reader-check"), VIEWER);
        assertThat(ownApp.statusCode()).as(ownApp.body()).isEqualTo(200);
        var otherAppGet = http.get(property(otherApp, "smtp", "host"), VIEWER);
        assertThat(otherAppGet.statusCode()).as("view holds no per-application scope: " + otherAppGet.body()).isEqualTo(200);
        var otherAppList = http.get("/api/platform-config/" + otherApp, VIEWER);
        assertThat(otherAppList.statusCode()).isEqualTo(200);

        var denied = http.get(property("smtp", "reader-check"), NOBODY);
        assertThat(denied.statusCode()).isEqualTo(403);
        assertThat(json(denied).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
        var deniedList = http.get("/api/platform-config/" + APP, NOBODY);
        assertThat(deniedList.statusCode()).isEqualTo(403);
    }

    /// `config-permissions.md` §A.5 test 2: an anchor principal with no config permission code is
    /// refused on GET and PUT — the old `ac.isAnchor() ||` bypass is gone.
    /// Mutant: restoring that bypass makes every assertion here pass on a
    /// 200/200/200 instead, so this is the test that must fail for it.
    @Test
    void anchorWithoutConfigPermissionIsRefusedOnGetAndPut() {
        http.put(property("smtp", "anchor-check"), "{\"value\":\"z\"}", MANAGER);

        var list = http.get("/api/platform-config/" + APP, ANCHOR_NO_CONFIG_PERMS);
        assertThat(list.statusCode()).as("mutant: ac.isAnchor() bypass restored").isEqualTo(403);
        assertThat(json(list).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");

        var get = http.get(property("smtp", "anchor-check"), ANCHOR_NO_CONFIG_PERMS);
        assertThat(get.statusCode()).as("mutant: ac.isAnchor() bypass restored").isEqualTo(403);
        assertThat(json(get).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");

        var put = http.put(property("smtp", "anchor-check"), "{\"value\":\"zz\"}", ANCHOR_NO_CONFIG_PERMS);
        assertThat(put.statusCode()).as("mutant: ac.isAnchor() bypass restored").isEqualTo(403);
        assertThat(json(put).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
    }

    /// `config-permissions.md` §A.5 test 3, as Go 4d4c6c8c changed it: `view` without `manage`
    /// cannot write or delete; a `SECRET` is `***` in the PUT answer, the get and the list for
    /// every caller — `manage` and the super-admin wildcard included (was: unmasked for
    /// `manage`). Mutants: the PUT answer unmasked; the mask applied only to non-managers.
    @Test
    void aSecretIsMaskedForEveryCallerAndViewCannotWrite() {
        var set = http.put(property("smtp", "password"), "{\"value\":\"hunter2\",\"valueType\":\"SECRET\"}", MANAGER);
        assertThat(set.statusCode()).as(set.body()).isEqualTo(200);
        assertThat(json(set).get("value").asText()).as("the set answer is masked too").isEqualTo("***");
        assertThat(set.body()).doesNotContain("hunter2");

        var putDenied = http.put(property("smtp", "password"), "{\"value\":\"hunter3\"}", VIEWER);
        assertThat(putDenied.statusCode()).isEqualTo(403);
        assertThat(json(putDenied).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");

        var deleteDenied = http.delete(property("smtp", "password"), VIEWER);
        assertThat(deleteDenied.statusCode()).isEqualTo(403);
        assertThat(json(deleteDenied).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");

        for (var caller : List.of(MANAGER, VIEWER, ADMIN, REVEALER)) {
            var get = http.get(property("smtp", "password"), caller);
            assertThat(json(get).get("value").asText()).isEqualTo("***");
            assertThat(get.body()).doesNotContain("hunter2");
            var list = http.get("/api/platform-config/" + APP, caller);
            assertThat(list.body()).doesNotContain("hunter2");
            assertThat(json(list).get("items")).anySatisfy(item -> {
                assertThat(item.get("property").asText()).isEqualTo("password");
                assertThat(item.get("value").asText()).isEqualTo("***");
            });
        }
        // The value survived the failed PUT above (still "hunter2", not "hunter3").
        assertThat(json(http.get(secretOf("smtp", "password"), REVEALER)).get("value").asText()).isEqualTo("hunter2");
    }

    /// docs/spec/audit-redaction.md test 2: a `SECRET` config value never
    /// appears in the audit row (`SetPropertyCommand` implements
    /// `AuditMasked`; `value` is masked unless `valueType` is exactly
    /// `PLAIN`), while a `PLAIN` value is still recorded — the point of the
    /// rule is to hide secrets, not to blind the audit trail generally.
    /// Mutant: `SetPropertyCommand#auditMaskedFields` always returns
    /// `Set.of()` (never masks) -> the SECRET assertion fails; mutant: it
    /// always returns `Set.of("value")` (masks PLAIN too) -> the PLAIN
    /// assertion fails.
    @Test
    void secretConfigValueNeverAppearsInTheAuditRowButPlainValueDoes() throws Exception {
        var set = http.put(property("audit", "apikey"), "{\"value\":\"sk_live_topsecret\",\"valueType\":\"SECRET\"}", MANAGER);
        assertThat(set.statusCode()).as(set.body()).isEqualTo(200);
        var plain = http.put(property("audit", "plainprop"), "{\"value\":\"visible-value\",\"valueType\":\"PLAIN\"}", MANAGER);
        assertThat(plain.statusCode()).as(plain.body()).isEqualTo(200);

        boolean sawSecret = false;
        boolean sawPlain = false;
        try (var c = TestPg.dataSource().getConnection();
             var ps = c.prepareStatement(
                     "SELECT operation_json::text FROM aud_logs WHERE operation = 'SetPropertyCommand' "
                             + "AND operation_json->>'applicationCode' = ?")) {
            ps.setString(1, APP);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var parsed = Json.MAPPER.readTree(rs.getString(1));
                    String prop = parsed.get("property").asString();
                    if ("apikey".equals(prop)) {
                        sawSecret = true;
                        assertThat(rs.getString(1)).as("the secret value never lands in the audit row").doesNotContain("sk_live_topsecret");
                        assertThat(parsed.get("value").asString()).isEqualTo("***");
                    }
                    if ("plainprop".equals(prop)) {
                        sawPlain = true;
                        assertThat(parsed.get("value").asString()).as("a PLAIN value is still recorded").isEqualTo("visible-value");
                    }
                }
            }
        }
        assertThat(sawSecret).as("a SetPropertyCommand row for the SECRET property was written").isTrue();
        assertThat(sawPlain).as("a SetPropertyCommand row for the PLAIN property was written").isTrue();
    }

    /// `config-permissions.md` §A.5 test 5: the three access-grant routes are withdrawn; they answer
    /// 404 like any other unknown route — never the old `ANCHOR_REQUIRED`.
    @Test
    void theThreeAccessGrantRoutesAnswer404() {
        var list = http.get("/api/platform-config/" + APP + "/access", ADMIN);
        assertThat(list.statusCode()).as("mutant: the access routes were not removed").isEqualTo(404);

        var grant = http.post("/api/platform-config/" + APP + "/access", "{\"roleCode\":\"x\",\"canWrite\":true}", ADMIN);
        assertThat(grant.statusCode()).isEqualTo(404);

        var revoke = http.delete("/api/platform-config/access/cfa_whatever", ADMIN);
        assertThat(revoke.statusCode()).isEqualTo(404);
    }

    /// Go `TestSetProperty_NoClientExistenceOracle` (and the delete's): a caller without write
    /// access gets the same 403 for a client that exists and one that does not; an authorised
    /// caller is told an unknown client is not found. Mutant: the client resolved before the
    /// application rule.
    @Test
    void aCallerWithoutWriteAccessLearnsNothingAboutWhichClientsExist() {
        for (String ref : List.of(CLIENT_IDENT, "pcapi-no-such" + RUN)) {
            var put = http.put(property("oracle", "p") + "?clientId=" + ref, "{\"value\":\"v\"}", VIEWER);
            assertThat(put.statusCode()).as(ref).isEqualTo(403);
            assertThat(json(put).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
            var del = http.delete(property("oracle", "p") + "?clientId=" + ref, VIEWER);
            assertThat(del.statusCode()).as(ref).isEqualTo(403);
            var get = http.get(property("oracle", "p") + "?clientId=" + ref, NOBODY);
            assertThat(get.statusCode()).as(ref).isEqualTo(403);
        }
        var unknown = http.put(property("oracle", "p") + "?clientId=pcapi-no-such" + RUN, "{\"value\":\"v\"}", MANAGER);
        assertThat(unknown.statusCode()).isEqualTo(404);
        assertThat(json(unknown).get("error").asText()).isEqualTo("Client_NOT_FOUND");
        assertThat(http.delete(property("oracle", "p") + "?clientId=pcapi-no-such" + RUN, MANAGER).statusCode()).isEqualTo(404);
        assertThat(http.put(property("oracle", "p") + "?clientId=" + CLIENT_IDENT, "{\"value\":\"v\"}", MANAGER).statusCode()).isEqualTo(200);
    }

    // ── The reveal ─────────────────────────────────────────────────────────

    /// The reveal's success: `SecretResponse`, `Cache-Control: no-store`, one audit row per
    /// reveal; `updatedAt` is the value's version. Mutants: the no-store header removed; the
    /// audit insert skipped.
    @Test
    void theRevealAnswersThePlaintextNeverCachedAndAudited() {
        var set = http.put(property("sftp", "password") + "?clientId=" + CLIENT, "{\"value\":\"s3cr3t-pw\",\"valueType\":\"SECRET\"}", MANAGER);
        assertThat(set.statusCode()).as(set.body()).isEqualTo(200);
        String id = json(set).get("id").asText();
        int before = revealAudits(id);

        var r = http.get(secretOf("sftp", "password") + "?clientId=" + CLIENT_IDENT, REVEALER);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.headers().firstValue("Cache-Control")).contains("no-store");
        var body = json(r);
        assertThat(body.get("applicationCode").asText()).isEqualTo(APP);
        assertThat(body.get("section").asText()).isEqualTo("sftp");
        assertThat(body.get("property").asText()).isEqualTo("password");
        assertThat(body.get("clientId").asText()).as("named by identifier, answered by id").isEqualTo(CLIENT);
        assertThat(body.get("value").asText()).isEqualTo("s3cr3t-pw");
        assertThat(body.get("updatedAt").asText()).isEqualTo(json(set).get("updatedAt").asText())
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z");
        assertThat(body.properties()).extracting(java.util.Map.Entry::getKey)
                .containsExactlyInAnyOrder("applicationCode", "section", "property", "clientId", "value", "updatedAt");
        assertThat(revealAudits(id)).as("one audit row per reveal").isEqualTo(before + 1);
        http.get(secretOf("sftp", "password") + "?clientId=" + CLIENT, ADMIN);
        assertThat(revealAudits(id)).isEqualTo(before + 2);

        var global = http.put(property("sftp", "token"), "{\"value\":\"t0k\",\"valueType\":\"SECRET\"}", MANAGER);
        var g = json(http.get(secretOf("sftp", "token"), REVEALER));
        assertThat(g.has("clientId")).as("the global value has no clientId").isFalse();
        assertThat(g.get("value").asText()).isEqualTo("t0k");
        assertThat(json(global).get("value").asText()).isEqualTo("***");
    }

    /// The reveal's refusals: view and manage do not imply it (403); a missing property is 404;
    /// a PLAIN one is 400 NOT_A_SECRET; an unknown client is 404 only for an authorised caller;
    /// none of them writes an audit row.
    @Test
    void theRevealsRefusals() {
        var set = http.put(property("refuse", "secret"), "{\"value\":\"kept\",\"valueType\":\"SECRET\"}", MANAGER);
        String id = json(set).get("id").asText();
        http.put(property("refuse", "plain"), "{\"value\":\"p\",\"valueType\":\"PLAIN\"}", MANAGER);

        var manager = http.get(secretOf("refuse", "secret"), MANAGER);
        assertThat(manager.statusCode()).as("mutant: reveal implied by manage").isEqualTo(403);
        assertThat(json(manager).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
        assertThat(manager.body()).doesNotContain("kept");
        assertThat(http.get(secretOf("refuse", "secret"), NOBODY).statusCode()).isEqualTo(403);
        assertThat(http.get(secretOf("refuse", "secret")).statusCode()).as("unauthenticated").isEqualTo(403);

        var missing = http.get(secretOf("refuse", "missing"), REVEALER);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing).get("error").asText()).isEqualTo("Config_NOT_FOUND");
        var plain = http.get(secretOf("refuse", "plain"), REVEALER);
        assertThat(plain.statusCode()).isEqualTo(400);
        assertThat(json(plain).get("error").asText()).isEqualTo("NOT_A_SECRET");
        var unknownClient = http.get(secretOf("refuse", "secret") + "?clientId=nobody" + RUN, REVEALER);
        assertThat(unknownClient.statusCode()).isEqualTo(404);
        assertThat(json(unknownClient).get("error").asText()).isEqualTo("Client_NOT_FOUND");
        assertThat(http.get(secretOf("refuse", "secret") + "?clientId=nobody" + RUN, MANAGER).statusCode())
                .as("an unauthorised caller is not told the client does not exist").isEqualTo(403);
        assertThat(revealAudits(id)).isZero();
    }

    /// An application's service account reveals its own application's value with
    /// `platform:application-service:config:reveal`, and its `X-On-Behalf-Of` is recorded; a
    /// person's header is ignored. Mutants: the header honoured from anyone; not recorded.
    @Test
    void aServiceAccountsRevealRecordsWhoItActsFor() {
        var set = http.put(property("obo", "key"), "{\"value\":\"obo-secret\",\"valueType\":\"SECRET\"}", MANAGER);
        String id = json(set).get("id").asText();
        String prn = ConfigFixtures.serviceAccountPrincipal(APP_ID, List.of());
        String[] sa = {
                Authenticator.TEST_PRINCIPAL, prn,
                Authenticator.TEST_PRINCIPAL_TYPE, "SERVICE",
                Authenticator.TEST_SCOPE, "ANCHOR",
                Authenticator.TEST_APPLICATIONS, APP_ID,
                Authenticator.TEST_PERMISSIONS, "platform:application-service:config:reveal",
                PlatformConfigApi.ON_BEHALF_OF, "carol@example.com"};
        var r = http.get(secretOf("obo", "key"), sa);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("value").asText()).isEqualTo("obo-secret");
        String[] person = {
                Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
                Authenticator.TEST_PRINCIPAL_TYPE, "USER",
                Authenticator.TEST_SCOPE, "ANCHOR",
                Authenticator.TEST_PERMISSIONS, CONFIG_REVEAL,
                PlatformConfigApi.ON_BEHALF_OF, "mallory@example.com"};
        assertThat(http.get(secretOf("obo", "key"), person).statusCode()).isEqualTo(200);
        var rows = ConfigFixtures.DB.fetch("SELECT principal_id, operation_json->>'onBehalfOf' AS obo FROM aud_logs "
                + "WHERE entity_id = ? AND operation = 'SECRET_REVEALED' ORDER BY id", id);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("principal_id")).isEqualTo(prn);
        assertThat(rows.get(0).get("obo")).isEqualTo("carol@example.com");
        assertThat(rows.get(1).get("obo")).as("a person acts for themselves").isNull();

        String[] badHeader = sa.clone();
        badHeader[badHeader.length - 1] = "x".repeat(257);
        var bad = http.get(secretOf("obo", "key"), badHeader);
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(json(bad).get("error").asText()).isEqualTo("INVALID_ON_BEHALF_OF");
    }

    /// No log line, at any level and from any logger, carries a secret's plaintext through a
    /// write and a reveal — neither its message, its key-value pairs, its MDC nor any
    /// exception in it. Mutant: `PlatformConfig#toString` (or the command's) printing the value,
    /// logged by a temporary debug line in the repository.
    @Test
    void neitherAWriteNorARevealLogsTheSecret() {
        String secret = "never-logged-" + RUN;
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
            var set = http.put(property("logs", "key"), "{\"value\":\"" + secret + "\",\"valueType\":\"SECRET\"}", MANAGER);
            assertThat(set.statusCode()).isEqualTo(200);
            var again = http.put(property("logs", "key"), "{\"value\":\"" + secret + "\"}", MANAGER);
            assertThat(again.statusCode()).isEqualTo(200);
            var r = http.get(secretOf("logs", "key"), REVEALER);
            assertThat(json(r).get("value").asText()).isEqualTo(secret);
            assertThat(http.get(secretOf("logs", "key"), MANAGER).statusCode()).isEqualTo(403);
        } finally {
            root.detachAppender(appender);
            root.setLevel(rootLevel);
            fc.setLevel(fcLevel);
        }
        assertThat(appender.list).as("the capture saw the requests").isNotEmpty();
        for (var e : appender.list) {
            assertThat(e.getFormattedMessage()).doesNotContain(secret);
            if (e.getKeyValuePairs() != null) {
                e.getKeyValuePairs().forEach(kv -> assertThat(String.valueOf(kv.value)).doesNotContain(secret));
            }
            e.getMDCPropertyMap().values().forEach(v -> assertThat(v).doesNotContain(secret));
            for (IThrowableProxy t = e.getThrowableProxy(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain(secret);
            }
        }
    }

    // ── Negative paths ─────────────────────────────────────────────────────

    @Test
    void unauthenticatedIsRefused() {
        var anon = http.get("/api/platform-config/" + APP);
        assertThat(anon.statusCode()).isEqualTo(403);
        assertThat(json(anon).get("error").asText()).isEqualTo("UNAUTHENTICATED");
    }

    @Test
    void validationAndMalformedJsonAre400Envelopes() {
        // value is schema-required AND schema-typed as a non-nullable string, so there is no
        // longer an HTTP-reachable value that is both schema-valid and Java-null: an absent
        // value now 400s VALIDATION before ever reaching SetProperty's own `cmd.value() == null`
        // check (that check is still pinned directly against the operation in
        // PlatformConfigOperationsTest — "missing value").
        var noValue = http.put(property("smtp", "port"), "{\"description\":\"no value\"}", MANAGER);
        assertThat(noValue.statusCode()).isEqualTo(400);
        assertThat(json(noValue).get("error").asText()).isEqualTo("VALIDATION");

        var badType = http.put(property("smtp", "port"), "{\"value\":\"x\",\"valueType\":\"NOT_A_TYPE\"}", MANAGER);
        assertThat(badType.statusCode()).isEqualTo(400);
        assertThat(json(badType).get("error").asText()).isEqualTo("INVALID_VALUE_TYPE");

        var malformed = http.put(property("smtp", "port"), "{not json", MANAGER);
        assertThat(malformed.statusCode()).isEqualTo(400);
        assertThat(json(malformed).get("error").asText()).isEqualTo("INVALID_JSON");

        var mask = http.put(property("smtp", "secretmask"), "{\"value\":\"***\",\"valueType\":\"SECRET\"}", MANAGER);
        assertThat(mask.statusCode()).isEqualTo(400);
        assertThat(json(mask).get("error").asText()).isEqualTo("SECRET_VALUE_MASKED");

        var noApp = http.put(property("pcapi-no-app" + RUN, "s", "p"), "{\"value\":\"x\"}", MANAGER);
        assertThat(noApp.statusCode()).isEqualTo(404);
        assertThat(json(noApp).get("error").asText()).isEqualTo("Application_NOT_FOUND");
    }

    /// Without a key, a SECRET write is 400 ENCRYPTION_NOT_CONFIGURED and a reveal 500; nothing is
    /// stored in plaintext.
    @Test
    void withoutAKeySecretsFailClosedOnTheWire() {
        var noKeyState = new PlatformConfigApi.State(ConfigFixtures.rules(Optional.empty()), ConfigFixtures.UOW);
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        try (var noKey = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            PlatformConfigApi.register(routes, noKeyState);
        })) {
            var put = noKey.put(property("nokey", "s"), "{\"value\":\"plain-would-leak\",\"valueType\":\"SECRET\"}", MANAGER);
            assertThat(put.statusCode()).as(put.body()).isEqualTo(400);
            assertThat(json(put).get("error").asText()).isEqualTo("ENCRYPTION_NOT_CONFIGURED");
            assertThat(noKey.get(property("nokey", "s"), ADMIN).statusCode()).as("nothing was written").isEqualTo(404);
            assertThat(http.put(property("nokey", "k"), "{\"value\":\"v\",\"valueType\":\"SECRET\"}", MANAGER).statusCode()).isEqualTo(200);
            var reveal = noKey.get(secretOf("nokey", "k"), REVEALER);
            assertThat(reveal.statusCode()).isEqualTo(500);
            assertThat(reveal.body()).doesNotContain("\"value\"");
        }
    }
}
