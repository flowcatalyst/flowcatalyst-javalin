package io.flowcatalyst.platform.ingestion;

import java.time.Instant;
import java.util.Objects;

/// A config entry as read (`docs/spec/ingestion.md` §11.1): the platform-config
/// row of the ingestion's application, section `ingest`, scope `CLIENT` at its
/// client.
///
/// @param value     the JSON the entry holds; `""` for a [#secret] row, whose value is never read
/// @param secret    the row's type is `SECRET`, which an entry never is: it reads as invalid
/// @param updatedAt when the entry was last written
public record ConfigEntry(String value, boolean secret, Instant updatedAt) {

    public ConfigEntry {
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    /// A `PLAIN` entry.
    public static ConfigEntry plain(String value, Instant updatedAt) {
        return new ConfigEntry(value, false, updatedAt);
    }

    /// A row of the section that is a `SECRET`: its stored form is not kept.
    public static ConfigEntry secretRow(Instant updatedAt) {
        return new ConfigEntry("", true, updatedAt);
    }
}
