package io.flowcatalyst.platform.ingestion;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/// How an api-poll logs in to the API it polls (`docs/spec/ingestion.md` §2.4).
/// Every credential is a secret's name.
public sealed interface ApiAuth {

    /// The `kind` it is written with.
    String wireKind();

    /// No credentials.
    record None() implements ApiAuth {
        @Override
        public String wireKind() {
            return "none";
        }
    }

    record Basic(String username, SecretRef password) implements ApiAuth {
        public Basic {
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(password, "password");
        }

        @Override
        public String wireKind() {
            return "basic";
        }
    }

    record Bearer(SecretRef token) implements ApiAuth {
        public Bearer {
            Objects.requireNonNull(token, "token");
        }

        @Override
        public String wireKind() {
            return "bearer";
        }
    }

    /// A secret sent in a header.
    record ApiKey(String header, SecretRef value) implements ApiAuth {
        public ApiKey {
            Objects.requireNonNull(header, "header");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public String wireKind() {
            return "api-key";
        }
    }

    /// A token from the OAuth client-credentials grant.
    ///
    /// @param scope         `null` when not sent
    /// @param audience      `null` when not sent
    /// @param credentialsIn as written ([CredentialsIn]); `""` when not given
    record ClientCredentials(String tokenUrl, String clientId, SecretRef clientSecret, String scope, String audience,
                             String credentialsIn) implements ApiAuth {
        public ClientCredentials {
            Objects.requireNonNull(tokenUrl, "tokenUrl");
            Objects.requireNonNull(clientId, "clientId");
            Objects.requireNonNull(clientSecret, "clientSecret");
            Objects.requireNonNull(credentialsIn, "credentialsIn");
        }

        @Override
        public String wireKind() {
            return "oauth-client-credentials";
        }

        /// Where the client's id and secret go in the token request.
        public enum CredentialsIn {
            BASIC_HEADER, BODY;

            public static Optional<CredentialsIn> fromWire(String s) {
                return switch (s) {
                    case "BASIC_HEADER" -> Optional.of(BASIC_HEADER);
                    case "BODY" -> Optional.of(BODY);
                    default -> Optional.empty();
                };
            }
        }
    }

    /// A username and password posted to a login endpoint; the token is read
    /// from the answer at `tokenPath` and sent in `header` after `prefix`.
    ///
    /// @param format        as written ([Format]); `""` when not given
    /// @param extraFields   further fields of the login request, by name (Go's map order)
    /// @param expiresInPath `null` when the answer says nothing of the token's life
    /// @param lifetime      how long a token is used when the answer does not say
    record Login(String url, String format, String usernameField, String passwordField, String username,
                 SecretRef password, Map<String, String> extraFields, String tokenPath, String expiresInPath,
                 IsoDuration lifetime, String header, String prefix) implements ApiAuth {
        public Login {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(usernameField, "usernameField");
            Objects.requireNonNull(passwordField, "passwordField");
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(password, "password");
            extraFields = sortedCopy(extraFields);
            Objects.requireNonNull(tokenPath, "tokenPath");
            Objects.requireNonNull(lifetime, "lifetime");
            Objects.requireNonNull(header, "header");
            Objects.requireNonNull(prefix, "prefix");
        }

        @Override
        public String wireKind() {
            return "login";
        }

        static SortedMap<String, String> sortedCopy(Map<String, String> m) {
            TreeMap<String, String> out = new TreeMap<>(SettingValue.GO_KEY_ORDER);
            out.putAll(m);
            return java.util.Collections.unmodifiableSortedMap(out);
        }

        /// How the login request carries its fields.
        public enum Format {
            FORM, JSON;

            public static Optional<Format> fromWire(String s) {
                return switch (s) {
                    case "FORM" -> Optional.of(FORM);
                    case "JSON" -> Optional.of(JSON);
                    default -> Optional.empty();
                };
            }
        }
    }
}
