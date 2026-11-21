package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.ingestion.GoText;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionTrace;
import io.flowcatalyst.platform.ingestion.IngestionTraceIngest;
import io.flowcatalyst.platform.ingestion.IngestionFailure;
import io.flowcatalyst.platform.ingestion.IngestionReach;
import io.flowcatalyst.platform.ingestion.IngestionRepository;
import io.flowcatalyst.platform.ingestion.IngestionRuntime;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeKinds;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.FailureReport;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.Refusal;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.RouteReport;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.RouteStatus;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.StateValue;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.WindowReport;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings;
import io.flowcatalyst.platform.ingestion.RuntimeKind;
import io.flowcatalyst.platform.ingestion.Source;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeDtos.PollResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeDtos.ReleaseResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeDtos.RuntimeIngestion;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeDtos.RuntimeTest;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest.TestAnswer;
import io.flowcatalyst.platform.ingestion.operations.IngestionServices;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.ingestion.operations.Access;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.platform.shared.auth.PrincipalType;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/// The runtime API (`docs/spec/ingestion.md` §12.7; Go `runtimeapi/api.go`):
/// what an ingestion runtime calls to register and be given work (poll), to
/// hand leases back (release), to report on its routes (report) and to keep a
/// polled source's state. Mounted only while `FC_INGESTION_ENABLED` is on.
///
/// | Method | Path | Status |
/// |---|---|---|
/// | POST | `/api/ingestion-runtime/v1/poll` | 200; 409 `RUNTIME_ID_IN_USE`; 426 `CONTRACT_VERSION_UNSUPPORTED` |
/// | POST | `/api/ingestion-runtime/v1/leases/release` | 200; 409 `RUNTIME_ID_IN_USE` |
/// | POST | `/api/ingestion-runtime/v1/report` | 204 (bodies up to `FC_INGESTION_REPORT_MAX_BYTES`) |
/// | GET | `/api/ingestion-runtime/v1/state/{ingestionId}/{key}` | 200; 404 `STATE_NOT_FOUND`; 409 `LEASE_NOT_HELD` |
/// | PUT | `/api/ingestion-runtime/v1/state/{ingestionId}/{key}` | 204; 409 `LEASE_NOT_HELD` |
/// | POST | `/api/ingestion-runtime/v1/ingestions/{id}/jobs` | 200 (bodies up to `FC_INGESTION_JOBS_MAX_BYTES`); 404; 409 `INGESTION_NOT_LIVE`, `RUNTIME_KIND_NOT_CARRIED`, `LEASE_NOT_HELD`, `CLIENT_NOT_ACTIVE`, `INGESTION_CONFIG_NOT_READY`, `INGESTION_TARGET_INVALID` ([RuntimeJobs]) |
/// | GET | `/api/ingestion-runtime/v1/ingestions/{id}/secrets/{name}` | 200; 404 `SECRET_NOT_FOUND`; 409 as the jobs call, or a reference's code; 503 `SECRET_REFERENCE_UNAVAILABLE` ([RuntimeSecrets]) |
/// | POST | `/api/ingestion-runtime/v1/traces` | 202 (bodies up to 1 MiB); 400 `RUNTIME_ID_REQUIRED`, `TRACE_BATCH_TOO_LARGE` ([IngestionTraceIngest]) |
///
/// Every route is for a runtime's service account alone: it holds
/// `platform:ingestion:runtime:operate` (the seeded `platform:ingestion-runtime`
/// role), is a service account, at anchor tier, bound to no application (owner
/// ruling R1). Such an account reaches every client and application: one fleet
/// runs the whole platform's ingestions. The runtime ids it sends are its own
/// word: two runtimes are kept apart by the leases and the instance guard,
/// not by their credentials (`docs/spec/ingestion.md` §12.6).
///
/// The poll also hands out the "test connection" requests a runtime takes, and
/// the report records their answers ([IngestionTestRequest]); the poll lists
/// the open trace windows of what it lists, and the traces call stores what a
/// runtime captured in one (`docs/spec/ingestion.md` §14.5).
public final class IngestionRuntimeApi {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionRuntimeApi.class);

    private IngestionRuntimeApi() {
    }

    /// The handlers' dependencies.
    ///
    /// @param services    the ingestions, the resolver of a target, the config entries and the platform
    ///                    config through which a bound secret is read
    /// @param asOf        the time each call decides as of: the database's clock in production
    ///                    ([AsOf.Database]), a test's own otherwise
    /// @param jobs        where a record's dispatch job is created (its payload follows the writers' switch)
    /// @param events      where a record of an EVENT target is stored: the repository `POST /api/events/batch`
    ///                    inserts through, so the stream fans the event out to its subscriptions
    /// @param connections finds the service account of the target's connection, which signs the jobs
    /// @param audit       records each refused secret fetch (`SECRET_FETCH_REFUSED`)
    /// @param traceLimiter the trace call's per-ingestion rate cap, one per platform process
    public record State(IngestionRuntimeRepository runtime, IngestionServices services, IngestionRuntimeSettings settings,
                        UnitOfWork uow, Supplier<AsOf> asOf, DispatchJobLifecycle jobs, EventRepository events,
                        ConnectionRepository connections, AuditLogRepository audit,
                        IngestionTraceIngest.RateLimiter traceLimiter) {

        /// With a rate cap of its own.
        public State(IngestionRuntimeRepository runtime, IngestionServices services, IngestionRuntimeSettings settings,
                     UnitOfWork uow, Supplier<AsOf> asOf, DispatchJobLifecycle jobs, EventRepository events,
                     ConnectionRepository connections, AuditLogRepository audit) {
            this(runtime, services, settings, uow, asOf, jobs, events, connections, audit, new IngestionTraceIngest.RateLimiter());
        }

        public State {
            Objects.requireNonNull(runtime, "runtime");
            Objects.requireNonNull(services, "services");
            Objects.requireNonNull(settings, "settings");
            Objects.requireNonNull(uow, "uow");
            Objects.requireNonNull(asOf, "asOf");
            Objects.requireNonNull(jobs, "jobs");
            Objects.requireNonNull(events, "events");
            Objects.requireNonNull(connections, "connections");
            Objects.requireNonNull(audit, "audit");
            Objects.requireNonNull(traceLimiter, "traceLimiter");
        }

        /// Timed by the database's clock.
        public static State of(IngestionRuntimeRepository runtime, IngestionServices services, IngestionRuntimeSettings settings,
                               UnitOfWork uow, DispatchJobLifecycle jobs, EventRepository events,
                               ConnectionRepository connections, AuditLogRepository audit) {
            return new State(runtime, services, settings, uow, AsOf::database, jobs, events, connections, audit);
        }

        IngestionRepository repo() {
            return services.repo();
        }

        /// The platform's clock for trace decisions (Go `wall`): a test's own time,
        /// else the platform's, never the database's (a runtime's `at` is compared
        /// with the platform's own time, as the function trace log does).
        Instant wall() {
            return switch (asOf.get()) {
                case AsOf.At at -> at.instant();
                case AsOf.Database _ -> services.clock().instant();
            };
        }
    }

    public static void register(Routes routes, State s) {
        Routes write = routes.in(Group.API_WRITE);
        Routes reports = write.withBodyLimit(s.settings().reportMaxBytes());
        Routes jobs = write.withBodyLimit(s.settings().jobsMaxBytes());
        Routes traces = write.withBodyLimit(IngestionTrace.MAX_BATCH_BYTES); // the design's 1 MiB batch cap
        write.post("/api/ingestion-runtime/v1/poll", Auth.scoped(ctx -> poll(ctx, s)));
        write.post("/api/ingestion-runtime/v1/leases/release", Auth.scoped(ctx -> release(ctx, s)));
        reports.post("/api/ingestion-runtime/v1/report", Auth.scoped(ctx -> report(ctx, s)));
        routes.get("/api/ingestion-runtime/v1/state/{ingestionId}/{key}", Auth.scoped(ctx -> getState(ctx, s)));
        write.put("/api/ingestion-runtime/v1/state/{ingestionId}/{key}", Auth.scoped(ctx -> putState(ctx, s)));
        jobs.post("/api/ingestion-runtime/v1/ingestions/{id}/jobs", Auth.scoped(ctx -> createJobs(ctx, s)));
        routes.get("/api/ingestion-runtime/v1/ingestions/{id}/secrets/{name}", Auth.scoped(ctx -> RuntimeSecrets.getSecret(ctx, s)));
        traces.post("/api/ingestion-runtime/v1/traces", Auth.scoped(ctx -> traces(ctx, s)));
    }

    // ── who may call ───────────────────────────────────────────────────────

    /// Refuses a caller that is not a runtime's service account (Go
    /// `auth.RequireIngestionRuntime`): the permission first (403
    /// `PERMISSION_REQUIRED`), then a service account, at anchor tier, bound to
    /// no application.
    static void requireRuntime(AuthContext ac) {
        Checks.require(ac, Permission.INGESTION_RUNTIME_OPERATE);
        if (ac.principalType() != PrincipalType.SERVICE) {
            throw UseCaseException.authorization("INGESTION_RUNTIME_SERVICE_ACCOUNT_REQUIRED",
                    "the ingestion runtime API is for a runtime's service account; this principal is not a service account");
        }
        if (!ac.isAnchor()) {
            throw UseCaseException.authorization("INGESTION_RUNTIME_ANCHOR_REQUIRED",
                    "the ingestion runtime API needs an anchor-tier service account; this one is linked to clients");
        }
        if (!ac.allApplications() && !ac.applications().isEmpty()) {
            throw UseCaseException.authorization("INGESTION_RUNTIME_APPLICATION_BOUND",
                    "the ingestion runtime API needs a service account that belongs to no application; this one is bound to one");
        }
    }

    /// The reach of a caller that passed [#requireRuntime]: every client and
    /// every application. It only spells out the reach such an account has:
    /// one bound to no application holds no list to confine it by.
    static AuthContext runtimeReach(AuthContext ac) {
        return new AuthContext(ac.principalId(), ac.principalType(), Scope.ANCHOR, ac.email(), ac.name(), ac.clients(),
                ac.roles(), ac.applications(), true, ac.permissions(), ac.tokenUse(), ac.credential());
    }

    // ── poll ───────────────────────────────────────────────────────────────

    private static void poll(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        requireRuntime(ac);
        JsonNode b = ctx.bodyAsClass(JsonNode.class);
        long version = integer(b, "contractVersion");
        if (!IngestionRuntime.supportedContract(version)) {
            // Go's map is written in key order: max before min.
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("maxContractVersion", IngestionRuntime.CONTRACT_VERSION);
            details.put("minContractVersion", IngestionRuntime.MIN_CONTRACT_VERSION);
            HttpError.write(ctx, 426, "CONTRACT_VERSION_UNSUPPORTED", IngestionRuntime.unsupportedContractMessage(version), details);
            return;
        }
        var req = new IngestionRuntimeRepository.PollRequest(b.get("runtimeId").asString(), (int) version, kinds(b.get("kinds")),
                IngestionRuntime.knownBuiltins(strings(b.get("builtinKinds"))), text(b, "url"),
                IngestionReach.listReach(runtimeReach(ac)), s.asOf().get(), s.settings().lease(), text(b, "instanceId"),
                s.settings().unhealthyCooldown(), s.settings().recentWindow());
        var res = refused(s.uow().inTransaction(t -> s.runtime().poll(t.dbTx(), req)));
        List<RuntimeIngestion> listed = new ArrayList<>(res.ingestions().size());
        for (var item : res.ingestions()) {
            if (item.ingestion().definition().source() instanceof Source.Configured) {
                // The poll resolves every reference before it lists; one left over is a bug,
                // and must not stop the runtime's other routes.
                LOG.atError().setMessage("ingestion not listed: its source names a config entry the poll did not resolve")
                        .addKeyValue("ingestion_id", item.ingestion().id()).log();
                continue;
            }
            listed.add(RuntimeIngestion.of(item));
        }
        List<RuntimeTest> tests = new ArrayList<>(res.tests().size());
        for (var t : res.tests()) tests.add(new RuntimeTest(t.id(), t.expiresAt(), RuntimeIngestion.of(t)));
        ctx.json(new PollResponse(res.asOf(), IngestionRuntime.leaseFor(s.settings().lease()), listed, tests, traceWindows(s, res)));
    }

    /// The open trace windows of the ingestions the answer lists (Go
    /// `traceWindows`, design section 2): a polled one is in the answer only for
    /// its lease holder, so this follows the answer, not the table. `null` (the
    /// field left out) when none is open.
    private static List<IngestionRuntimeDtos.RuntimeTrace> traceWindows(State s, IngestionRuntimeRepository.PollResult res) {
        List<String> ids = res.ingestions().stream().map(item -> item.ingestion().id()).toList();
        List<IngestionRuntimeDtos.RuntimeTrace> out = new ArrayList<>();
        for (var w : s.repo().traces().liveWindows(ids, res.asOf())) out.add(IngestionRuntimeDtos.RuntimeTrace.of(w));
        return out.isEmpty() ? null : out;
    }

    /// The reported kinds as `encoding/json` reads `[]RuntimeKind`: keys
    /// matched ignoring case, unknown ones ignored. Absent or `null` is none.
    private static List<RuntimeKind> kinds(JsonNode v) {
        if (v == null || v.isNull()) return List.of();
        return IngestionRuntimeKinds.readReported(v)
                .orElseThrow(() -> UseCaseException.validation("INVALID_JSON", "kinds must be a list of kinds"));
    }

    // ── release ────────────────────────────────────────────────────────────

    /// Ends the leases of the single-owner routes the runtime has stopped, so
    /// another runtime takes them at its next poll instead of after they
    /// expire, and with `goodbye` marks the runtime gone. Never 404: a runtime
    /// reads a 404 as a platform without this call.
    private static void release(Exchange ctx, State s) {
        requireRuntime(Auth.current());
        JsonNode b = ctx.bodyAsClass(JsonNode.class);
        List<String> ids = strings(b.get("ingestionIds"));
        if (ids == null) ids = List.of();
        if (ids.size() > IngestionRuntime.MAX_RELEASE_IDS) {
            // The schema's maxItems says so too; this holds whatever the body check lets through.
            throw UseCaseException.validation("RELEASE_TOO_MANY", "a release names at most " + IngestionRuntime.MAX_RELEASE_IDS
                    + " ingestions");
        }
        JsonNode goodbye = b.get("goodbye");
        var req = new IngestionRuntimeRepository.ReleaseRequest(b.get("runtimeId").asString(), text(b, "instanceId"), ids,
                goodbye != null && goodbye.asBoolean(), s.asOf().get());
        int released = refused(s.uow().inTransaction(t -> s.runtime().release(t.dbTx(), req)));
        ctx.json(new ReleaseResponse(released));
    }

    // ── report ─────────────────────────────────────────────────────────────

    private static void report(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        requireRuntime(ac);
        JsonNode b = ctx.bodyAsClass(JsonNode.class);
        List<RouteReport> routes = new ArrayList<>();
        for (JsonNode r : items(b.get("routes"))) {
            RouteStatus status = RouteStatus.fromWire(r.get("status").asString()).orElseThrow(() ->
                    UseCaseException.validation("REPORT_ROUTE_STATUS_INVALID", "a route's status is STARTED, FAILING or FAILED"));
            routes.add(new RouteReport(r.get("ingestionId").asString(), (int) integer(r, "version"), status, text(r, "error")));
        }
        List<WindowReport> metrics = new ArrayList<>();
        for (JsonNode w : items(b.get("metrics"))) {
            String id = w.get("ingestionId").asString();
            Instant from = time(w, "from");
            Instant to = time(w, "to");
            if (to.isBefore(from) || Duration.between(from, to).compareTo(IngestionRuntime.MAX_WINDOW) > 0) {
                throw UseCaseException.validation("REPORT_WINDOW_INVALID", "a window ends after it starts and lasts at most a day: " + id);
            }
            metrics.add(new WindowReport(id, from, to, integer(w, "completed"), integer(w, "failed"), integer(w, "records"),
                    integer(w, "dispatchJobs"), w.hasNonNull("polls") ? integer(w, "polls") : 0,
                    w.hasNonNull("lastPollAt") ? time(w, "lastPollAt") : null));
        }
        List<FailureReport> failures = new ArrayList<>();
        for (JsonNode f : items(b.get("failures"))) {
            String id = f.get("ingestionId").asString();
            String category = f.hasNonNull("category") ? f.get("category").asString() : "";
            IngestionFailure.Category c = category.isEmpty() ? IngestionFailure.Category.PAYLOAD
                    // The schema's enum says so too; this holds when the relaxed body check lets an unknown value through.
                    : IngestionFailure.Category.fromWire(category).orElseThrow(() -> UseCaseException.validation(
                    "REPORT_FAILURE_CATEGORY_INVALID", "a failure's category is payload or rejected: " + id));
            failures.add(new FailureReport(id, (int) integer(f, "version"), time(f, "at"), f.get("kind").asString(), c,
                    f.get("message").asString(), f.hasNonNull("afterRecords") ? integer(f, "afterRecords") : null,
                    text(f, "excerpt")));
        }
        List<TestAnswer> tests = new ArrayList<>();
        for (JsonNode t : items(b.get("tests"))) {
            List<String> steps = new ArrayList<>();
            for (JsonNode step : items(t.get("steps"))) {
                if (step.asString().codePointCount(0, step.asString().length()) > IngestionRuntime.MAX_STEP_LENGTH) {
                    throw UseCaseException.validation("REPORT_STEP_TOO_LONG", "a step of test " + t.get("id").asString()
                            + " is longer than " + IngestionRuntime.MAX_STEP_LENGTH + " characters");
                }
                steps.add(step.asString());
            }
            // The schema's enum says so too; this holds whatever the body check lets through.
            IngestionTestRequest.Outcome outcome = IngestionTestRequest.Outcome.fromWire(text(t, "outcome")).orElseThrow(() ->
                    UseCaseException.validation("REPORT_TEST_OUTCOME_INVALID", "a test's outcome is RESULTS, NO_RESULTS, REFUSED, "
                            + "FAILED or NOT_SUPPORTED: " + t.get("id").asString()));
            tests.add(new TestAnswer(t.get("id").asString(), new IngestionTestRequest.TestResult(outcome, steps,
                    t.hasNonNull("records") ? integer(t, "records") : null, text(t, "excerpt"))));
        }
        var rep = new IngestionRuntimeRepository.Report(b.get("runtimeId").asString(), routes, metrics, failures, tests,
                runtimeReach(ac), s.asOf().get());
        s.uow().inTransaction(t -> s.runtime().record(t.dbTx(), rep));
        ctx.status(204);
    }

    // ── jobs ───────────────────────────────────────────────────────────────

    /// Makes a dispatch job (or, for an EVENT target, an event) of each record,
    /// from the ingestion's own target ([RuntimeJobs]). The lease (a polled
    /// source) and the client's status are checked in the transaction that
    /// makes the jobs, with the lease row held until it commits; the records'
    /// keys are claimed there too.
    private static void createJobs(Exchange ctx, State s) {
        RuntimeJobs.Batch b = RuntimeJobs.prepare(ctx, s);
        if (b == null) return; // an EVENT target's, answered
        AsOf asOf = s.asOf().get();
        Result<Integer, Refusal> made;
        try {
            made = s.uow().inTransaction(t -> s.runtime().withJobKeys(t.dbTx(), b.ingestion(), b.runtimeId(), b.keys(), asOf,
                    (tx, existing) -> RuntimeJobs.create(s, b, tx, existing)));
        } catch (UseCaseException e) {
            throw e;
        } catch (RuntimeException e) {
            throw UseCaseException.internal("REPO", "create jobs failed", e);
        }
        ctx.json(RuntimeJobs.answer(b, refused(made))); // LEASE_NOT_HELD, CLIENT_NOT_ACTIVE
    }

    // ── traces ─────────────────────────────────────────────────────────────

    /// A runtime ships a batch of trace records (Go `traces`, design section 4):
    /// the platform applies the batch caps, the per-ingestion rate, the
    /// truncations and the acceptance rule ([IngestionTraceIngest#accept]);
    /// whatever it does not store is counted as dropped, never an error.
    private static void traces(Exchange ctx, State s) {
        requireRuntime(Auth.current());
        JsonNode b = ctx.bodyAsClass(JsonNode.class);
        String runtimeId = text(b, "runtimeId");
        if (runtimeId == null || GoText.trimSpace(runtimeId).isEmpty()) {
            throw UseCaseException.validation("RUNTIME_ID_REQUIRED", "runtimeId is required");
        }
        List<JsonNode> items = items(b.get("records"));
        if (items.size() > IngestionTrace.MAX_BATCH_RECORDS) {
            // The schema's maxItems says so too; this holds whatever the body check lets through.
            throw UseCaseException.validation("TRACE_BATCH_TOO_LARGE", "a batch holds at most 500 records");
        }
        if (items.isEmpty()) {
            ctx.status(202).json(new IngestionRuntimeDtos.IngestionTraceAck(0, 0));
            return;
        }
        List<String> raw = IngestionTraceIngest.rawData(ctx.body());
        List<IngestionTraceIngest.Sent> sent = new ArrayList<>(items.size());
        java.util.Set<String> named = new java.util.LinkedHashSet<>();
        for (int k = 0; k < items.size(); k++) {
            JsonNode r = items.get(k);
            String ingestionId = orEmpty(text(r, "ingestionId"));
            named.add(ingestionId);
            sent.add(new IngestionTraceIngest.Sent(orEmpty(text(r, "id")), ingestionId, integer(r, "version"),
                    orEmpty(text(r, "windowId")), orEmpty(text(r, "captureId")), integer(r, "at"), orEmpty(text(r, "kind")),
                    orEmpty(text(r, "level")), orEmpty(text(r, "message")), k < raw.size() ? raw.get(k) : null));
        }
        Map<String, IngestionTrace.Window> windows = new java.util.HashMap<>();
        for (var w : s.repo().traces().windows(named)) windows.put(w.ingestionId(), w);
        var outcome = IngestionTraceIngest.accept(runtimeId, sent, windows, s.wall(), s.traceLimiter());
        try {
            s.uow().inTransaction(t -> {
                s.repo().traces().insert(t.dbTx(), outcome.keep());
                return null;
            });
        } catch (UseCaseException e) {
            throw e;
        } catch (RuntimeException e) {
            throw UseCaseException.internal("REPO", "insert_trace_records failed", e);
        }
        if (outcome.dropped() > 0) {
            LOG.atDebug().setMessage("ingestion trace records dropped").addKeyValue("runtimeId", runtimeId)
                    .addKeyValue("accepted", outcome.keep().size()).addKeyValue("dropped", outcome.dropped()).log();
        }
        ctx.status(202).json(new IngestionRuntimeDtos.IngestionTraceAck(outcome.keep().size(), outcome.dropped()));
    }

    private static String orEmpty(String v) {
        return v == null ? "" : v;
    }

    // ── state ──────────────────────────────────────────────────────────────

    /// The ingestion a state call names, for a runtime: 404 `INGESTION_NOT_FOUND`
    /// when there is none.
    static Ingestion requireIngestion(State s, String id) {
        AuthContext ac = Auth.current();
        requireRuntime(ac);
        Ingestion i = s.repo().findById(id).orElseThrow(() -> Access.notFound(id));
        IngestionReach.checkReach(runtimeReach(ac), i);
        return i;
    }

    /// What the jobs and secret calls need beyond the runtime permission (Go
    /// `requireRuntimeIngestion`): the ingestion is the caller's to reach
    /// (`INGESTION_NOT_FOUND`), is live (409 `INGESTION_NOT_LIVE`), and the
    /// runtime carries its kind (409 `RUNTIME_KIND_NOT_CARRIED`). `withLease`
    /// also checks, for a polled source, that the runtime holds the lease (409
    /// `LEASE_NOT_HELD`) and that the client is active (409 `CLIENT_NOT_ACTIVE`):
    /// the secret call and the events of an EVENT target; the jobs call checks
    /// both again inside the transaction that makes the jobs. `found` is given
    /// the ingestion as soon as it is read, so a refusal after that still knows
    /// whose it was (the secret call audits it on the ingestion).
    static Ingestion requireRuntimeIngestion(State s, String id, String runtimeId, boolean withLease,
                                             java.util.function.Consumer<Ingestion> found) {
        requireRuntime(Auth.current());
        Ingestion i = s.repo().findById(id).orElseThrow(() -> Access.notFound(id));
        found.accept(i);
        IngestionReach.checkReach(runtimeReach(Auth.current()), i);
        if (!i.isLive()) throw UseCaseException.conflict("INGESTION_NOT_LIVE", "ingestion " + id + " is paused or has no live version");
        var refused = withLease ? s.runtime().checkRuntime(i, runtimeId, s.asOf().get()) : s.runtime().checkRuntimeKind(i, runtimeId);
        if (refused.isPresent()) throw refused.get().toException();
        if (withLease) {
            var c = s.services().resolver().client(i.clientId());
            var inactive = IngestionRuntimeRepository.clientActive(c.status().name(), c.id());
            if (inactive.isPresent()) throw inactive.get().toException();
        }
        return i;
    }

    private static void getState(Exchange ctx, State s) {
        Ingestion i = requireIngestion(s, ctx.pathParam("ingestionId"));
        StateValue v = refused(s.runtime().getState(i.id(), ctx.queryParam("runtimeId"), ctx.pathParam("key"), s.asOf().get()));
        switch (v) {
            case StateValue.Absent _ -> throw UseCaseException.notFound("STATE_NOT_FOUND", "nothing is stored under that key");
            case StateValue.Stored stored -> ctx.json(new IngestionRuntimeDtos.StateValue(stored.value()));
        }
    }

    private static void putState(Exchange ctx, State s) {
        Ingestion i = requireIngestion(s, ctx.pathParam("ingestionId"));
        String value = ctx.bodyAsClass(JsonNode.class).get("value").asString();
        if (value.codePointCount(0, value.length()) > IngestionRuntime.MAX_STATE_VALUE) {
            throw UseCaseException.validation("STATE_VALUE_TOO_LONG", "a value is at most " + IngestionRuntime.MAX_STATE_VALUE
                    + " characters");
        }
        String runtimeId = ctx.queryParam("runtimeId");
        String key = ctx.pathParam("key");
        AsOf asOf = s.asOf().get();
        refused(s.uow().inTransaction(t -> s.runtime().putState(t.dbTx(), i.id(), runtimeId, key, value, asOf)));
        ctx.status(204);
    }

    // ── reading a body the lockfile has validated ──────────────────────────

    /// The value, or the refusal as its 409.
    private static <T> T refused(Result<T, Refusal> r) {
        return r.orElseThrow(Refusal::toException);
    }

    static List<JsonNode> items(JsonNode v) {
        List<JsonNode> out = new ArrayList<>();
        if (v != null && v.isArray()) v.forEach(out::add);
        return out;
    }

    private static List<String> strings(JsonNode v) {
        if (v == null || v.isNull()) return null;
        List<String> out = new ArrayList<>();
        for (JsonNode x : v) out.add(x.asString());
        return out;
    }

    static String text(JsonNode b, String field) {
        JsonNode v = b.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    /// An integer field (`encoding/json` reading an `int`/`int64`): one that
    /// does not fit a 64-bit integer is refused.
    static long integer(JsonNode b, String field) {
        JsonNode v = b.get(field);
        if (v == null || v.isNull()) return 0;
        if (!v.isIntegralNumber() || !v.canConvertToLong()) {
            throw UseCaseException.validation("INVALID_JSON", field + " must be an integer");
        }
        return v.asLong();
    }

    private static Instant time(JsonNode b, String field) {
        try {
            return OffsetDateTime.parse(b.get(field).asString()).toInstant();
        } catch (DateTimeParseException | NullPointerException e) {
            throw UseCaseException.validation("INVALID_JSON", field + " must be an RFC 3339 time");
        }
    }
}
