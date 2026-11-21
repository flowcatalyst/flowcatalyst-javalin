package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionReach;
import io.flowcatalyst.platform.ingestion.Problems;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionCreated;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;

import java.util.ArrayList;

/// Validates the definition, resolves its application and target, enforces
/// the (application, client, code) uniqueness, saves the ingestion with its
/// first version and emits [IngestionCreated] (`docs/spec/ingestion.md` §8.11).
public final class CreateIngestion {

    private CreateIngestion() {
    }

    public static Operation<CreateCommand, IngestionCreated> of(IngestionServices s) {
        return Operation.<CreateCommand, IngestionCreated>named("CreateIngestion")
                .validate(cmd -> {
                    var errors = new ArrayList<>(Ingestion.validateCode(cmd.code()).errors());
                    errors.addAll(cmd.definition().validate().errors());
                    if (cmd.application() == null || cmd.application().isEmpty()) {
                        errors.add(new Problems.FieldError("application", Problems.Code.NOT_NULL, "is required"));
                    }
                    if (!errors.isEmpty()) throw new Problems(errors).toException();
                })
                // The caller must reach the client, and hold promote when the first version is
                // live; the application's reach is checked once it is resolved, in execute; the
                // coarse "may create ingestions" permission is the route's.
                .authorize(cmd -> {
                    Checks.checkScopeAccess(Auth.current(), cmd.clientId());
                    if (cmd.live()) Access.requirePromote(Access.PROMOTE_CREATE);
                })
                .execute((cmd, ec) -> {
                    Application app = s.resolver().application(cmd.application());
                    IngestionReach.checkApplicationReach(Auth.current(), app.id());
                    Resolved res = Access.checkAuthor(s, null, new Access.Identity(app.code(), cmd.clientId(), cmd.code()), cmd.definition());
                    s.resolver().target(app.code(), cmd.clientId(), res.definition().target());
                    if (s.repo().findByCode(app.id(), cmd.clientId(), cmd.code()).isPresent()) {
                        throw UseCaseException.conflict("INGESTION_CODE_EXISTS",
                                "an ingestion with code '" + cmd.code() + "' already exists for this application and client");
                    }
                    Ingestion i = Ingestion.create(app.id(), cmd.clientId(), cmd.code(), cmd.definition(), cmd.live(), cmd.note(),
                            ec.principalId(), s.clock().instant());
                    return Plan.save(i, s.repo(), IngestionCreated.of(ec, i));
                });
    }
}
