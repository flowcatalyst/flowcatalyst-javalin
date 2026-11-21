package io.flowcatalyst.platform.ingestion.operations;

/// A release of a set (`docs/spec/ingestion.md` §10.6; Go `ReleaseSetCommand`).
public record ReleaseSetCommand(String name) {
}
