package io.flowcatalyst.platform.ingestion;

import java.util.Objects;

/// How the caller of an http source authenticates to the runtime's listener
/// (`docs/spec/ingestion.md` §2.4).
public sealed interface HttpAuth {

    /// The `kind` it is written with.
    String wireKind();

    /// The caller's own platform access token, which must reach the client and
    /// the `application` (a code).
    ///
    /// @param principalId `prn_…` narrowing it to one principal; `null` for any
    record FlowCatalystToken(String application, String principalId) implements HttpAuth {
        public FlowCatalystToken {
            Objects.requireNonNull(application, "application");
        }

        @Override
        public String wireKind() {
            return "flowcatalyst-token";
        }
    }

    /// A username and a password held as a secret.
    record Basic(String username, SecretRef password) implements HttpAuth {
        public Basic {
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(password, "password");
        }

        @Override
        public String wireKind() {
            return "basic";
        }
    }

    /// A bearer token held as a secret.
    record Bearer(SecretRef token) implements HttpAuth {
        public Bearer {
            Objects.requireNonNull(token, "token");
        }

        @Override
        public String wireKind() {
            return "bearer";
        }
    }
}
