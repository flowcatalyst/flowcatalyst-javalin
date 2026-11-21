package io.flowcatalyst.platform.ingestion.operations;

/// Pause an ingestion, or resume a paused one (`docs/spec/ingestion.md` §8.11). Resume takes
/// this command too, as Go's `ResumeCommand` is an alias of it: the audit row of either names
/// `PauseCommand`.
public record PauseCommand(String id) {
}
