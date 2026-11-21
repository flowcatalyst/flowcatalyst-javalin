package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.platform.platformconfig.operations.DeleteProperty;
import io.flowcatalyst.platform.platformconfig.operations.DeletePropertyCommand;
import io.flowcatalyst.platform.platformconfig.operations.SetProperty;
import io.flowcatalyst.platform.platformconfig.operations.SetPropertyCommand;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.DB;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.UOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Client confinement and the audited reveal, end to end through the rules and the use
/// cases (Go `confinement_pg_test.go`, `service_pg_test.go`). One application per test
/// with three clients, enabled for two (a, b) and disabled for one (c); a service account
/// bound to it with no explicit clients, one with client c explicitly; a SECRET value for
/// each client and a global one.
class PlatformConfigConfinementTest {

    private static final List<String> APP_SVC = List.of("platform:application-service:config:view",
            "platform:application-service:config:manage", "platform:application-service:config:reveal");

    private record Fixture(PlatformConfigRules rules, String app, String appId, String a, String b, String c,
                           String aIdent, AuthContext saApp, AuthContext saExplicit) {

        void set(AuthContext ac, String clientId, String value) {
            Auth.runAs(ac, () -> SetProperty.of(rules).run(UOW,
                    new SetPropertyCommand(app, "settings", "colour", value, "PLAIN", null, clientId),
                    ExecutionContext.of(ac.principalId())));
        }

        void delete(AuthContext ac, String section, String clientId) {
            Auth.runAs(ac, () -> DeleteProperty.of(rules).run(UOW,
                    new DeletePropertyCommand(app, section, section.equals("secrets") ? "api-key" : "colour", clientId, null),
                    ExecutionContext.of(ac.principalId())));
        }
    }

    private static Fixture fixture(String tag) {
        String run = ConfigFixtures.run();
        String app = tag + run;
        String appId = ConfigFixtures.application(app);
        var rules = ConfigFixtures.rules(Optional.of(ConfigFixtures.freshKey()));
        String[] ids = new String[3];
        boolean[] enabled = {true, true, false};
        for (int i = 0; i < 3; i++) {
            ids[i] = ConfigFixtures.client(app + "-" + (char) ('a' + i));
            ConfigFixtures.clientConfig(appId, ids[i], enabled[i]);
        }
        var saApp = ConfigFixtures.serviceAccount(ConfigFixtures.serviceAccountPrincipal(appId, List.of()), List.of(appId),
                APP_SVC.toArray(String[]::new));
        var saExplicit = ConfigFixtures.serviceAccount(ConfigFixtures.serviceAccountPrincipal(appId, List.of(ids[2])),
                List.of(appId), APP_SVC.toArray(String[]::new));
        var f = new Fixture(rules, app, appId, ids[0], ids[1], ids[2], app + "-a", saApp, saExplicit);
        var admin = ConfigFixtures.superAdmin();
        for (String cid : new String[]{null, ids[0], ids[1], ids[2]}) {
            Auth.runAs(admin, () -> SetProperty.of(rules).run(UOW,
                    new SetPropertyCommand(app, "secrets", "api-key", "v-" + (cid == null ? "global" : cid), "SECRET", null, cid),
                    ExecutionContext.of(admin.principalId())));
        }
        return f;
    }

    private static List<String> listedClients(List<PlatformConfig> rows) {
        var out = new ArrayList<String>();
        for (var r : rows) out.add(r.clientId() == null ? "global" : r.clientId());
        return out;
    }

    private static String code(ThrowingCallable call) {
        try {
            call.call();
            return "OK";
        } catch (UseCaseException e) {
            return e.error().code();
        } catch (Throwable t) {
            throw new AssertionError(t);
        }
    }

    private static AuthContext revealer() {
        return ConfigFixtures.anchor("platform:admin:config:reveal", "platform:admin:config:view", "platform:admin:config:manage");
    }

    private static int revealAudits(String configId) {
        return DB.fetchCount(DB.selectFrom(io.flowcatalyst.db.generated.Tables.AUD_LOGS)
                .where(io.flowcatalyst.db.generated.Tables.AUD_LOGS.ENTITY_ID.eq(configId)
                        .and(io.flowcatalyst.db.generated.Tables.AUD_LOGS.OPERATION.eq("SECRET_REVEALED"))));
    }

    /// Go `TestConfinement_ServiceAccountReachesTheApplicationsEnabledClients`. Mutant: the
    /// enabled-clients fallback replaced by "everything".
    @Test
    void aServiceAccountReachesItsApplicationsEnabledClients() {
        var f = fixture("pcconfen");
        var sa = f.saApp();
        assertThat(listedClients(f.rules().list(sa, f.app()))).containsExactlyInAnyOrder("global", f.a(), f.b());

        assertThat(f.rules().reveal(sa, f.app(), "secrets", "api-key", f.aIdent(), null).value())
                .as("an enabled client, named by its identifier").isEqualTo("v-" + f.a());
        assertThat(f.rules().reveal(sa, f.app(), "secrets", "api-key", "", null).value()).isEqualTo("v-global");
        assertThat(code(() -> f.rules().reveal(sa, f.app(), "secrets", "api-key", f.c(), null))).isEqualTo("FORBIDDEN");

        assertThat(code(() -> f.rules().get(sa, f.app(), "secrets", "api-key", f.c()))).isEqualTo("FORBIDDEN");
        assertThat(f.rules().get(sa, f.app(), "secrets", "api-key", f.b()).clientId()).isEqualTo(f.b());

        f.set(sa, f.b(), "blue");
        f.set(sa, null, "green"); // its application's global value
        assertThat(code(() -> f.set(sa, f.c(), "red"))).isEqualTo("FORBIDDEN");

        assertThat(code(() -> f.delete(sa, "secrets", f.c()))).isEqualTo("FORBIDDEN");
        f.delete(sa, "secrets", f.b());
    }

    /// Go `TestConfinement_ServiceAccountExplicitClientsWin`. Mutant: explicit ids ignored.
    @Test
    void aServiceAccountsExplicitClientsWin() {
        var f = fixture("pcconfex");
        var sa = f.saExplicit();
        assertThat(listedClients(f.rules().list(sa, f.app()))).containsExactlyInAnyOrder("global", f.c());
        assertThat(f.rules().reveal(sa, f.app(), "secrets", "api-key", f.c(), null).value()).isEqualTo("v-" + f.c());
        assertThat(code(() -> f.rules().reveal(sa, f.app(), "secrets", "api-key", f.a(), null))).isEqualTo("FORBIDDEN");
        assertThat(code(() -> f.set(sa, f.a(), "red"))).isEqualTo("FORBIDDEN");
        f.set(sa, f.c(), "red");
    }

    /// Go `TestConfinement_AnchorAdministratorUnchanged`.
    @Test
    void anAnchorAdministratorIsNotConfinedToClients() {
        var f = fixture("pcconfad");
        assertThat(listedClients(f.rules().list(revealer(), f.app()))).containsExactlyInAnyOrder("global", f.a(), f.b(), f.c());
        assertThat(f.rules().reveal(revealer(), f.app(), "secrets", "api-key", f.c(), null).value()).isEqualTo("v-" + f.c());
    }

    /// Go `TestConfinement_GrantsBelowAnchorReachOwnClientsOnly`, in Java's terms (no grants: the
    /// admin permissions): below anchor tier a caller reaches its own clients only — other
    /// clients' values are not listed, and neither they nor the application-wide value can be
    /// set or deleted. Mutant: the list's reach filter dropped.
    @Test
    void belowAnchorTierACallerReachesItsOwnClientsOnly() {
        var f = fixture("pcconfbt");
        var tenant = ConfigFixtures.tenant(List.of(f.a()), List.of(), true, "platform:admin:config:view",
                "platform:admin:config:manage");
        f.set(ConfigFixtures.superAdmin(), f.b(), "b-plain");
        var listed = listedClients(f.rules().list(tenant, f.app()));
        assertThat(listed).as("another client's values are not listed").doesNotContain(f.b(), f.c()).contains(f.a(), "global");
        assertThat(code(() -> f.rules().get(tenant, f.app(), "settings", "colour", f.b()))).isEqualTo("FORBIDDEN");

        f.set(tenant, f.a(), "mine");
        assertThat(code(() -> f.set(tenant, f.b(), "theirs"))).isEqualTo("FORBIDDEN");
        assertThat(code(() -> f.set(tenant, null, "everyone's"))).isEqualTo("FORBIDDEN");
        assertThat(code(() -> f.delete(tenant, "settings", f.b()))).isEqualTo("FORBIDDEN");
        assertThat(code(() -> f.delete(tenant, "secrets", null))).isEqualTo("FORBIDDEN");
        f.delete(tenant, "settings", f.a());
    }

    /// Go `TestServiceReveal_AuditedAndPermissioned` + `TestReveal_RecordsOnBehalfOf`: a reveal
    /// answers the plaintext and writes one audit row naming the principal, the client and the
    /// on-behalf-of, never the value; view and manage do not imply reveal; no audit log wired,
    /// no reveal (and no row). Mutants: the audit insert skipped; the audit-or-refuse rule
    /// turned into a logged warning; the value put in the audit row.
    @Test
    void aRevealIsAuditedAndRefusedWithoutAnAuditLog() {
        var f = fixture("pcconfrv");
        var r = f.rules().reveal(f.saApp(), f.app(), "secrets", "api-key", f.a(), "bob@example.com");
        assertThat(r.value()).isEqualTo("v-" + f.a());
        assertThat(r.toString()).doesNotContain("v-" + f.a());
        var rows = DB.fetch("SELECT entity_type, operation, principal_id, client_id, operation_json::text AS j FROM aud_logs "
                + "WHERE entity_id = ? AND operation = 'SECRET_REVEALED'", r.config().id());
        assertThat(rows).hasSize(1);
        var row = rows.getFirst();
        assertThat(row.get("entity_type")).isEqualTo("PLATFORM_CONFIG");
        assertThat(row.get("principal_id")).isEqualTo(f.saApp().principalId());
        assertThat(row.get("client_id")).isEqualTo(f.a());
        assertThat(row.get("j", String.class)).contains("\"onBehalfOf\": \"bob@example.com\"", "\"property\": \"api-key\"")
                .doesNotContain("v-" + f.a());

        var viewer = ConfigFixtures.anchor("platform:admin:config:view", "platform:admin:config:manage");
        assertThat(code(() -> f.rules().reveal(viewer, f.app(), "secrets", "api-key", "", null))).isEqualTo("PERMISSION_REQUIRED");

        var unaudited = new PlatformConfigRules(f.rules().configs(), new ClientRepository(ConfigFixtures.DS), Optional.empty(),
                Clock.systemUTC());
        String globalId = f.rules().get(revealer(), f.app(), "secrets", "api-key", "").id();
        int before = revealAudits(globalId);
        assertThat(code(() -> unaudited.reveal(revealer(), f.app(), "secrets", "api-key", "", null))).isEqualTo("AUDIT");
        assertThat(revealAudits(globalId)).as("the refused reveal wrote nothing").isEqualTo(before);
    }

    /// The audit row that cannot be written refuses the reveal: an audit repository over a
    /// database without `aud_logs` fails every insert. Mutant: the insert failure swallowed.
    @Test
    void aRevealWhoseAuditRowCannotBeWrittenIsRefused() {
        var f = fixture("pcconfaf");
        var broken = new AuditLogRepository(io.flowcatalyst.testpg.TestPg.newDatabase("pc_no_audit_" + ConfigFixtures.run()));
        var rules = new PlatformConfigRules(f.rules().configs(), new ClientRepository(ConfigFixtures.DS), Optional.of(broken),
                Clock.systemUTC());
        assertThatThrownBy(() -> rules.reveal(revealer(), f.app(), "secrets", "api-key", "", null))
                .isInstanceOf(UseCaseException.class)
                .satisfies(e -> {
                    var err = ((UseCaseException) e).error();
                    assertThat(err).isInstanceOf(UseCaseError.Internal.class);
                    assertThat(err.code()).isEqualTo("AUDIT");
                    assertThat(e.getMessage()).doesNotContain("v-global");
                });
    }

    /// 404 for a missing property, 400 NOT_A_SECRET for a PLAIN one (both before any audit row).
    @Test
    void aRevealOfAMissingOrPlainPropertyIsRefused() {
        var f = fixture("pcconfnf");
        f.set(ConfigFixtures.superAdmin(), null, "plain-value");
        assertThat(code(() -> f.rules().reveal(revealer(), f.app(), "secrets", "missing", "", null))).isEqualTo("Config_NOT_FOUND");
        assertThat(code(() -> f.rules().reveal(revealer(), f.app(), "settings", "colour", "", null))).isEqualTo("NOT_A_SECRET");
    }

    /// Without a key a reveal is refused (legacy plaintext included), never answered in clear.
    @Test
    void withoutAKeyARevealIsRefused() {
        var f = fixture("pcconfnk");
        var noKey = ConfigFixtures.rules(Optional.empty());
        assertThat(code(() -> noKey.reveal(revealer(), f.app(), "secrets", "api-key", "", null))).isEqualTo("REVEAL");
        String legacy = ConfigFixtures.insertSecretRow(f.app(), "secrets", "legacy", null, "legacy-plain");
        assertThat(code(() -> noKey.reveal(revealer(), f.app(), "secrets", "legacy", "", null))).isEqualTo("REVEAL");
        assertThat(ConfigFixtures.storedValue(legacy)).isEqualTo("legacy-plain");
    }

    /// Go `TestServiceListAndDelete`: list needs view; a SECRET listed is in its stored form,
    /// never its plaintext (the response masks it).
    @Test
    void listNeedsViewAndNeverCarriesAPlaintext() {
        var f = fixture("pcconfls");
        assertThat(code(() -> f.rules().list(ConfigFixtures.anchor(), f.app()))).isEqualTo("PERMISSION_REQUIRED");
        var rows = f.rules().list(revealer(), f.app());
        assertThat(rows).hasSize(4).allSatisfy(r -> assertThat(r.value()).startsWith("encrypted:").doesNotStartWith("v-"));
        assertThat(rows.getFirst().toString()).contains("value=***");
    }
}
