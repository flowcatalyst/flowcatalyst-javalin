package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionVersion;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionVersionLive;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

/// Moves the live pointer to a saved version, forwards or back, and emits
/// [IngestionVersionLive] (`docs/spec/ingestion.md` §8.11). The version is
/// judged by the authoring checks against the version live now, not the one
/// that was live when it was saved: what runtimes would be steered from is this.
public final class MakeVersionLive {

    private MakeVersionLive() {
    }

    public static Operation<MakeVersionLiveCommand, IngestionVersionLive> of(IngestionServices s) {
        return Operation.<MakeVersionLiveCommand, IngestionVersionLive>named("MakeIngestionVersionLive")
                .validate(cmd -> Access.requireId(cmd.id()))
                .authorize(Operation.Authorize.publicAccess()) // reach needs the row: Access.loadEditable in execute
                .execute((cmd, ec) -> {
                    Ingestion i = Access.loadEditable(s.repo(), cmd.id());
                    IngestionVersion v = s.repo().findVersion(i.id(), cmd.version()).orElseThrow(() ->
                            UseCaseException.notFound("INGESTION_VERSION_NOT_FOUND",
                                    "Ingestion " + i.code() + " has no version " + cmd.version()));
                    Access.judge(s, i, Access.identityOf(s, i), v.definition(), false);
                    Ingestion live = switch (i.makeLive(v, s.clock().instant())) {
                        case Result.Ok<Ingestion, Ingestion.NotSaved>(Ingestion ok) -> ok;
                        case Result.Err<Ingestion, Ingestion.NotSaved>(Ingestion.NotSaved why) ->
                                throw UseCaseException.internal("REPO", "make_live failed: " + why, null);
                    };
                    return Plan.save(live, s.repo(), IngestionVersionLive.of(ec, live, v.number()));
                });
    }
}
