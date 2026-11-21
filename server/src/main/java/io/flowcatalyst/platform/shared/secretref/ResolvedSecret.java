package io.flowcatalyst.platform.shared.secretref;

import java.util.Objects;

/// The secret a reference points at, in flight between the resolver and the
/// one consumer it is handed to. Not a bare `String` in a `Result`: that
/// `Ok`'s `toString` would print the secret. `toString` here never does.
///
/// @param value the resolved secret
public record ResolvedSecret(String value) {

    public ResolvedSecret {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public String toString() {
        return "ResolvedSecret[***]";
    }
}
