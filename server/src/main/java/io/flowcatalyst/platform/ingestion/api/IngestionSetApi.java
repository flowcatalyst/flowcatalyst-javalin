package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.GoText;
import io.flowcatalyst.platform.ingestion.IngestionFile;
import io.flowcatalyst.platform.ingestion.IngestionSet;
import io.flowcatalyst.platform.ingestion.IngestionSetRepository;
import io.flowcatalyst.platform.ingestion.SetArchiveStore;
import io.flowcatalyst.platform.ingestion.operations.ApplySet;
import io.flowcatalyst.platform.ingestion.operations.ApplySetCommand;
import io.flowcatalyst.platform.ingestion.operations.IngestionServices;
import io.flowcatalyst.platform.ingestion.operations.ReleaseSet;
import io.flowcatalyst.platform.ingestion.operations.ReleaseSetCommand;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/// The set routes (`docs/spec/ingestion.md` §10.7; Go `api/sets.go`): a set
/// owns the ingestions it applied from definition files until it is released.
/// Mounted with the ingestion routes, only while `FC_INGESTION_ENABLED` is on.
///
/// | Method | Path | Permission | Status |
/// |---|---|---|---|
/// | GET | `/api/ingestion-sets` | view, at anchor tier and not application-scoped | 200 |
/// | PUT | `/api/ingestion-sets/{name}` (`?dryRun`) | set apply | 200 |
/// | GET | `/api/ingestion-sets/{name}/applies` | view, as the list | 200 |
/// | GET | `/api/ingestion-sets/{name}/applies/{applyId}` | view, as the list | 200 |
/// | POST | `/api/ingestion-sets/{name}/applies/{applyId}/reapply` (`?dryRun`) | set apply | 200 |
/// | POST | `/api/ingestion-sets/{name}/release` | set apply | 200 |
public final class IngestionSetApi {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionSetApi.class);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /// The most files an apply keeps, and their size in all (Go counts bytes).
    static final int MAX_FILES = 500;
    static final int MAX_FILE_CHARS = 2_000_000;

    private IngestionSetApi() {
    }

    public record State(IngestionServices services, IngestionSetRepository sets, SetArchiveStore archive, UnitOfWork uow) {
        public State {
            Objects.requireNonNull(services, "services");
            Objects.requireNonNull(sets, "sets");
            Objects.requireNonNull(archive, "archive");
            Objects.requireNonNull(uow, "uow");
        }
    }

    public static void register(Routes routes, State s) {
        Routes write = routes.in(Group.API_WRITE);
        routes.get("/api/ingestion-sets", Auth.scoped(ctx -> list(ctx, s)));
        write.put("/api/ingestion-sets/{name}", Auth.scoped(ctx -> apply(ctx, s)));
        routes.get("/api/ingestion-sets/{name}/applies", Auth.scoped(ctx -> listApplies(ctx, s)));
        routes.get("/api/ingestion-sets/{name}/applies/{applyId}", Auth.scoped(ctx -> getApply(ctx, s)));
        write.post("/api/ingestion-sets/{name}/applies/{applyId}/reapply", Auth.scoped(ctx -> reapply(ctx, s)));
        write.post("/api/ingestion-sets/{name}/release", Auth.scoped(ctx -> release(ctx, s)));
    }

    // ── Wire shapes (the lockfile's) ───────────────────────────────────────

    public record IngestionSetResponse(String id, String name, int ingestions, Instant createdAt, Instant updatedAt) {
    }

    public record IngestionSetListResponse(List<IngestionSetResponse> sets) {
    }

    public record IngestionSetPlanResponse(String name, boolean dryRun, String applyId, List<IngestionSet.Change> changes) {
    }

    public record IngestionSetApplyResponse(String id, String set, Instant appliedAt, String appliedBy, String goingBackTo,
                                            int items, int files, List<IngestionSet.Change> changes) {
        static IngestionSetApplyResponse of(String set, IngestionSet.Apply a) {
            return new IngestionSetApplyResponse(a.id(), set, a.appliedAt(), a.appliedBy(), a.summary().goingBackTo(),
                    a.summary().items(), a.summary().files(), a.summary().changes());
        }
    }

    public record IngestionSetApplyListResponse(List<IngestionSetApplyResponse> applies) {
    }

    public record IngestionSetArchiveResponse(String set, String applyId, Instant appliedAt, String appliedBy, String goingBackTo,
                                              List<JsonNode> items, List<IngestionSet.SetFile> files) {
    }

    public record IngestionSetReleaseResponse(String name, int released) {
    }

    // ── Handlers ───────────────────────────────────────────────────────────

    /// The view permission, for a caller who sees every client and
    /// application: a set spans them, and its list and history name them all.
    private static void canReadSets() {
        AuthContext ac = Auth.current();
        Checks.require(ac, Permission.INGESTION_VIEW);
        if (!ac.isAnchor() || ac.isApplicationScoped()) {
            throw UseCaseException.authorization("INGESTION_SET_ANCHOR_ONLY",
                    "sets span clients and applications: only a caller that reaches all of them lists or reads them");
        }
    }

    private static void list(Exchange ctx, State s) {
        canReadSets();
        List<IngestionSetResponse> out = s.sets().list().stream()
                .map(x -> new IngestionSetResponse(x.id(), x.name(), x.ingestions(), x.createdAt(), x.updatedAt())).toList();
        ctx.json(new IngestionSetListResponse(out));
    }

    private static void apply(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_SET_APPLY);
        JsonNode body = ctx.bodyAsClass(JsonNode.class);
        List<IngestionFile> items = new ArrayList<>();
        int n = 0;
        for (JsonNode item : body.path("items")) {
            try {
                items.add(fileOf(item));
            } catch (UseCaseException e) {
                throw ApplySet.inItem(n, e);
            }
            n++;
        }
        List<IngestionSet.SetFile> files = setFiles(body.path("files"));
        runApply(ctx, s, new ApplySetCommand(ctx.pathParam("name"), items, files, dryRun(ctx), null));
    }

    private static void runApply(Exchange ctx, State s, ApplySetCommand cmd) {
        ApplySet.Result res = ApplySet.of(s.services(), s.sets(), s.archive()).run(s.uow(), cmd, Auth.executionContext());
        // The applies no longer kept: their archives go once the rows are gone. A store
        // that cannot delete leaves garbage, not a wrong answer.
        for (String digest : res.forgotten()) {
            try {
                s.archive().delete(digest);
            } catch (SetArchiveStore.Unavailable e) {
                LOG.atWarn().setMessage("ingestion set archive is no longer kept and could not be removed")
                        .addKeyValue("set", res.set()).addKeyValue("digest", digest).addKeyValue("err", e.getMessage()).log();
            }
        }
        ctx.json(new IngestionSetPlanResponse(res.set(), res.dryRun(), res.applyId(), res.changes()));
    }

    private static IngestionSet findSet(State s, String name) {
        return s.sets().findByName(name).orElseThrow(() ->
                UseCaseException.notFound("INGESTION_SET_NOT_FOUND", "Ingestion set not found: " + name));
    }

    private static void listApplies(Exchange ctx, State s) {
        canReadSets();
        IngestionSet set = findSet(s, ctx.pathParam("name"));
        List<IngestionSetApplyResponse> out = s.sets().listApplies(set.id()).stream()
                .map(a -> IngestionSetApplyResponse.of(set.name(), a)).toList();
        ctx.json(new IngestionSetApplyListResponse(out));
    }

    private static void getApply(Exchange ctx, State s) {
        canReadSets();
        Read read = readApply(s, ctx.pathParam("name"), ctx.pathParam("applyId"));
        IngestionSet.Archive a = read.archive();
        List<JsonNode> items = a.items().stream().map(IngestionSetApi::itemOf).toList();
        ctx.json(new IngestionSetArchiveResponse(a.set(), a.applyId(), a.appliedAt(), a.appliedBy(), a.goingBackTo(), items, a.files()));
    }

    private record Read(IngestionSet set, IngestionSet.Apply apply, IngestionSet.Archive archive) {
    }

    /// A kept apply and the archive of what it was given: 404
    /// `INGESTION_SET_APPLY_NOT_FOUND` when the set does not keep it or the
    /// store no longer holds the archive.
    private static Read readApply(State s, String name, String applyId) {
        IngestionSet set = findSet(s, name);
        UseCaseException noApply = UseCaseException.notFound("INGESTION_SET_APPLY_NOT_FOUND", "the set does not keep apply " + applyId);
        IngestionSet.Apply apply = s.sets().findApply(set.id(), applyId).orElseThrow(() -> noApply);
        if (apply.archiveDigest().isEmpty()) throw noApply;
        byte[] data;
        try {
            data = s.archive().open(apply.archiveDigest()).orElseThrow(() -> noApply);
        } catch (SetArchiveStore.Unavailable e) {
            throw UseCaseException.internal("INGESTION_SET_ARCHIVE_UNAVAILABLE", "the set archive could not be read; try again", e);
        }
        return switch (IngestionSet.Archive.decode(data)) {
            case Result.Ok<IngestionSet.Archive, String>(IngestionSet.Archive a) -> new Read(set, apply, a);
            case Result.Err<IngestionSet.Archive, String>(String why) -> throw UseCaseException.internal(
                    "INGESTION_SET_ARCHIVE_UNAVAILABLE", "the set archive could not be read; try again",
                    new IllegalStateException("set archive " + apply.archiveDigest() + " does not parse: " + why));
        };
    }

    private static void reapply(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_SET_APPLY);
        String name = ctx.pathParam("name");
        Read read = readApply(s, name, ctx.pathParam("applyId"));
        runApply(ctx, s, new ApplySetCommand(name, read.archive().items(), read.archive().files(), dryRun(ctx), read.apply().id()));
    }

    private static void release(Exchange ctx, State s) {
        Checks.require(Auth.current(), Permission.INGESTION_SET_APPLY);
        ReleaseSet.Result res = ReleaseSet.of(s.services(), s.sets()).run(s.uow(), new ReleaseSetCommand(ctx.pathParam("name")),
                Auth.executionContext());
        ctx.json(new IngestionSetReleaseResponse(res.name(), res.released()));
    }

    // ── Request reading ────────────────────────────────────────────────────

    /// An item read as a definition file (Go `IngestionSetItem.file`).
    static IngestionFile fileOf(JsonNode item) {
        Definition def = IngestionDtos.definitionOf(item);
        Boolean active = IngestionDtos.flag(item, "active");
        return new IngestionFile(orEmpty(IngestionDtos.text(item, "application")), orEmpty(IngestionDtos.text(item, "client")),
                orEmpty(IngestionDtos.text(item, "code")), active, def);
    }

    /// An archived item as the wire writes it (`IngestionSetItem`): the
    /// identity, `active` when it says, then the definition's own fields.
    static JsonNode itemOf(IngestionFile f) {
        ObjectNode o = NODES.objectNode();
        o.put("application", f.application()).put("client", f.client()).put("code", f.code());
        if (f.active() != null) o.put("active", f.active());
        ObjectNode d = f.definition().toJson();
        o.set("name", d.get("name"));
        if (f.definition().keepFailedPayloads()) o.put("keepFailedPayloads", true);
        o.set("source", d.get("source"));
        o.set("split", d.get("split"));
        o.set("target", d.get("target"));
        return o;
    }

    /// The files kept with an apply, checked (400 `INGESTION_SET_FILES_INVALID`).
    static List<IngestionSet.SetFile> setFiles(JsonNode files) {
        if (files.size() > MAX_FILES) {
            throw UseCaseException.validation("INGESTION_SET_FILES_INVALID", "files: at most " + MAX_FILES + " files");
        }
        List<IngestionSet.SetFile> out = new ArrayList<>();
        long chars = 0;
        int n = 0;
        for (JsonNode f : files) {
            String path = f.path("path").asString("");
            String content = f.path("content").asString("");
            if (GoText.isBlank(path) || path.getBytes(StandardCharsets.UTF_8).length > 300) {
                throw UseCaseException.validation("INGESTION_SET_FILES_INVALID", "files[" + n + "].path: must be 1 to 300 characters");
            }
            chars += content.getBytes(StandardCharsets.UTF_8).length;
            out.add(new IngestionSet.SetFile(path, content));
            n++;
        }
        if (chars > MAX_FILE_CHARS) {
            throw UseCaseException.validation("INGESTION_SET_FILES_INVALID", "files: at most " + MAX_FILE_CHARS + " characters in all");
        }
        return out;
    }

    /// `?dryRun`, as Go's `strconv.ParseBool` reads it true (the lockfile's
    /// request validation has refused what it does not read).
    private static boolean dryRun(Exchange ctx) {
        String v = ctx.queryParam("dryRun");
        return v != null && switch (v) {
            case "1", "t", "T", "TRUE", "true", "True" -> true;
            default -> false;
        };
    }

    private static String orEmpty(String v) {
        return v == null ? "" : v;
    }
}
