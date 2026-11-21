package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionFailure;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionFailureDismissed;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.TxOperation;

/// Records that someone has seen a failure a runtime reported and dealt with
/// it, and emits [IngestionFailureDismissed] (`docs/spec/ingestion.md` §8.11).
/// A notice (a rejected failure) then stops showing on the ingestion.
/// Dismissing one already dismissed changes nothing: no event, no audit row.
/// Dismissing is not editing the definition, so an ingestion a set owns can
/// have its failures dismissed.
public final class DismissFailure {

    private DismissFailure() {
    }

    /// What a dismissal did.
    public sealed interface Dismissal {
        IngestionFailure failure();

        /// Dismissed now, with its event.
        record Dismissed(IngestionFailure failure, IngestionFailureDismissed event) implements Dismissal {
        }

        /// Dismissed before; nothing was written.
        record AlreadyDismissed(IngestionFailure failure) implements Dismissal {
        }
    }

    public static TxOperation<DismissFailureCommand, Dismissal> of(IngestionServices s) {
        return TxOperation.<DismissFailureCommand, Dismissal>named("DismissIngestionFailure")
                .validate(cmd -> {
                    Access.requireId(cmd.ingestionId());
                    UseCaseException.requireNonBlank(cmd.failureId(), "FAILURE_ID_REQUIRED", "failureId is required");
                })
                .authorize(Operation.Authorize.publicAccess()) // the ingestion's reach needs the row: Access.load in execute
                .execute((tx, cmd, ec) -> {
                    Ingestion i = Access.load(s.repo(), cmd.ingestionId());
                    IngestionFailure f = s.failures().find(i.id(), cmd.failureId()).orElseThrow(() ->
                            UseCaseException.notFound("INGESTION_FAILURE_NOT_FOUND",
                                    "Ingestion " + i.id() + " has no failure " + cmd.failureId()));
                    if (f.dismissed()) return new Dismissal.AlreadyDismissed(f);
                    IngestionFailure dismissed = f.dismiss(ec.principalId(), s.clock().instant());
                    var event = tx.commit(dismissed, s.failures(), IngestionFailureDismissed.of(ec, i, dismissed), cmd);
                    return new Dismissal.Dismissed(dismissed, event);
                });
    }
}
