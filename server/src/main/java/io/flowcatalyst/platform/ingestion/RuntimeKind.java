package io.flowcatalyst.platform.ingestion;

import tools.jackson.databind.JsonNode;

import java.util.Objects;

/// A source kind a runtime reports in its poll (`docs/spec/ingestion.md`
/// §2.2): one built on an extension, or `camel-route`. The platform stores and
/// lists it and enforces its required permission; it knows nothing else about
/// the kind. A runtime may also name built-in kinds ([SourceKinds#carriedKinds]
/// says what that means); those are never listed as extensions.
///
/// Reading a runtime's report, and the stored `ing_runtimes.kinds`, is the
/// runtime API's (a later slice of the port).
///
/// @param kind               the kind's name, written as the type of a custom source
/// @param description        `""` for none
/// @param requiredPermission held by whoever creates or changes an ingestion of the kind; `""` for none
/// @param settings           what the runtime says of the kind's settings, for the form; `null` for nothing
public record RuntimeKind(String kind, String description, String requiredPermission, JsonNode settings) {

    public RuntimeKind {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(requiredPermission, "requiredPermission");
        settings = settings == null ? null : settings.deepCopy();
    }

    public static RuntimeKind named(String kind) {
        return new RuntimeKind(kind, "", "", null);
    }

    @Override
    public JsonNode settings() {
        return settings == null ? null : settings.deepCopy();
    }
}
