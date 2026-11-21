package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionVersion;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionVersionLive;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionVersionSaved;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.TxScopedUnitOfWork;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/// What a save of a definition did (`docs/spec/ingestion.md` §8.11). A save is
/// deduplicated by the digest of the definition (owner ruling 2026-10-25): a
/// definition that an existing version already says is never saved twice.
///
/// @param ingestion the ingestion after the save (as read when nothing was written)
/// @param version   the version the outcome names: the live one ([Outcome#UNCHANGED],
///                  [Outcome#SAVED], [Outcome#MADE_LIVE]) or the draft ([Outcome#DRAFT],
///                  [Outcome#DRAFT_EXISTS])
/// @param warnings  what the saved definition says that will not run as meant
public record SaveResult(Ingestion ingestion, Outcome outcome, int version, List<String> warnings) {

    public SaveResult {
        Objects.requireNonNull(ingestion, "ingestion");
        Objects.requireNonNull(outcome, "outcome");
        warnings = List.copyOf(warnings);
    }

    /// What a save did; the name is the wire string.
    public enum Outcome {
        /// The live version already says it; nothing was written.
        UNCHANGED,
        /// Saved as a new version and made live.
        SAVED,
        /// A saved version that was not live already says it; it was made live and nothing new saved.
        MADE_LIVE,
        /// Saved as a new version that is not live, a draft that waits for promote.
        DRAFT,
        /// A saved version that is not live already says it; nothing was saved.
        DRAFT_EXISTS
    }

    SaveResult withWarnings(List<String> w) {
        return new SaveResult(ingestion, outcome, version, w);
    }

    /// Whether the save left the definition in a version that is not live.
    public boolean awaitingPromote() {
        return switch (outcome) {
            case DRAFT, DRAFT_EXISTS -> true;
            case UNCHANGED, SAVED, MADE_LIVE -> false;
        };
    }

    /// What the save did, for a person.
    public String message() {
        String n = Integer.toString(version);
        return switch (outcome) {
            case UNCHANGED -> "The definition is what the live version " + n + " says; nothing was saved.";
            case MADE_LIVE -> "Version " + n + " already said this; it is now live and nothing new was saved.";
            case DRAFT -> "Saved as a draft (version " + n + "); someone with promote makes it live.";
            case DRAFT_EXISTS -> "Version " + n + ", a draft, already says this, so nothing was saved; someone with promote makes it live.";
            case SAVED -> "Saved as version " + n + " and made live.";
        };
    }

    /// The part of a save that does not write a new live version, called after
    /// the authoring checks for a definition that is not the live version's,
    /// inside the operation's transaction:
    ///
    /// - a saved version already says `def`: the live one is [Outcome#UNCHANGED];
    ///   otherwise `live` makes it live ([Outcome#MADE_LIVE], audited as a
    ///   [MakeVersionLiveCommand] with [IngestionVersionLive], as the make-live
    ///   call would) and not live writes nothing ([Outcome#DRAFT_EXISTS]);
    /// - none does and the save is not live: `def` is saved as a draft
    ///   ([Outcome#DRAFT], audited as a [SaveVersionCommand] that is not live,
    ///   with [IngestionVersionSaved]), whichever call asked;
    /// - none does and the save is live: empty, and the caller saves the new
    ///   live version with its own event.
    ///
    /// The audit row names what was written, not the call that asked.
    static Optional<SaveResult> reuseOrDraft(IngestionServices s, TxScopedUnitOfWork tx, Ingestion i, Definition def,
                                              boolean live, String note, ExecutionContext ec) {
        Optional<IngestionVersion> match = s.repo().findVersionByDefinition(i.id(), def);
        if (match.isPresent()) {
            IngestionVersion m = match.get();
            if (m.number() == i.version()) return Optional.of(new SaveResult(i, Outcome.UNCHANGED, i.version(), List.of()));
            if (!live) return Optional.of(new SaveResult(i, Outcome.DRAFT_EXISTS, m.number(), List.of()));
            Ingestion madeLive = switch (i.makeLive(m, s.clock().instant())) {
                case Result.Ok<Ingestion, Ingestion.NotSaved>(Ingestion ok) -> ok;
                case Result.Err<Ingestion, Ingestion.NotSaved>(Ingestion.NotSaved why) ->
                        throw UseCaseException.internal("REPO", "make_live failed: " + why, null);
            };
            tx.commit(madeLive, s.repo(), IngestionVersionLive.of(ec, madeLive, m.number()),
                    new MakeVersionLiveCommand(i.id(), m.number()));
            return Optional.of(new SaveResult(madeLive, Outcome.MADE_LIVE, m.number(), List.of()));
        }
        if (live) return Optional.empty();
        var saved = i.saveVersion(def, false, note, ec.principalId(), s.clock().instant());
        tx.commit(saved.ingestion(), s.repo(), IngestionVersionSaved.of(ec, saved.ingestion(), saved.version().number(), false),
                new SaveVersionCommand(i.id(), def, false, note));
        return Optional.of(new SaveResult(saved.ingestion(), Outcome.DRAFT, saved.version().number(), List.of()));
    }
}
