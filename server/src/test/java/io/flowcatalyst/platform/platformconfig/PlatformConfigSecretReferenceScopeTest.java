package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.platformconfig.operations.SetProperty;
import io.flowcatalyst.platform.platformconfig.operations.SetPropertyCommand;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.secretref.FakeSecretStores;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/// A scoped allow-list on platform-config secrets (`docs/spec/secret-references.md`
/// §2; Go `secretref_scope_pg_test.go` TA2): `{app}` and `{client}` admit a
/// reference only at the row's own application code and client id, at the
/// write and at the reveal; the application-wide value has no client, so a
/// `{client}` entry never admits one for it.
class PlatformConfigSecretReferenceScopeTest {

    private static final String RUN = ConfigFixtures.run();
    private static final String APP = "pcscope" + RUN;
    private static final String CLIENT_A = ConfigFixtures.client("pcscope-a-" + RUN);
    private static final String CLIENT_B = ConfigFixtures.client("pcscope-b-" + RUN);
    private static final FakeSecretStores AWS = new FakeSecretStores();
    private static final PlatformConfigRules RULES = new PlatformConfigRules(
            new PlatformConfigRepository(ConfigFixtures.DS, Optional.of(ConfigFixtures.freshKey())),
            new ClientRepository(ConfigFixtures.DS), Optional.of(new AuditLogRepository(ConfigFixtures.DS)),
            Clock.systemUTC(),
            new SecretReferences(SecretReferenceConfig.allowing("aws-sm://prod/{app}/{client}/"), AWS,
                    new FakeSecretStores.MutableClock(Instant.parse("2026-11-21T10:00:00Z"))));
    private static final AuthContext ADMIN = ConfigFixtures.superAdmin();

    static {
        ConfigFixtures.application(APP);
    }

    private static String set(String clientId, String property, String value) {
        try {
            Auth.runAs(ADMIN, () -> SetProperty.of(RULES).run(ConfigFixtures.UOW,
                    new SetPropertyCommand(APP, "s", property, value, "SECRET", null, clientId),
                    ExecutionContext.of(ADMIN.principalId())));
            return "stored";
        } catch (UseCaseException e) {
            assertThat(e.error()).isInstanceOf(UseCaseError.Validation.class);
            return e.error().code();
        }
    }

    private static String reveal(String clientId, String property) {
        try {
            return RULES.reveal(ADMIN, APP, "s", property, clientId, null).value();
        } catch (UseCaseException e) {
            return e.error().code();
        }
    }

    @Test
    void aClientScopedValueResolvesForItsOwnClientIdOnly() {
        AWS.secrets.put("prod/" + APP + "/" + CLIENT_A + "/db", "a-secret");
        AWS.secrets.put("prod/" + APP + "/" + CLIENT_B + "/db", "b-secret");

        assertThat(set(CLIENT_A, "own", "aws-sm://prod/" + APP + "/" + CLIENT_A + "/db")).isEqualTo("stored");
        assertThat(reveal(CLIENT_A, "own")).isEqualTo("a-secret");

        assertThat(set(CLIENT_A, "theirs", "aws-sm://prod/" + APP + "/" + CLIENT_B + "/db"))
                .as("another client's path is refused at the write").isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
        assertThat(set(null, "global", "aws-sm://prod/" + APP + "/" + CLIENT_A + "/db"))
                .as("the application-wide value has no client: {client} never matches").isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");

        // Stored past the check (the list was wider then): it does not resolve for client A.
        ConfigFixtures.insertSecretRow(APP, "s", "copied", CLIENT_A, "placeholder");
        var row = RULES.configs().findByCoordinate(ConfigCoordinate.of(APP, "s", "copied", CLIENT_A)).orElseThrow();
        ConfigFixtures.UOW.inTransaction(tx -> {
            RULES.configs().persist(row.set("aws-sm://prod/" + APP + "/" + CLIENT_B + "/db", null, null), tx.dbTx());
            return null;
        });
        assertThat(reveal(CLIENT_A, "copied")).isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
    }
}
