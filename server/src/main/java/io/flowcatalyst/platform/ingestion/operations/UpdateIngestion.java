package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionUpdated;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.TxOperation;

import java.util.List;

/// Saves the definition as the ingestion's next version, deduplicated by
/// digest (owner ruling 2026-10-25; `docs/spec/ingestion.md` §8.11):
///
/// - the live version already says it: nothing is written ([SaveResult.Outcome#UNCHANGED]);
/// - for a caller who holds promote: a saved version that is not live and says
///   it is made live instead of saving a duplicate (`MADE_LIVE`); otherwise it
///   is saved and made live, emitting [IngestionUpdated] (`SAVED`);
/// - for a caller without promote: a draft that already says it is answered and
///   nothing is saved (`DRAFT_EXISTS`); otherwise it is saved as a version that
///   is not live (`DRAFT`). An update without promote is never refused for it.
///
/// The live version the caller read must still be the live one (409
/// `INGESTION_VERSION_CONFLICT`).
public final class UpdateIngestion {

    private UpdateIngestion() {
    }

    public static TxOperation<UpdateCommand, SaveResult> of(IngestionServices s) {
        return TxOperation.<UpdateCommand, SaveResult>named("UpdateIngestion")
                .validate(cmd -> {
                    Access.requireId(cmd.id());
                    Access.validateDefinition(cmd.definition());
                })
                // Reach, the set that owns it and the authoring checks need the row: in execute.
                // Promote decides only whether the save is live, never whether it is allowed.
                .authorize(Operation.Authorize.publicAccess())
                .execute((tx, cmd, ec) -> {
                    Ingestion i = Access.loadEditable(s.repo(), cmd.id());
                    if (cmd.expectedVersion() != i.version()) {
                        throw UseCaseException.conflict("INGESTION_VERSION_CONFLICT", "expected live version " + cmd.expectedVersion()
                                + " but it is " + i.version() + "; read the ingestion again and retry");
                    }
                    if (i.version() > 0 && cmd.definition().sameAs(i.definition())) {
                        return new SaveResult(i, SaveResult.Outcome.UNCHANGED, i.version(), List.of());
                    }
                    Resolved effective = Access.checkAuthor(s, i, Access.identityOf(s, i), cmd.definition());
                    Access.checkTarget(s, i, effective.definition());
                    boolean live = Access.liveIfPermitted(true);
                    var reused = SaveResult.reuseOrDraft(s, tx, i, cmd.definition(), live, cmd.note(), ec);
                    if (reused.isPresent()) return reused.get().withWarnings(effective.warnings());
                    var saved = i.saveVersion(cmd.definition(), true, cmd.note(), ec.principalId(), s.clock().instant());
                    tx.commit(saved.ingestion(), s.repo(), IngestionUpdated.of(ec, saved.ingestion()), cmd);
                    return new SaveResult(saved.ingestion(), SaveResult.Outcome.SAVED, saved.ingestion().version(), effective.warnings());
                });
    }
}
