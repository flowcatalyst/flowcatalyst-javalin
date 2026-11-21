package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionAuthoring;
import io.flowcatalyst.platform.ingestion.IngestionReach;
import io.flowcatalyst.platform.ingestion.IngestionRepository;
import io.flowcatalyst.platform.ingestion.Problems;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.SecretSteering;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.util.List;

/// Load-or-404 with the reach check, and the checks every save makes
/// (`docs/spec/ingestion.md` §8.10). The coarse permission is the route's;
/// reach needs the row, which is why the by-id operations declare
/// `Authorize.publicAccess()` and call [#load] first in their execute phase.
public final class Access {

    private Access() {
    }

    /// The 404 for an ingestion id that names nothing: `INGESTION_NOT_FOUND`
    /// "Ingestion not found: <id>".
    public static UseCaseException notFound(String id) {
        return UseCaseException.notFound("INGESTION_NOT_FOUND", "Ingestion not found: " + id);
    }

    /// The ingestion `id`, if it exists and the current caller reaches it.
    ///
    /// @throws UseCaseException not-found `INGESTION_NOT_FOUND`; authorization `SCOPE_FORBIDDEN` | `UNAUTHENTICATED`
    public static Ingestion load(IngestionRepository repo, String id) {
        Ingestion i = repo.findById(id).orElseThrow(() -> notFound(id));
        IngestionReach.checkReach(Auth.current(), i);
        return i;
    }

    /// [#load] for an operation that changes the definition: a set owns its
    /// ingestions until it is released, and they are read-only meanwhile
    /// (409 `INGESTION_SET_OWNED`). Pausing and dismissing are not editing.
    static Ingestion loadEditable(IngestionRepository repo, String id) {
        Ingestion i = load(repo, id);
        if (i.managedBy() != null) {
            throw UseCaseException.conflict("INGESTION_SET_OWNED",
                    "the ingestion belongs to set " + i.managedBy() + " and is changed by applying the set, or after releasing it");
        }
        return i;
    }

    static void requireId(String id) {
        UseCaseException.requireNonBlank(id, "ID_REQUIRED", "id is required");
    }

    /// The shape check every operation that takes a definition makes before
    /// anything is read (400 `INGESTION_INVALID`).
    static void validateDefinition(Definition def) {
        Problems p = def.validate();
        if (!p.isEmpty()) throw p.toException();
    }

    /// What names an ingestion's config entry: its application's code, its
    /// client and its own code (`config: true` is the code).
    record Identity(String application, String clientId, String code) {
    }

    /// The identity of a saved ingestion.
    static Identity identityOf(IngestionServices s, Ingestion i) {
        Application app = s.resolver().applicationById(i.applicationId()).orElseThrow(() ->
                UseCaseException.internal("REPO", "application lookup failed", null));
        return new Identity(app.code(), i.clientId(), i.code());
    }

    /// Refuses a caller who may not save `next` over `i` (`null` for a
    /// create), judged on the effective definitions ([IngestionAuthoring#checkAuthor]):
    /// `next` with its entry's settings against the live version with its
    /// entry's settings. An entry that is not there does not stop the save;
    /// the answer's warnings say so. The answer's definition is the effective
    /// one, whose target is the one to resolve.
    static Resolved checkAuthor(IngestionServices s, Ingestion i, Identity who, Definition next) {
        return judge(s, i, who, next, true);
    }

    /// [#checkAuthor], with `validate` false when the effective definition is
    /// not to be judged for its shape again (making a saved version live).
    static Resolved judge(IngestionServices s, Ingestion i, Identity who, Definition next, boolean validate) {
        Resolved nextRes = s.configs().resolve(who.application(), who.clientId(), who.code(), next);
        if (validate && nextRes.status() == Resolved.ConfigStatus.INVALID) {
            throw entryProblems(nextRes).toException();
        }
        Definition current = null;
        Definition live = null;
        if (i != null) {
            current = i.definition();
            if (i.version() > 0) {
                Resolved liveRes = s.configs().resolve(who.application(), who.clientId(), who.code(), i.definition());
                // A live version whose entry is not usable runs nowhere: the save is judged as a first one.
                if (liveRes.runnable()) live = liveRes.definition();
            }
        }
        IngestionAuthoring.checkAuthor(Auth.current(), new SecretSteering.Change(current, live, nextRes.definition(), List.of()), s.kinds());
        return nextRes;
    }

    /// The problems of an invalid entry, each saying whose they are.
    static Problems entryProblems(Resolved r) {
        return new Problems(r.problems().errors().stream()
                .map(p -> new Problems.FieldError(p.field(), p.code(), "(config entry " + r.key() + ") " + p.message()))
                .toList());
    }

    /// Refuses a save that would make a version live for a caller without
    /// `platform:ingestion:ingestion:promote` (owner ruling R3): 403
    /// `INGESTION_PROMOTE_REQUIRED`, `message` saying how to save it without.
    static void requirePromote(String message) {
        var ac = Auth.current();
        if (ac != null && ac.hasPermission(Permission.INGESTION_PROMOTE)) return;
        throw UseCaseException.authorization("INGESTION_PROMOTE_REQUIRED", message);
    }

    static final String PROMOTE_CREATE = "creating a live ingestion needs platform:ingestion:ingestion:promote; "
            + "without it the ingestion is created as a draft that someone who holds the permission makes live";
    static final String PROMOTE_VERSION = "saving a version as live needs platform:ingestion:ingestion:promote; save it with live: false";

    /// What a save that asks for a live version gets: live for a caller who
    /// holds promote, otherwise a draft (owner ruling 2026-10-25: a save
    /// without promote becomes a draft, never a refusal). `requested` false is
    /// always a draft.
    public static boolean liveIfPermitted(boolean requested) {
        var ac = Auth.currentOptional().orElse(null);
        return requested && ac != null && ac.hasPermission(Permission.INGESTION_PROMOTE);
    }

    /// The target of a definition for an existing ingestion, resolved with its
    /// application's code.
    static void checkTarget(IngestionServices s, Ingestion i, Definition def) {
        Application app = s.resolver().applicationById(i.applicationId()).orElseThrow(() ->
                UseCaseException.internal("INGESTION_APPLICATION_MISSING", "the ingestion's application no longer exists", null));
        s.resolver().target(app.code(), i.clientId(), def.target());
    }
}
