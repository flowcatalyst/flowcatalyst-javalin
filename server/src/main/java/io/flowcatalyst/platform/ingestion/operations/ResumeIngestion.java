package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.Source;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionResumed;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

/// Undoes [PauseIngestion] and emits [IngestionResumed]
/// (`docs/spec/ingestion.md` §8.11). It refuses an ingestion that could not run
/// yet (owner ruling 2026-10-29): a source that names a config entry needs the
/// entry set (409 `INGESTION_CONFIG_NOT_SET`). The secrets an entry's
/// effective definition binds are checked with the entries (the config slice
/// of the port); inline settings are not checked, as in Go.
public final class ResumeIngestion {

    private ResumeIngestion() {
    }

    public static Operation<PauseCommand, IngestionResumed> of(IngestionServices s) {
        return Operation.<PauseCommand, IngestionResumed>named("ResumeIngestion")
                .validate(cmd -> Access.requireId(cmd.id()))
                .authorize(Operation.Authorize.publicAccess()) // reach needs the row: Access.load in execute
                .execute((cmd, ec) -> {
                    Ingestion loaded = Access.load(s.repo(), cmd.id());
                    requireReady(s, loaded);
                    Ingestion i = loaded.resume(s.clock().instant());
                    return Plan.save(i, s.repo(), IngestionResumed.of(ec, i));
                });
    }

    private static void requireReady(IngestionServices s, Ingestion i) {
        // Inline settings: saved with everything they need, nothing is read (a secret that is
        // missing fails at the runtime, as it always has).
        if (!(i.definition().source() instanceof Source.Configured)) return;
        var who = Access.identityOf(s, i);
        Resolved res = s.configs().resolve(who.application(), i.clientId(), i.code(), i.definition());
        String why = switch (res.status()) {
            case MISSING -> "is not set";
            case INVALID -> "is not valid";
            case INLINE, SET -> null;
        };
        if (why != null) {
            throw UseCaseException.conflict("INGESTION_CONFIG_NOT_SET",
                    "the config entry " + res.key() + " " + why + " for client " + i.clientId() + "; set it before resuming");
        }
    }
}
