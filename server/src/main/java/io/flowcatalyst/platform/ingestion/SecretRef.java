package io.flowcatalyst.platform.ingestion;

import java.util.Objects;

/// A secret named by a definition (`docs/spec/ingestion.md` §2.5): a
/// definition never holds a value. The runtime reads the value through the
/// platform, from the ingestion's application's `secrets` config section at
/// the ingestion's client.
///
/// @param name `name` or `store:name` (`sftp-password`, `files:sftp-password`);
///             `""` when the definition names none, which validation refuses
public record SecretRef(String name) {

    public SecretRef {
        Objects.requireNonNull(name, "name");
    }
}
