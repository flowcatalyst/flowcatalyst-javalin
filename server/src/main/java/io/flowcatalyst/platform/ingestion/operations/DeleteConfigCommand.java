package io.flowcatalyst.platform.ingestion.operations;

/// Deleting the config entry an ingestion names (Go `DeleteConfigCommand`).
public record DeleteConfigCommand(String id) {
}
