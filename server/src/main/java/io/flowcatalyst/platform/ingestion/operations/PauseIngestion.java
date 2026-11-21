package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionPaused;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

/// Stops runtimes running the ingestion without changing its definition, and
/// emits [IngestionPaused] (`docs/spec/ingestion.md` §8.11). Pausing is not
/// editing, so an ingestion a set owns can still be paused. Pausing one that is
/// paused saves it again and emits again, as Go does.
public final class PauseIngestion {

    private PauseIngestion() {
    }

    public static Operation<PauseCommand, IngestionPaused> of(IngestionServices s) {
        return Operation.<PauseCommand, IngestionPaused>named("PauseIngestion")
                .validate(cmd -> Access.requireId(cmd.id()))
                .authorize(Operation.Authorize.publicAccess()) // reach needs the row: Access.load in execute
                .execute((cmd, ec) -> {
                    Ingestion i = Access.load(s.repo(), cmd.id()).pause(s.clock().instant());
                    return Plan.save(i, s.repo(), IngestionPaused.of(ec, i));
                });
    }
}
