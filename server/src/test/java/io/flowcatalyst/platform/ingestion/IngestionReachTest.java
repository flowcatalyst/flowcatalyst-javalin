package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.sqsDef;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [IngestionReach] (`docs/spec/ingestion.md` §8.4; Go `reach_test.go`): reach is
/// the client axis below anchor tier and the application axis for an
/// application-scoped principal; neither is authority.
class IngestionReachTest {

    private static final Ingestion TARGET = new Ingestion("ing_x", "app_one", "clt_a", "orders", true, 1, 1,
            sqsDef("Orders", "orders"), null, Instant.EPOCH, Instant.EPOCH, new Ingestion.Origin.Read(1, 1), List.of());

    private static AuthContext ac(Scope scope, List<String> clients, List<String> apps, boolean allApps) {
        return new AuthContext("prn_reach0000001", null, scope, null, null, clients, List.of(), apps, allApps, List.of(), null);
    }

    private record Case(String name, AuthContext ac, boolean allowed) {
    }

    /// Go `TestCheckReach`, case for case.
    @Test
    void checkReach() {
        List<Case> cases = List.of(
                new Case("anchor, all applications", ac(Scope.ANCHOR, List.of(), List.of(), true), true),
                new Case("client tier with the client", ac(Scope.CLIENT, List.of("clt_a"), List.of(), true), true),
                new Case("client tier without the client", ac(Scope.CLIENT, List.of("clt_b"), List.of(), true), false),
                new Case("client tier with no clients", ac(Scope.CLIENT, List.of(), List.of(), true), false),
                new Case("application-scoped to the application", ac(Scope.ANCHOR, List.of(), List.of("app_one"), false), true),
                new Case("application-scoped to another", ac(Scope.ANCHOR, List.of(), List.of("app_two"), false), false),
                new Case("anchor without application access", ac(Scope.ANCHOR, List.of(), List.of(), false), false),
                new Case("unauthenticated", null, false));
        for (Case c : cases) {
            if (c.allowed()) {
                IngestionReach.checkReach(c.ac(), TARGET);
                continue;
            }
            assertThatThrownBy(() -> IngestionReach.checkReach(c.ac(), TARGET)).as(c.name())
                    .isInstanceOfSatisfying(UseCaseException.class, e -> assertThat(e.error()).isInstanceOf(UseCaseError.Authorization.class));
        }
    }

    /// The codes: the client axis first, then the application's.
    @Test
    void theRefusalsSayWhichAxis() {
        assertThatThrownBy(() -> IngestionReach.checkReach(ac(Scope.CLIENT, List.of("clt_b"), List.of("app_one"), false), TARGET))
                .hasMessageContaining("SCOPE_FORBIDDEN").hasMessageContaining("no access to this resource's client");
        assertThatThrownBy(() -> IngestionReach.checkReach(ac(Scope.ANCHOR, List.of(), List.of("app_two"), false), TARGET))
                .hasMessageContaining("SCOPE_FORBIDDEN").hasMessageContaining("no access to this ingestion's application");
        assertThatThrownBy(() -> IngestionReach.checkReach(null, TARGET)).hasMessageContaining("UNAUTHENTICATED");
        assertThatThrownBy(() -> IngestionReach.checkApplicationReach(null, "app_one")).hasMessageContaining("SCOPE_FORBIDDEN");
    }

    /// Go `TestListReach`: a caller with no clients below anchor tier, or
    /// application-scoped to none, reaches nothing, not everything.
    @Test
    void listReach() {
        var anchor = IngestionReach.listReach(ac(Scope.ANCHOR, List.of(), List.of(), true));
        assertThat(anchor.clients()).isInstanceOf(Visibility.Everything.class);
        assertThat(anchor.applications()).isInstanceOf(IngestionRepository.Applications.All.class);

        var client = IngestionReach.listReach(ac(Scope.CLIENT, List.of("clt_a"), List.of(), true));
        assertThat(client.clients()).isEqualTo(new Visibility.Tenants(List.of("clt_a")));
        assertThat(client.applications()).isInstanceOf(IngestionRepository.Applications.All.class);

        var none = IngestionReach.listReach(ac(Scope.CLIENT, List.of(), List.of(), false));
        assertThat(none.clients()).isEqualTo(new Visibility.Tenants(List.of()));
        assertThat(none.applications()).isEqualTo(new IngestionRepository.Applications.Only(List.of()));

        var scoped = IngestionReach.listReach(ac(Scope.ANCHOR, List.of(), List.of("app_one"), false));
        assertThat(scoped.clients()).isInstanceOf(Visibility.Everything.class);
        assertThat(scoped.applications()).isEqualTo(new IngestionRepository.Applications.Only(List.of("app_one")));
    }
}
