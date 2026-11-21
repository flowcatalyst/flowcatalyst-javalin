package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.audit.AuditLog;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.ingestion.BuiltInKind;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.GoText;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionFailure;
import io.flowcatalyst.platform.ingestion.IngestionFailureRepository;
import io.flowcatalyst.platform.ingestion.IngestionReach;
import io.flowcatalyst.platform.ingestion.IngestionRepository;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeKinds;
import io.flowcatalyst.platform.ingestion.IngestionVersion;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.RuntimeKind;
import io.flowcatalyst.platform.ingestion.SourceKinds;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionFailureListResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionFailureResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionHistoryEntry;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionHistoryResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionListResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionSourceKindListResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionSourceKindResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionVersionListResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.IngestionVersionResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionDtos.SaveOutcome;
import io.flowcatalyst.platform.ingestion.operations.Access;
import io.flowcatalyst.platform.ingestion.operations.CreateCommand;
import io.flowcatalyst.platform.ingestion.operations.CreateIngestion;
import io.flowcatalyst.platform.ingestion.operations.DeleteCommand;
import io.flowcatalyst.platform.ingestion.operations.DeleteIngestion;
import io.flowcatalyst.platform.ingestion.operations.DismissFailure;
import io.flowcatalyst.platform.ingestion.operations.DismissFailureCommand;
import io.flowcatalyst.platform.ingestion.operations.IngestionServices;
import io.flowcatalyst.platform.ingestion.operations.MakeVersionLive;
import io.flowcatalyst.platform.ingestion.operations.MakeVersionLiveCommand;
import io.flowcatalyst.platform.ingestion.operations.PauseCommand;
import io.flowcatalyst.platform.ingestion.operations.PauseIngestion;
import io.flowcatalyst.platform.ingestion.operations.ResumeIngestion;
import io.flowcatalyst.platform.ingestion.operations.SaveResult;
import io.flowcatalyst.platform.ingestion.operations.SaveVersion;
import io.flowcatalyst.platform.ingestion.operations.SaveVersionCommand;
import io.flowcatalyst.platform.ingestion.operations.UpdateCommand;
import io.flowcatalyst.platform.ingestion.operations.UpdateIngestion;
import io.flowcatalyst.platform.shared.apicommon.QueryParams;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/// The ingestion routes (`docs/spec/ingestion.md` §8.12; Go `ingestion/api`).
/// Mounted only while `FC_INGESTION_ENABLED` is on, so off they answer 404. A
/// handler checks the route's permission, reads the request, runs the
/// operation and answers the ingestion as it now is. Paths, methods, status
/// codes and shapes are the lockfile's.
///
/// | Method | Path | Permission | Status |
/// |---|---|---|---|
/// | GET | `/api/ingestions` | view | 200 |
/// | POST | `/api/ingestions` | create | 201 |
/// | GET | `/api/ingestions/{id}` | view | 200 |
/// | PUT | `/api/ingestions/{id}` | update | 200 |
/// | DELETE | `/api/ingestions/{id}` | delete | 204 |
/// | POST | `/api/ingestions/{id}/pause`, `/resume` | update | 200 |
/// | GET | `/api/ingestions/{id}/versions` | view | 200 |
/// | POST | `/api/ingestions/{id}/versions` | update (and promote when live) | 201 |
/// | POST | `/api/ingestions/{id}/versions/{version}/live` | promote | 200 |
/// | GET | `/api/ingestions/{id}/definition` | view | 200 (`application/yaml`) |
/// | GET | `/api/ingestions/{id}/history` | view | 200 |
/// | GET | `/api/ingestions/{id}/failures` | view | 200 |
/// | POST | `/api/ingestions/{id}/failures/{failureId}/dismiss` | update | 200 |
/// | GET | `/api/ingestion-source-kinds` | view | 200 |
///
/// The config entry's and secrets' routes are [IngestionConfigApi]'s, the
/// "test connection" routes [IngestionTestApi]'s and the trace routes
/// [IngestionTraceApi]'s, mounted with these.
public final class IngestionApi {

    /// The notice of a running ingestion whose kind no live runtime carries.
    static final String NO_RUNTIME_NOTICE = "no runtime carries this kind";

    private IngestionApi() {
    }

    /// The handlers' dependencies.
    public record State(IngestionServices services, IngestionRuntimeKinds runtimeKinds, ApplicationRepository apps,
                        ClientRepository clients, AuditLogRepository audit, UnitOfWork uow) {
        public State {
            Objects.requireNonNull(services, "services");
            Objects.requireNonNull(runtimeKinds, "runtimeKinds");
            Objects.requireNonNull(apps, "apps");
            Objects.requireNonNull(clients, "clients");
            Objects.requireNonNull(audit, "audit");
            Objects.requireNonNull(uow, "uow");
        }

        IngestionRepository repo() {
            return services.repo();
        }
    }

    /// The routes with the trace settings' defaults (tests).
    public static void register(Routes routes, State s) {
        register(routes, s, io.flowcatalyst.platform.ingestion.IngestionTrace.Settings.defaults());
    }

    /// The routes, the trace routes with `trace`'s pickup grace.
    public static void register(Routes routes, State s, io.flowcatalyst.platform.ingestion.IngestionTrace.Settings trace) {
        Routes write = routes.in(Group.API_WRITE);
        routes.get("/api/ingestions", Auth.scoped(ctx -> list(ctx, s)));
        write.post("/api/ingestions", Auth.scoped(ctx -> create(ctx, s)));
        routes.get("/api/ingestions/{id}", Auth.scoped(ctx -> getById(ctx, s)));
        write.put("/api/ingestions/{id}", Auth.scoped(ctx -> update(ctx, s)));
        write.delete("/api/ingestions/{id}", Auth.scoped(ctx -> delete(ctx, s)));
        write.post("/api/ingestions/{id}/pause", Auth.scoped(ctx -> pause(ctx, s)));
        write.post("/api/ingestions/{id}/resume", Auth.scoped(ctx -> resume(ctx, s)));
        routes.get("/api/ingestions/{id}/versions", Auth.scoped(ctx -> listVersions(ctx, s)));
        write.post("/api/ingestions/{id}/versions", Auth.scoped(ctx -> saveVersion(ctx, s)));
        write.post("/api/ingestions/{id}/versions/{version}/live", Auth.scoped(ctx -> makeLive(ctx, s)));
        routes.get("/api/ingestions/{id}/definition", Auth.scoped(ctx -> definition(ctx, s)));
        routes.get("/api/ingestions/{id}/history", Auth.scoped(ctx -> history(ctx, s)));
        routes.get("/api/ingestions/{id}/failures", Auth.scoped(ctx -> failures(ctx, s)));
        write.post("/api/ingestions/{id}/failures/{failureId}/dismiss", Auth.scoped(ctx -> dismissFailure(ctx, s)));
        routes.get("/api/ingestion-source-kinds", Auth.scoped(ctx -> sourceKinds(ctx, s)));
        IngestionConfigApi.register(routes, s);
        IngestionTestApi.register(routes, s);
        IngestionTraceApi.register(routes, s, trace);
    }

    // ── Handlers ───────────────────────────────────────────────────────────

    private static void list(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, Permission.INGESTION_VIEW);
        var reach = IngestionReach.listReach(ac);
        String status = optional(ctx.queryParam("status"));
        int limit = QueryParams.intParam(ctx, "limit").orElse(0);
        String clientId = null;
        String clientRef = ctx.queryParam("clientId");
        if (clientRef != null && !clientRef.isEmpty()) clientId = resolveClient(s, clientRef);
        var page = s.repo().list(new IngestionRepository.ListFilter(optional(ctx.queryParam("applicationCode")), clientId,
                optional(ctx.queryParam("q")), status == null ? null : IngestionRepository.Status.parseWire(status),
                optional(ctx.queryParam("kind")), reach.clients(), reach.applications(),
                optional(ctx.queryParam("after")), limit));
        List<String> shown = page.items().stream().map(item -> item.ingestion().id()).toList();
        Function<Ingestion, String> notice = runtimeNotices(s, shown);
        Map<String, IngestionFailureRepository.Notices> notices = s.services().failures().noticesOf(shown);
        List<IngestionResponse> out = new ArrayList<>();
        for (var item : page.items()) {
            Ingestion i = item.ingestion();
            out.add(IngestionResponse.of(i, item.applicationCode(), item.clientIdentifier(), shown(ac, s, item.applicationCode(), i),
                    notice.apply(i), notices.getOrDefault(i.id(), IngestionFailureRepository.Notices.NONE)));
        }
        ctx.json(new IngestionListResponse(out, page.next(), page.next() != null));
    }

    private static void getById(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_VIEW);
        ctx.json(respond(s, find(s, ctx.pathParam("id"))));
    }

    /// The coarse permission here; reach in the use case. The client reference
    /// is resolved only after the permission check, so a caller without it
    /// learns nothing about which clients exist.
    private static void create(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_CREATE);
        JsonNode body = ctx.bodyAsClass(JsonNode.class);
        Definition def = IngestionDtos.definitionOf(body);
        String clientId = resolveClient(s, IngestionDtos.text(body, "client"));
        Boolean requested = IngestionDtos.flag(body, "live");
        // Live by default; without promote the first version is a draft (owner ruling
        // 2026-10-25), whatever the request asked.
        boolean live = Access.liveIfPermitted(requested == null || requested);
        var cmd = new CreateCommand(orEmpty(IngestionDtos.text(body, "application")), clientId,
                orEmpty(IngestionDtos.text(body, "code")), def, live, IngestionDtos.text(body, "note"));
        var event = CreateIngestion.of(s.services()).run(s.uow(), cmd, Auth.executionContext());
        Ingestion created = s.repo().findById(event.ingestionId()).orElseThrow(() -> Access.notFound(event.ingestionId()));
        // The outcome names the event's version, the live one: 0 for a draft, as Go answers
        // (spec §8.12: Go's own documentation says a draft's outcome names the draft).
        var outcome = live ? SaveResult.Outcome.SAVED : SaveResult.Outcome.DRAFT;
        var save = SaveOutcome.of(new SaveResult(created, outcome, event.version(), List.of()));
        ctx.status(201).json(respond(s, created).withSave(save, List.of()));
    }

    /// An update that changes nothing answers 200 with the ingestion as it is;
    /// `save` says what the update did.
    private static void update(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_UPDATE);
        JsonNode body = ctx.bodyAsClass(JsonNode.class);
        Definition def = IngestionDtos.definitionOf(body);
        var cmd = new UpdateCommand(ctx.pathParam("id"), IngestionDtos.number(body, "expectedVersion"), def,
                IngestionDtos.text(body, "note"));
        SaveResult res = UpdateIngestion.of(s.services()).run(s.uow(), cmd, Auth.executionContext());
        // The answer shows the live definition; the warnings of the one just saved (a draft
        // over a live version, say) are added to its own.
        ctx.json(respond(s, reload(s, res.ingestion().id())).withSave(SaveOutcome.of(res), res.warnings()));
    }

    private static void delete(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_DELETE);
        DeleteIngestion.of(s.services()).run(s.uow(), new DeleteCommand(ctx.pathParam("id")), Auth.executionContext());
        ctx.status(204);
    }

    private static void pause(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_UPDATE);
        String id = ctx.pathParam("id");
        PauseIngestion.of(s.services()).run(s.uow(), new PauseCommand(id), Auth.executionContext());
        ctx.json(respond(s, reload(s, id)));
    }

    private static void resume(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_UPDATE);
        String id = ctx.pathParam("id");
        ResumeIngestion.of(s.services()).run(s.uow(), new PauseCommand(id), Auth.executionContext());
        ctx.json(respond(s, reload(s, id)));
    }

    private static void listVersions(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_VIEW);
        Ingestion i = find(s, ctx.pathParam("id"));
        List<IngestionVersionResponse> out = s.repo().listVersions(i.id()).stream()
                .map(v -> IngestionVersionResponse.of(v, i.version())).toList();
        ctx.json(new IngestionVersionListResponse(out));
    }

    private static void saveVersion(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, Permission.INGESTION_UPDATE);
        JsonNode body = ctx.bodyAsClass(JsonNode.class);
        boolean live = Boolean.TRUE.equals(IngestionDtos.flag(body, "live"));
        if (live) Checks.require(ac, Permission.INGESTION_PROMOTE);
        Definition def = IngestionDtos.definitionOf(body);
        String id = ctx.pathParam("id");
        var cmd = new SaveVersionCommand(id, def, live, IngestionDtos.text(body, "note"));
        SaveResult res = SaveVersion.of(s.services()).run(s.uow(), cmd, Auth.executionContext());
        IngestionVersion v = s.repo().findVersion(id, res.version()).orElseThrow(() ->
                UseCaseException.internal("REPO", "post-save version reload failed", null));
        ctx.status(201).json(IngestionVersionResponse.of(v, res.ingestion().version()).withSave(SaveOutcome.of(res), res.warnings()));
    }

    private static void makeLive(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_PROMOTE);
        String id = ctx.pathParam("id");
        int version = pathVersion(ctx);
        MakeVersionLive.of(s.services()).run(s.uow(), new MakeVersionLiveCommand(id, version), Auth.executionContext());
        ctx.json(respond(s, reload(s, id)));
    }

    /// The ingestion as a definition file, the YAML `fcdev ingest apply` reads
    /// back (`docs/spec/ingestion.md` §9.4). The client is written by its
    /// identifier, which ports between environments; `active` is the state it
    /// is in. A definition that does not render (an extension's source with no
    /// settings, as in Go) answers 500 `MARSHAL`.
    private static void definition(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_VIEW);
        Ingestion i = find(s, ctx.pathParam("id"));
        Application app = s.apps().findById(i.applicationId()).orElseThrow(() ->
                UseCaseException.internal("REPO", "application lookup failed", null));
        Client c = s.clients().findById(i.clientId()).orElseThrow(() ->
                UseCaseException.internal("REPO", "client lookup failed", null));
        var file = new io.flowcatalyst.platform.ingestion.IngestionFile(app.code(), c.identifier(), i.code(), i.active(), i.definition());
        String yaml = switch (file.yaml()) {
            case io.flowcatalyst.sdk.result.Result.Ok<String, io.flowcatalyst.platform.ingestion.IngestionFile.RenderError>(String text) -> text;
            case io.flowcatalyst.sdk.result.Result.Err<String, io.flowcatalyst.platform.ingestion.IngestionFile.RenderError>(var why) ->
                    throw UseCaseException.internal("MARSHAL", "definition does not render", new IllegalStateException(why.message()));
        };
        ctx.contentType("application/yaml").result(yaml);
    }

    /// The ingestion's rows of the audit log, newest first: who did what and
    /// when, written by the use-case envelope with every change.
    private static void history(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_VIEW);
        Ingestion i = find(s, ctx.pathParam("id"));
        int limit = QueryParams.intParam(ctx, "limit").orElse(0);
        if (limit <= 0) limit = 50;
        int offset = QueryParams.intParam(ctx, "offset").orElse(0);
        // One more than the page, to know whether there is a next one.
        List<AuditLog> rows = s.audit().findWithFilters(
                new AuditLogRepository.ListFilter("Ingestion", i.id(), null, null, null, null), limit + 1, offset);
        List<IngestionHistoryEntry> entries = rows.stream().limit(limit).map(IngestionHistoryEntry::of).toList();
        ctx.json(new IngestionHistoryResponse(entries, rows.size() > limit));
    }

    private static void failures(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_VIEW);
        Ingestion i = find(s, ctx.pathParam("id"));
        String category = optional(ctx.queryParam("category"));
        var page = s.services().failures().list(i.id(), new IngestionFailureRepository.Filter(
                goBool(ctx.queryParam("undismissed")),
                category == null ? null : IngestionFailure.Category.fromWire(category).orElseThrow(() ->
                        QueryParams.validation(List.of(QueryParams.error("expected value to be one of \"payload, rejected\"",
                                "category", category)))),
                optional(ctx.queryParam("after")), QueryParams.intParam(ctx, "limit").orElse(0)));
        ctx.json(new IngestionFailureListResponse(page.items().stream().map(IngestionFailureResponse::of).toList(),
                page.next(), page.next() != null));
    }

    /// Dismissing one already dismissed answers it as it is and writes nothing.
    private static void dismissFailure(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_UPDATE);
        var cmd = new DismissFailureCommand(ctx.pathParam("id"), ctx.pathParam("failureId"));
        var res = DismissFailure.of(s.services()).run(s.uow(), cmd, Auth.executionContext());
        ctx.json(IngestionFailureResponse.of(res.failure()));
    }

    /// The platform's own kinds, then the kinds the live runtimes report: the
    /// catalogue the definition form is drawn from, so it is global (no
    /// ingestion's reach applies, only the view permission).
    private static void sourceKinds(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_VIEW);
        List<IngestionSourceKindResponse> kinds = new ArrayList<>();
        for (BuiltInKind k : BuiltInKind.values()) {
            if (k == BuiltInKind.CUSTOM) continue;
            kinds.add(new IngestionSourceKindResponse(k.wire(), null, true, k.singleOwner(), null, null));
        }
        for (RuntimeKind k : s.runtimeKinds().liveKinds()) {
            if (BuiltInKind.isBuiltIn(k.kind())) continue; // a runtime cannot redefine a platform kind
            kinds.add(new IngestionSourceKindResponse(k.kind(), k.description().isEmpty() ? null : k.description(), false,
                    BuiltInKind.CUSTOM.singleOwner(), k.requiredPermission().isEmpty() ? null : k.requiredPermission(),
                    k.settings() == null || k.settings().isNull() ? null : k.settings()));
        }
        ctx.json(new IngestionSourceKindListResponse(kinds));
    }

    // ── Read-side helpers ──────────────────────────────────────────────────

    /// A request's client reference (the `clt_` id or the identifier) as the
    /// client id: 400 `CLIENT_REQUIRED` when blank, 404 `CLIENT_NOT_FOUND` when
    /// it names no client, so a reference to nothing never reaches a query.
    static String resolveClient(State s, String raw) {
        String ref = raw == null ? "" : GoText.trimSpace(raw);
        if (ref.isEmpty()) throw UseCaseException.validation("CLIENT_REQUIRED", "client is required");
        // Identifiers are stored lower-case.
        Optional<Client> c = s.clients().findById(ref).or(() -> s.clients().findByIdentifier(GoText.toLower(ref)));
        return c.map(Client::id).orElseThrow(() -> UseCaseException.notFound("CLIENT_NOT_FOUND", "Client not found: " + ref));
    }

    /// The ingestion a by-id read acts on, if the caller reaches it.
    private static Ingestion find(State s, String id) {
        return Access.load(s.repo(), id);
    }

    /// The ingestion an operation just changed, read again.
    private static Ingestion reload(State s, String id) {
        return s.repo().findById(id).orElseThrow(() -> Access.notFound(id));
    }

    /// One ingestion's answer, with its application's code and its client's identifier.
    private static IngestionResponse respond(State s, Ingestion i) {
        Application app = s.apps().findById(i.applicationId()).orElseThrow(() ->
                UseCaseException.internal("REPO", "application lookup failed", null));
        Client c = s.clients().findById(i.clientId()).orElseThrow(() ->
                UseCaseException.internal("REPO", "client lookup failed", null));
        var notices = s.services().failures().noticesOf(List.of(i.id()));
        return IngestionResponse.of(i, app.code(), c.identifier(), shown(Auth.current(), s, app.code(), i),
                runtimeNotices(s, List.of(i.id())).apply(i), notices.getOrDefault(i.id(), IngestionFailureRepository.Notices.NONE));
    }

    /// Where the settings stand, as the caller may see it: the settings of the
    /// config entry a source names are shown only to a caller who can update
    /// ingestions; anyone else gets the status and the reference as given,
    /// which the warnings then follow.
    private static Resolved shown(AuthContext ac, State s, String applicationCode, Ingestion i) {
        Resolved res = s.services().configs().resolve(applicationCode, i.clientId(), i.code(), i.definition());
        return IngestionConfigApi.canSeeEntries(ac) ? res : res.redacted(i.definition());
    }

    /// The notice of a running ingestion that runs nowhere (Go
    /// `runtimeNotices`), for the ingestions of an answer (`ids`): that no live
    /// runtime carries its kind (nothing has failed, nobody is there to run it
    /// yet), or, when one does, that no runtime has held a running polled one
    /// for longer than a lease and two minutes ([IngestionUnheld], by the
    /// database's clock and the configured lease). `null` for everything else.
    private static Function<Ingestion, String> runtimeNotices(State s, List<String> ids) {
        Predicate<String> carries = s.runtimeKinds().anyLiveRuntimeCarries();
        Map<String, java.time.Instant> unheld = new io.flowcatalyst.platform.ingestion.IngestionUnheld(s.repo(), s.services().configs())
                .unheld(ids, io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf.database(), s.runtimeKinds().lease());
        return i -> {
            if (!i.isLive()) return null;
            if (!carries.test(SourceKinds.runKind(i.definition().source()))) return NO_RUNTIME_NOTICE;
            java.time.Instant since = unheld.get(i.id());
            if (since != null) return io.flowcatalyst.platform.ingestion.IngestionUnheld.notice(since);
            return null;
        };
    }

    private static int pathVersion(Exchange ctx) {
        String raw = ctx.pathParam("version");
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw QueryParams.validation(List.of(Map.of("message", "invalid integer", "location", "path.version", "value", raw)));
        }
    }

    /// A boolean query parameter as Go's `strconv.ParseBool` reads one true
    /// (the lockfile's request validation has refused anything it does not read).
    private static boolean goBool(String v) {
        return v != null && switch (v) {
            case "1", "t", "T", "TRUE", "true", "True" -> true;
            default -> false;
        };
    }

    private static String optional(String v) {
        return v == null || v.isEmpty() ? null : v;
    }

    private static String orEmpty(String v) {
        return v == null ? "" : v;
    }
}
