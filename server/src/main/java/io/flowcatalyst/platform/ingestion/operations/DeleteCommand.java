package io.flowcatalyst.platform.ingestion.operations;

/// Delete an ingestion (`docs/spec/ingestion.md` §8.11).
public record DeleteCommand(String id) {
}
