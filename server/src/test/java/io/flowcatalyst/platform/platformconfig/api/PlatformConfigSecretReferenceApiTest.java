package io.flowcatalyst.platform.platformconfig.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.ConfigFixtures;
import io.flowcatalyst.platform.platformconfig.ConfigValueType;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.secretref.FakeSecretStores;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkClientException;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.APP_PLATFORM_CONFIGS;
import static io.flowcatalyst.db.generated.Tables.AUD_LOGS;
import static org.assertj.core.api.Assertions.assertThat;

/// Platform-config `SECRET`s that are external secret references, over HTTP
/// (`docs/spec/secret-references.md` §2, §3, §6, §7; Go
/// `platformconfig/secretref_pg_test.go`, `api/api_pg_test.go`
/// `TestSecretReference_ListShowsReferenceAndRevealResolves`): refused at the
/// write when unsupported or not allowed; stored sealed like any secret; shown
/// as the reference where a secret is masked; revealed as the secret it points
/// at; a failure `409` with its code or `503 SECRET_REFERENCE_UNAVAILABLE`, and
/// no `SECRET_REVEALED` audit row.
@SuppressWarnings("deprecation")
class PlatformConfigSecretReferenceApiTest {

    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
    private static final String APP = "pcref" + RUN;
    private static final String OTHER_APP = "pcrefother" + RUN;
    private static final Encryption KEY = ConfigFixtures.freshKey();
    private static final FakeSecretStores AWS = new FakeSecretStores();
    private static final SecretReferences REFS = new SecretReferences(
            SecretReferenceConfig.allowing("aws-sm://prod/{app}/", "aws-ps:///shared/"), AWS,
            new FakeSecretStores.MutableClock(Instant.parse("2026-11-21T10:00:00Z")));
    private static final PlatformConfigRepository REPO = new PlatformConfigRepository(ConfigFixtures.DS, Optional.of(KEY));
    private static final PlatformConfigRules RULES = new PlatformConfigRules(REPO, new ClientRepository(ConfigFixtures.DS),
            Optional.of(new AuditLogRepository(ConfigFixtures.DS)), Clock.systemUTC(), REFS);

    /// View, manage and reveal at anchor tier (`platform:config-secrets-admin`).
    private static final String[] REVEALER = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS,
            "platform:admin:config:view,platform:admin:config:manage,platform:admin:config:reveal"};

    private static TestHttp http;

    @BeforeAll
    static void start() {
        ConfigFixtures.application(APP);
        ConfigFixtures.application(OTHER_APP);
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            PlatformConfigApi.register(routes, new PlatformConfigApi.State(RULES, ConfigFixtures.UOW));
        });
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    private static JsonNode json(HttpResponse<String> r) {
        try {
            return Json.MAPPER.readTree(r.body());
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + r.body(), e);
        }
    }

    private static String property(String section, String property) {
        return "/api/config/" + APP + "/" + section + "/" + property;
    }

    private static HttpResponse<String> putSecret(String section, String property, String value) {
        return http.put(property(section, property), "{\"value\":\"" + value + "\",\"valueType\":\"SECRET\"}", REVEALER);
    }

    private static String storedValue(String section, String property) {
        return ConfigFixtures.DB.select(APP_PLATFORM_CONFIGS.VALUE).from(APP_PLATFORM_CONFIGS)
                .where(APP_PLATFORM_CONFIGS.APPLICATION_CODE.eq(APP).and(APP_PLATFORM_CONFIGS.SECTION.eq(section))
                        .and(APP_PLATFORM_CONFIGS.PROPERTY.eq(property)))
                .fetchOne(APP_PLATFORM_CONFIGS.VALUE);
    }

    private static int revealAudits(String configId) {
        return ConfigFixtures.DB.fetchCount(ConfigFixtures.DB.selectFrom(AUD_LOGS)
                .where(AUD_LOGS.ENTITY_ID.eq(configId).and(AUD_LOGS.OPERATION.eq("SECRET_REVEALED"))));
    }

    /// Stores `value` as a `SECRET` straight through the repository, past the
    /// write check: a row written while the allow-list was wider.
    private static String storeDirectly(String section, String property, String value) {
        var c = PlatformConfig.create(ConfigCoordinate.global(APP, section, property), value)
                .set(value, ConfigValueType.SECRET, null);
        ConfigFixtures.UOW.inTransaction(tx -> {
            REPO.persist(c, tx.dbTx());
            return null;
        });
        return c.id();
    }

    @Test
    void aReferenceTheSchemeOrTheAllowListRefusesIsA400AndNothingIsStored() {
        for (String v : List.of("gcp-sm://p/s", "vault://x#y", "env://HOME")) {
            var r = putSecret("w", "unsupported", v);
            assertThat(r.statusCode()).as(v).isEqualTo(400);
            assertThat(json(r).get("error").asText()).isEqualTo("SECRET_REFERENCE_UNSUPPORTED");
            assertThat(json(r).get("message").asText()).contains("aws-sm://", "aws-ps://");
        }
        for (String v : List.of("aws-sm://other/x", "aws-sm://prod/" + OTHER_APP + "/db", "aws-sm://prod/" + APP + "-admin/x")) {
            var r = putSecret("w", "notallowed", v);
            assertThat(r.statusCode()).as(v).isEqualTo(400);
            assertThat(json(r).get("error").asText()).isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
            assertThat(json(r).get("message").asText()).contains("aws-sm://prod/{app}/");
        }
        assertThat(storedValue("w", "unsupported")).isNull();
        assertThat(storedValue("w", "notallowed")).isNull();

        // A SECRET kept by leaving valueType out is checked where the stored type is known.
        assertThat(putSecret("w", "kept", "an ordinary secret").statusCode()).isEqualTo(200);
        var kept = http.put(property("w", "kept"), "{\"value\":\"env://HOME\"}", REVEALER);
        assertThat(kept.statusCode()).isEqualTo(400);
        assertThat(json(kept).get("error").asText()).isEqualTo("SECRET_REFERENCE_UNSUPPORTED");

        // A PLAIN value is not a secret: it is not checked.
        assertThat(http.put(property("w", "plain"), "{\"value\":\"env://HOME\"}", REVEALER).statusCode()).isEqualTo(200);
    }

    @Test
    void anAllowedReferenceIsSealedShownAsTheReferenceAndRevealedResolved() {
        String ref = "aws-sm://prod/" + APP + "/sftp#password";
        AWS.secrets.put("prod/" + APP + "/sftp", "{\"password\":\"pw-from-aws\"}");

        var set = putSecret("sftp", "ref", ref);
        assertThat(set.statusCode()).isEqualTo(200);
        assertThat(json(set).get("value").asText()).as("the PUT answer shows the reference").isEqualTo(ref);
        assertThat(putSecret("sftp", "password", "s3cr3t-pw").statusCode()).isEqualTo(200);

        assertThat(storedValue("sftp", "ref")).as("sealed, as every config secret is")
                .startsWith("encrypted:").doesNotContain("aws-sm");

        var get = http.get(property("sftp", "ref"), REVEALER);
        assertThat(json(get).get("value").asText()).isEqualTo(ref);
        var list = json(http.get("/api/platform-config/" + APP, REVEALER)).get("items");
        Map<String, String> shown = new HashMap<>();
        list.forEach(i -> shown.put(i.get("section").asText() + "/" + i.get("property").asText(), i.get("value").asText()));
        assertThat(shown).containsEntry("sftp/ref", ref).containsEntry("sftp/password", "***");

        var reveal = http.get(property("sftp", "ref") + "/secret", REVEALER);
        assertThat(reveal.statusCode()).isEqualTo(200);
        assertThat(reveal.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(json(reveal).get("value").asText()).isEqualTo("pw-from-aws");
        assertThat(revealAudits(json(get).get("id").asText())).isEqualTo(1);
        assertThat(json(http.get(property("sftp", "password") + "/secret", REVEALER)).get("value").asText())
                .as("a plain secret is unchanged").isEqualTo("s3cr3t-pw");

        // A Parameter Store reference under a plain entry.
        AWS.parameters.put("/shared/np/token", "tok-from-ssm");
        assertThat(putSecret("ps", "token", "aws-ps:///shared/np/token").statusCode()).isEqualTo(200);
        assertThat(json(http.get(property("ps", "token") + "/secret", REVEALER)).get("value").asText())
                .isEqualTo("tok-from-ssm");
    }

    @Test
    void aSecretThatCannotBeOpenedStaysMasked() {
        String ref = "aws-sm://prod/" + APP + "/masked";
        assertThat(putSecret("m", "ref", ref).statusCode()).isEqualTo(200);
        // Another key cannot open it: the read shows the mask, not the reference.
        var otherKey = new PlatformConfigRules(new PlatformConfigRepository(ConfigFixtures.DS, Optional.of(ConfigFixtures.freshKey())),
                new ClientRepository(ConfigFixtures.DS), Optional.empty(), Clock.systemUTC(), REFS);
        var noKey = new PlatformConfigRules(new PlatformConfigRepository(ConfigFixtures.DS),
                new ClientRepository(ConfigFixtures.DS), Optional.empty(), Clock.systemUTC(), REFS);
        var c = REPO.findByCoordinate(ConfigCoordinate.global(APP, "m", "ref")).orElseThrow();
        assertThat(RULES.shownValue(c)).isEqualTo(ref);
        assertThat(otherKey.shownValue(c)).isEqualTo("***");
        assertThat(noKey.shownValue(c)).isEqualTo("***");
    }

    @Test
    void aReferenceThatDoesNotResolveIs409WithItsCodeOr503AndWritesNoAuditRow() {
        AWS.secrets.put("prod/" + APP + "/nokey", "{\"other\":\"x\"}");
        AWS.failures.put("prod/" + APP + "/denied", FakeSecretStores.awsError("AccessDeniedException"));
        AWS.failures.put("prod/" + APP + "/down", SdkClientException.create("connection refused"));
        Map<String, String> want = Map.of(
                "gone", "SECRET_REFERENCE_NOT_FOUND",
                "denied", "SECRET_REFERENCE_DENIED",
                "nokey", "SECRET_REFERENCE_KEY_MISSING");
        Map<String, String> refs = Map.of(
                "gone", "aws-sm://prod/" + APP + "/gone",
                "denied", "aws-sm://prod/" + APP + "/denied",
                "nokey", "aws-sm://prod/" + APP + "/nokey#password",
                "down", "aws-sm://prod/" + APP + "/down");
        Map<String, String> ids = new HashMap<>();
        refs.forEach((prop, ref) -> {
            var r = putSecret("fail", prop, ref);
            assertThat(r.statusCode()).as(prop).isEqualTo(200);
            ids.put(prop, json(r).get("id").asText());
        });
        // Stored while the allow-list was wider: another application's path.
        ids.put("other", storeDirectly("fail", "other", "aws-sm://prod/" + OTHER_APP + "/db"));
        AWS.secrets.put("prod/" + OTHER_APP + "/db", "other-apps-secret");

        want.forEach((prop, code) -> {
            var r = http.get(property("fail", prop) + "/secret", REVEALER);
            assertThat(r.statusCode()).as(prop).isEqualTo(409);
            assertThat(json(r).get("error").asText()).as(prop).isEqualTo(code);
            assertThat(json(r).get("message").asText()).as("names the reference").contains(refs.get(prop));
        });
        var other = http.get(property("fail", "other") + "/secret", REVEALER);
        assertThat(other.statusCode()).isEqualTo(409);
        assertThat(json(other).get("error").asText()).isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
        assertThat(other.body()).doesNotContain("other-apps-secret");

        var down = http.get(property("fail", "down") + "/secret", REVEALER);
        assertThat(down.statusCode()).isEqualTo(503);
        assertThat(json(down).get("error").asText()).isEqualTo("SECRET_REFERENCE_UNAVAILABLE");
        assertThat(json(down).get("message").asText()).contains(refs.get("down"));

        ids.forEach((prop, id) -> assertThat(revealAudits(id)).as("a reveal that did not resolve revealed nothing: " + prop)
                .isZero());
    }

    /// Captured log output across a write, a reveal that resolves, a stale
    /// serve and a reveal that fails names the reference and never the value.
    @Test
    void noLogCarriesTheResolvedValue() {
        String secret = "never-logged-" + RUN;
        String ref = "aws-sm://prod/" + APP + "/logs#k";
        AWS.secrets.put("prod/" + APP + "/logs", "{\"k\":\"" + secret + "\"}");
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
            assertThat(putSecret("logs", "k", ref).statusCode()).isEqualTo(200);
            assertThat(json(http.get(property("logs", "k") + "/secret", REVEALER)).get("value").asText()).isEqualTo(secret);
            AWS.failures.put("prod/" + APP + "/logsdown", SdkClientException.create("down"));
            assertThat(putSecret("logs", "down", "aws-sm://prod/" + APP + "/logsdown").statusCode()).isEqualTo(200);
            assertThat(http.get(property("logs", "down") + "/secret", REVEALER).statusCode()).isEqualTo(503);
        } finally {
            root.detachAppender(appender);
            root.setLevel(rootLevel);
            fc.setLevel(fcLevel);
        }
        assertThat(appender.list).isNotEmpty();
        boolean namesTheReference = false;
        for (var e : appender.list) {
            assertThat(e.getFormattedMessage()).doesNotContain(secret);
            if (e.getKeyValuePairs() != null) {
                for (var kv : e.getKeyValuePairs()) {
                    assertThat(String.valueOf(kv.value)).doesNotContain(secret);
                    namesTheReference |= String.valueOf(kv.value).contains("aws-sm://prod/" + APP + "/logsdown");
                }
            }
            e.getMDCPropertyMap().values().forEach(v -> assertThat(v).doesNotContain(secret));
            for (IThrowableProxy t = e.getThrowableProxy(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain(secret);
            }
        }
        assertThat(namesTheReference).as("the 503 is logged with the reference").isTrue();
    }
}
