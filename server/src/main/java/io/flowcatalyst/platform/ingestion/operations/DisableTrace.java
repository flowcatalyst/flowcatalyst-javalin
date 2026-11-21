package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionTraceRepository;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.TraceDisabled;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.TxOperation;
import org.jooq.exception.DataAccessException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/// Switches an ingestion's tracing off now (`docs/spec/ingestion.md` §14.3; Go
/// `DisableTrace`): an open window's hard stop becomes now, so records captured
/// just before and still queued in a runtime are accepted within the slack.
/// Idempotent: with no open window it succeeds, writes nothing and emits
/// nothing (no event, no audit row); [TraceDisabled] is for an open window that ended.
public final class DisableTrace {

    private DisableTrace() {
    }

    public static TxOperation<DisableTraceCommand, TraceState> of(IngestionServices s) {
        return TxOperation.<DisableTraceCommand, TraceState>named("DisableIngestionTrace")
                .validate(cmd -> Access.requireId(cmd.ingestionId()))
                .authorize(cmd -> Checks.require(Auth.current(), Permission.INGESTION_TRACE_MANAGE))
                .execute((tx, cmd, ec) -> {
                    Ingestion i = Access.load(s.repo(), cmd.ingestionId()); // reach needs the row
                    Instant now = s.clock().instant().truncatedTo(ChronoUnit.MICROS);
                    Optional<IngestionTraceRepository.Ended> ended;
                    try {
                        ended = s.repo().traces().endWindow(tx.dbTx(), i.id(), now);
                    } catch (DataAccessException e) {
                        throw UseCaseException.internal("REPO", "trace window write failed", e);
                    }
                    if (ended.isEmpty()) return TraceState.of(null, now);
                    if (ended.get().wasLive()) tx.emitEvent(TraceDisabled.of(ec, i, ended.get().window().windowId()), cmd);
                    return TraceState.of(ended.get().window(), now);
                });
    }

    /// An ingestion's window as of `now`, with the reach check of any by-id read
    /// (Go `ReadTrace`): the ingestion beside it.
    public record Read(Ingestion ingestion, TraceState state) {
    }

    public static Read read(IngestionServices s, String id) {
        Ingestion i = Access.load(s.repo(), id);
        return new Read(i, TraceState.of(s.repo().traces().window(i.id()).orElse(null), s.clock().instant()));
    }
}
