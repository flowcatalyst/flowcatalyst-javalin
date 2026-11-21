package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.ConfigEntries;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionConfigDeleted;
import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

import java.util.ArrayList;
import java.util.List;

/// Deletes the config entry the ingestion names and emits
/// [IngestionConfigDeleted] (`docs/spec/ingestion.md` §11.6; Go
/// `DeleteIngestionConfig`). Every ingestion that names it then waits for it
/// (MISSING) and stops running; the event lists them. It needs the permission
/// writing the entry needs, and no more: nothing is saved over anything, so
/// there is no definition to judge. An entry that is not there is 404
/// `INGESTION_CONFIG_NOT_FOUND`.
public final class DeleteIngestionConfig {

    private DeleteIngestionConfig() {
    }

    public static Operation<DeleteConfigCommand, IngestionConfigDeleted> of(IngestionServices s) {
        return Operation.<DeleteConfigCommand, IngestionConfigDeleted>named("DeleteIngestionConfig")
                .validate(cmd -> Access.requireId(cmd.id()))
                .authorize(Operation.Authorize.publicAccess()) // reach needs the row: execute
                .execute((cmd, ec) -> {
                    SetIngestionConfig.Loaded l = SetIngestionConfig.loadConfigured(s, cmd.id());
                    Ingestion i = l.ingestion();
                    String key = l.named().key();
                    var who = l.who();
                    var configs = s.platformConfig().configs();
                    PlatformConfig c = configs.findByCoordinate(ConfigCoordinate.of(who.application(), ConfigEntries.SECTION, key, who.clientId()))
                            .orElseThrow(() -> UseCaseException.notFound("INGESTION_CONFIG_NOT_FOUND", "the config entry " + key + " is not set"));
                    List<String> codes = new ArrayList<>();
                    for (Ingestion a : s.configs().namingConfig(i.applicationId(), i.clientId(), key)) codes.add(a.code());
                    if (!codes.contains(i.code())) codes.add(i.code());
                    return Plan.delete(c, configs, IngestionConfigDeleted.of(ec, i, key, codes));
                });
    }
}
