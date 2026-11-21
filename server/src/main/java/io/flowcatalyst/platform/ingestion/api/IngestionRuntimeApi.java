package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.ingestion.Ingestion;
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
///
/// Every route is for a runtime's service account alone: it holds
/// `platform:ingestion:runtime:operate` (the seeded `platform:ingestion-runtime`
/// role), is a service account, at anchor tier, bound to no application (owner
/// ruling R1). Such an account reaches every client and application: one fleet
/// runs the whole platform's ingestions. The runtime ids it sends are its own
/// word: two runtimes are kept apart by the leases and the instance guard,
/// not by their credentials (`docs/spec/ingestion.md` §12.6).
///
/// Slice 5b adds the jobs, events, secrets and test-connection calls; slice 6
/// the traces.
public final class IngestionRuntimeApi {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionRuntimeApi.class);

    private IngestionRuntimeApi() {
    }

    /// The handlers' dependencies.
    ///
    /// @param asOf the time each call decides as of: the database's clock in production
    ///             ([AsOf.Database]), a test's own otherwise
    public record State(IngestionRuntimeRepository runtime, IngestionRepository repo, IngestionRuntimeSettings settings,
                        UnitOfWork uow, Supplier<AsOf> asOf) {
        public State {
            Objects.requireNonNull(runtime, "runtime");
            Objects.requireNonNull(repo, "repo");
            Objects.requireNonNull(settings, "settings");
            Objects.requireNonNull(uow, "uow");
            Objects.requireNonNull(asOf, "asOf");
        }

        /// Timed by the database's clock.
        public static State of(IngestionRuntimeRepository runtime, IngestionRepository repo, IngestionRuntimeSettings settings,
                               UnitOfWork uow) {
            return new State(runtime, repo, settings, uow, AsOf::database);
        }
    }

    public static void register(Routes routes, State s) {
        Routes write = routes.in(Group.API_WRITE);
        Routes reports = write.withBodyLimit(s.settings().reportMaxBytes());
        write.post("/api/ingestion-runtime/v1/poll", Auth.scoped(ctx -> poll(ctx, s)));
        write.post("/api/ingestion-runtime/v1/leases/release", Auth.scoped(ctx -> release(ctx, s)));
        reports.post("/api/ingestion-runtime/v1/report", Auth.scoped(ctx -> report(ctx, s)));
        routes.get("/api/ingestion-runtime/v1/state/{ingestionId}/{key}", Auth.scoped(ctx -> getState(ctx, s)));
        write.put("/api/ingestion-runtime/v1/state/{ingestionId}/{key}", Auth.scoped(ctx -> putState(ctx, s)));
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
        // INGESTION-5B: `tests` carries the test requests the poll claimed (Go `fromTest`);
        // slice 6 adds `traces`, the open trace windows of the listed ingestions.
        ctx.json(new PollResponse(res.asOf(), IngestionRuntime.leaseFor(s.settings().lease()), listed, List.of(), null));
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
        for (JsonNode t : items(b.get("tests"))) {
            for (JsonNode step : items(t.get("steps"))) {
                if (step.asString().codePointCount(0, step.asString().length()) > IngestionRuntime.MAX_STEP_LENGTH) {
                    throw UseCaseException.validation("REPORT_STEP_TOO_LONG", "a step of test " + t.get("id").asString()
                            + " is longer than " + IngestionRuntime.MAX_STEP_LENGTH + " characters");
                }
            }
            // INGESTION-5B: the answer is recorded with the report (Go `TestAnswer`, `answerTest`);
            // until slice 5b no test request exists, and an answer to none is dropped, as Go drops it.
        }
        var rep = new IngestionRuntimeRepository.Report(b.get("runtimeId").asString(), routes, metrics, failures,
                runtimeReach(ac), s.asOf().get());
        s.uow().inTransaction(t -> s.runtime().record(t.dbTx(), rep));
        ctx.status(204);
    }

    // ── state ──────────────────────────────────────────────────────────────

    /// The ingestion a state call names, for a runtime: 404 `INGESTION_NOT_FOUND`
    /// when there is none.
    private static Ingestion requireIngestion(State s, String id) {
        AuthContext ac = Auth.current();
        requireRuntime(ac);
        Ingestion i = s.repo().findById(id).orElseThrow(() -> Access.notFound(id));
        IngestionReach.checkReach(runtimeReach(ac), i);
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

    private static List<JsonNode> items(JsonNode v) {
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

    private static String text(JsonNode b, String field) {
        JsonNode v = b.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }

    /// An integer field (`encoding/json` reading an `int`/`int64`): one that
    /// does not fit a 64-bit integer is refused.
    private static long integer(JsonNode b, String field) {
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
