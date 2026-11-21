package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionDeleted;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

/// Removes an ingestion with its versions and the rows runtimes keep about it,
/// and emits [IngestionDeleted] (`docs/spec/ingestion.md` §8.11). Removing one
/// needs only the delete permission, whatever its source kind; one a set owns
/// is refused (`INGESTION_SET_OWNED`).
public final class DeleteIngestion {

    private DeleteIngestion() {
    }

    public static Operation<DeleteCommand, IngestionDeleted> of(IngestionServices s) {
        return Operation.<DeleteCommand, IngestionDeleted>named("DeleteIngestion")
                .validate(cmd -> Access.requireId(cmd.id()))
                .authorize(Operation.Authorize.publicAccess()) // reach needs the row: Access.loadEditable in execute
                .execute((cmd, ec) -> {
                    Ingestion i = Access.loadEditable(s.repo(), cmd.id());
                    return Plan.delete(i, s.repo(), IngestionDeleted.of(ec, i));
                });
    }
}
