package io.flowcatalyst.platform.platformconfig.operations;

import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.platformconfig.operations.PlatformConfigEvents.PropertyDeleted;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

/// Deletes one config value and emits [PropertyDeleted], with its audit row
/// (`docs/spec/platformconfig.md` §2, §9; Go `DeletePropertyOp`, owner
/// question 3 answered by Go `ebdf116c`). Its authorize phase is the whole
/// write rule ([PlatformConfigRules#authorizeSet]), so no caller relies on
/// its own checks. A value that is not there is 404 `Config_NOT_FOUND`; the
/// route treats that as done (the delete stays idempotent on the wire). The
/// reserved section (ingestion settings) is refused: 400 `CONFIG_SECTION_RESERVED`.
public final class DeleteProperty {

    /// The code of the not-found [DeleteProperty] raises for an absent value.
    public static final String CONFIG_NOT_FOUND = "Config_NOT_FOUND";

    private DeleteProperty() {
    }

    public static Operation<DeletePropertyCommand, PropertyDeleted> of(PlatformConfigRules rules) {
        var configs = rules.configs();
        return Operation.<DeletePropertyCommand, PropertyDeleted>named("DeleteProperty")
                .validate(cmd -> {
                    UseCaseException.requireNonBlank(cmd.applicationCode(), "FIELD_REQUIRED", "applicationCode is required");
                    UseCaseException.requireNonBlank(cmd.section(), "FIELD_REQUIRED", "section is required");
                    UseCaseException.requireNonBlank(cmd.property(), "FIELD_REQUIRED", "property is required");
                    PlatformConfigRules.requireWritableSection(cmd.section());
                })
                .authorize(cmd -> rules.authorizeSet(Auth.current(), cmd.applicationCode(), cmd.clientId()))
                .execute((cmd, ec) -> {
                    var coordinate = cmd.coordinate();
                    var c = configs.findByCoordinate(coordinate)
                            .orElseThrow(() -> HttpError.notFound("Config", coordinate.path()));
                    return Plan.delete(c, configs, PropertyDeleted.of(ec, c));
                });
    }
}
