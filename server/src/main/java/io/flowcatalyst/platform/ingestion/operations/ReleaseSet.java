package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionReach;
import io.flowcatalyst.platform.ingestion.IngestionSet;
import io.flowcatalyst.platform.ingestion.IngestionSetRepository;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionManaged;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionSetReleased;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.TxOperation;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/// Ends a set's ownership (`docs/spec/ingestion.md` §10.6; Go
/// `operations/set_release.go`): its ingestions stay exactly as they are,
/// version and all, and are edited one at a time again. It emits
/// [IngestionManaged] for each and [IngestionSetReleased]. Releasing a set that
/// owns nothing (released already) answers 0 and still emits the set's event.
public final class ReleaseSet {

    private ReleaseSet() {
    }

    /// How many ingestions the set let go of.
    public record Result(String name, int released) {
    }

    public static TxOperation<ReleaseSetCommand, Result> of(IngestionServices s, IngestionSetRepository sets) {
        Objects.requireNonNull(sets, "sets");
        return TxOperation.<ReleaseSetCommand, Result>named("ReleaseIngestionSet")
                .validate(cmd -> {
                    if (!IngestionSet.validName(cmd.name())) {
                        throw UseCaseException.validation("INGESTION_SET_NAME_INVALID", "name must be lowercase letters, digits and '-', at most 64");
                    }
                })
                // Reach is checked on each ingestion in execute; the coarse permission is the route's.
                .authorize(Operation.Authorize.publicAccess())
                .execute((scoped, cmd, ec) -> {
                    sets.lockSets(scoped.dbTx());
                    IngestionSet set = sets.findByName(cmd.name()).orElseThrow(() ->
                            UseCaseException.notFound("INGESTION_SET_NOT_FOUND", "Ingestion set not found: " + cmd.name()));
                    List<Ingestion> owned = s.repo().listManagedBy(set.id());
                    for (Ingestion i : owned) IngestionReach.checkReach(Auth.current(), i);
                    Instant now = s.clock().instant();
                    for (Ingestion i : owned) {
                        Ingestion released = i.release(now);
                        scoped.commit(released, s.repo(), IngestionManaged.of(ec, released), cmd);
                    }
                    scoped.emitEvent(IngestionSetReleased.of(ec, set.id(), cmd.name(), owned.size()), cmd);
                    return new Result(cmd.name(), owned.size());
                });
    }
}
