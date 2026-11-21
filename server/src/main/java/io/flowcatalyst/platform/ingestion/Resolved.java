package io.flowcatalyst.platform.ingestion;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/// A definition read against the config entry its source names
/// (`docs/spec/ingestion.md` §8.7): what runs, and where its settings stand.
///
/// @param key        the entry's key; `null` while the settings are inline
/// @param status     where the settings stand
/// @param definition what runs: the effective definition when [ConfigStatus#SET] (inline settings
///                   are their own), otherwise the definition as given, whose source is still the
///                   reference and must not be read for its settings
/// @param problems   why the entry is [ConfigStatus#INVALID]; empty otherwise
/// @param updatedAt  when the entry was last written; `null` when there is none
public record Resolved(String key, ConfigStatus status, Definition definition, Problems problems, Instant updatedAt) {

    public Resolved {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(problems, "problems");
    }

    /// Where an ingestion's settings stand in this environment; the name is the wire string.
    public enum ConfigStatus {
        /// The source holds its settings; there is no entry.
        INLINE,
        /// The source names an entry whose value makes a valid definition.
        SET,
        /// The source names an entry this environment does not have for the client.
        MISSING,
        /// The entry exists but its value does not make a valid definition.
        INVALID
    }

    /// The warning a reference to an entry that is not set adds, before the colon.
    public static final String WARN_CONFIG_MISSING = "CONFIG_MISSING";

    private static final String CONFIG_MISSING_MESSAGE =
            "the config entry is not set for this client in this environment; the ingestion does not run until it is";

    /// Settings inline: the definition is its own effective definition.
    public static Resolved inline(Definition def) {
        return new Resolved(null, ConfigStatus.INLINE, def, Problems.none(), null);
    }

    /// The source names the entry `key`, which is not there.
    public static Resolved missing(String key, Definition def) {
        return new Resolved(Objects.requireNonNull(key, "key"), ConfigStatus.MISSING, def, Problems.none(), null);
    }

    /// Whether the ingestion can run as [#definition] says.
    public boolean runnable() {
        return switch (status) {
            case INLINE, SET -> true;
            case MISSING, INVALID -> false;
        };
    }

    /// What a caller who may not read the entry's settings sees: the status,
    /// problems and update time, with the definition as it was given
    /// (`reference`), so nothing built from it quotes the entry. Inline
    /// settings have no entry: unchanged.
    public Resolved redacted(Definition reference) {
        return switch (status) {
            case INLINE -> this;
            case SET, MISSING, INVALID -> new Resolved(key, status, reference, problems, updatedAt);
        };
    }

    /// What saves but will not run as meant: `CONFIG_MISSING` for an entry
    /// that is not set, then the runnable definition's own warnings.
    public List<String> warnings() {
        List<String> out = new ArrayList<>();
        if (status == ConfigStatus.MISSING) {
            out.add(WARN_CONFIG_MISSING + ": " + CONFIG_MISSING_MESSAGE + " (entry " + key + ")");
        }
        if (runnable()) out.addAll(definition.warnings());
        return List.copyOf(out);
    }
}
