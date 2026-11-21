package io.flowcatalyst.platform.platformconfig.operations;

import tools.jackson.databind.JsonNode;
import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.ConfigFixtures;
import io.flowcatalyst.platform.platformconfig.ConfigScope;
import io.flowcatalyst.platform.platformconfig.ConfigValueType;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository.SecretRead;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.platformconfig.operations.PlatformConfigEvents.PropertySet;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.DomainEvent;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.testpg.TestPg;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The platform-config use cases against the embedded Postgres
/// (`docs/spec/platformconfig.md` §2, §3, §5, §9): validation, the authorize phase
/// ([PlatformConfigRules#authorizeSet]), persistence (upsert-by-natural-key, a `SECRET`
/// sealed at rest), the delete use case, and the envelope's guarantee that a write lands
/// together with its `msg_events` and `aud_logs` rows. The access-grant aggregate is
/// withdrawn (`config-permissions.md` §A.3) — permissions always come from roles.
///
/// The fixture never truncates, so every test owns its rows: application
/// codes are namespaced by a per-JVM suffix, and each is created as an application
/// (a value for a code that names no application is refused).
@SuppressWarnings("deprecation")
class PlatformConfigOperationsTest {

    private static final DataSource DS = TestPg.dataSource();
    private static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    private static final Encryption KEY = ConfigFixtures.freshKey();
    private static final PlatformConfigRules rules = ConfigFixtures.rules(Optional.of(KEY));
    private static final PlatformConfigRepository configs = rules.configs();
    private static final UnitOfWork uow = ConfigFixtures.UOW;

    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
    private static final String PRINCIPAL = EntityType.PRINCIPAL.generate();
    /// Holds `CONFIG_MANAGE` (the seeded `platform:admin` shape, `config-permissions.md` §A.4) at
    /// anchor tier with all-applications access — the fixture's "may write anything" principal.
    private static final AuthContext MANAGER = new AuthContext(PRINCIPAL, Scope.ANCHOR, "manager@x.io",
            List.of("*"), List.of(), List.of(), true, List.of("platform:admin:config:manage"));
    private static final ExecutionContext EC = ExecutionContext.of(PRINCIPAL);

    // ── Fixture ────────────────────────────────────────────────────────────

    private static <C, E extends DomainEvent> E runAsManager(Operation<C, E> op, C cmd) {
        return Auth.runAs(MANAGER, () -> op.run(uow, cmd, EC));
    }

    /// A CLIENT-scoped principal of client `cli_<run>` holding exactly `permissions`.
    private static AuthContext clientWithPermissions(String... permissions) {
        return new AuthContext(EntityType.PRINCIPAL.generate(), Scope.CLIENT, "c@x.io", List.of("cli_" + RUN),
                List.of(), List.of(), true, List.of(permissions));
    }

    private static <C, E extends DomainEvent> E runAs(AuthContext ac, Operation<C, E> op, C cmd) {
        return Auth.runAs(ac, () -> op.run(uow, cmd, ExecutionContext.of(ac.principalId())));
    }

    /// A per-run application code, created as an application.
    private static String app(String tag) {
        String code = tag + RUN;
        ConfigFixtures.application(code);
        return code;
    }

    private static SetPropertyCommand set(String app, String section, String property, String value) {
        return new SetPropertyCommand(app, section, property, value, null, null, null);
    }

    private static SetPropertyCommand secret(String app, String section, String property, String value) {
        return new SetPropertyCommand(app, section, property, value, "SECRET", null, null);
    }

    private static PropertySet setAsManager(SetPropertyCommand cmd) {
        return runAsManager(SetProperty.of(rules), cmd);
    }

    private static PlatformConfig reload(String id) {
        return configs.findById(id).orElseThrow(() -> new AssertionError("config " + id + " not found"));
    }

    private static String plaintextOf(String id) {
        return switch (configs.readSecret(reload(id))) {
            case SecretRead.Plaintext(var value, _) -> value;
            case SecretRead.NoKey() -> throw new AssertionError("no key");
            case SecretRead.Unreadable(var reason) -> throw new AssertionError("unreadable: " + reason);
        };
    }

    private static void assertUseCaseError(ThrowingCallable call, Class<? extends UseCaseError> kind, String code) {
        assertThatThrownBy(call)
                .isInstanceOf(UseCaseException.class)
                .extracting(t -> ((UseCaseException) t).error())
                .satisfies(err -> {
                    assertThat(err).as("error kind").isInstanceOf(kind);
                    assertThat(err.code()).as("error code").isEqualTo(code);
                });
    }

    private static JsonNode json(String s) {
        try {
            return Json.MAPPER.readTree(s);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /// `msg_events` rows of one type on the aggregate's subject.
    private static Result<Record> eventsFor(String id, String type) {
        return DB.fetch("SELECT type, subject, source, message_group, data::text AS data, deduplication_id FROM msg_events WHERE subject = ? AND type = ?",
                PlatformConfigEvents.subjectFor(id), type);
    }

    /// `aud_logs` rows for one aggregate and command.
    private static Result<Record> auditsFor(String id, String operation) {
        return DB.fetch("SELECT entity_type, entity_id, operation, operation_json::text AS operation_json, principal_id FROM aud_logs WHERE entity_id = ? AND operation = ?",
                id, operation);
    }

    // ── SetProperty ────────────────────────────────────────────────────────

    @Test
    void setWritesTheRowTheEventAndTheAuditTogether() {
        String app = app("pcset");
        var ev = setAsManager(new SetPropertyCommand(app, "smtp", "host", "mail.example.com", null, "SMTP relay host", null));

        assertThat(ev.configId()).startsWith("pcf_");
        assertThat(ev.applicationCode()).isEqualTo(app);
        assertThat(ev.section()).isEqualTo("smtp");
        assertThat(ev.property()).isEqualTo("host");
        assertThat(ev.eventType()).isEqualTo(PlatformConfigEvents.PROPERTY_SET);
        assertThat(ev.source()).isEqualTo(PlatformConfigEvents.SOURCE);
        assertThat(ev.subject()).isEqualTo(PlatformConfigEvents.subjectFor(ev.configId()));
        assertThat(ev.messageGroup()).isEqualTo(PlatformConfigEvents.messageGroupFor(ev.configId()));

        var got = reload(ev.configId());
        assertThat(got.value()).isEqualTo("mail.example.com");
        assertThat(got.scope()).as("no clientId → GLOBAL").isEqualTo(ConfigScope.GLOBAL);
        assertThat(got.clientId()).isNull();
        assertThat(got.valueType()).as("defaults to PLAIN").isEqualTo(ConfigValueType.PLAIN);
        assertThat(got.description()).isEqualTo("SMTP relay host");
        assertThat(configs.findByCoordinate(ConfigCoordinate.global(app, "smtp", "host"))).contains(got);

        var events = eventsFor(ev.configId(), PlatformConfigEvents.PROPERTY_SET);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().get("source")).isEqualTo(PlatformConfigEvents.SOURCE);
        assertThat(events.getFirst().get("message_group")).isEqualTo(PlatformConfigEvents.messageGroupFor(ev.configId()));
        assertThat(events.getFirst().get("deduplication_id")).isEqualTo(PlatformConfigEvents.PROPERTY_SET + "-" + ev.eventId());
        var data = json(events.getFirst().get("data", String.class));
        assertThat(data.get("configId").asText()).isEqualTo(ev.configId());
        assertThat(data.get("applicationCode").asText()).isEqualTo(app);
        assertThat(data.get("section").asText()).isEqualTo("smtp");
        assertThat(data.get("property").asText()).isEqualTo("host");
        assertThat(data.has("value")).as("the payload never carries the value").isFalse();

        var audits = auditsFor(ev.configId(), "SetPropertyCommand");
        assertThat(audits).hasSize(1);
        assertThat(audits.getFirst().get("entity_type")).isEqualTo("Platformconfig");
        assertThat(audits.getFirst().get("principal_id")).isEqualTo(PRINCIPAL);
        var opJson = json(audits.getFirst().get("operation_json", String.class));
        assertThat(opJson.get("applicationCode").asText()).isEqualTo(app);
        // docs/spec/audit-redaction.md: no valueType means "keep the current type", which may be
        // SECRET, so the value is masked unless the command says PLAIN explicitly (an explicit
        // PLAIN value is still recorded — PlatformConfigApiTest pins that).
        assertThat(opJson.get("value").asText()).isEqualTo("***");
    }

    /// A second set on the same coordinate updates the row in place; a SECRET is stored sealed
    /// and its plaintext changes with each set (Go `TestSetProperty_Upsert_OverwriteExisting`).
    @Test
    void setOnAnExistingCoordinateUpdatesInPlace() {
        String app = app("pcupsert");
        var first = setAsManager(set(app, "smtp", "password", "hunter2"));
        var second = setAsManager(new SetPropertyCommand(app, "smtp", "password", "correct-horse", "SECRET", null, null));
        assertThat(second.configId()).as("upsert reuses the row's id").isEqualTo(first.configId());

        var got = reload(first.configId());
        assertThat(got.valueType()).isEqualTo(ConfigValueType.SECRET);
        assertThat(got.value()).as("stored sealed").startsWith(PlatformConfig.ENCRYPTED_PREFIX).doesNotContain("correct-horse");
        assertThat(plaintextOf(first.configId())).isEqualTo("correct-horse");

        var third = setAsManager(set(app, "smtp", "password", "again"));
        assertThat(third.configId()).isEqualTo(first.configId());
        assertThat(reload(first.configId()).valueType()).as("absent valueType keeps SECRET").isEqualTo(ConfigValueType.SECRET);
        assertThat(plaintextOf(first.configId())).as("a kept SECRET is sealed again").isEqualTo("again");
        assertThat(eventsFor(first.configId(), PlatformConfigEvents.PROPERTY_SET)).hasSize(3);
    }

    @Test
    void setForAClientIsASeparateClientScopedCoordinate() {
        String app = app("pcclient");
        var global = setAsManager(set(app, "ui", "colour", "blue"));
        var client = setAsManager(new SetPropertyCommand(app, "ui", "colour", "red", null, null, "cli_" + RUN));
        assertThat(client.configId()).isNotEqualTo(global.configId());

        var got = reload(client.configId());
        assertThat(got.scope()).isEqualTo(ConfigScope.CLIENT);
        assertThat(got.clientId()).isEqualTo("cli_" + RUN);
        assertThat(configs.findByCoordinate(ConfigCoordinate.global(app, "ui", "colour")).map(PlatformConfig::value)).contains("blue");
        assertThat(configs.findByCoordinate(ConfigCoordinate.of(app, "ui", "colour", "cli_" + RUN)).map(PlatformConfig::value)).contains("red");
        assertThat(configs.findByApplication(app)).extracting(PlatformConfig::id).containsExactlyInAnyOrder(global.configId(), client.configId());
    }

    /// Owner ruling 2026-09-06 #19 (X-06 at the wire): an unknown valueType is refused before anything is read or written.
    @Test
    void unknownValueTypeIsRefused() {
        String app = app("pcbanana");
        assertUseCaseError(() -> setAsManager(new SetPropertyCommand(app, "s", "p", "v", "BANANA", null, null)),
                UseCaseError.Validation.class, "INVALID_VALUE_TYPE");
        assertThat(configs.findByCoordinate(ConfigCoordinate.global(app, "s", "p"))).isEmpty();
    }

    static Stream<Arguments> malformedSetCommands() {
        return Stream.of(
                Arguments.of("missing applicationCode", new SetPropertyCommand(null, "s", "p", "v", null, null, null), "applicationCode is required"),
                Arguments.of("blank applicationCode", new SetPropertyCommand("  ", "s", "p", "v", null, null, null), "applicationCode is required"),
                Arguments.of("missing section", new SetPropertyCommand("a", null, "p", "v", null, null, null), "section is required"),
                Arguments.of("missing property", new SetPropertyCommand("a", "s", "", "v", null, null, null), "property is required"),
                Arguments.of("missing value", new SetPropertyCommand("a", "s", "p", null, null, null, null), "value is required"));
    }

    @ParameterizedTest(name = "{0} → FIELD_REQUIRED")
    @MethodSource("malformedSetCommands")
    void setRejectsAMalformedCommand(String label, SetPropertyCommand cmd, String message) {
        assertUseCaseError(() -> setAsManager(cmd), UseCaseError.Validation.class, "FIELD_REQUIRED");
        assertThatThrownBy(() -> setAsManager(cmd)).hasMessageContaining(message);
    }

    @Test
    void setAcceptsAnEmptyValue() {
        var ev = setAsManager(set(app("pcempty"), "s", "p", ""));
        assertThat(reload(ev.configId()).value()).isEmpty();
    }

    /// The use case's authorization: `CONFIG_MANAGE` gates the write, checked in the authorize
    /// phase — never scope, never a per-application grant. `CONFIG_VIEW` alone, no permission at
    /// all, and no principal are all refused before anything is written. Below anchor tier a
    /// `CONFIG_MANAGE` holder writes its own client's value, never the application-wide value
    /// nor another client's (Go ebdf116c's reach; spec §3.3). Mutants: the anchor test dropped
    /// from the global write rule; the client reach dropped.
    @Test
    void setRequiresConfigManageAndTheClientReach() {
        String app = app("pcauthz");

        assertUseCaseError(() -> runAs(clientWithPermissions(), SetProperty.of(rules), set(app, "s", "noperm", "x")),
                UseCaseError.Authorization.class, "PERMISSION_REQUIRED");
        assertUseCaseError(() -> runAs(clientWithPermissions("platform:admin:config:view"), SetProperty.of(rules), set(app, "s", "viewonly", "x")),
                UseCaseError.Authorization.class, "PERMISSION_REQUIRED");
        assertThatThrownBy(() -> runAs(clientWithPermissions("platform:admin:config:view"), SetProperty.of(rules), set(app, "s", "viewonly", "x")))
                .hasMessageContaining("platform:admin:config:manage");
        assertUseCaseError(() -> SetProperty.of(rules).run(uow, set(app, "s", "anon", "x"), ExecutionContext.of(null)),
                UseCaseError.Authorization.class, "UNAUTHENTICATED");
        var manager = clientWithPermissions("platform:admin:config:manage");
        assertUseCaseError(() -> runAs(manager, SetProperty.of(rules), set(app, "s", "global", "x")),
                UseCaseError.Authorization.class, "FORBIDDEN");
        assertUseCaseError(() -> runAs(manager, SetProperty.of(rules),
                        new SetPropertyCommand(app, "s", "theirs", "x", null, null, "cli_other" + RUN)),
                UseCaseError.Authorization.class, "FORBIDDEN");
        assertThat(configs.findByApplication(app)).isEmpty();

        var ev = runAs(manager, SetProperty.of(rules), new SetPropertyCommand(app, "s", "granted", "x", null, null, "cli_" + RUN));
        assertThat(reload(ev.configId()).value()).isEqualTo("x");
    }

    /// Go `TestSetProperty_AnchorNeedsConfigUpdate`: anchor scope is reach, not authority; an
    /// application-bound service account with the application-service permission writes its own
    /// application's value, never another's, and the permission does not reach every application.
    @Test
    void anAnchorNeedsManageAndAServiceAccountTheApplicationServicePermission() {
        String app = app("pcgate");
        String appId = ConfigFixtures.application(app);
        String other = app("pcgateother");
        var cmd = set(app, "s", "p", "v");
        for (var perms : List.of(List.<String>of(), List.of("platform:admin:config:view"))) {
            assertThatThrownBy(() -> runAs(ConfigFixtures.anchor(perms.toArray(String[]::new)), SetProperty.of(rules), cmd))
                    .as(perms.toString()).hasMessageContaining("permission required");
        }
        runAs(ConfigFixtures.anchor("platform:admin:config:manage"), SetProperty.of(rules), cmd);

        String prn = ConfigFixtures.serviceAccountPrincipal(appId, List.of());
        var sa = ConfigFixtures.serviceAccount(prn, List.of(appId), "platform:application-service:config:manage");
        runAs(sa, SetProperty.of(rules), set(app, "s", "by-sa", "v"));
        assertThat(configs.findByCoordinate(ConfigCoordinate.global(app, "s", "by-sa"))).isPresent();
        assertUseCaseError(() -> runAs(sa, SetProperty.of(rules), set(other, "s", "p", "v")),
                UseCaseError.Authorization.class, "FORBIDDEN");
        assertUseCaseError(() -> runAs(ConfigFixtures.anchor("platform:application-service:config:manage"), SetProperty.of(rules), cmd),
                UseCaseError.Authorization.class, "PERMISSION_REQUIRED");
    }

    /// Go `TestSetProperty_RefusesAnUnknownApplication`: no value waits for a future application
    /// with that code. Mutant: `requireApplication` removed.
    @Test
    void aValueForAnUnknownApplicationIsRefused() {
        String app = "pcnosuchapp" + RUN;
        assertUseCaseError(() -> setAsManager(set(app, "s", "p", "v")), UseCaseError.NotFound.class, "Application_NOT_FOUND");
        assertThat(configs.findByApplication(app)).isEmpty();
    }

    // ── SECRET values (spec §1.2, §5) ──────────────────────────────────────

    /// Go `TestSecret_StoredEncrypted_RevealedOnlyThroughRevealValue`: the column holds the marker
    /// and a sealed value, never the plaintext; the key opens it, another key does not. Mutant:
    /// `storedValue` returns the plaintext.
    @Test
    void aSecretIsStoredSealedAndOnlyItsKeyOpensIt() {
        String app = app("pcsecret");
        var ev = setAsManager(secret(app, "sftp", "password", "s3cr3t-pw"));
        String raw = ConfigFixtures.storedValue(ev.configId());
        assertThat(raw).startsWith("encrypted:").doesNotContain("s3cr3t-pw");
        assertThat(plaintextOf(ev.configId())).isEqualTo("s3cr3t-pw");
        var other = new PlatformConfigRepository(DS, Optional.of(ConfigFixtures.freshKey()));
        assertThat(other.readSecret(reload(ev.configId()))).isInstanceOf(SecretRead.Unreadable.class);
    }

    /// Go `TestSecret_NoKey_FailsClosedInsteadOfStoringPlaintext`: no key, no SECRET written
    /// (`ENCRYPTION_NOT_CONFIGURED`), and nothing in the table; a PLAIN value still is.
    /// Mutant: the `storesSecrets()` refusal removed (the repository's last line then throws
    /// instead, so the error code is what pins it).
    @Test
    void withoutAKeyASecretIsRefusedNeverStoredInPlaintext() {
        String app = app("pcnokey");
        var noKey = ConfigFixtures.rules(Optional.empty());
        assertUseCaseError(() -> Auth.runAs(MANAGER, () -> SetProperty.of(noKey).run(uow, secret(app, "s", "p", "v"), EC)),
                UseCaseError.Validation.class, "ENCRYPTION_NOT_CONFIGURED");
        assertThat(configs.findByApplication(app)).as("nothing was written").isEmpty();
        Auth.runAs(MANAGER, () -> SetProperty.of(noKey).run(uow, set(app, "s", "plain", "v"), EC));
        assertThat(configs.findByCoordinate(ConfigCoordinate.global(app, "s", "plain")).map(PlatformConfig::value)).contains("v");
    }

    /// Go `TestSetProperty_RefusesTheMaskAsASecret`: the mask written back is refused whether the
    /// type is named or kept; so is an empty secret; the stored secret is unchanged. Mutants: the
    /// named-type check removed (the kept-type check in execute still catches it — so both cases
    /// are asserted); the kept-type check removed.
    @Test
    void theMaskAndAnEmptyValueAreRefusedAsASecret() {
        String app = app("pcmask");
        var ev = setAsManager(secret(app, "secrets", "api-key", "v-global"));
        assertUseCaseError(() -> setAsManager(secret(app, "secrets", "api-key", "***")),
                UseCaseError.Validation.class, "SECRET_VALUE_MASKED");
        assertUseCaseError(() -> setAsManager(set(app, "secrets", "api-key", " *** ")),
                UseCaseError.Validation.class, "SECRET_VALUE_MASKED");
        assertUseCaseError(() -> setAsManager(secret(app, "secrets", "api-key", "")),
                UseCaseError.Validation.class, "SECRET_VALUE_REQUIRED");
        assertUseCaseError(() -> setAsManager(set(app, "secrets", "api-key", "")),
                UseCaseError.Validation.class, "SECRET_VALUE_REQUIRED");
        assertThat(plaintextOf(ev.configId())).isEqualTo("v-global");
        // A PLAIN value may be "***" — it is not a secret.
        var plain = setAsManager(new SetPropertyCommand(app, "ui", "stars", "***", "PLAIN", null, null));
        assertThat(reload(plain.configId()).value()).isEqualTo("***");
    }

    // ── DeleteProperty ─────────────────────────────────────────────────────

    /// Go `TestDelete_IsAuditedWithAnEvent`: deleting is a use case — the row goes, one
    /// `DeletePropertyCommand` audit row (with the service account's on-behalf-of and the
    /// client), one `property-deleted` event. Mutant: the event's clientId dropped.
    @Test
    void deleteIsAnAuditedUseCaseWithAnEvent() {
        String app = app("pcdel");
        var ev = setAsManager(new SetPropertyCommand(app, "secrets", "api-key", "v", "SECRET", null, "cli_" + RUN));
        var cmd = new DeletePropertyCommand(app, "secrets", "api-key", "cli_" + RUN, "alice@example.com");
        var deleted = runAsManager(DeleteProperty.of(rules), cmd);
        assertThat(deleted.configId()).isEqualTo(ev.configId());
        assertThat(configs.findById(ev.configId())).isEmpty();

        var audits = auditsFor(ev.configId(), "DeletePropertyCommand");
        assertThat(audits).hasSize(1);
        var opJson = json(audits.getFirst().get("operation_json", String.class));
        assertThat(opJson.get("onBehalfOf").asText()).isEqualTo("alice@example.com");
        assertThat(opJson.get("clientId").asText()).isEqualTo("cli_" + RUN);
        assertThat(audits.getFirst().get("principal_id")).isEqualTo(PRINCIPAL);

        var events = eventsFor(ev.configId(), PlatformConfigEvents.PROPERTY_DELETED);
        assertThat(events).hasSize(1);
        var data = json(events.getFirst().get("data", String.class));
        assertThat(data.get("configId").asText()).isEqualTo(ev.configId());
        assertThat(data.get("clientId").asText()).isEqualTo("cli_" + RUN);
        assertThat(data.has("value")).isFalse();

        assertUseCaseError(() -> runAsManager(DeleteProperty.of(rules), cmd), UseCaseError.NotFound.class, "Config_NOT_FOUND");
    }

    /// The delete's authorize phase is the whole write rule. Mutant: authorize phase made public.
    @Test
    void deleteRequiresManageAndTheClientReach() {
        String app = app("pcdelauthz");
        setAsManager(set(app, "s", "p", "v"));
        var cmd = new DeletePropertyCommand(app, "s", "p", null, null);
        assertUseCaseError(() -> runAs(clientWithPermissions("platform:admin:config:view"), DeleteProperty.of(rules), cmd),
                UseCaseError.Authorization.class, "PERMISSION_REQUIRED");
        assertUseCaseError(() -> runAs(clientWithPermissions("platform:admin:config:manage"), DeleteProperty.of(rules), cmd),
                UseCaseError.Authorization.class, "FORBIDDEN");
        assertThat(configs.findByCoordinate(ConfigCoordinate.global(app, "s", "p"))).isPresent();
    }
}
