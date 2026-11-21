package io.flowcatalyst.platform.ingestion.operations;

/// Make a saved version of an ingestion the live one (`docs/spec/ingestion.md` §8.11).
public record MakeVersionLiveCommand(String id, int version) {
}
