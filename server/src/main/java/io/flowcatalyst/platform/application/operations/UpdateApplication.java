package io.flowcatalyst.platform.application.operations;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.application.operations.ApplicationEvents.ApplicationUpdated;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

import java.util.Objects;

/// Replaces the supplied mutable fields (absent = unchanged) and emits
/// [ApplicationUpdated]. The code is immutable.
///
/// The type (spec §3.1, Go `d061e387`): `APPLICATION` or `INTEGRATION`, any
/// other value 400 `APPLICATION_TYPE_INVALID`. `APPLICATION` to `INTEGRATION`
/// is always allowed; `INTEGRATION` to `APPLICATION` is refused with 409
/// `APPLICATION_TYPE_IN_USE` while the application owns any ingestion, since an
/// ingestion may only belong to an integration, and then nothing else of the
/// update is saved either.
public final class UpdateApplication {

    private UpdateApplication() {
    }

    public static Operation<UpdateCommand, ApplicationUpdated> of(ApplicationRepository repo, IngestionCounter ingestions) {
        Objects.requireNonNull(ingestions, "ingestions");
        return Operation.<UpdateCommand, ApplicationUpdated>named("UpdateApplication")
                .validate(cmd -> {
                    UseCaseException.requireNonBlank(cmd.id(), "ID_REQUIRED", "id is required");
                    if (cmd.name() != null) {
                        UseCaseException.requireNonBlank(cmd.name(), "NAME_REQUIRED", "name cannot be empty");
                    }
                    if (cmd.type() != null) parseType(cmd.type());
                })
                .authorize(Operation.Authorize.publicAccess()) // platform-level; load-or-404 is in Access.byId
                .execute((cmd, ec) -> {
                    Application a = Access.byId(repo, cmd.id());
                    if (cmd.name() != null) a = a.withName(cmd.name());
                    if (cmd.description() != null) a = a.withDescription(cmd.description());
                    if (cmd.iconUrl() != null) a = a.withIconUrl(cmd.iconUrl());
                    if (cmd.website() != null) a = a.withWebsite(cmd.website());
                    if (cmd.logo() != null) a = a.withLogo(cmd.logo());
                    if (cmd.logoMimeType() != null) a = a.withLogoMimeType(cmd.logoMimeType());
                    if (cmd.defaultBaseUrl() != null) a = a.withDefaultBaseUrl(cmd.defaultBaseUrl());
                    if (cmd.type() != null) {
                        ApplicationType next = parseType(cmd.type());
                        if (next != a.type()) {
                            switch (next) {
                                case APPLICATION -> {
                                    int n = ingestions.countByApplication(a.id());
                                    if (n > 0) {
                                        throw UseCaseException.conflict("APPLICATION_TYPE_IN_USE", "application " + a.code() + " owns " + n
                                                + " ingestion(s); delete them or move them to another application first");
                                    }
                                }
                                case INTEGRATION -> {
                                    // always open: an application may become an integration
                                }
                            }
                            a = a.withType(next);
                        }
                    }
                    return Plan.save(a, repo, ApplicationUpdated.of(ec, a));
                });
    }

    /// The wire type, strictly (the stored reader [ApplicationType#parse] is lenient).
    private static ApplicationType parseType(String s) {
        return switch (s) {
            case "APPLICATION" -> ApplicationType.APPLICATION;
            case "INTEGRATION" -> ApplicationType.INTEGRATION;
            default -> throw UseCaseException.validation("APPLICATION_TYPE_INVALID", "type must be APPLICATION or INTEGRATION");
        };
    }
}
