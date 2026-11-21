package io.flowcatalyst.platform.ingestion.operations;

/// Dismiss a failure a runtime reported for an ingestion (`docs/spec/ingestion.md` §8.11).
public record DismissFailureCommand(String ingestionId, String failureId) {
}
