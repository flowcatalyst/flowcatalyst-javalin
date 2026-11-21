package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.usecase.HasId;

import java.time.Instant;
import java.util.Objects;

/// One saved definition of an ingestion (`docs/spec/ingestion.md` §2.10), a
/// row of `ing_versions`. Written once and never changed; a version runs only
/// while it is the ingestion's live one.
///
/// @param id          `inv_…` TSID
/// @param number      1-based, unique per ingestion
/// @param digest      the sha256 (hex) of the definition's canonical form, computed by the
///                    database when the version is written; two versions with the same digest
///                    say the same thing. `null` before it is written
/// @param note        `null` for none
/// @param appliedFrom the set apply that produced it; `null` for a version saved by hand
/// @param createdBy   the principal that saved it; `null` when unknown
public record IngestionVersion(String id, String ingestionId, int number, Definition definition, String digest,
                               String note, String appliedFrom, String createdBy, Instant createdAt) implements HasId {

    public IngestionVersion {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ingestionId, "ingestionId");
        if (number < 1) throw new IllegalArgumentException("a version is numbered from 1");
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    /// The same version, recorded as produced by a set apply.
    IngestionVersion appliedFrom(String applyId) {
        return new IngestionVersion(id, ingestionId, number, definition, digest, note, applyId, createdBy, createdAt);
    }
}
