package io.flowcatalyst.platform.ingestion.operations;

/// Switch tracing off for an ingestion now (`DELETE /api/ingestions/{id}/trace`;
/// Go `DisableTraceCommand`).
public record DisableTraceCommand(String ingestionId) {
}
