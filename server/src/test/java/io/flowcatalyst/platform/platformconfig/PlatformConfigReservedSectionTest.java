package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.platform.platformconfig.api.PlatformConfigApi;
import io.flowcatalyst.platform.platformconfig.operations.DeleteProperty;
import io.flowcatalyst.platform.platformconfig.operations.DeletePropertyCommand;
import io.flowcatalyst.platform.platformconfig.operations.SetProperty;
import io.flowcatalyst.platform.platformconfig.operations.SetPropertyCommand;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.APP_PLATFORM_CONFIGS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The reserved section `ingest`, which holds the per-environment settings of
/// ingestions (`docs/spec/platformconfig.md` §1.3; Go `reserved_test.go`,
/// `operations/ops_pg_test.go` `TestSetAndDeleteProperty_RefuseTheReservedSection`,
/// `service_pg_test.go` `TestServiceReads_HideReservedValueFromWhoCannotUpdateIngestions`):
/// the generic writes refuse it, and its value is shown only to a caller who
/// can update ingestions.
class PlatformConfigReservedSectionTest {

    private static final String RUN = ConfigFixtures.run();
    private static final String APP = "pcres" + RUN;
    private static final PlatformConfigRules RULES = ConfigFixtures.rules(Optional.of(ConfigFixtures.freshKey()));
    private static final String UPDATE = "platform:ingestion:ingestion:update";
    private static TestHttp http;

    @BeforeAll
    static void start() {
        ConfigFixtures.application(APP);
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            PlatformConfigApi.register(routes, new PlatformConfigApi.State(RULES, ConfigFixtures.UOW));
        });
        // The entry, as an ingestion writes it, and a value of another section.
        for (String[] row : new String[][] {{"ingest", "{\"username\":\"feed\"}"}, {"other", "plain-value"}}) {
            ConfigFixtures.DB.insertInto(APP_PLATFORM_CONFIGS).set(APP_PLATFORM_CONFIGS.ID, EntityType.PLATFORM_CONFIG.generate())
                    .set(APP_PLATFORM_CONFIGS.APPLICATION_CODE, APP).set(APP_PLATFORM_CONFIGS.SECTION, row[0])
                    .set(APP_PLATFORM_CONFIGS.PROPERTY, "key").set(APP_PLATFORM_CONFIGS.SCOPE, "GLOBAL")
                    .set(APP_PLATFORM_CONFIGS.VALUE_TYPE, "PLAIN").set(APP_PLATFORM_CONFIGS.VALUE, row[1]).execute();
        }
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    private static String[] who(String... perms) {
        return new String[] {Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(), Authenticator.TEST_SCOPE, "ANCHOR",
                Authenticator.TEST_PERMISSIONS, String.join(",", perms)};
    }

    private static JsonNode json(String body) {
        return Json.MAPPER.readTree(body);
    }

    /// Go `TestRequireWritableSection`: `ingest` in any case and padded is
    /// reserved, as Go's `strings.EqualFold` compares it; other sections are not.
    @Test
    void requireWritableSection() {
        for (String ok : List.of("secrets", "ingestion", "", "ingestX", "İngest", "ıngest")) {
            PlatformConfigRules.requireWritableSection(ok);
        }
        for (String section : List.of("ingest", "INGEST", "  ingest ", " Ingest ", "ingeſt")) {
            assertThatThrownBy(() -> PlatformConfigRules.requireWritableSection(section)).as(section)
                    .isInstanceOfSatisfying(UseCaseException.class, e -> {
                        assertThat(e.error()).isInstanceOf(UseCaseError.Validation.class);
                        assertThat(e.error().code()).isEqualTo("CONFIG_SECTION_RESERVED");
                        assertThat(e.error().message()).isEqualTo("section 'ingest' holds ingestion settings, which are changed on the "
                                + "ingestion (PUT /api/ingestions/{id}/config), not here");
                    });
        }
    }

    /// Go `TestSetAndDeleteProperty_RefuseTheReservedSection`: the operations
    /// every generic write surface runs refuse it, whatever the caller holds,
    /// and write nothing; any other section is as before.
    @Test
    void setAndDeletePropertyRefuseTheReservedSection() {
        var admin = ConfigFixtures.superAdmin();
        for (String section : List.of("ingest", " Ingest ")) {
            var set = new SetPropertyCommand(APP, section, "mix-positions", "{\"a\":1}", null, null, null, null);
            assertThatThrownBy(() -> Auth.runAs(admin, () -> SetProperty.of(RULES).run(ConfigFixtures.UOW, set, ExecutionContext.of(admin.principalId()))))
                    .isInstanceOfSatisfying(UseCaseException.class, e -> assertThat(e.error().code()).isEqualTo("CONFIG_SECTION_RESERVED"));
            var del = new DeletePropertyCommand(APP, section, "key", null, null);
            assertThatThrownBy(() -> Auth.runAs(admin, () -> DeleteProperty.of(RULES).run(ConfigFixtures.UOW, del, ExecutionContext.of(admin.principalId()))))
                    .isInstanceOfSatisfying(UseCaseException.class, e -> assertThat(e.error().code()).isEqualTo("CONFIG_SECTION_RESERVED"));
        }
        assertThat(RULES.configs().findByCoordinate(ConfigCoordinate.global(APP, "ingest", "mix-positions"))).as("nothing was written").isEmpty();
        assertThat(RULES.configs().findByCoordinate(ConfigCoordinate.global(APP, "ingest", "key"))).as("nothing was deleted").isPresent();
        Auth.runAs(admin, () -> SetProperty.of(RULES).run(ConfigFixtures.UOW,
                new SetPropertyCommand(APP, "ingestion", "x", "1", null, null, null, null), ExecutionContext.of(admin.principalId())));

        // And over HTTP.
        var r = http.put("/api/config/" + APP + "/ingest/key", "{\"value\":\"{}\"}", who("platform:*:*:*"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(json(r.body()).get("error").asString()).isEqualTo("CONFIG_SECTION_RESERVED");
        r = http.delete("/api/config/" + APP + "/ingest/key", who("platform:*:*:*"));
        assertThat(r.statusCode()).as("not treated as done: " + r.body()).isEqualTo(400);
        assertThat(RULES.configs().findByCoordinate(ConfigCoordinate.global(APP, "ingest", "key"))).isPresent();
    }

    /// Go `TestServiceReads_HideReservedValueFromWhoCannotUpdateIngestions`:
    /// the list and the get show an entry's value only to a caller who can
    /// update ingestions; other sections and that caller's reads are unchanged.
    @Test
    void readsHideTheReservedValueFromWhoCannotUpdateIngestions() {
        String[] viewer = who("platform:admin:config:view");
        String[] editor = who("platform:admin:config:view", UPDATE);
        JsonNode rows = json(http.get("/api/platform-config/" + APP, viewer).body()).get("items");
        assertThat(valueOf(rows, "ingest")).isEqualTo("***");
        assertThat(valueOf(rows, "other")).isEqualTo("plain-value");
        assertThat(json(http.get("/api/config/" + APP + "/ingest/key", viewer).body()).get("value").asString()).isEqualTo("***");

        rows = json(http.get("/api/platform-config/" + APP, editor).body()).get("items");
        assertThat(valueOf(rows, "ingest")).isEqualTo("{\"username\":\"feed\"}");
        assertThat(json(http.get("/api/config/" + APP + "/ingest/key", editor).body()).get("value").asString()).isEqualTo("{\"username\":\"feed\"}");
    }

    private static String valueOf(JsonNode rows, String section) {
        for (JsonNode row : rows) {
            if (row.get("section").asString().equals(section)) return row.get("value").asString();
        }
        throw new AssertionError("no row of " + section);
    }
}
