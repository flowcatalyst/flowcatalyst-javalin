package io.flowcatalyst.platform.function.api;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolRepository;
import io.flowcatalyst.platform.function.ClientPolicyRepository;
import io.flowcatalyst.platform.function.FunctionAddress;
import io.flowcatalyst.platform.function.FunctionHostRepository;
import io.flowcatalyst.platform.function.FunctionLimits;
import io.flowcatalyst.platform.function.FunctionRepository;
import io.flowcatalyst.platform.function.FunctionSettingsRepository;
import io.flowcatalyst.platform.function.FunctionVersionRepository;
import io.flowcatalyst.platform.function.TriggerObjectRepository;
import io.flowcatalyst.platform.function.artifact.Signatures;
import io.flowcatalyst.platform.function.operations.TriggerSync;
import io.flowcatalyst.platform.scheduledjob.ScheduledJobRepository;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.secretref.FakeSecretStores;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.FN_SECRETS;
import static org.assertj.core.api.Assertions.assertThat;

/// Function secrets that are external secret references, over HTTP
/// (`docs/spec/secret-references.md` §2, §7; Go
/// `operations/settings_secretref_test.go`, `settings_scope_pg_test.go` TA3):
/// the write refuses an unsupported scheme and a reference outside the
/// allow-list for the function's own application (before anything is
/// stored), stores an allowed one verbatim, and the list shows it.
@SuppressWarnings("deprecation")
class FunctionSecretReferenceApiTest {

    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
    private static final String APP = "fsr-" + RUN;
    private static final String OTHER_APP = "fsrother-" + RUN;

    private static final ApplicationRepository applications = new ApplicationRepository(TestPg.dataSource());
    private static final FunctionRepository functions = new FunctionRepository(TestPg.dataSource());
    private static final Encryption ENCRYPTION = Encryption.withKey(Encryption.generateKey());
    private static final SecretReferences REFS = new SecretReferences(
            SecretReferenceConfig.allowing("aws-sm://prod/{app}/"), new FakeSecretStores(),
            new FakeSecretStores.MutableClock(Instant.parse("2026-11-21T10:00:00Z")));
    private static final FunctionSettingsRepository settings =
            new FunctionSettingsRepository(TestPg.dataSource(), Optional.of(ENCRYPTION), REFS);
    private static final UnitOfWork uow = new UnitOfWork(TestPg.dataSource(), new PlatformSink(Json.MAPPER));
    private static final DSLContext DB = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, "usr_anchor_" + RUN, Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};

    private static TestHttp http;
    private static String address;

    @BeforeAll
    static void start() {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var ds = TestPg.dataSource();
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            FunctionApi.register(routes, new FunctionApi.State(functions, applications, new ClientRepository(ds), uow,
                    new FunctionVersionRepository(ds), new FunctionHostRepository(ds), new ClientPolicyRepository(ds),
                    FunctionLimits.defaults(), new Signatures.Off(), TriggerSync.none(), new TriggerObjectRepository(ds),
                    new SubscriptionRepository(ds), new DispatchPoolRepository(ds), new ScheduledJobRepository(ds),
                    settings, Optional.of(ENCRYPTION), Optional.empty()));
        });
        Application a = Application.create(ApplicationType.APPLICATION, APP, "Function secret references");
        uow.inTransaction(tx -> {
            applications.persist(a, tx.dbTx());
            return null;
        });
        var r = http.post("/api/functions",
                "{\"applicationCode\":\"" + APP + "\",\"serviceName\":\"svc\",\"name\":\"fn\",\"runtime\":\"jvm\"}", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        address = APP + ".svc.fn";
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

    private static HttpResponse<String> put(String key, String value) {
        return http.put("/api/functions/" + address + "/secrets/" + key, "{\"value\":\"" + value + "\"}", ANCHOR);
    }

    private static String functionId() {
        return functions.findByAddress(FunctionAddress.parse(address)).orElseThrow().id();
    }

    private static String stored(String key) {
        return DB.select(FN_SECRETS.VALUE_REF).from(FN_SECRETS)
                .where(FN_SECRETS.FUNCTION_ID.eq(functionId()).and(FN_SECRETS.KEY.eq(key))).fetchOne(FN_SECRETS.VALUE_REF);
    }

    @Test
    void anUnsupportedSchemeOrAReferenceOutsideTheAllowListIsRefusedAndNothingIsStored() {
        for (String v : List.of("gcp-sm://p/s", "vault://x#y", "env://HOME")) {
            var r = put("UNSUPPORTED", v);
            assertThat(r.statusCode()).as(v).isEqualTo(400);
            assertThat(json(r).get("error").asText()).isEqualTo("SECRET_REFERENCE_UNSUPPORTED");
        }
        // Refused by the pre-check (no application could be admitted), and by the owner-exact
        // check once the function is loaded (another application's path, a sibling name).
        for (String v : List.of("aws-sm://other/db", "aws-sm://prod/" + OTHER_APP + "/db", "aws-sm://prod/" + APP + "-admin/x")) {
            var r = put("STOLEN", v);
            assertThat(r.statusCode()).as(v).isEqualTo(400);
            assertThat(json(r).get("error").asText()).as(v).isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
        }
        assertThat(stored("UNSUPPORTED")).isNull();
        assertThat(stored("STOLEN")).as("a refused write stores nothing").isNull();
    }

    /// The pre-check runs in validate, before the function is loaded: a reference no
    /// application could be admitted for is refused even for an address that names no function.
    @Test
    void aRefusalInValidateComesBeforeTheFunctionIsLoaded() {
        var r = http.put("/api/functions/" + APP + ".svc.nosuchfn/secrets/K", "{\"value\":\"aws-sm://other/db\"}", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(json(r).get("error").asText()).isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
        var unsupported = http.put("/api/functions/" + APP + ".svc.nosuchfn/secrets/K", "{\"value\":\"env://HOME\"}", ANCHOR);
        assertThat(json(unsupported).get("error").asText()).isEqualTo("SECRET_REFERENCE_UNSUPPORTED");
        assertThat(http.put("/api/functions/" + APP + ".svc.nosuchfn/secrets/K", "{\"value\":\"aws-sm://prod/" + APP + "/x\"}",
                ANCHOR).statusCode()).as("an admissible reference reaches the lookup").isEqualTo(404);
    }

    @Test
    void anAllowedReferenceIsStoredVerbatimAndListedAsTheReference() {
        String ref = "aws-sm://prod/" + APP + "/stripe#key";
        assertThat(put("STRIPE", ref).statusCode()).isEqualTo(204);
        assertThat(put("PLAIN", "an-ordinary-secret").statusCode()).isEqualTo(204);
        assertThat(stored("STRIPE")).as("a reference is stored verbatim, never sealed").isEqualTo(ref);
        assertThat(stored("PLAIN")).startsWith("encrypted:");

        var list = http.get("/api/functions/" + address + "/secrets", ANCHOR);
        assertThat(list.statusCode()).isEqualTo(200);
        JsonNode keys = json(list).get("keys");
        JsonNode stripe = null;
        JsonNode plain = null;
        for (JsonNode k : keys) {
            if (k.get("key").asText().equals("STRIPE")) stripe = k;
            if (k.get("key").asText().equals("PLAIN")) plain = k;
        }
        assertThat(stripe).isNotNull();
        assertThat(stripe.get("reference").asText()).as("a reference is shown").isEqualTo(ref);
        assertThat(plain).isNotNull();
        assertThat(plain.has("reference")).as("an ordinary secret shows nothing").isFalse();
        assertThat(list.body()).doesNotContain("an-ordinary-secret");
    }
}
