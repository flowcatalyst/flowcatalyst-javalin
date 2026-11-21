package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.ingestion.ConfigRef;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.GoText;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionAuthoring;
import io.flowcatalyst.platform.ingestion.IngestionReach;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest;
import io.flowcatalyst.platform.ingestion.Problems;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.SecretSteering;
import io.flowcatalyst.platform.ingestion.Source;
import io.flowcatalyst.platform.ingestion.SourceAddressGuard;
import io.flowcatalyst.platform.ingestion.api.IngestionApi.State;
import io.flowcatalyst.platform.ingestion.operations.Access;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;

/// The "test connection" routes (`docs/spec/ingestion.md` §13.4; Go
/// `api/tests.go`). The test is pull-based: the request is queued here, a
/// runtime that carries the kind receives it in its next poll and posts the
/// result through its report, and the page reads the result from the GET.
///
/// | Method | Path | Permission | Status |
/// |---|---|---|---|
/// | POST | `/api/ingestion-tests` | test | 202; 400 `INGESTION_TEST_INVALID`, `INGESTION_INVALID`, `INGESTION_CONFIG_MISSING`, `INGESTION_CONFIG_KEY_UNKNOWN`; 403; 404 |
/// | GET | `/api/ingestion-tests/{id}` | test | 200; 403; 404 `INGESTION_TEST_NOT_FOUND` |
final class IngestionTestApi {

    private IngestionTestApi() {
    }

    static void register(Routes routes, State s) {
        Routes write = routes.in(Group.API_WRITE);
        write.post("/api/ingestion-tests", Auth.scoped(ctx -> queueTest(ctx, s)));
        routes.get("/api/ingestion-tests/{id}", Auth.scoped(ctx -> getTest(ctx, s)));
    }

    /// The request names either a saved ingestion (`ingestionId` alone), whose
    /// live definition is tested, or a definition not saved yet with its
    /// `application`, `client` and (for `config: true`) `code`. Either way the
    /// runtime is given the effective definition: the settings of the config
    /// entry the source names, read now.
    private static void queueTest(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, Permission.INGESTION_TEST);
        JsonNode b = ctx.bodyAsClass(JsonNode.class);
        String ingestionId = IngestionDtos.text(b, "ingestionId");
        JsonNode definition = b.get("definition");
        boolean hasDefinition = definition != null && !definition.isNull();
        String application = orEmpty(IngestionDtos.text(b, "application"));
        String client = orEmpty(IngestionDtos.text(b, "client"));
        String applicationId;
        String clientId;
        Definition def;
        if (ingestionId != null && !hasDefinition && application.isEmpty() && client.isEmpty()) {
            Ingestion i = Access.load(s.repo(), ingestionId);
            ingestionId = i.id();
            applicationId = i.applicationId();
            clientId = i.clientId();
            Application app = s.apps().findById(i.applicationId()).orElseThrow(() ->
                    UseCaseException.internal("REPO", "application lookup failed", null));
            def = testable(s, app.code(), i.clientId(), i.code(), i.definition());
            // A definition saved before the outbound guard existed is held to it here: a test
            // sends the runtime where the source points.
            Problems guard = SourceAddressGuard.checkSourceAddresses(def.source());
            if (!guard.isEmpty()) throw guard.toException();
        } else if (ingestionId == null && hasDefinition) {
            def = IngestionDtos.definitionOf(definition);
            Problems p = def.validate();
            if (!p.isEmpty()) throw p.toException();
            // The client is resolved only after the permission check, as for create.
            clientId = IngestionApi.resolveClient(s, client);
            Checks.checkScopeAccess(ac, clientId);
            Application app = s.services().resolver().application(GoText.trimSpace(application));
            IngestionReach.checkApplicationReach(ac, app.id());
            applicationId = app.id();
            // The entry a source names is read now, and the runtime is given the effective
            // definition; an entry that is not there stops the test.
            def = testable(s, app.code(), clientId, GoText.trimSpace(orEmpty(IngestionDtos.text(b, "code"))), def);
            // Trying an unsaved definition runs it on a runtime, so it needs what creating it
            // would: the kind's permission, the runtime identity, the secrets it points (the
            // outbound guard is in validate, above), judged on the effective definition.
            IngestionAuthoring.checkAuthor(ac, new SecretSteering.Change(null, null, def, List.of()), s.services().kinds());
        } else {
            throw UseCaseException.validation("INGESTION_TEST_INVALID", "name either ingestionId, or application, client and definition");
        }
        String testedId = ingestionId;
        String app = applicationId;
        String clt = clientId;
        Definition tested = def;
        IngestionTestRequest t = s.uow().inTransaction(tx -> s.repo().queueTest(tx.dbTx(), testedId, app, clt, tested,
                ac.principalId(), Instant.now()));
        ctx.status(202).json(respond(s, t));
    }

    /// The definition a runtime is given to test (Go `testable`): `def` with the
    /// settings of its config entry. A test needs them to try anything, so an
    /// entry that is missing or invalid is a 400 (`INGESTION_CONFIG_MISSING`,
    /// the entry's problems) rather than a queued test no runtime could run.
    /// `code` is the ingestion's, the entry's key for `config: true`; an unsaved
    /// definition tested without one cannot use it.
    static Definition testable(State s, String applicationCode, String clientId, String code, Definition def) {
        if (!(def.source() instanceof Source.Configured c)) return def;
        if (c.config() instanceof ConfigRef.Own && code.isEmpty()) {
            throw UseCaseException.validation("INGESTION_CONFIG_KEY_UNKNOWN",
                    "the source says config: true, the ingestion's code, which this test was not given; send code, or name the key");
        }
        Resolved res = s.services().configs().resolve(applicationCode, clientId, code, def);
        return switch (res.status()) {
            case MISSING -> throw UseCaseException.validation("INGESTION_CONFIG_MISSING",
                    "the config entry " + res.key() + " is not set for this client; set it (PUT /api/ingestions/{id}/config) before testing");
            case INVALID -> throw entryProblems(res).toException();
            case INLINE, SET -> res.definition();
        };
    }

    /// The problems of an invalid entry, each saying whose they are (Go `operations.EntryProblems`).
    private static Problems entryProblems(Resolved r) {
        return new Problems(r.problems().errors().stream()
                .map(p -> new Problems.FieldError(p.field(), p.code(), "(config entry " + r.key() + ") " + p.message()))
                .toList());
    }

    private static void getTest(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, Permission.INGESTION_TEST);
        String id = ctx.pathParam("id");
        IngestionTestRequest t = s.repo().findTest(id).orElseThrow(() ->
                UseCaseException.notFound("INGESTION_TEST_NOT_FOUND", "Ingestion test not found: " + id));
        Checks.checkScopeAccess(ac, t.clientId());
        IngestionReach.checkApplicationReach(ac, t.applicationId());
        ctx.json(respond(s, t));
    }

    /// A request as it reads now, with the notice that no runtime carries its
    /// kind while that is so (the request then expires unanswered, which is not
    /// a failure of the source).
    private static IngestionDtos.IngestionTestResponse respond(State s, IngestionTestRequest t) {
        Predicate<String> carries = s.runtimeKinds().anyLiveRuntimeCarries();
        IngestionTestRequest.Status status = t.effectiveStatus(Instant.now());
        String notice = status == IngestionTestRequest.Status.PENDING && !carries.test(t.kind()) ? IngestionApi.NO_RUNTIME_NOTICE : null;
        return IngestionDtos.IngestionTestResponse.of(t, status, notice);
    }

    private static String orEmpty(String v) {
        return v == null ? "" : v;
    }
}
