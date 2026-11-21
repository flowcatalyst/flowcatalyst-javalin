package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.application.operations.UpdateApplication;
import io.flowcatalyst.platform.application.operations.UpdateCommand;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.sqsDef;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.APPS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.REPO;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.UOW;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.client;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.integration;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.tx;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An integration that owns an ingestion cannot be turned back into an
/// application (the resolver only accepts integrations); once the ingestion
/// is gone it can, and the change to an integration is always open (Go
/// `application_type_pg_test.go` and `application/operations/update_test.go`,
/// `docs/spec/application.md` §3.1).
class ApplicationTypeGuardTest {

    private static final AuthContext ANCHOR = new AuthContext("prn_apptype00001", Scope.ANCHOR, null, List.of(), List.of(),
            List.of(), true, List.of("platform:*:*:*"));

    private static void update(Application app, String type, String name) {
        Auth.runAs(ANCHOR, () -> UpdateApplication.of(APPS, REPO::countByApplication).run(UOW,
                new UpdateCommand(app.id(), name, null, null, null, null, null, null, type), Auth.executionContext()));
    }

    private static ApplicationType typeOf(Application app) {
        return APPS.findById(app.id()).orElseThrow().type();
    }

    @Test
    void anIntegrationThatOwnsIngestionsStaysOne() {
        Application app = integration("typed");
        Client c = client("Acme");
        Ingestion i = Ingestion.create(app.id(), c.id(), "typed-" + unique(), sqsDef("Typed", "typed"), true, null, null, Instant.now());
        IngestionTestKit.save(i);
        assertThat(REPO.countByApplication(app.id())).isEqualTo(1);

        assertThatThrownBy(() -> update(app, "APPLICATION", "Renamed")).isInstanceOfSatisfying(UseCaseException.class, e -> {
            assertThat(e.error()).isInstanceOf(UseCaseError.Conflict.class);
            assertThat(e.code()).isEqualTo("APPLICATION_TYPE_IN_USE");
            assertThat(e.error().message()).isEqualTo("application " + app.code()
                    + " owns 1 ingestion(s); delete them or move them to another application first");
        });
        assertThat(typeOf(app)).isEqualTo(ApplicationType.INTEGRATION);
        assertThat(APPS.findById(app.id()).orElseThrow().name()).as("nothing else is saved either").isEqualTo(app.name());

        update(app, "INTEGRATION", null); // already an integration
        assertThat(typeOf(app)).isEqualTo(ApplicationType.INTEGRATION);

        tx(t -> REPO.delete(i, t));
        update(app, "APPLICATION", null);
        assertThat(typeOf(app)).isEqualTo(ApplicationType.APPLICATION);
        update(app, "INTEGRATION", null);
        assertThat(typeOf(app)).as("the change to an integration is always open").isEqualTo(ApplicationType.INTEGRATION);
        update(app, null, "Kept");
        assertThat(typeOf(app)).as("no type leaves it as it is").isEqualTo(ApplicationType.INTEGRATION);
    }

    /// Go `TestUpdateApplication_ValidateType`: only the two names, exactly.
    @Test
    void theTypeIsOneOfTwoNames() {
        Application app = integration("valid");
        for (String bad : List.of("", "integration", "OTHER")) {
            assertThatThrownBy(() -> update(app, bad, null)).as(bad).isInstanceOfSatisfying(UseCaseException.class, e -> {
                assertThat(e.error()).isInstanceOf(UseCaseError.Validation.class);
                assertThat(e.code()).isEqualTo("APPLICATION_TYPE_INVALID");
                assertThat(e.error().message()).isEqualTo("type must be APPLICATION or INTEGRATION");
            });
        }
        assertThat(typeOf(app)).isEqualTo(ApplicationType.INTEGRATION);
    }
}
