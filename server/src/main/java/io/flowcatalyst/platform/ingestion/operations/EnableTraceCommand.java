package io.flowcatalyst.platform.ingestion.operations;

/// Switch tracing on for an ingestion (`PUT /api/ingestions/{id}/trace`; Go
/// `EnableTraceCommand`, the audit row's name and fields).
///
/// @param windowSecs      how long each runtime captures, from when it first sees the window: 60, 300 or
///                        900; 0 is the default (60)
/// @param sampleEverySecs how often a runtime starts a capture, 1 to 60; 0 is the default (5)
public record EnableTraceCommand(String ingestionId, long windowSecs, long sampleEverySecs) {
}
