package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionVersionSaved;
import io.flowcatalyst.sdk.usecase.op.TxOperation;

import java.util.List;

/// Records the definition as the ingestion's next version, deduplicated by
/// digest as [UpdateIngestion] is (`docs/spec/ingestion.md` §8.11): the live
/// version's definition writes nothing (`UNCHANGED`); one a saved version that
/// is not live says is made live when `live` (`MADE_LIVE`) and otherwise
/// answered as that draft (`DRAFT_EXISTS`); anything else is saved, live
/// (`SAVED`, emitting [IngestionVersionSaved] with live true) or as a draft
/// (`DRAFT`). Unlike the update it does not need the live version to be the
/// one the caller read. Saving live needs promote (403 `INGESTION_PROMOTE_REQUIRED`).
public final class SaveVersion {

    private SaveVersion() {
    }

    public static TxOperation<SaveVersionCommand, SaveResult> of(IngestionServices s) {
        return TxOperation.<SaveVersionCommand, SaveResult>named("SaveIngestionVersion")
                .validate(cmd -> {
                    Access.requireId(cmd.id());
                    Access.validateDefinition(cmd.definition());
                })
                // Promote when the version is saved live (the route checks it too); the
                // per-resource checks need the row, in execute.
                .authorize(cmd -> {
                    if (cmd.live()) Access.requirePromote(Access.PROMOTE_VERSION);
                })
                .execute((tx, cmd, ec) -> {
                    Ingestion i = Access.loadEditable(s.repo(), cmd.id());
                    if (i.version() > 0 && cmd.definition().sameAs(i.definition())) {
                        return new SaveResult(i, SaveResult.Outcome.UNCHANGED, i.version(), List.of());
                    }
                    Resolved effective = Access.checkAuthor(s, i, Access.identityOf(s, i), cmd.definition());
                    Access.checkTarget(s, i, effective.definition());
                    var reused = SaveResult.reuseOrDraft(s, tx, i, cmd.definition(), cmd.live(), cmd.note(), ec);
                    if (reused.isPresent()) return reused.get().withWarnings(effective.warnings());
                    var saved = i.saveVersion(cmd.definition(), true, cmd.note(), ec.principalId(), s.clock().instant());
                    int number = saved.version().number();
                    tx.commit(saved.ingestion(), s.repo(), IngestionVersionSaved.of(ec, saved.ingestion(), number, true), cmd);
                    return new SaveResult(saved.ingestion(), SaveResult.Outcome.SAVED, number, effective.warnings());
                });
    }
}
