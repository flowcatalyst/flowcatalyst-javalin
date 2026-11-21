package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.util.Objects;

/// Which ingestions a caller reaches (`docs/spec/ingestion.md` §8.4): below
/// anchor tier only those of its own clients, and an application-scoped
/// principal (an application's service account, even at anchor tier) only its
/// own applications'. Reach is not authority: holding the route's permission
/// is the caller's separate gate.
public final class IngestionReach {

    private IngestionReach() {
    }

    /// Refuses a caller that may not act on `i`: the client axis first (403
    /// `SCOPE_FORBIDDEN` "no access to this resource's client", or
    /// `UNAUTHENTICATED` with no caller), then the application axis.
    public static void checkReach(AuthContext ac, Ingestion i) {
        Checks.checkScopeAccess(ac, i.clientId());
        checkApplicationReach(ac, i.applicationId());
    }

    /// Whether [#checkReach] lets `ac` act on `i`, for a caller that leaves
    /// out what it does not reach instead of refusing (a runtime's report).
    public static boolean reaches(AuthContext ac, Ingestion i) {
        return Checks.canAccessScope(ac, i.clientId()) && ac.canAccessApplication(i.applicationId());
    }

    /// The application axis of [#checkReach], for a create that has resolved
    /// its application but has no ingestion yet: 403 `SCOPE_FORBIDDEN` "no
    /// access to this ingestion's application".
    public static void checkApplicationReach(AuthContext ac, String applicationId) {
        if (ac == null || !ac.canAccessApplication(applicationId)) {
            throw UseCaseException.authorization("SCOPE_FORBIDDEN", "no access to this ingestion's application");
        }
    }

    /// The clients and applications a list is confined to: every client at
    /// anchor tier, else its own (none when it has none); every application
    /// unless it is application-scoped, else its own (none when it has none).
    public record ListReach(Visibility clients, IngestionRepository.Applications applications) {
        public ListReach {
            Objects.requireNonNull(clients, "clients");
            Objects.requireNonNull(applications, "applications");
        }
    }

    public static ListReach listReach(AuthContext ac) {
        Objects.requireNonNull(ac, "ac");
        IngestionRepository.Applications apps = ac.isApplicationScoped()
                ? new IngestionRepository.Applications.Only(ac.applications())
                : new IngestionRepository.Applications.All();
        return new ListReach(ac.visibility(), apps);
    }
}
