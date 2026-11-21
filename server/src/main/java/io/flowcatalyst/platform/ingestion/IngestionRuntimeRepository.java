package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.CorruptRowException;
import io.flowcatalyst.platform.shared.LogThrottle;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record3;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static io.flowcatalyst.db.generated.Tables.ING_EXCHANGE_METRICS;
import static io.flowcatalyst.db.generated.Tables.ING_FAILURES;
import static io.flowcatalyst.db.generated.Tables.ING_JOB_KEYS;
import static io.flowcatalyst.db.generated.Tables.ING_LEASES;
import static io.flowcatalyst.db.generated.Tables.ING_ROUTE_STATES;
import static io.flowcatalyst.db.generated.Tables.ING_RUNTIMES;
import static io.flowcatalyst.db.generated.Tables.ING_STATE;
import static io.flowcatalyst.db.generated.Tables.TNT_CLIENTS;

/// The runtime side of ingestion (`docs/spec/ingestion.md` §12; Go
/// `runtime.go`, `lease.go`, `release.go`, `report.go`, `activity.go` and the
/// write half of `failures.go`): runtimes register and are given work by the
/// poll, hold polled sources by lease, keep a polled source's state, hand
/// leases back, and report how their routes are doing.
///
/// Every decision about a lease is timed by one clock ([AsOf]): the database's
/// in production, read once per transaction, so replicas whose own clocks
/// disagree still agree on who holds what; a test's own time otherwise.
///
/// The writes run on the caller's transaction ([DbTx]): the routes open one
/// per call. The lease section of a poll and a release run one at a time
/// under a transaction-scoped advisory lock (`hashtext('ingestion-leases')`,
/// the key Go takes, so a Go and a Java platform on one database serialise
/// together), after the runtime's own row is locked: always in that order.
public final class IngestionRuntimeRepository {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionRuntimeRepository.class);
    private static final LogThrottle UNREADABLE = new LogThrottle(Duration.ofMinutes(1));
    private static final List<String> UNHEALTHY = List.of(RouteStatus.FAILED.name(), RouteStatus.FAILING.name());

    private final DSLContext dsl;
    private final IngestionRepository ingestions;
    private final ConfigEntries configs;

    public IngestionRuntimeRepository(DataSource dataSource, IngestionRepository ingestions, ConfigEntries configs) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
        this.ingestions = Objects.requireNonNull(ingestions, "ingestions");
        this.configs = Objects.requireNonNull(configs, "configs");
    }

    // ── the clock and the refusals ─────────────────────────────────────────

    /// The time a call decides as of.
    public sealed interface AsOf {

        /// The database's clock (`now()`, the transaction's start): production.
        record Database() implements AsOf {
        }

        /// A time of the caller's own (tests).
        record At(Instant instant) implements AsOf {
            public At {
                Objects.requireNonNull(instant, "instant");
            }
        }

        static AsOf database() {
            return new Database();
        }

        static AsOf at(Instant instant) {
            return new At(instant);
        }
    }

    /// The time `asOf` names, read through `t` (in its transaction, so every
    /// statement of it agrees), to the microsecond Postgres keeps.
    static Instant clock(DSLContext t, AsOf asOf) {
        Instant now = switch (asOf) {
            case AsOf.At at -> at.instant();
            case AsOf.Database _ -> t.select(DSL.currentOffsetDateTime()).fetchOne(0, OffsetDateTime.class).toInstant();
        };
        return now.truncatedTo(ChronoUnit.MICROS);
    }

    /// What a runtime is refused, each a 409 with Go's code and words.
    public sealed interface Refusal {

        String code();

        String message();

        /// The process asking is not the live one that last polled as the
        /// runtime id (Go `runtimeInUse`).
        record RuntimeIdInUse(String runtimeId) implements Refusal {
            @Override
            public String code() {
                return "RUNTIME_ID_IN_USE";
            }

            @Override
            public String message() {
                return "runtime id " + runtimeId + " is in use by another live process";
            }
        }

        /// The runtime does not hold the ingestion's lease: a polled source's
        /// state belongs to its holder alone (Go `leaseNotHeld`).
        record LeaseNotHeld(String runtimeId, String ingestionId) implements Refusal {
            @Override
            public String code() {
                return "LEASE_NOT_HELD";
            }

            @Override
            public String message() {
                return "runtime " + runtimeId + " does not hold the lease of ingestion " + ingestionId;
            }
        }

        /// The runtime has not reported that it carries the ingestion's kind: it
        /// never polled, or polled without it (Go `CheckRuntimeKind`).
        record RuntimeKindNotCarried(String runtimeId, String kind) implements Refusal {
            @Override
            public String code() {
                return "RUNTIME_KIND_NOT_CARRIED";
            }

            @Override
            public String message() {
                return "runtime " + runtimeId + " has not reported that it carries kind " + kind + "; it must poll first";
            }
        }

        /// The ingestion's client is suspended or deactivated: its ingestions take
        /// no jobs and are listed to no runtime (Go `ClientActive`).
        record ClientNotActive(String clientId, String status) implements Refusal {
            @Override
            public String code() {
                return "CLIENT_NOT_ACTIVE";
            }

            @Override
            public String message() {
                return "client " + clientId + " is " + status + ": its ingestions take no jobs";
            }
        }

        /// The 409 a route answers.
        default UseCaseException toException() {
            return UseCaseException.conflict(code(), message());
        }
    }

    /// How a runtime's route of an ingestion is doing (`ing_route_states.status`).
    public enum RouteStatus {
        /// Running.
        STARTED,
        /// Running, but the source keeps failing.
        FAILING,
        /// Could not be built or started.
        FAILED;

        /// The status written `s`; empty for anything else.
        public static Optional<RouteStatus> fromWire(String s) {
            for (RouteStatus v : values()) {
                if (v.name().equals(s)) return Optional.of(v);
            }
            return Optional.empty();
        }
    }

    // ── the runtime's row ──────────────────────────────────────────────────

    /// What the runtime's row said before this call wrote it.
    private record Previous(String instanceId, Instant lastSeen, Instant left) {
    }

    /// Reads and locks the runtime's row (Go `previousPoll`): two processes
    /// polling as one runtime id are decided one at a time. Empty when the
    /// runtime has never polled (or was pruned).
    private static Optional<Previous> previousPoll(DSLContext t, String runtimeId) {
        var R = ING_RUNTIMES;
        return t.select(R.INSTANCE_ID, R.LAST_SEEN_AT, R.LEFT_AT).from(R).where(R.RUNTIME_ID.eq(runtimeId)).forUpdate()
                .fetchOptional(r -> new Previous(r.value1(), r.value2().toInstant(),
                        r.value3() == null ? null : r.value3().toInstant()));
    }

    /// Whether `instance` may not act as the runtime: another instance polled
    /// as it within one lease and has not left since (Go `heldByAnother`).
    private static boolean heldByAnother(Optional<Previous> prev, String instance, Instant now, Duration lease) {
        return prev.isPresent() && prev.get().instanceId() != null && !prev.get().instanceId().equals(instance)
                && IngestionRuntime.liveAt(prev.get().lastSeen(), prev.get().left(), now, lease);
    }

    /// Takes the lease section's lock until the transaction ends.
    private static void lockLeases(DSLContext t) {
        t.execute("SELECT pg_advisory_xact_lock(hashtext('ingestion-leases'))");
    }

    // ── the poll ───────────────────────────────────────────────────────────

    /// One runtime's poll.
    ///
    /// @param runtimeId         the asking runtime
    /// @param contractVersion   checked by the caller ([IngestionRuntime#supportedContract])
    /// @param kinds             the kinds its extensions add (and camel-route)
    /// @param builtinKinds      the built-in kinds it declared; `null` when it declared none
    /// @param url               informational, never called; `null` for none
    /// @param reach             the clients and applications the answer is confined to
    /// @param asOf              the time the poll is answered as of
    /// @param lease             how long the leases it takes or renews last
    /// @param instanceId        the process the poll comes from; `null`: no check, and none stored
    /// @param unhealthyCooldown how long a failed route keeps an ingestion away from the runtime that failed it
    /// @param recentWindow      how far back a runtime returning after a gap looks for its fleet
    public record PollRequest(String runtimeId, int contractVersion, List<RuntimeKind> kinds, List<String> builtinKinds,
                              String url, IngestionReach.ListReach reach, AsOf asOf, Duration lease, String instanceId,
                              Duration unhealthyCooldown, Duration recentWindow) {
        public PollRequest {
            Objects.requireNonNull(runtimeId, "runtimeId");
            kinds = List.copyOf(Objects.requireNonNull(kinds, "kinds"));
            builtinKinds = builtinKinds == null ? null : List.copyOf(builtinKinds);
            Objects.requireNonNull(reach, "reach");
            Objects.requireNonNull(asOf, "asOf");
            Objects.requireNonNull(lease, "lease");
            Objects.requireNonNull(unhealthyCooldown, "unhealthyCooldown");
            Objects.requireNonNull(recentWindow, "recentWindow");
        }
    }

    /// What a runtime should run: every shared live ingestion of a kind it
    /// carries, and the polled ones whose lease it now holds, in id order; and
    /// the test requests it took.
    ///
    /// @param asOf  the time the poll was answered as of
    /// @param tests the pending test requests of the kinds it carries that this poll took, oldest first
    public record PollResult(List<IngestionRepository.ListItem> ingestions, Instant asOf, List<IngestionTestRequest> tests) {
        public PollResult {
            ingestions = List.copyOf(ingestions);
            tests = List.copyOf(tests);
        }
    }

    /// Notes that the runtime is alive, takes or renews its leases, and answers
    /// with what it should run (Go `Poll`). A polled source (single owner) is
    /// listed to one runtime at a time, the holder of its lease; a lease is
    /// never handed over directly: one released passes on when it expires. A
    /// runtime that does not carry an ingestion's kind never gets it, and one
    /// whose config entry is missing or invalid is not listed, leased or
    /// counted. A runtime does not keep or take an ingestion it recently failed
    /// while another live carrier has not (health-aware placement), and one
    /// returning after a gap claims at most its share over the fleet seen
    /// recently. A poll from another process than the live one that last polled
    /// as the runtime id is refused ([Refusal.RuntimeIdInUse]) and writes nothing.
    public Result<PollResult, Refusal> poll(DbTx tx, PollRequest req) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        List<String> carried = SourceKinds.carriedKinds(req.kinds(), req.builtinKinds());
        Instant now = clock(t, req.asOf());
        // The instance guard comes before anything is written: a refused poll
        // does not count as the runtime being seen, and takes nothing.
        Optional<Previous> prev = previousPoll(t, req.runtimeId());
        if (req.instanceId() != null && heldByAnother(prev, req.instanceId(), now, req.lease())) {
            return Result.err(new Refusal.RuntimeIdInUse(req.runtimeId()));
        }
        // A runtime that was not live before this poll (new, silent for a
        // lease, or gone with a goodbye) returns after a gap.
        boolean returning = prev.isEmpty() || !IngestionRuntime.liveAt(prev.get().lastSeen(), prev.get().left(), now, req.lease());
        upsertRuntime(t, req, now);
        IngestionRuntimeKinds.rememberRequirements(t, req.runtimeId(), req.kinds(), utc(now));

        List<IngestionRepository.ListItem> live = resolved(t,
                ingestions.liveIngestions(t, req.reach().clients(), req.reach().applications()));

        // The lease section runs one poll at a time: each renews what it holds
        // and then claims what is free, so two interleaved would lock lease rows
        // in different orders and could deadlock.
        lockLeases(t);
        Map<String, Integer> polled = polledKinds(live);
        Map<String, List<String>> liveCarriers = carriersSeen(t, now.minus(req.lease()), now);
        Map<String, Integer> shares = new HashMap<>();
        polled.forEach((kind, n) -> shares.put(kind, IngestionRuntime.fairShare(n, liveCarriers.getOrDefault(kind, List.of()).size())));
        // Returning after a gap, it claims at most its share over the runtimes
        // seen recently: after an outage longer than a lease every runtime
        // returns at once, and the first would otherwise count only itself.
        Map<String, Integer> claimCap = null;
        if (returning) {
            Map<String, List<String>> recent = carriersSeen(t, now.minus(req.recentWindow()), now);
            claimCap = new HashMap<>();
            for (var e : polled.entrySet()) {
                claimCap.put(e.getKey(), Math.min(
                        IngestionRuntime.fairShare(e.getValue(), recent.getOrDefault(e.getKey(), List.of()).size()),
                        shares.get(e.getKey())));
            }
        }
        Instant since = now.minus(req.unhealthyCooldown());
        Set<String> avoid = unhealthyHere(t, req.runtimeId(), since, live, liveCarriers);
        // Failing elsewhere and not here: held beyond the share, so one avoided
        // there is never left unheld because every healthy runtime is at its share.
        Set<String> rescue = failingElsewhere(t, req.runtimeId(), since);
        Set<String> mine = new HashSet<>(t.select(ING_LEASES.INGESTION_ID).from(ING_LEASES)
                .where(ING_LEASES.RUNTIME_ID.eq(req.runtimeId()).and(ING_LEASES.RELEASED.isFalse())
                        .and(ING_LEASES.EXPIRES_AT.gt(utc(now))))
                .fetch(ING_LEASES.INGESTION_ID));

        List<IngestionRepository.ListItem> runnable = new ArrayList<>();
        for (var item : live) {
            if (carried.contains(SourceKinds.runKind(item.ingestion().definition().source()))) runnable.add(item);
        }
        var claims = new Claims(t, req.runtimeId(), now, now.plus(req.lease()), shares, claimCap);
        // Renewed first: a rescued one whatever the share, then the rest up to
        // the share; then unleased ones up to the share (and the cap), or beyond
        // it for a rescued one. One to avoid is neither renewed nor claimed: its
        // lease is released below, as any surplus is.
        for (var item : runnable) {
            String id = item.ingestion().id();
            if (singleOwner(item) && mine.contains(id) && !avoid.contains(id) && rescue.contains(id)) claims.claim(item, true);
        }
        for (var item : runnable) {
            String id = item.ingestion().id();
            if (singleOwner(item) && mine.contains(id) && !claims.kept(id) && !avoid.contains(id) && claims.under(item)) {
                claims.claim(item, true);
            }
        }
        for (var item : runnable) {
            String id = item.ingestion().id();
            if (!singleOwner(item) || claims.kept(id) || avoid.contains(id) || (!claims.under(item) && !rescue.contains(id))
                    || claims.capped(item)) {
                continue;
            }
            claims.claim(item, false);
        }
        List<IngestionRepository.ListItem> out = new ArrayList<>();
        for (var item : runnable) {
            if (!singleOwner(item) || claims.kept(item.ingestion().id())) out.add(item);
        }
        // A runtime that stops running an ingestion marks its lease released;
        // nobody else takes it before it expires: the holder may be finishing a batch.
        t.update(ING_LEASES).set(ING_LEASES.RELEASED, true)
                .where(ING_LEASES.RUNTIME_ID.eq(req.runtimeId()).and(ING_LEASES.RELEASED.isFalse())
                        .and(ING_LEASES.INGESTION_ID.notIn(claims.held())))
                .execute();
        // The pending test requests of the kinds the runtime carries, within its reach, in
        // this transaction (Go `claimTests`).
        List<IngestionTestRequest> tests = IngestionTestRequest.claim(t, req.runtimeId(), now, carried, req.reach());
        return Result.ok(new PollResult(out, now, tests));
    }

    /// The renew-and-claim bookkeeping of one poll.
    private static final class Claims {
        private final DSLContext t;
        private final String runtimeId;
        private final OffsetDateTime now;
        private final OffsetDateTime expiresAt;
        private final Map<String, Integer> shares;
        private final Map<String, Integer> claimCap;
        private final List<String> held = new ArrayList<>();
        private final Set<String> kept = new HashSet<>();
        private final Map<String, Integer> heldOf = new HashMap<>();
        private final Map<String, Integer> claimedOf = new HashMap<>();

        Claims(DSLContext t, String runtimeId, Instant now, Instant expiresAt, Map<String, Integer> shares,
               Map<String, Integer> claimCap) {
            this.t = t;
            this.runtimeId = runtimeId;
            this.now = utc(now);
            this.expiresAt = utc(expiresAt);
            this.shares = shares;
            this.claimCap = claimCap;
        }

        void claim(IngestionRepository.ListItem item, boolean renewal) {
            String id = item.ingestion().id();
            if (claimLease(t, id, runtimeId, now, expiresAt) == 0) return; // another runtime holds it
            held.add(id);
            kept.add(id);
            String kind = kindOf(item);
            heldOf.merge(kind, 1, Integer::sum);
            if (!renewal) claimedOf.merge(kind, 1, Integer::sum);
        }

        boolean kept(String id) {
            return kept.contains(id);
        }

        List<String> held() {
            return held;
        }

        boolean under(IngestionRepository.ListItem item) {
            String kind = kindOf(item);
            return heldOf.getOrDefault(kind, 0) < shares.getOrDefault(kind, 0);
        }

        boolean capped(IngestionRepository.ListItem item) {
            String kind = kindOf(item);
            return claimCap != null && claimedOf.getOrDefault(kind, 0) >= claimCap.getOrDefault(kind, 0);
        }
    }

    /// Takes or renews the lease in one statement (Go `IngestionLeaseClaim`): a
    /// row is taken over only by its holder (a renewal) or once it has expired,
    /// and two runtimes racing for one ingestion are serialised on the row, so
    /// exactly one affects it. A renewal keeps when it was first acquired.
    /// Answers 1 when the runtime now holds it, 0 when another does.
    static int claimLease(DSLContext t, String ingestionId, String runtimeId, OffsetDateTime now, OffsetDateTime expiresAt) {
        var L = ING_LEASES;
        return t.insertInto(L)
                .set(L.INGESTION_ID, ingestionId).set(L.RUNTIME_ID, runtimeId).set(L.ACQUIRED_AT, now)
                .set(L.EXPIRES_AT, expiresAt).set(L.RELEASED, false)
                .onConflict(L.INGESTION_ID).doUpdate()
                .set(L.ACQUIRED_AT, DSL.when(L.RUNTIME_ID.eq(DSL.excluded(L.RUNTIME_ID))
                                .and(L.EXPIRES_AT.gt(DSL.excluded(L.ACQUIRED_AT))), L.ACQUIRED_AT)
                        .otherwise(DSL.excluded(L.ACQUIRED_AT)))
                .set(L.RUNTIME_ID, DSL.excluded(L.RUNTIME_ID))
                .set(L.EXPIRES_AT, DSL.excluded(L.EXPIRES_AT))
                .set(L.RELEASED, false)
                .where(L.RUNTIME_ID.eq(DSL.excluded(L.RUNTIME_ID)).or(L.EXPIRES_AT.le(DSL.excluded(L.ACQUIRED_AT))))
                .execute();
    }

    /// Whether the runtime holds the ingestion's lease at `now`. A released
    /// lease still counts until it expires: its holder may be finishing its
    /// last batch.
    static boolean leaseHeld(DSLContext t, String ingestionId, String runtimeId, Instant now) {
        var L = ING_LEASES;
        return t.fetchExists(L, L.INGESTION_ID.eq(ingestionId).and(L.RUNTIME_ID.eq(runtimeId)).and(L.EXPIRES_AT.gt(utc(now))));
    }

    private void upsertRuntime(DSLContext t, PollRequest req, Instant now) {
        var R = ING_RUNTIMES;
        OffsetDateTime at = utc(now);
        JSONB kinds = JSONB.jsonb(kindsJson(req.kinds()));
        JSONB builtin = req.builtinKinds() == null ? null : JSONB.jsonb(Json.write(req.builtinKinds()));
        t.insertInto(R)
                .set(R.RUNTIME_ID, req.runtimeId()).set(R.KINDS, kinds).set(R.BUILTIN_KINDS, builtin)
                .set(R.CONTRACT_VERSION, req.contractVersion()).set(R.URL, req.url()).set(R.INSTANCE_ID, req.instanceId())
                .set(R.FIRST_SEEN_AT, at).set(R.LAST_SEEN_AT, at)
                .onConflict(R.RUNTIME_ID).doUpdate()
                .set(R.KINDS, DSL.excluded(R.KINDS))
                .set(R.BUILTIN_KINDS, DSL.excluded(R.BUILTIN_KINDS))
                .set(R.CONTRACT_VERSION, DSL.excluded(R.CONTRACT_VERSION))
                .set(R.URL, DSL.excluded(R.URL))
                .set(R.INSTANCE_ID, DSL.excluded(R.INSTANCE_ID))
                .setNull(R.LEFT_AT)
                .set(R.LAST_SEEN_AT, DSL.excluded(R.LAST_SEEN_AT))
                .execute();
    }

    /// The reported kinds as Go stores them (`json.Marshal([]RuntimeKind)`):
    /// `kind`, then `description`, `requiredPermission` and `settings` when set.
    static String kindsJson(List<RuntimeKind> kinds) {
        ArrayNode out = Json.MAPPER.createArrayNode();
        for (RuntimeKind k : kinds) {
            ObjectNode o = out.addObject();
            o.put("kind", k.kind());
            if (!k.description().isEmpty()) o.put("description", k.description());
            if (!k.requiredPermission().isEmpty()) o.put("requiredPermission", k.requiredPermission());
            if (k.settings() != null) o.set("settings", k.settings());
        }
        return Json.write(out);
    }

    /// `live` with each ingestion's config entry applied ([ConfigEntries#resolveListed]).
    private List<IngestionRepository.ListItem> resolved(DSLContext t, List<IngestionRepository.ListItem> live) {
        Map<String, String> identifiers = new HashMap<>();
        List<ConfigEntries.Listed> listed = new ArrayList<>(live.size());
        for (var item : live) {
            identifiers.put(item.ingestion().id(), item.clientIdentifier());
            listed.add(new ConfigEntries.Listed(item.ingestion(), item.applicationCode()));
        }
        List<IngestionRepository.ListItem> out = new ArrayList<>();
        for (ConfigEntries.Listed l : configs.resolveListed(t, listed)) {
            out.add(new IngestionRepository.ListItem(l.ingestion(), l.applicationCode(), identifiers.get(l.ingestion().id())));
        }
        return out;
    }

    private static boolean singleOwner(IngestionRepository.ListItem item) {
        return item.ingestion().definition().source().singleOwner();
    }

    private static String kindOf(IngestionRepository.ListItem item) {
        return SourceKinds.runKind(item.ingestion().definition().source());
    }

    /// The live polled (single-owner) ingestions of each kind.
    private static Map<String, Integer> polledKinds(List<IngestionRepository.ListItem> live) {
        Map<String, Integer> polled = new HashMap<>();
        for (var item : live) {
            if (singleOwner(item)) polled.merge(kindOf(item), 1, Integer::sum);
        }
        return polled;
    }

    /// For each kind, the runtimes that polled after `since` (and not after
    /// `until`), have not left since, and carry the kind, by runtime id. Over
    /// one lease these are the live runtimes, the asker included. A runtime
    /// whose kinds do not read is left out (logged).
    private static Map<String, List<String>> carriersSeen(DSLContext t, Instant since, Instant until) {
        var R = ING_RUNTIMES;
        Map<String, List<String>> carriers = new HashMap<>();
        for (Record3<String, JSONB, JSONB> r : t.select(R.RUNTIME_ID, R.KINDS, R.BUILTIN_KINDS).from(R)
                .where(R.LAST_SEEN_AT.gt(utc(since)).and(R.LAST_SEEN_AT.le(utc(until)))
                        .and(R.LEFT_AT.isNull().or(R.LEFT_AT.lt(R.LAST_SEEN_AT))))
                .orderBy(R.RUNTIME_ID)
                .fetch()) {
            List<String> names;
            try {
                names = IngestionRuntimeKinds.decodeCarried(r.value2(), r.value3());
            } catch (IngestionRuntimeKinds.Unreadable e) {
                var held = UNREADABLE.admit();
                if (held.isPresent()) {
                    LOG.atWarn().setMessage("ingestion runtime reported kinds that do not parse")
                            .addKeyValue("runtime_id", r.value1()).addKeyValue("reason", e.getMessage())
                            .addKeyValue("count", held.getAsLong() + 1).log();
                }
                continue;
            }
            for (String k : names) carriers.computeIfAbsent(k, _ -> new ArrayList<>()).add(r.value1());
        }
        return carriers;
    }

    /// The polled ingestions the runtime should neither renew nor claim: those
    /// it reported FAILED or FAILING after `since`, while another live carrier
    /// of the kind has not (Go `unhealthyHere`). One every live carrier has
    /// failed stays where it is, so a definition broken everywhere stays put
    /// and visible. A route has one state per runtime, the latest: STARTED
    /// again is not avoided.
    private static Set<String> unhealthyHere(DSLContext t, String runtimeId, Instant since,
                                             List<IngestionRepository.ListItem> live, Map<String, List<String>> liveCarriers) {
        var F = ING_ROUTE_STATES.as("f");
        var M = ING_ROUTE_STATES.as("mine");
        Map<String, Set<String>> failedBy = new HashMap<>();
        for (var r : t.select(F.INGESTION_ID, F.RUNTIME_ID).from(F)
                .where(F.STATUS.in(UNHEALTHY).and(F.UPDATED_AT.gt(utc(since)))
                        .and(F.INGESTION_ID.in(DSL.select(M.INGESTION_ID).from(M)
                                .where(M.RUNTIME_ID.eq(runtimeId).and(M.STATUS.in(UNHEALTHY)).and(M.UPDATED_AT.gt(utc(since)))))))
                .fetch()) {
            failedBy.computeIfAbsent(r.value1(), _ -> new HashSet<>()).add(r.value2());
        }
        Set<String> avoid = new HashSet<>();
        if (failedBy.isEmpty()) return avoid;
        for (var item : live) {
            Set<String> by = failedBy.get(item.ingestion().id());
            if (by == null || !singleOwner(item)) continue;
            for (String other : liveCarriers.getOrDefault(kindOf(item), List.of())) {
                if (!other.equals(runtimeId) && !by.contains(other)) {
                    avoid.add(item.ingestion().id());
                    break;
                }
            }
        }
        return avoid;
    }

    /// The ingestions another runtime reported FAILED or FAILING after `since`
    /// while this one has not (Go `failingElsewhere`).
    private static Set<String> failingElsewhere(DSLContext t, String runtimeId, Instant since) {
        var F = ING_ROUTE_STATES.as("f");
        var M = ING_ROUTE_STATES.as("mine");
        return new HashSet<>(t.selectDistinct(F.INGESTION_ID).from(F)
                .where(F.STATUS.in(UNHEALTHY).and(F.UPDATED_AT.gt(utc(since))).and(F.RUNTIME_ID.ne(runtimeId))
                        .and(F.INGESTION_ID.notIn(DSL.select(M.INGESTION_ID).from(M)
                                .where(M.RUNTIME_ID.eq(runtimeId).and(M.STATUS.in(UNHEALTHY)).and(M.UPDATED_AT.gt(utc(since)))))))
                .fetch(F.INGESTION_ID));
    }

    // ── release ────────────────────────────────────────────────────────────

    /// A runtime handing back the leases of single-owner routes it has stopped.
    ///
    /// @param instanceId   when set, it must be the instance that last polled as the runtime (or none was stored)
    /// @param ingestionIds the ingestions whose routes have stopped; one the runtime does not hold is ignored
    /// @param goodbye      the runtime is shutting down: it stops counting as live at once
    public record ReleaseRequest(String runtimeId, String instanceId, List<String> ingestionIds, boolean goodbye, AsOf asOf) {
        public ReleaseRequest {
            Objects.requireNonNull(runtimeId, "runtimeId");
            ingestionIds = List.copyOf(Objects.requireNonNull(ingestionIds, "ingestionIds"));
            Objects.requireNonNull(asOf, "asOf");
        }
    }

    /// Ends now the leases of the named ingestions that the runtime holds (one
    /// already expired keeps its earlier end), so another runtime's next poll
    /// can take them, and with `goodbye` marks the runtime gone (Go `Release`).
    /// Answers how many leases it ended. A release from another instance than
    /// the one stored is refused and writes nothing. It runs under the poll's
    /// lease lock, so it never interleaves with a poll's renew-and-claim.
    public Result<Integer, Refusal> release(DbTx tx, ReleaseRequest req) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        Instant now = clock(t, req.asOf());
        // The runtime row first, then the lease lock: the order a poll takes them.
        Optional<Previous> prev = previousPoll(t, req.runtimeId());
        if (req.instanceId() != null && prev.isPresent() && prev.get().instanceId() != null
                && !prev.get().instanceId().equals(req.instanceId())) {
            return Result.err(new Refusal.RuntimeIdInUse(req.runtimeId()));
        }
        lockLeases(t);
        int released = 0;
        if (!req.ingestionIds().isEmpty()) {
            var L = ING_LEASES;
            released = t.update(L)
                    .set(L.EXPIRES_AT, DSL.least(L.EXPIRES_AT, DSL.val(utc(now))))
                    .set(L.RELEASED, true)
                    .where(L.RUNTIME_ID.eq(req.runtimeId()).and(L.INGESTION_ID.in(req.ingestionIds())))
                    .execute();
        }
        if (req.goodbye()) {
            t.update(ING_RUNTIMES).set(ING_RUNTIMES.LEFT_AT, utc(now)).where(ING_RUNTIMES.RUNTIME_ID.eq(req.runtimeId())).execute();
        }
        return Result.ok(released);
    }

    // ── state ──────────────────────────────────────────────────────────────

    /// What a value read finds.
    public sealed interface StateValue {

        /// Nothing is stored under the key.
        record Absent() implements StateValue {
        }

        record Stored(String value) implements StateValue {
            public Stored {
                Objects.requireNonNull(value, "value");
            }
        }
    }

    /// Reads a value a polled source keeps, for the holder of its lease (Go
    /// `GetState`); a released lease counts until it expires.
    public Result<StateValue, Refusal> getState(String ingestionId, String runtimeId, String key, AsOf asOf) {
        Instant now = clock(dsl, asOf);
        if (!leaseHeld(dsl, ingestionId, runtimeId, now)) return Result.err(new Refusal.LeaseNotHeld(runtimeId, ingestionId));
        StateValue v = dsl.select(ING_STATE.VALUE).from(ING_STATE)
                .where(ING_STATE.INGESTION_ID.eq(ingestionId).and(ING_STATE.KEY.eq(key)))
                .fetchOptional(ING_STATE.VALUE)
                .<StateValue>map(StateValue.Stored::new)
                .orElseGet(StateValue.Absent::new);
        return Result.ok(v);
    }

    /// Stores a value, if the runtime holds the ingestion's lease (Go
    /// `PutState`). The lease row is locked while the value is written, so the
    /// lease cannot run out and pass to another runtime in between.
    public Result<StateValue.Stored, Refusal> putState(DbTx tx, String ingestionId, String runtimeId, String key, String value,
                                                      AsOf asOf) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        Instant now = clock(t, asOf);
        var L = ING_LEASES;
        boolean held = t.select(L.INGESTION_ID).from(L)
                .where(L.INGESTION_ID.eq(ingestionId).and(L.RUNTIME_ID.eq(runtimeId)).and(L.EXPIRES_AT.gt(utc(now))))
                .forUpdate()
                .fetchOptional()
                .isPresent();
        if (!held) return Result.err(new Refusal.LeaseNotHeld(runtimeId, ingestionId));
        var S = ING_STATE;
        t.insertInto(S).set(S.INGESTION_ID, ingestionId).set(S.KEY, key).set(S.VALUE, value).set(S.UPDATED_AT, utc(now))
                .onConflict(S.INGESTION_ID, S.KEY).doUpdate()
                .set(S.VALUE, DSL.excluded(S.VALUE)).set(S.UPDATED_AT, DSL.excluded(S.UPDATED_AT))
                .execute();
        return Result.ok(new StateValue.Stored(value));
    }

    // ── what a runtime may make: jobs, events, secrets ─────────────────────

    /// Refuses a runtime that has not polled (so the platform does not know
    /// what it carries) or does not carry the ingestion's kind (Go
    /// `CheckRuntimeKind`). A runtime that said goodbye still carries what it
    /// last reported, as in Go.
    ///
    /// @throws UseCaseException internal `REPO` when the runtime's reported kinds do not read
    public Optional<Refusal> checkRuntimeKind(Ingestion i, String runtimeId) {
        var R = ING_RUNTIMES;
        List<String> carried = dsl.select(R.KINDS, R.BUILTIN_KINDS).from(R).where(R.RUNTIME_ID.eq(runtimeId)).fetchOptional()
                .map(r -> {
                    try {
                        return IngestionRuntimeKinds.decodeCarried(r.value1(), r.value2());
                    } catch (IngestionRuntimeKinds.Unreadable e) {
                        throw UseCaseException.internal("REPO", "runtime check failed", e);
                    }
                })
                .orElse(List.of());
        String kind = SourceKinds.runKind(i.definition().source());
        return carried.contains(kind) ? Optional.empty() : Optional.of(new Refusal.RuntimeKindNotCarried(runtimeId, kind));
    }

    /// Refuses a runtime that may not act for the ingestion (Go `CheckRuntime`):
    /// it must carry the ingestion's kind ([#checkRuntimeKind]) and, for a polled
    /// source, hold its lease at `asOf` (a released lease counts until it
    /// expires). The secret fetch is authorised by this on top of the runtime
    /// permission; the jobs call checks the lease again inside the transaction
    /// that makes the jobs ([#withJobKeys]).
    public Optional<Refusal> checkRuntime(Ingestion i, String runtimeId, AsOf asOf) {
        Optional<Refusal> kind = checkRuntimeKind(i, runtimeId);
        if (kind.isPresent() || !i.definition().source().singleOwner()) return kind;
        Instant now = clock(dsl, asOf);
        return leaseHeld(dsl, i.id(), runtimeId, now) ? Optional.empty() : Optional.of(new Refusal.LeaseNotHeld(runtimeId, i.id()));
    }

    /// Refuses an ingestion whose client is not `ACTIVE` (Go `ClientActive`).
    public static Optional<Refusal> clientActive(String status, String clientId) {
        return "ACTIVE".equals(status) ? Optional.empty() : Optional.of(new Refusal.ClientNotActive(clientId, status));
    }

    /// The job a record is about to become, under the external id the runtime
    /// gave the record.
    public record JobKey(String externalId, String jobId) {
        public JobKey {
            Objects.requireNonNull(externalId, "externalId");
            Objects.requireNonNull(jobId, "jobId");
        }
    }

    /// Makes the jobs, in the transaction of [#withJobKeys].
    @FunctionalInterface
    public interface CreateJobs<R> {
        /// @param existing each job whose key another request (or an earlier record of this
        ///                 one) already holds, mapped to the job that holds it
        R create(DbTx tx, Map<String, String> existing);
    }

    /// Checks, claims and creates in one transaction, `tx` (Go `WithJobKeys`). It
    /// holds the ingestion's lease row (a polled source, `FOR SHARE`) so the
    /// lease cannot pass to another runtime while the jobs are made, refuses a
    /// client that is not active, claims the keys, and calls `create` with the
    /// jobs whose key another request (or an earlier record of this one)
    /// already holds. The keys are claimed in external id order (code point
    /// order, Go's byte order of UTF-8), so two requests sharing keys take them
    /// in the same order and wait on each other rather than deadlock; the sort
    /// is stable, so of two records with the same key the earlier one claims it
    /// every time. If `create` throws, the transaction rolls back and no key is
    /// kept, so a retry is never told a job exists that was never made. A
    /// refusal is answered before anything is written.
    public <R> Result<R, Refusal> withJobKeys(DbTx tx, Ingestion i, String runtimeId, List<JobKey> keys, AsOf asOf,
                                              CreateJobs<R> create) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        List<JobKey> ordered = new ArrayList<>(keys);
        ordered.sort((a, b) -> IngestionRuntime.compareCodePoints(a.externalId(), b.externalId()));
        Instant now = clock(t, asOf);
        if (i.definition().source().singleOwner()) {
            var L = ING_LEASES;
            boolean held = t.select(L.INGESTION_ID).from(L)
                    .where(L.INGESTION_ID.eq(i.id()).and(L.RUNTIME_ID.eq(runtimeId)).and(L.EXPIRES_AT.gt(utc(now))))
                    .forShare()
                    .fetchOptional()
                    .isPresent();
            if (!held) return Result.err(new Refusal.LeaseNotHeld(runtimeId, i.id()));
        }
        String status = t.select(TNT_CLIENTS.STATUS).from(TNT_CLIENTS).where(TNT_CLIENTS.ID.eq(i.clientId())).fetchOptional(TNT_CLIENTS.STATUS)
                .orElseThrow(() -> UseCaseException.internal("REPO", "create jobs failed: the ingestion's client " + i.clientId()
                        + " does not exist", null));
        Optional<Refusal> inactive = clientActive(status, i.clientId());
        if (inactive.isPresent()) return Result.err(inactive.get());
        Map<String, String> held = new HashMap<>();
        if (!ordered.isEmpty()) {
            var K = ING_JOB_KEYS;
            OffsetDateTime at = utc(now);
            List<org.jooq.Query> claims = new ArrayList<>(ordered.size());
            for (JobKey k : ordered) {
                claims.add(t.insertInto(K).set(K.INGESTION_ID, i.id()).set(K.EXTERNAL_ID, k.externalId())
                        .set(K.JOB_ID, k.jobId()).set(K.CREATED_AT, at).onConflictDoNothing());
            }
            // One statement after another, in order, as Go's claims are.
            t.batch(claims).execute();
            List<String> names = ordered.stream().map(JobKey::externalId).distinct().toList();
            t.select(K.EXTERNAL_ID, K.JOB_ID).from(K).where(K.INGESTION_ID.eq(i.id()).and(K.EXTERNAL_ID.in(names)))
                    .fetch().forEach(r -> held.put(r.value1(), r.value2()));
        }
        Map<String, String> existing = new HashMap<>();
        for (JobKey k : keys) {
            String holder = held.get(k.externalId());
            if (!k.jobId().equals(holder)) existing.put(k.jobId(), holder);
        }
        return Result.ok(create.create(tx, existing));
    }

    // ── reports ────────────────────────────────────────────────────────────

    /// The state of one ingestion's route on the runtime.
    ///
    /// @param version the version the runtime built
    /// @param error   why it is not well; `null` for nothing said
    public record RouteReport(String ingestionId, int version, RouteStatus status, String error) {
        public RouteReport {
            Objects.requireNonNull(ingestionId, "ingestionId");
            Objects.requireNonNull(status, "status");
        }
    }

    /// The exchange counts of one ingestion over a window.
    ///
    /// @param polls      polls finished in the window, empty ones included
    /// @param lastPollAt when the last of them ended; `null` when none was reported
    public record WindowReport(String ingestionId, Instant from, Instant to, long completed, long failed, long records,
                               long dispatch, long polls, Instant lastPollAt) {
        public WindowReport {
            Objects.requireNonNull(ingestionId, "ingestionId");
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
        }
    }

    /// One thing that went wrong with an ingestion.
    ///
    /// @param kind         `REJECTED`, `NOT_DISPATCHED`, `SOURCE` or `AUTH`, as the runtime said
    /// @param afterRecords how many of the payload's records were read before it failed; `null` for none said (0)
    /// @param excerpt      the start of what it failed on; kept only for an ingestion that keeps failed payloads
    public record FailureReport(String ingestionId, int version, Instant at, String kind, IngestionFailure.Category category,
                                String message, Long afterRecords, String excerpt) {
        public FailureReport {
            Objects.requireNonNull(ingestionId, "ingestionId");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(category, "category");
            Objects.requireNonNull(message, "message");
        }
    }

    /// What a runtime sends back in one batch.
    ///
    /// @param caller bounds the report to the ingestions the runtime's account reaches
    /// @param tests  its answers to the test requests it took
    public record Report(String runtimeId, List<RouteReport> routes, List<WindowReport> metrics, List<FailureReport> failures,
                         List<IngestionTestRequest.TestAnswer> tests, AuthContext caller, AsOf asOf) {
        public Report {
            Objects.requireNonNull(runtimeId, "runtimeId");
            routes = List.copyOf(routes);
            metrics = List.copyOf(metrics);
            failures = List.copyOf(failures);
            tests = List.copyOf(tests);
            Objects.requireNonNull(caller, "caller");
            Objects.requireNonNull(asOf, "asOf");
        }

        /// A report with no test answers.
        public Report(String runtimeId, List<RouteReport> routes, List<WindowReport> metrics, List<FailureReport> failures,
                      AuthContext caller, AsOf asOf) {
            this(runtimeId, routes, metrics, failures, List.of(), caller, asOf);
        }
    }

    /// How many entries of a report were recorded and how many ignored.
    public record ReportSummary(int accepted, int ignored) {
    }

    /// Stores a runtime's report (Go `Record`). An entry about an ingestion
    /// that does not exist, that the caller does not reach, or whose polled
    /// source the runtime does not hold the lease of, is ignored: a runtime
    /// that lost its lease may still be reporting the batch it finished. Shared
    /// sources have no lease and are recorded. A window is idempotent per
    /// (ingestion, runtime, window start): sent again it replaces the counts.
    /// Times from more than [IngestionRuntime#CLOCK_SKEW] ahead are recorded as
    /// now; NUL characters are dropped.
    public ReportSummary record(DbTx tx, Report rep) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        Instant now = clock(t, rep.asOf());
        OffsetDateTime at = utc(now);
        Map<String, Ingestion> accepted = acceptable(t, rep, now);
        int[] counts = new int[2];
        java.util.function.Function<String, Ingestion> ok = id -> {
            Ingestion i = accepted.get(id);
            counts[i == null ? 1 : 0]++;
            return i;
        };
        for (RouteReport r : rep.routes()) {
            if (ok.apply(r.ingestionId()) == null) continue;
            var S = ING_ROUTE_STATES;
            t.insertInto(S).set(S.INGESTION_ID, r.ingestionId()).set(S.RUNTIME_ID, rep.runtimeId()).set(S.VERSION, r.version())
                    .set(S.STATUS, r.status().name()).set(S.ERROR, IngestionRuntime.stripNul(r.error())).set(S.UPDATED_AT, at)
                    .onConflict(S.INGESTION_ID, S.RUNTIME_ID).doUpdate()
                    .set(S.VERSION, DSL.excluded(S.VERSION)).set(S.STATUS, DSL.excluded(S.STATUS))
                    .set(S.ERROR, DSL.excluded(S.ERROR)).set(S.UPDATED_AT, DSL.excluded(S.UPDATED_AT))
                    .execute();
        }
        for (WindowReport w : rep.metrics()) {
            if (ok.apply(w.ingestionId()) == null) continue;
            var M = ING_EXCHANGE_METRICS;
            int secs = (int) Duration.between(w.from(), w.to()).toSeconds();
            int polls = (int) Math.min(Math.max(w.polls(), 0), Integer.MAX_VALUE);
            t.insertInto(M).set(M.INGESTION_ID, w.ingestionId()).set(M.RUNTIME_ID, rep.runtimeId())
                    .set(M.WINDOW_START, utc(IngestionRuntime.clampFuture(w.from(), now))).set(M.WINDOW_SECS, secs)
                    .set(M.COMPLETED, w.completed()).set(M.FAILED, w.failed()).set(M.RECORDS, w.records()).set(M.JOBS, w.dispatch())
                    .set(M.POLLS, polls)
                    .set(M.LAST_POLL_AT, w.lastPollAt() == null ? null : utc(IngestionRuntime.clampFuture(w.lastPollAt(), now)))
                    .set(M.CREATED_AT, at)
                    .onConflict(M.INGESTION_ID, M.RUNTIME_ID, M.WINDOW_START).doUpdate()
                    .set(M.WINDOW_SECS, DSL.excluded(M.WINDOW_SECS)).set(M.COMPLETED, DSL.excluded(M.COMPLETED))
                    .set(M.FAILED, DSL.excluded(M.FAILED)).set(M.RECORDS, DSL.excluded(M.RECORDS))
                    .set(M.JOBS, DSL.excluded(M.JOBS)).set(M.POLLS, DSL.excluded(M.POLLS))
                    .set(M.LAST_POLL_AT, DSL.excluded(M.LAST_POLL_AT))
                    .execute();
        }
        for (FailureReport f : rep.failures()) {
            Ingestion i = ok.apply(f.ingestionId());
            if (i == null) continue;
            // A payload is kept only for an ingestion whose client has agreed.
            String excerpt = i.definition().keepFailedPayloads() ? IngestionRuntime.stripNul(f.excerpt()) : null;
            var F = ING_FAILURES;
            t.insertInto(F).set(F.ID, EntityType.INGESTION_FAILURE.generate()).set(F.INGESTION_ID, f.ingestionId())
                    .set(F.RUNTIME_ID, rep.runtimeId()).set(F.VERSION, f.version())
                    .set(F.KIND, IngestionRuntime.stripNul(f.kind())).set(F.CATEGORY, f.category().wire())
                    .set(F.MESSAGE, IngestionRuntime.stripNul(f.message()))
                    .set(F.AFTER_RECORDS, f.afterRecords() == null ? 0L : f.afterRecords())
                    .set(F.EXCERPT, excerpt)
                    .set(F.OCCURRED_AT, utc(IngestionRuntime.clampFuture(f.at(), now))).set(F.CREATED_AT, at)
                    .execute();
        }
        // The answers to test requests, in this transaction (Go `answerTest`): each is
        // recorded only by the runtime that took the request, while it is open.
        for (IngestionTestRequest.TestAnswer a : rep.tests()) IngestionTestRequest.answer(t, rep.runtimeId(), now, a);
        return new ReportSummary(counts[0], counts[1]);
    }

    /// The ingestions a report names that it may be recorded for.
    private Map<String, Ingestion> acceptable(DSLContext t, Report rep, Instant now) {
        Set<String> named = new LinkedHashSet<>();
        rep.routes().forEach(r -> named.add(r.ingestionId()));
        rep.metrics().forEach(w -> named.add(w.ingestionId()));
        rep.failures().forEach(f -> named.add(f.ingestionId()));
        Map<String, Ingestion> out = new HashMap<>();
        for (Ingestion i : ingestions.findReadableByIds(t, named)) {
            if (!IngestionReach.reaches(rep.caller(), i)) continue;
            if (i.definition().source().singleOwner() && !leaseHeld(t, i.id(), rep.runtimeId(), now)) continue;
            out.put(i.id(), i);
        }
        return out;
    }

    // ── what the runtimes said, for the pages ──────────────────────────────

    /// What one runtime last reported for an ingestion.
    ///
    /// @param error why it is not well; `null` for nothing said
    public record RouteState(String runtimeId, int version, RouteStatus status, String error, Instant updatedAt) {
    }

    /// The ingestion's route states, one per runtime that has reported it, by
    /// runtime id (Go `ListRouteStates`). A status this build does not know is
    /// a corrupt row.
    public List<RouteState> routeStates(String ingestionId) {
        var S = ING_ROUTE_STATES;
        return dsl.selectFrom(S).where(S.INGESTION_ID.eq(ingestionId)).orderBy(S.RUNTIME_ID).fetch(r -> new RouteState(
                r.getRuntimeId(), r.getVersion(),
                RouteStatus.fromWire(r.getStatus()).orElseThrow(() -> new CorruptRowException(
                        "ingestion route state", r.getIngestionId() + "/" + r.getRuntimeId(),
                        new IllegalStateException("status " + r.getStatus()))),
                r.getError(), r.getUpdatedAt().toInstant()));
    }

    /// What the runtimes reported over a period, all runtimes together.
    ///
    /// @param polls how many polls they reported finishing, empty ones included
    public record Exchanges(long completed, long failed, long records, long jobs, long polls) {
    }

    /// An ingestion's exchanges over the last day and the last week.
    ///
    /// @param lastExchange the start of the newest window with an exchange in the week; `null` for none
    /// @param lastPoll     the end of the newest poll a runtime reported in the week; `null` for none
    /// @param lastFailure  when the newest failure kept happened; `null` for none
    public record Activity(Exchanges day, Exchanges week, Instant lastExchange, Instant lastPoll, Instant lastFailure) {
    }

    /// The ingestion's activity as of `now` (Go `ActivityOf`). A window counts
    /// in the period its start falls in.
    public Activity activityOf(String ingestionId, Instant now) {
        var M = ING_EXCHANGE_METRICS;
        OffsetDateTime day = utc(now.minus(Duration.ofHours(24)));
        OffsetDateTime week = utc(now.minus(Duration.ofDays(7)));
        var inDay = M.WINDOW_START.ge(day);
        var r = dsl.select(
                        sumIf(M.COMPLETED, inDay), sumIf(M.FAILED, inDay), sumIf(M.RECORDS, inDay), sumIf(M.JOBS, inDay),
                        sumIf(M.POLLS.cast(Long.class), inDay),
                        sum(M.COMPLETED), sum(M.FAILED), sum(M.RECORDS), sum(M.JOBS), sum(M.POLLS.cast(Long.class)))
                .from(M).where(M.INGESTION_ID.eq(ingestionId).and(M.WINDOW_START.ge(week)))
                .fetchOne();
        Objects.requireNonNull(r, "an aggregate answers one row");
        Instant lastExchange = dsl.select(M.WINDOW_START).from(M)
                .where(M.INGESTION_ID.eq(ingestionId).and(M.WINDOW_START.ge(week)).and(M.COMPLETED.plus(M.FAILED).gt(0L)))
                .orderBy(M.WINDOW_START.desc()).limit(1).fetchOptional(M.WINDOW_START).map(OffsetDateTime::toInstant).orElse(null);
        Instant lastPoll = dsl.select(M.LAST_POLL_AT).from(M)
                .where(M.INGESTION_ID.eq(ingestionId).and(M.WINDOW_START.ge(week)).and(M.LAST_POLL_AT.isNotNull()))
                .orderBy(M.LAST_POLL_AT.desc()).limit(1).fetchOptional(M.LAST_POLL_AT).map(OffsetDateTime::toInstant).orElse(null);
        Instant lastFailure = dsl.select(ING_FAILURES.OCCURRED_AT).from(ING_FAILURES).where(ING_FAILURES.INGESTION_ID.eq(ingestionId))
                .orderBy(ING_FAILURES.ID.desc()).limit(1).fetchOptional(ING_FAILURES.OCCURRED_AT)
                .map(OffsetDateTime::toInstant).orElse(null);
        return new Activity(
                new Exchanges(r.value1(), r.value2(), r.value3(), r.value4(), r.value5()),
                new Exchanges(r.value6(), r.value7(), r.value8(), r.value9(), r.value10()),
                lastExchange, lastPoll, lastFailure);
    }

    private static org.jooq.Field<Long> sumIf(org.jooq.Field<Long> f, org.jooq.Condition when) {
        return DSL.coalesce(DSL.sum(f).filterWhere(when), DSL.inline(java.math.BigDecimal.ZERO)).cast(Long.class);
    }

    private static org.jooq.Field<Long> sum(org.jooq.Field<Long> f) {
        return DSL.coalesce(DSL.sum(f), DSL.inline(java.math.BigDecimal.ZERO)).cast(Long.class);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
