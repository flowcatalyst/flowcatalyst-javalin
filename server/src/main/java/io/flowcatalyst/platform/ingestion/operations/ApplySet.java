package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionFile;
import io.flowcatalyst.platform.ingestion.IngestionReach;
import io.flowcatalyst.platform.ingestion.IngestionSet;
import io.flowcatalyst.platform.ingestion.IngestionSetRepository;
import io.flowcatalyst.platform.ingestion.Problems;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.SetArchiveStore;
import io.flowcatalyst.platform.ingestion.Source;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionCreated;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionDeleted;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionManaged;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionSetApplied;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionUpdated;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.TxScopedUnitOfWork;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.TxOperation;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/// Makes a set's ingestions what its items say, in one transaction
/// (`docs/spec/ingestion.md` §10.5; Go `operations/set_apply.go`): creates what
/// is new, saves a changed definition as a new live version, takes in an
/// ingestion of the same application, client and code that was made by hand
/// (changing it if it differs), and deletes what the set owns but no longer
/// lists. An ingestion owned by another set stops the whole apply; whatever
/// fails, an unresolvable reference included, nothing is written.
///
/// An apply that changes something is recorded, with what it was given kept
/// in the set archive, and emits [IngestionSetApplied] after the events of the
/// ingestions it touched; the newest [IngestionSet#MAX_APPLIES] are kept. A dry
/// run makes every check and writes nothing (it does not take the sets' lock).
///
/// The items' versions are made live without the promote permission, as Go
/// makes them: the set apply permission is the authority (owner decision in
/// the ledger).
public final class ApplySet {

    private ApplySet() {
    }

    /// The command the audit log records for an apply: its shape, not the
    /// definitions or the files, which the archive keeps. Named as Go names it,
    /// so the history's `operation` is Go's word.
    public record setAuditCommand(String name, int items, int files, boolean dryRun, String goingBackTo) {
    }

    /// What an apply did, or what a dry run would do.
    ///
    /// @param applyId   the recorded apply; `null` for a dry run and for an apply that changed nothing
    /// @param forgotten the archives of applies no longer kept, to remove once the transaction has committed
    public record Result(String set, boolean dryRun, String applyId, List<IngestionSet.Change> changes, List<String> forgotten) {
        public Result {
            changes = List.copyOf(changes);
            forgotten = List.copyOf(forgotten);
        }
    }

    /// One item resolved against what exists.
    private static final class Planned {
        final IngestionFile file;
        final Application app;
        final Client client;
        final Ingestion existing;
        IngestionSet.Change change;

        Planned(IngestionFile file, Application app, Client client, Ingestion existing, IngestionSet.Change change) {
            this.file = file;
            this.app = app;
            this.client = client;
            this.existing = existing;
            this.change = change;
        }
    }

    public static TxOperation<ApplySetCommand, Result> of(IngestionServices s, IngestionSetRepository sets, SetArchiveStore archive) {
        Objects.requireNonNull(sets, "sets");
        Objects.requireNonNull(archive, "archive");
        return TxOperation.<ApplySetCommand, Result>named("ApplyIngestionSet")
                .validate(cmd -> {
                    Problems p = validate(cmd);
                    if (!p.isEmpty()) throw p.toException();
                })
                // Reach is checked per item in execute, once its client and application are
                // resolved; the coarse "may apply sets" permission is the route's.
                .authorize(Operation.Authorize.publicAccess())
                .execute((scoped, cmd, ec) -> {
                    if (!cmd.dryRun()) sets.lockSets(scoped.dbTx());
                    IngestionSet set = sets.findByName(cmd.name()).orElse(null);
                    List<Planned> items = planItems(s, sets, set, cmd);
                    List<Planned> removals = planRemovals(s, set, items);
                    List<IngestionSet.Change> changes = new ArrayList<>();
                    items.forEach(p -> changes.add(p.change));
                    removals.forEach(p -> changes.add(p.change));
                    if (cmd.dryRun() || changes.stream().allMatch(c -> c.action() == IngestionSet.Action.UNCHANGED)) {
                        return new Result(cmd.name(), cmd.dryRun(), null, changes, List.of());
                    }

                    Instant now = s.clock().instant().truncatedTo(ChronoUnit.MICROS);
                    if (set == null) {
                        set = new IngestionSet(EntityType.INGESTION_SET.generate(), cmd.name(), now, now, 0);
                        sets.insert(scoped.dbTx(), set);
                    }
                    String applyId = EntityType.INGESTION_SET_APPLY.generate();
                    var audit = new setAuditCommand(cmd.name(), cmd.items().size(), cmd.files().size(), false, cmd.goingBackTo());
                    for (int n = 0; n < items.size(); n++) {
                        Planned p = items.get(n);
                        writeItem(scoped, s, set.id(), applyId, p, ec, audit, now);
                        changes.set(n, p.change);
                    }
                    for (Planned p : removals) {
                        scoped.commitDelete(p.existing, s.repo(), IngestionDeleted.of(ec, p.existing), audit);
                    }

                    var applied = new IngestionSet.Archive(cmd.name(), applyId, now, ec.principalId() == null ? "" : ec.principalId(),
                            cmd.goingBackTo(), cmd.items(), cmd.files());
                    IngestionSet.Encoded encoded = applied.encode();
                    // Inside the transaction: when the archive cannot be kept, nothing is applied.
                    try {
                        archive.put(encoded.digest(), encoded.data());
                    } catch (SetArchiveStore.Unavailable e) {
                        throw UseCaseException.internal("INGESTION_SET_ARCHIVE_UNAVAILABLE",
                                "what the apply was given could not be kept in the set archive; nothing was applied", e);
                    }
                    var record = new IngestionSet.Apply(applyId, set.id(), encoded.digest(),
                            new IngestionSet.ApplySummary(cmd.items().size(), cmd.files().size(), cmd.goingBackTo(), changes),
                            ec.principalId(), now);
                    List<String> forgotten = sets.recordApply(scoped.dbTx(), record);
                    sets.touch(scoped.dbTx(), set.id(), now);

                    scoped.emitEvent(IngestionSetApplied.of(ec, set.id(), cmd.name(), applyId, cmd.goingBackTo(),
                            count(changes, IngestionSet.Action.CREATE), count(changes, IngestionSet.Action.CHANGE),
                            count(changes, IngestionSet.Action.ADOPT), count(changes, IngestionSet.Action.REMOVE)), audit);
                    return new Result(cmd.name(), false, applyId, changes, forgotten);
                });
    }

    private static int count(List<IngestionSet.Change> changes, IngestionSet.Action action) {
        return (int) changes.stream().filter(c -> c.action() == action).count();
    }

    /// The shape check: the name, and each item as a create checks it, with
    /// the item's index in the field path.
    static Problems validate(ApplySetCommand cmd) {
        List<Problems.FieldError> problems = new ArrayList<>();
        if (!IngestionSet.validName(cmd.name())) {
            problems.add(new Problems.FieldError("name", Problems.Code.INVALID, "must be lowercase letters, digits and '-', at most 64"));
        }
        for (int n = 0; n < cmd.items().size(); n++) {
            IngestionFile f = cmd.items().get(n);
            List<Problems.FieldError> item = new ArrayList<>(Ingestion.validateCode(f.code()).errors());
            item.addAll(f.validate().errors());
            if (io.flowcatalyst.platform.ingestion.GoText.isBlank(f.application())) {
                item.add(new Problems.FieldError("application", Problems.Code.NOT_NULL, "is required"));
            }
            if (io.flowcatalyst.platform.ingestion.GoText.isBlank(f.client())) {
                item.add(new Problems.FieldError("client", Problems.Code.NOT_NULL, "is required"));
            }
            for (Problems.FieldError p : item) {
                problems.add(new Problems.FieldError("items[" + n + "]." + p.field(), p.code(), p.message()));
            }
        }
        return new Problems(problems);
    }

    /// Resolves every item (its application, client, target and reach), finds
    /// what exists for it, and decides what the apply does. An item for every
    /// client is planned once per client there is now. Nothing is written.
    private static List<Planned> planItems(IngestionServices s, IngestionSetRepository sets, IngestionSet set, ApplySetCommand cmd) {
        AuthContext ac = Auth.current();
        Map<String, Application> apps = new HashMap<>();
        Map<String, Integer> seen = new HashMap<>();
        List<Planned> out = new ArrayList<>();
        List<Client> everyClient = null;
        for (int n = 0; n < cmd.items().size(); n++) {
            IngestionFile f = cmd.items().get(n);
            Application app = apps.get(f.application());
            if (app == null) {
                try {
                    app = s.resolver().application(io.flowcatalyst.platform.ingestion.GoText.trimSpace(f.application()));
                } catch (UseCaseException e) {
                    throw inItem(n, e);
                }
                apps.put(f.application(), app);
            }
            if (!io.flowcatalyst.platform.ingestion.GoText.trimSpace(f.client()).equals(IngestionFile.ALL_CLIENTS)) {
                try {
                    Client c = s.resolver().client(clientRef(f.client()));
                    out.add(planItem(s, sets, set, ac, app, c, f, n, seen));
                } catch (UseCaseException e) {
                    throw inItem(n, e);
                }
                continue;
            }
            if (!Checks.canAccessScope(ac, null)) {
                throw inItem(n, UseCaseException.authorization("SCOPE_FORBIDDEN",
                        "client \"*\" is every client, which needs a caller that reaches every client (anchor tier)"));
            }
            if (everyClient == null) everyClient = s.resolver().clients();
            for (Client c : everyClient) {
                try {
                    out.add(planItem(s, sets, set, ac, app, c, f.withClient(c.identifier()), n, seen));
                } catch (UseCaseException e) {
                    throw inItem(n, prefixed("client " + c.identifier() + ": ", e));
                }
            }
        }
        return out;
    }

    /// Resolves and decides one ingestion: item `n` of the apply, for client `c`.
    private static Planned planItem(IngestionServices s, IngestionSetRepository sets, IngestionSet set, AuthContext ac,
                                    Application app, Client c, IngestionFile f, int n, Map<String, Integer> seen) {
        Checks.checkScopeAccess(ac, c.id());
        IngestionReach.checkApplicationReach(ac, app.id());
        String key = app.id() + "/" + c.id() + "/" + f.code();
        Integer first = seen.putIfAbsent(key, n);
        if (first != null) {
            throw UseCaseException.validation(Problems.CODE,
                    "items[" + n + "].code is also item " + first + "'s, for the same application and client");
        }
        Ingestion existing = s.repo().findByCode(app.id(), c.id(), f.code()).orElse(null);
        // What saving the file over what exists asks of the caller: the kind's permission, the
        // runtime identity, the secrets it points. An entry not there is warned about.
        Resolved effective = Access.checkAuthor(s, existing, new Access.Identity(app.code(), c.id(), f.code()), f.definition());
        s.resolver().target(app.code(), c.id(), effective.definition().target());
        var p = new Planned(f, app, c, existing,
                new IngestionSet.Change(app.code(), c.identifier(), f.code(), null, null, List.of(), effective.warnings()));
        decide(p, sets, set);
        return p;
    }

    /// A client reference as the resolver finds it: a `clt_` id as it is, an
    /// identifier in the lower case it is stored in.
    static String clientRef(String ref) {
        String r = io.flowcatalyst.platform.ingestion.GoText.trimSpace(ref);
        boolean id = r.length() > "clt_".length() && r.startsWith("clt_");
        return id ? r : io.flowcatalyst.platform.ingestion.GoText.toLower(r);
    }

    /// The item's action from what exists.
    private static void decide(Planned p, IngestionSetRepository sets, IngestionSet set) {
        if (p.existing == null) {
            p.change = p.change.withAction(IngestionSet.Action.CREATE);
            return;
        }
        Ingestion i = p.existing;
        p.change = p.change.withIngestionId(i.id());
        boolean owned = i.managedBy() != null && set != null && i.managedBy().equals(set.id());
        if (i.managedBy() != null && !owned) {
            String name = sets.names(List.of(i.managedBy())).getOrDefault(i.managedBy(), i.managedBy());
            throw UseCaseException.conflict("INGESTION_SET_OWNED",
                    "ingestion " + i.code() + " is owned by set " + name + "; release that set first");
        }
        List<String> changed = new ArrayList<>(i.definition().changedFields(p.file.definition()));
        // A file that does not say keeps whatever a pause or resume since made.
        if (p.file.active() != null && i.active() != p.file.active()) changed.add("active");
        // A draft (nothing live) is not what the file says even when it reads the same.
        if (i.version() == 0 && changed.isEmpty()) changed.add("live");
        IngestionSet.Action action = !owned ? IngestionSet.Action.ADOPT
                : changed.isEmpty() ? IngestionSet.Action.UNCHANGED : IngestionSet.Action.CHANGE;
        p.change = p.change.withChanged(changed).withAction(action);
    }

    /// Whether the ingestion is created running: a file that says so decides;
    /// one that does not leaves a source that names a config entry paused,
    /// since its settings and secrets are set after the apply (owner ruling
    /// 2026-10-29).
    private static boolean createActive(Planned p) {
        if (p.file.active() != null) return p.file.active();
        return !(p.file.definition().source() instanceof Source.Configured);
    }

    /// What the set owns but the items no longer list.
    private static List<Planned> planRemovals(IngestionServices s, IngestionSet set, List<Planned> items) {
        if (set == null) return List.of();
        AuthContext ac = Auth.current();
        List<Planned> out = new ArrayList<>();
        for (Ingestion i : s.repo().listManagedBy(set.id())) {
            if (items.stream().anyMatch(p -> p.existing != null && p.existing.id().equals(i.id()))) continue;
            IngestionReach.checkReach(ac, i);
            Application app = s.resolver().applicationById(i.applicationId()).orElseThrow(() ->
                    UseCaseException.internal("INGESTION_APPLICATION_MISSING", "the ingestion's application no longer exists", null));
            Client c = s.resolver().client(i.clientId());
            out.add(new Planned(null, app, c, i, new IngestionSet.Change(app.code(), c.identifier(), i.code(),
                    IngestionSet.Action.REMOVE, i.id(), List.of(), null)));
        }
        return out;
    }

    /// Commits one planned item with its event, and fills in a created ingestion's id.
    private static void writeItem(TxScopedUnitOfWork scoped, IngestionServices s, String setId, String applyId, Planned p,
                                  ExecutionContext ec, setAuditCommand audit, Instant now) {
        String by = ec.principalId();
        switch (p.change.action()) {
            case UNCHANGED -> {
                return;
            }
            case CREATE -> {
                Ingestion i = Ingestion.create(p.app.id(), p.client.id(), p.file.code(), p.file.definition(), true, null, by, now);
                if (!createActive(p)) i = i.pause(now);
                i = i.takeInto(setId, applyId, now);
                scoped.commit(i, s.repo(), IngestionCreated.of(ec, i), audit);
                p.change = p.change.withIngestionId(i.id());
                return;
            }
            case CHANGE, ADOPT, REMOVE -> {
                // below
            }
        }
        // Adopted or changed: the definition is saved as the next live version when it
        // differs from the live one; a paused flag or the owner alone writes none.
        Ingestion i = p.existing;
        if (i.version() == 0 || !i.definition().changedFields(p.file.definition()).isEmpty()) {
            i = i.saveVersion(p.file.definition(), true, null, by, now).ingestion();
        }
        if (p.file.active() != null) i = p.file.active() ? i.resume(now) : i.pause(now);
        boolean wasOwned = i.managedBy() != null;
        i = i.takeInto(setId, applyId, now);
        if (p.change.changed().isEmpty() && !wasOwned) {
            scoped.commit(i, s.repo(), IngestionManaged.of(ec, i), audit);
            return;
        }
        scoped.commit(i, s.repo(), IngestionUpdated.of(ec, i), audit);
    }

    /// Says which item an error is about, keeping its kind and code so the
    /// caller still sees the right status.
    public static UseCaseException inItem(int n, UseCaseException e) {
        return prefixed("items[" + n + "]: ", e);
    }

    /// `e` with `prefix` before its message, the same kind, code and details.
    static UseCaseException prefixed(String prefix, UseCaseException e) {
        UseCaseError err = e.error();
        UseCaseError at = switch (err) {
            case UseCaseError.Validation v -> new UseCaseError.Validation(v.code(), prefix + v.message(), v.details());
            case UseCaseError.BusinessRule v -> new UseCaseError.BusinessRule(v.code(), prefix + v.message(), v.details());
            case UseCaseError.Authorization v -> new UseCaseError.Authorization(v.code(), prefix + v.message(), v.details());
            case UseCaseError.NotFound v -> new UseCaseError.NotFound(v.code(), prefix + v.message(), v.details());
            case UseCaseError.Conflict v -> new UseCaseError.Conflict(v.code(), prefix + v.message(), v.details());
            case UseCaseError.Internal v -> new UseCaseError.Internal(v.code(), prefix + v.message(), v.details(), v.cause());
        };
        return new UseCaseException(at);
    }
}
