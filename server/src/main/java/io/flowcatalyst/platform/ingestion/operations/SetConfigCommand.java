package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.sdk.usecase.AuditMasked;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/// Writing the config entry an ingestion names (`docs/spec/ingestion.md`
/// §11.6; Go `SetConfigCommand`).
///
/// @param id           the ingestion the entry is written through: the entry is its
///                     application's, at its client, under the key its source names
/// @param value        the entry: the kind's settings as an inline source holds them,
///                     and optionally `targetUrl`; `null` when not given
/// @param secrets      secret values by secret name, written with the entry as `SECRET`
///                     values of the application's `secrets` section at the ingestion's client
/// @param secretFields secret values by the path of the setting they belong to: the
///                     platform names each secret and writes the name into the value
public record SetConfigCommand(String id, ObjectNode value, Map<String, String> secrets, Map<String, String> secretFields)
        implements AuditMasked {

    public SetConfigCommand {
        secrets = secrets == null ? Map.of() : java.util.Collections.unmodifiableMap(new TreeMap<>(secrets));
        secretFields = secretFields == null ? Map.of() : java.util.Collections.unmodifiableMap(new TreeMap<>(secretFields));
    }

    /// The value and the secrets stay out of the audit row: the value is
    /// settings, and a person may put a secret in a text setting. The event
    /// names the settings, never a value.
    @Override
    public Set<String> auditMaskedFields() {
        return Set.of("value", "secrets", "secretFields");
    }

    /// Names the ingestion and the secrets' names and paths, never a value.
    @Override
    public String toString() {
        return "SetConfigCommand[id=" + id + ", value=***, secrets=" + secrets.keySet() + ", secretFields=" + secretFields.keySet() + "]";
    }
}
