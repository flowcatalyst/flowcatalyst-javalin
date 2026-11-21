package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionTrace;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.TraceEnabled;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.TxOperation;
import org.jooq.exception.DataAccessException;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/// Switches tracing on for an ingestion (`docs/spec/ingestion.md` §14.3; Go
/// `operations/trace.go` `EnableTrace`): a new window (a new window id, so every
/// runtime starts a fresh capture) whose hard stop is now plus the window plus
/// the pickup grace, replacing the ingestion's earlier window, and emits
/// [TraceEnabled]. Capture records headers and bodies, so the caller needs
/// `platform:ingestion:trace:view-bodies` as well as `:manage`; the permissions
/// are the use case's, so every caller is held to the same. A paused ingestion,
/// or one a set owns, may be traced: tracing changes no definition.
public final class EnableTrace {

    /// The codes of a refused window or sample (Go `TraceWindowInvalid`, `TraceSampleInvalid`).
    public static final String WINDOW_INVALID = "TRACE_WINDOW_INVALID";
    public static final String SAMPLE_INVALID = "TRACE_SAMPLE_INVALID";

    private EnableTrace() {
    }

    /// @param grace the pickup grace (`FC_INGESTION_TRACE_PICKUP_GRACE`)
    public static TxOperation<EnableTraceCommand, TraceState> of(IngestionServices s, Duration grace) {
        return TxOperation.<EnableTraceCommand, TraceState>named("EnableIngestionTrace")
                .validate(cmd -> {
                    Access.requireId(cmd.ingestionId());
                    if (cmd.windowSecs() != 0 && !IngestionTrace.validWindowSecs(cmd.windowSecs())) {
                        throw UseCaseException.validation(WINDOW_INVALID, "windowSecs must be 60, 300 or 900");
                    }
                    if (cmd.sampleEverySecs() != 0 && (cmd.sampleEverySecs() < IngestionTrace.MIN_SAMPLE_EVERY_SECS
                            || cmd.sampleEverySecs() > IngestionTrace.MAX_SAMPLE_EVERY_SECS)) {
                        throw UseCaseException.validation(SAMPLE_INVALID, "sampleEverySecs must be between 1 and 60");
                    }
                })
                .authorize(cmd -> {
                    Checks.require(Auth.current(), Permission.INGESTION_TRACE_MANAGE);
                    Checks.require(Auth.current(), Permission.INGESTION_TRACE_VIEW_BODIES);
                })
                .execute((tx, cmd, ec) -> {
                    Ingestion i = Access.load(s.repo(), cmd.ingestionId()); // reach needs the row
                    int windowSecs = cmd.windowSecs() == 0 ? IngestionTrace.DEFAULT_WINDOW_SECS : (int) cmd.windowSecs();
                    int sampleEvery = cmd.sampleEverySecs() == 0 ? IngestionTrace.DEFAULT_SAMPLE_EVERY_SECS : (int) cmd.sampleEverySecs();
                    // Postgres keeps microseconds: the answer is then what a read gives back.
                    Instant now = s.clock().instant().truncatedTo(ChronoUnit.MICROS);
                    var w = new IngestionTrace.Window(i.id(), Tsid.generateWithPrefix(IngestionTrace.WINDOW_ID_PREFIX), windowSecs,
                            sampleEvery, now.plusSeconds(windowSecs).plus(grace), ec.principalId(), now, now);
                    try {
                        s.repo().traces().upsertWindow(tx.dbTx(), w);
                    } catch (DataAccessException e) {
                        throw UseCaseException.internal("REPO", "trace window write failed", e);
                    }
                    tx.emitEvent(TraceEnabled.of(ec, i, w), cmd);
                    return TraceState.of(w, now);
                });
    }
}
