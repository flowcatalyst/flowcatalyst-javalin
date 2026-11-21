package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.IngestionTrace;

import java.time.Instant;

/// An ingestion's trace window as a read or a write reports it (Go `TraceState`).
///
/// @param window `null` when tracing was never switched on
/// @param live   the window is open at the time it was read
public record TraceState(IngestionTrace.Window window, boolean live) {

    /// `window` (`null`: never on) as of `now` (Go `TraceStateOf`).
    public static TraceState of(IngestionTrace.Window window, Instant now) {
        return new TraceState(window, window != null && window.live(now));
    }
}
