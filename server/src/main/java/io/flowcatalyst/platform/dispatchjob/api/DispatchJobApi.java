package io.flowcatalyst.platform.dispatchjob.api;

import io.flowcatalyst.platform.dispatchjob.processing.DeliverySigningGuard;
import io.flowcatalyst.sdk.result.Result;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.flowcatalyst.platform.dispatchjob.Attempt;
import io.flowcatalyst.platform.dispatchjob.CodeFacets;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobProjection;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository.Facet;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository.ListFilter;
import io.flowcatalyst.platform.dispatchjob.PayloadView;
import io.flowcatalyst.platform.dispatchjob.ResolvedJob;
import io.flowcatalyst.platform.dispatchjob.operations.Access;
import io.flowcatalyst.platform.dispatchjob.operations.CancelCommand;
import io.flowcatalyst.platform.dispatchjob.operations.CancelDispatchJob;
import io.flowcatalyst.platform.dispatchjob.operations.CompleteCommand;
import io.flowcatalyst.platform.dispatchjob.operations.CompleteDispatchJob;
import io.flowcatalyst.platform.dispatchjob.operations.EditDispatchJobPayload;
import io.flowcatalyst.platform.dispatchjob.operations.EditPayloadCommand;
import io.flowcatalyst.platform.dispatchjob.operations.RequeueCommand;
import io.flowcatalyst.platform.dispatchjob.operations.RequeueDispatchJobs;
import io.flowcatalyst.platform.dispatchjob.processing.ClientCodeResolver;
import io.flowcatalyst.platform.dispatchjob.processing.DeliveryCredentials;
import io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.platform.shared.apicommon.QueryParams;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Handler;
import io.flowcatalyst.http.Routes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.flowcatalyst.platform.shared.auth.Permission.DISPATCH_JOB_CANCEL;
import static io.flowcatalyst.platform.shared.auth.Permission.DISPATCH_JOB_COMPLETE;
import static io.flowcatalyst.platform.shared.auth.Permission.DISPATCH_JOB_EDIT_PAYLOAD;
import static io.flowcatalyst.platform.shared.auth.Permission.DISPATCH_JOB_REQUEUE;
import static io.flowcatalyst.platform.shared.auth.Permission.DISPATCH_JOB_VIEW;
import static io.flowcatalyst.platform.shared.auth.Permission.DISPATCH_JOB_VIEW_RAW;

/// The `/api/dispatch-jobs` surface (spec §3). Reads go straight to the
/// repository with SQL-side tenant scoping; each write (requeue, cancel, complete,
/// the payload edit) does exactly: coarse permission → command from DTO →
/// `Operation.run` → response. Every handler runs inside [Auth#scoped].
///
/// Every id-addressed route below (`{id}`, `{id}/raw`, `{id}/attempts`,
/// `{id}/cancel`, `{id}/complete`, `{id}/payload`) shares [io.flowcatalyst.platform.dispatchjob.operations.Access#loadOwn]
/// for its load-or-404: after the coarse gate, an out-of-scope target
/// answers 404 byte-identical to not-found (ledger PR-3, ruled 2026-09-01).
/// Before that ruling the three GET routes answered 403 `SCOPE_FORBIDDEN`
/// for an out-of-scope job while cancel/complete already answered 404 — the
/// two families are now the same rule, not two.
///
/// | Method | Path | Gate | Status |
/// |---|---|---|---|
/// | GET | `/api/dispatch-jobs` | view | 200 `[DispatchJobRead]` |
/// | GET | `/api/dispatch-jobs/list-raw` | view-raw | 200 `[DispatchJobRead]` |
/// | GET | `/api/dispatch-jobs/raw` | view-raw | 200 `[DispatchJobRead]` (SDK alias) |
/// | GET | `/api/dispatch-jobs/filter-options` | view | 200 [DispatchJobFilterOptionsResponse] |
/// | GET | `/api/dispatch-jobs/event/{eventId}` | view | 200 `[DispatchJobRead]` |
/// | GET | `/api/dispatch-jobs/by-event/{eventId}` | view | 200 `[DispatchJobRead]` (SDK alias) |
/// | GET | `/api/dispatch-jobs/{id}` | view | 200 [DispatchJobResponse]; 404 not-found (byte-identical for out-of-scope) |
/// | GET | `/api/dispatch-jobs/{id}/raw` | view-raw | 200 [DispatchJobResponse]; 404 not-found (byte-identical for out-of-scope) |
/// | GET | `/api/dispatch-jobs/{id}/attempts` | view | 200 `[AttemptDTO]`; 404 not-found (byte-identical for out-of-scope) |
/// | POST | `/api/dispatch-jobs/requeue` | requeue | 200 [RequeueResponse] |
/// | POST | `/api/dispatch-jobs/{id}/cancel` | cancel | 200 [DispatchJobResponse]; 404 not-found (byte-identical for out-of-scope); 409 `NOT_FAILED` |
/// | POST | `/api/dispatch-jobs/{id}/complete` | complete | 200 [DispatchJobResponse]; 404 not-found (byte-identical for out-of-scope); 409 `NOT_FAILED` |
/// | PUT | `/api/dispatch-jobs/{id}/payload` | edit-payload | 200 [DispatchJobResponse]; 400 the validation codes of [EditDispatchJobPayload]; 404 not-found (byte-identical for out-of-scope); 409 `NOT_EDITABLE`, `STATUS_CHANGED`; 413 `BODY_TOO_LARGE` over [io.flowcatalyst.platform.shared.payloadstore.PayloadService#payloadRequestMaxBytes]; 500 `PAYLOAD_STORE_UNAVAILABLE` |
/// | POST | `/api/dispatch-jobs/{id}/sign` | view-raw | 200 [io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery.Plan] (lockfile `DeliveryPlan`); 404 not-found (byte-identical for out-of-scope); 409 `PAYLOAD_MISSING`; 500 `PAYLOAD_UNAVAILABLE`; always registered — see [SignState] |
///
/// The writes are gated each on their own permission (`platform:messaging:dispatch-job:requeue`,
/// `:cancel`, `:complete`, `:edit-payload`; Go `ad37de21`); `view` only reads. Before V38 the
/// three older writes were gated on `view`.
///
/// The payload (payload-store spec, "Readers"): the routes that return one job (`{id}`,
/// `{id}/raw`, the reload after `{id}/cancel`, `{id}/complete` and `{id}/payload`) read an offloaded
/// payload from the payload store, and when it cannot be produced return the job without
/// it, `payloadUnavailable: true`, never a 500. `sign` builds the plan over the resolved
/// payload and refuses when it cannot. `{id}/attempts` and the lists load no payload.
public final class DispatchJobApi {

    private static final Logger LOG = LoggerFactory.getLogger(DispatchJobApi.class);

    /// Distinct values per facet on `filter-options` (spec §8).
    static final int FACET_LIMIT = 200;

    private DispatchJobApi() {
    }

    /// The handlers' dependencies. `clientCodes` resolves a list row's
    /// `clientId` to the client's `identifier` for [DispatchJobRead#clientIdentifier]
    /// (catch-up-2026-09-22.md C1: "a UI field that nothing reads is a
    /// defect" — the schema has carried `clientIdentifier` since before this
    /// slice, never populated); [ClientCodeResolver#none] for a caller that
    /// does not need it (matches [io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery]'s
    /// own default-free-but-required-at-the-call-site reasoning is NOT
    /// repeated here — unlike that class, a missing resolver here is simply
    /// "never populated", not a silently wrong delivery, so a convenience
    /// default is safe).
    public record State(DispatchJobRepository repo, UnitOfWork uow, ClientCodeResolver clientCodes) {
        public State {
            Objects.requireNonNull(repo, "repo");
            Objects.requireNonNull(uow, "uow");
            Objects.requireNonNull(clientCodes, "clientCodes");
        }

        public State(DispatchJobRepository repo, UnitOfWork uow) {
            this(repo, uow, ClientCodeResolver.none());
        }
    }

    /// The `sign` action's dependencies (spec `catch-up-2026-09-22.md` slice
    /// C3): `delivery` and `credentials` should be the exact SAME instances
    /// `/api/dispatch/process` uses, WHEN that route is mounted
    /// ([io.flowcatalyst.platform.dispatchjob.processing.ProcessingApi.State]'s
    /// own fields) — the resolver's by-id/by-application caches and the
    /// request builder must answer identically for both, or an operator
    /// previewing a delivery could see a different signing account than the
    /// one that will actually run. Unlike `/api/dispatch/process` itself,
    /// `sign` needs no `FLOWCATALYST_APP_KEY` — it never verifies the
    /// router's per-job HMAC bearer, only builds and signs a job's OWN
    /// delivery, which needs no platform-wide key — so `Platform` builds
    /// `delivery`/`credentials` unconditionally and this route is always
    /// registered, keeping the lockfile's `sign` operation at 100% coverage
    /// regardless of whether processing itself is configured.
    ///
    /// `signing` refuses a preview whose signer the caller may not use
    /// (`docs/spec/security-fixes-2026-09-24.md` S3.2): the signed plan IS a
    /// signature over the job's body, so answering it for an identity out of
    /// the caller's reach would make this route a signing oracle.
    public record SignState(DispatchJobRepository repo, SubscriberDelivery delivery, DeliveryCredentials credentials,
                             Clock clock, DeliverySigningGuard signing) {
        public SignState {
            Objects.requireNonNull(repo, "repo");
            Objects.requireNonNull(delivery, "delivery");
            Objects.requireNonNull(credentials, "credentials");
            Objects.requireNonNull(clock, "clock");
            Objects.requireNonNull(signing, "signing");
        }
    }

    /// Mounts the endpoints; paths, methods and status codes are the lockfile's.
    /// The literal segments are registered before `{id}` so they win.
    public static void register(Routes routes, State s) {
        Routes write = routes.in(Group.API_WRITE);
        // Registered BEFORE registerAt so this literal segment wins over registerAt's `{id}`.
        Handler listRaw = Auth.scoped(ctx -> list(ctx, s, DISPATCH_JOB_VIEW_RAW));
        routes.get("/api/dispatch-jobs/raw", listRaw); // SDK alias of list-raw (Laravel client)
        Handler byEvent = Auth.scoped(ctx -> byEvent(ctx, s));
        routes.get("/api/dispatch-jobs/by-event/{eventId}", byEvent); // SDK alias of event/{eventId}
        registerAt(routes, "/api/dispatch-jobs", s, Group.API_WRITE);
        write.post("/api/dispatch-jobs/{id}/complete", Auth.scoped(ctx -> complete(ctx, s)));
    }

    /// Mounts `list` / `list-raw` / `filter-options` / `event/{eventId}` /
    /// `{id}` / `{id}/raw` / `{id}/attempts` / `requeue` / `{id}/cancel` /
    /// `{id}/payload` under `prefix` (`/api/dispatch-jobs` for the SDK surface,
    /// `/bff/dispatch-jobs` for the SPA — bff spec §8, Go `registerBFF`). The
    /// SDK-only aliases and `/{id}/complete` are not part of the BFF surface
    /// and stay in [#register]. `/bff/dispatch-jobs` carries `Group.BFF`
    /// throughout (the caller wraps `routes`), so this overload never
    /// re-marks `requeue`/`{id}/cancel`/`{id}/payload` there — only [#register]'s `/api/`
    /// mount does, via [#registerAt(Routes,String,State,Group)].
    public static void registerAt(Routes routes, String prefix, State s) {
        registerAt(routes, prefix, s, null);
    }

    private static void registerAt(Routes routes, String prefix, State s, Group writeGroup) {
        Routes write = writeGroup != null ? routes.in(writeGroup) : routes;
        routes.get(prefix, Auth.scoped(ctx -> list(ctx, s, DISPATCH_JOB_VIEW)));
        routes.get(prefix + "/list-raw", Auth.scoped(ctx -> list(ctx, s, DISPATCH_JOB_VIEW_RAW)));
        routes.get(prefix + "/filter-options", Auth.scoped(ctx -> filterOptions(ctx, s)));
        routes.get(prefix + "/event/{eventId}", Auth.scoped(ctx -> byEvent(ctx, s)));
        write.post(prefix + "/requeue", Auth.scoped(ctx -> requeue(ctx, s)));
        routes.get(prefix + "/{id}", Auth.scoped(ctx -> getById(ctx, s, DISPATCH_JOB_VIEW)));
        routes.get(prefix + "/{id}/raw", Auth.scoped(ctx -> getById(ctx, s, DISPATCH_JOB_VIEW_RAW)));
        routes.get(prefix + "/{id}/attempts", Auth.scoped(ctx -> attempts(ctx, s)));
        write.post(prefix + "/{id}/cancel", Auth.scoped(ctx -> cancel(ctx, s)));
        // The edit carries one payload, up to the largest the deployment accepts: its body
        // cap is twice that plus 64 KiB (a payload sent as a JSON string can nearly double).
        write.withBodyLimit(s.repo().payloads().payloadRequestMaxBytes())
                .put(prefix + "/{id}/payload", Auth.scoped(ctx -> editPayload(ctx, s)));
    }

    /// Mounts `{id}/sign` under `prefix` (`/api/dispatch-jobs` or
    /// `/bff/dispatch-jobs`) — separate from [#registerAt] because its
    /// [SignState] carries dependencies (`delivery`, `credentials`) built
    /// once, shared with `/api/dispatch/process` when that route exists (see
    /// [SignState]'s doc), rather than [State]'s own `clientCodes`-only shape.
    public static void registerSign(Routes routes, String prefix, SignState s) {
        routes.post(prefix + "/{id}/sign", Auth.scoped(ctx -> sign(ctx, s)));
    }

    // ── Handlers ───────────────────────────────────────────────────────────

    /// The three list routes share one handler; only the gate differs (spec §3).
    private static void list(Exchange ctx, State s, Permission gate) {
        AuthContext ac = Auth.current();
        Checks.require(ac, gate);
        ctx.json(s.repo().findWithFilters(listFilter(ctx, ac)).stream()
                .map(p -> DispatchJobRead.from(p, s.clientCodes()))
                .toList());
    }

    /// Detail and raw detail share one handler; only the gate differs (spec §3).
    /// PR-3 (ledger, ruled 2026-09-01): out-of-scope answers 404
    /// byte-identical to not-found, via the same [Access#loadOwn] the
    /// cancel/complete operations use — never the 403 `SCOPE_FORBIDDEN` this
    /// route answered before.
    private static void getById(Exchange ctx, State s, Permission gate) {
        Checks.require(Auth.current(), gate);
        ctx.json(view(s, Access.loadOwn(s.repo(), ctx.pathParam("id"))));
    }

    /// One job returned with its payload: an offloaded one is read now; one that cannot be
    /// read leaves `payloadUnavailable` set ([DispatchJobRepository#viewPayload]).
    private static DispatchJobResponse view(State s, DispatchJob job) {
        return DispatchJobResponse.from(job, s.repo().viewPayload(job));
    }

    /// PR-3, same as [#getById]: 404 byte-identical for missing vs. out-of-scope.
    private static void attempts(Exchange ctx, State s) {
        Checks.require(Auth.current(), DISPATCH_JOB_VIEW);
        DispatchJob job = Access.loadOwn(s.repo(), ctx.pathParam("id")); // 404 + scope before exposing the history
        ctx.json(s.repo().attemptsByJob(job.id()).stream().map(AttemptDTO::from).toList());
    }

    /// `POST {id}/sign` (spec `catch-up-2026-09-22.md` slice C3): builds the
    /// delivery exactly as `/api/dispatch/process` would — the SAME
    /// [SubscriberDelivery] and the SAME [DeliveryCredentials] instance — and
    /// returns it WITHOUT sending (mutant: send it). Gated on
    /// `dispatch-job:view-raw`, the same permission `{id}/raw` uses, and the
    /// same [Access#loadOwn] 404-for-out-of-scope shape as every other
    /// id-addressed route here.
    private static void sign(Exchange ctx, SignState s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, DISPATCH_JOB_VIEW_RAW);
        DispatchJob job = Access.loadOwn(s.repo(), ctx.pathParam("id"));
        if (s.signing().check(ac, job) instanceof Result.Err<DispatchJob, DeliverySigningGuard.Refusal>(var refusal)) {
            throw HttpError.forbidden(refusal.message());
        }
        ResolvedJob resolved = resolveForPlan(s, job);
        var credentials = s.credentials().resolveOrBare(job);
        var plan = s.delivery().plan(resolved, credentials, Instant.now(s.clock()));
        ctx.json(plan);
    }

    /// The payload the plan is built over, read as a delivery would read it (payload-store
    /// spec, "Readers"): a payload that is gone is `409 PAYLOAD_MISSING` (it cannot be
    /// delivered), one that cannot be read now `500 PAYLOAD_UNAVAILABLE` (try again).
    private static ResolvedJob resolveForPlan(SignState s, DispatchJob job) {
        return switch (s.repo().resolve(job)) {
            case Result.Ok<ResolvedJob, ReadFailure>(ResolvedJob r) -> r;
            case Result.Err<ResolvedJob, ReadFailure>(ReadFailure why) -> {
                LOG.atError().setMessage("dispatch plan: payload unavailable")
                        .addKeyValue("job_id", job.id())
                        .addKeyValue("payload_id", why.payloadId())
                        .addKeyValue("reason", why.message())
                        .log();
                throw switch (why) {
                    case ReadFailure.Missing _ -> HttpError.conflict("PAYLOAD_MISSING",
                            "the job's payload is missing from the payload store; it cannot be delivered");
                    case ReadFailure.StoreUnavailable _, ReadFailure.StoreNotConfigured _ ->
                            HttpError.internal("PAYLOAD_UNAVAILABLE",
                                    "the job's payload could not be read from the payload store; try again",
                                    new IllegalStateException(why.message()));
                };
            }
        };
    }

    /// Platform-scoped jobs (`null` client) are visible to anchors / super-admins only here.
    private static void byEvent(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, DISPATCH_JOB_VIEW);
        ctx.json(s.repo().findByEventId(ctx.pathParam("eventId")).stream()
                .filter(p -> Checks.canAccessScope(ac, p.clientId()))
                .map(p -> DispatchJobRead.from(p, s.clientCodes()))
                .toList());
    }

    private static void filterOptions(Exchange ctx, State s) {
        Checks.require(Auth.current(), DISPATCH_JOB_VIEW);
        // Scoped as the list is (bug 18): platform jobs plus the caller's own tenants.
        ctx.json(DispatchJobFilterOptionsResponse.from(s.repo(), Auth.current().visibility()));
    }

    private static void requeue(Exchange ctx, State s) {
        Checks.require(Auth.current(), DISPATCH_JOB_REQUEUE);
        var cmd = ctx.bodyAsClass(RequeueRequest.class).toCommand();
        var event = RequeueDispatchJobs.of(s.repo()).run(s.uow(), cmd, Auth.executionContext());
        ctx.json(new RequeueResponse(event.requeued()));
    }

    /// Gated on `dispatch-job:cancel` (seam spec §8); the resource-level scope and
    /// the `FAILED` precondition are the operation's ([CancelDispatchJob]).
    private static void cancel(Exchange ctx, State s) {
        Checks.require(Auth.current(), DISPATCH_JOB_CANCEL);
        String id = ctx.pathParam("id");
        CancelDispatchJob.of(s.repo()).run(s.uow(), new CancelCommand(id), Auth.executionContext());
        ctx.json(view(s, reload(s, id)));
    }

    /// Same shape as [#cancel], gated on `dispatch-job:complete`; see [CompleteDispatchJob].
    private static void complete(Exchange ctx, State s) {
        Checks.require(Auth.current(), DISPATCH_JOB_COMPLETE);
        String id = ctx.pathParam("id");
        CompleteDispatchJob.of(s.repo()).run(s.uow(), new CompleteCommand(id), Auth.executionContext());
        ctx.json(view(s, reload(s, id)));
    }

    /// `PUT {id}/payload` (spec §2.5): rewrites the payload of a `PENDING` or `FAILED` job
    /// so an operator can fix it and then requeue it. Gated on `dispatch-job:edit-payload`;
    /// the resource-level scope, the status rule and the payload checks are the operation's
    /// ([EditDispatchJobPayload]). Answers the job reloaded, its payload resolved.
    private static void editPayload(Exchange ctx, State s) {
        Checks.require(Auth.current(), DISPATCH_JOB_EDIT_PAYLOAD);
        String id = ctx.pathParam("id");
        EditPayloadCommand cmd = ctx.bodyAsClass(EditPayloadRequest.class).toCommand(id);
        try {
            EditDispatchJobPayload.of(s.repo()).run(s.uow(), cmd, Auth.executionContext());
        } catch (UseCaseException e) {
            throw statusChanged(e);
        }
        ctx.json(view(s, reload(s, id)));
    }

    /// The statement's status guard refusing the edit (the job left the editable statuses
    /// between the operation's read and its write, [DispatchJobLifecycle.StatusChangedException])
    /// as a 409, the answer the operation gives when it sees the wrong status itself (Go
    /// `transitionConflict`). Any other failure passes through unchanged.
    private static UseCaseException statusChanged(UseCaseException e) {
        for (Throwable c = e; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof DispatchJobLifecycle.StatusChangedException) {
                return HttpError.conflict("STATUS_CHANGED",
                        "the job changed status while the action ran; reload it and try again");
            }
        }
        return e;
    }

    /// Re-fetches the job after a cancel/complete/payload edit so the SPA can refresh its
    /// row without a second GET (spec §8).
    private static DispatchJob reload(State s, String id) {
        return s.repo().findById(id).orElseThrow(() -> HttpError.notFound("DispatchJob", id));
    }

    // ── Read-side helpers ──────────────────────────────────────────────────

    /// Query params → filter (spec §4), plus the caller's SQL-side scope.
    private static ListFilter listFilter(Exchange ctx, AuthContext ac) {
        Page page = Page.from(ctx);
        return new ListFilter(
                queryParam(ctx, "status"),
                queryParam(ctx, "clientId"),
                queryParam(ctx, "dispatchPoolId"),
                queryParam(ctx, "subscriptionId"),
                queryParam(ctx, "code"),
                queryParam(ctx, "source"),
                queryParam(ctx, "messageGroup"),
                timestamp(queryParam(ctx, "since")),
                timestamp(queryParam(ctx, "until")),
                "createdAt.asc".equals(queryParam(ctx, "sort")),
                page.effectiveLimit(),
                page.offset(),
                csv(queryParam(ctx, "clientIds")),
                csv(queryParam(ctx, "statuses")),
                csv(queryParam(ctx, "codes")),
                csv(queryParam(ctx, "applications")),
                csv(queryParam(ctx, "subdomains")),
                csv(queryParam(ctx, "aggregates")),
                ac.visibility());
    }

    /// Absent or empty query parameter → `null`.
    private static String queryParam(Exchange ctx, String name) {
        String v = ctx.queryParam(name);
        return v == null || v.isEmpty() ? null : v;
    }

    /// `limit` / `size` / `offset` as sent (0 = absent): `size` wins when
    /// positive; the repository's guard supplies the default and the
    /// over-max fallback (spec §4, §8). A non-integer value is the
    /// [QueryParams] 400 `VALIDATION` envelope listing every bad parameter,
    /// in `limit, offset, size` order.
    record Page(int limit, int offset, int size) {
        static Page from(Exchange ctx) {
            var errors = new ArrayList<Map<String, Object>>();
            int limit = QueryParams.intParam(ctx, "limit", errors).orElse(0);
            int offset = QueryParams.intParam(ctx, "offset", errors).orElse(0);
            int size = QueryParams.intParam(ctx, "size", errors).orElse(0);
            if (!errors.isEmpty()) throw QueryParams.validation(errors);
            return new Page(limit, offset, size);
        }

        /// The row cap handed to the repository: the SPA's `size` when positive, else the SDK's `limit`.
        int effectiveLimit() {
            return size > 0 ? size : limit;
        }
    }

    /// RFC 3339 with any offset → instant; `null` or unparseable → `null` (spec §4, open question 8).
    private static Instant timestamp(String raw) {
        if (raw == null) return null;
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    /// Comma-separated → trimmed, non-blank parts; `null` → empty list (no filter).
    private static List<String> csv(String value) {
        if (value == null) return List.of();
        return Arrays.stream(value.split(",")).map(String::trim).filter(p -> !p.isEmpty()).toList();
    }

    // ── Wire DTOs (lockfile components) ────────────────────────────────────

    /// Body of `POST /api/dispatch-jobs/requeue`.
    public record RequeueRequest(List<String> ids) {
        public RequeueCommand toCommand() {
            return new RequeueCommand(ids);
        }
    }

    /// Body of `PUT /api/dispatch-jobs/{id}/payload` (lockfile `EditPayloadRequest`).
    ///
    /// @param payload            the new payload text (`minLength` 1 in the lockfile)
    /// @param payloadContentType the new media type; absent keeps the job's
    public record EditPayloadRequest(String payload, String payloadContentType) {
        public EditPayloadCommand toCommand(String id) {
            return new EditPayloadCommand(id, payload, payloadContentType);
        }

        /// Never the payload.
        @Override
        public String toString() {
            return "EditPayloadRequest[payload=" + (payload == null ? "null" : payload.length() + " chars")
                    + ", payloadContentType=" + payloadContentType + "]";
        }
    }

    /// `{requeued}` — rows actually reset.
    public record RequeueResponse(long requeued) {
    }

    /// The slim list shape, one per projection row. `dispatchMode` always
    /// equals `mode` (legacy duplicate); `application / subdomain / aggregate`
    /// are derived from the code; the schema's `priority` is never emitted
    /// (spec §3). `clientIdentifier` is resolved through the caller's
    /// [ClientCodeResolver] (catch-up-2026-09-22.md C1) — `null` when the row
    /// has no `clientId`, the resolver has none configured, or the lookup
    /// cannot resolve it, exactly like [io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery]'s
    /// own use of the same class. `descriptor`/`metadata` are the job's own
    /// (added 2026-09-22), `metadata` omitted when empty like [DispatchJobResponse]'s.
    public record DispatchJobRead(
            String id,
            String eventId,
            String subscriptionId,
            String clientId,
            String clientIdentifier,
            String application,
            String subdomain,
            String aggregate,
            String code,
            String source,
            String subject,
            String status,
            String kind,
            String targetUrl,
            String mode,
            String dispatchMode,
            String correlationId,
            String messageGroup,
            String descriptor,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<MetadataDTO> metadata,
            Instant scheduledFor,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Instant lastAttemptAt,
            int attemptCount) {

        public static DispatchJobRead from(DispatchJobProjection p, ClientCodeResolver clientCodes) {
            CodeFacets facets = p.facets();
            String clientIdentifier = p.clientId() == null ? null : clientCodes.identifierFor(p.clientId());
            return new DispatchJobRead(p.id(), p.eventId(), p.subscriptionId(), p.clientId(), clientIdentifier,
                    facets.application(), facets.subdomain(), facets.aggregate(), p.code(), p.source(), p.subject(),
                    p.status().name(), p.kind().name(), p.targetUrl(), p.mode().name(), p.mode().name(),
                    p.correlationId(), p.messageGroup(), p.descriptor(),
                    p.metadata().stream().map(MetadataDTO::from).toList(), p.scheduledFor(), p.createdAt(),
                    p.updatedAt(), p.completedAt(), p.lastAttemptAt(), p.attemptCount());
        }
    }

    /// The full detail shape; `attempts` and `metadata` are omitted when
    /// empty (never `[]`), and `attempts` is never hydrated today (spec §1.1).
    /// `payload` is the resolved payload, byte for byte; `payloadUnavailable` is `true`
    /// when it could not be produced (and `payload` is then absent), omitted otherwise
    /// (payload-store spec, "Readers").
    public record DispatchJobResponse(
            String id,
            String externalId,
            String kind,
            String code,
            String source,
            String subject,
            String targetUrl,
            String protocol,
            String payload,
            Boolean payloadUnavailable,
            String payloadContentType,
            boolean dataOnly,
            String eventId,
            String correlationId,
            String clientId,
            String subscriptionId,
            String serviceAccountId,
            String dispatchPoolId,
            String messageGroup,
            String mode,
            int sequence,
            int timeoutSeconds,
            String schemaId,
            int maxRetries,
            String retryStrategy,
            String status,
            int attemptCount,
            String lastError,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<AttemptDTO> attempts,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<MetadataDTO> metadata,
            String idempotencyKey,
            String descriptor,
            Instant createdAt,
            Instant updatedAt,
            Instant scheduledFor,
            Instant expiresAt,
            Instant lastAttemptAt,
            Instant completedAt,
            Long durationMillis) {

        /// `j` with its payload as `view` shows it: a read of one job resolves the payload
        /// first, so there is no way to build this from a job's unread payload.
        public static DispatchJobResponse from(DispatchJob j, PayloadView view) {
            String payload = switch (view) {
                case PayloadView.Shown(String shown) -> shown;
                case PayloadView.Unavailable _ -> null;
            };
            Boolean unavailable = switch (view) {
                case PayloadView.Shown _ -> null;
                case PayloadView.Unavailable _ -> Boolean.TRUE;
            };
            return new DispatchJobResponse(j.id(), j.externalId(), j.kind().name(), j.code(), j.source(), j.subject(),
                    j.targetUrl(), j.protocol().name(), payload, unavailable, j.payloadContentType(), j.dataOnly(), j.eventId(),
                    j.correlationId(), j.clientId(), j.subscriptionId(), j.serviceAccountId(), j.dispatchPoolId(),
                    j.messageGroup(), j.mode().name(), j.sequence(), j.timeoutSeconds(), j.schemaId(), j.maxRetries(),
                    j.retryStrategy().wire(), j.status().name(), j.attemptCount(), j.lastError(), List.of(),
                    j.metadata().stream().map(MetadataDTO::from).toList(), j.idempotencyKey(), j.descriptor(),
                    j.createdAt(), j.updatedAt(), j.scheduledFor(), j.expiresAt(), j.lastAttemptAt(), j.completedAt(),
                    j.durationMillis());
        }
    }

    /// One attempt on the wire. `request` is what the platform SENT
    /// ([Attempt.RequestInfo], `null` on an attempt recorded before
    /// 2026-09-22) — its wire shape already matches the lockfile's
    /// `RequestSummary` component for component, so it rides straight
    /// through with no separate DTO.
    public record AttemptDTO(
            int attemptNumber,
            Instant attemptedAt,
            Instant completedAt,
            Long durationMillis,
            Integer responseCode,
            String responseBody,
            boolean success,
            String errorMessage,
            String errorType,
            Attempt.RequestInfo request) {

        public static AttemptDTO from(Attempt a) {
            return new AttemptDTO(a.attemptNumber(), a.attemptedAt(), a.completedAt(), a.durationMillis(),
                    a.responseCode(), a.responseBody(), a.success(), a.errorMessage(),
                    a.errorType() == null ? null : a.errorType().name(), a.request());
        }
    }

    /// One `{key, value}` tag.
    public record MetadataDTO(String key, String value) {
        public static MetadataDTO from(DispatchJob.Metadata m) {
            return new MetadataDTO(m.key(), m.value());
        }
    }

    /// The six facets of `filter-options`; every list is present, possibly empty.
    public record DispatchJobFilterOptionsResponse(
            List<String> statuses,
            List<String> codes,
            List<String> clientIds,
            List<String> dispatchPoolIds,
            List<String> subscriptionIds,
            List<String> kinds) {

        public DispatchJobFilterOptionsResponse {
            statuses = statuses == null ? List.of() : List.copyOf(statuses);
            codes = codes == null ? List.of() : List.copyOf(codes);
            clientIds = clientIds == null ? List.of() : List.copyOf(clientIds);
            dispatchPoolIds = dispatchPoolIds == null ? List.of() : List.copyOf(dispatchPoolIds);
            subscriptionIds = subscriptionIds == null ? List.of() : List.copyOf(subscriptionIds);
            kinds = kinds == null ? List.of() : List.copyOf(kinds);
        }

        static DispatchJobFilterOptionsResponse from(DispatchJobRepository repo, Visibility visibility) {
            return new DispatchJobFilterOptionsResponse(
                    repo.distinctValues(Facet.STATUS, FACET_LIMIT, visibility),
                    repo.distinctValues(Facet.CODE, FACET_LIMIT, visibility),
                    repo.distinctValues(Facet.CLIENT_ID, FACET_LIMIT, visibility),
                    repo.distinctValues(Facet.DISPATCH_POOL_ID, FACET_LIMIT, visibility),
                    repo.distinctValues(Facet.SUBSCRIPTION_ID, FACET_LIMIT, visibility),
                    repo.distinctValues(Facet.KIND, FACET_LIMIT, visibility));
        }
    }
}
