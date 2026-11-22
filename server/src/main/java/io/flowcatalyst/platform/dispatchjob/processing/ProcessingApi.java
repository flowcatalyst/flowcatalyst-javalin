package io.flowcatalyst.platform.dispatchjob.processing;

import io.flowcatalyst.platform.shared.Failures;
import io.flowcatalyst.platform.shared.LogThrottle;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobStatus;
import io.flowcatalyst.platform.dispatchjob.ResolvedJob;
import io.flowcatalyst.platform.dispatchjob.jfr.DispatchProcessedEvent;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Routes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/// `POST /api/dispatch/process` (dispatch-seam spec §5) — the router's
/// mediation target for every dispatch job: the router never talks to the
/// real subscriber, it delivers a signed `{"messageId":"<id>"}` here and
/// this endpoint is the actual webhook client. It loads the job, delivers to
/// `target_url` via [SubscriberDelivery], records the attempt, and advances
/// `msg_dispatch_jobs.status` — always answering the router `ack:true`
/// except the paths the table below marks `false` (bad/missing auth token; a DB
/// error; a payload store that cannot be read; a delivery still in progress
/// elsewhere; an outcome that could not be written), so retries are entirely
/// platform-owned via `scheduled_for`, never via the queue's own redelivery,
/// except where the platform itself could not act on the job.
///
/// **Every internal error answers 503 `{"ack":false}`, never 500** (Go `2a8cd71e`,
/// owner ruling 2026-11-22: "yes to 503"), and so does an exception nothing here
/// caught ([#serve]'s guard, Go's `recover`). The router takes a 500 as the
/// target's permanent answer (R-57, `HttpMediator.classify`: rejected, acked to the
/// review flow, the message gone); a 503 is the target not ready
/// (`ErrorProcess`): the message goes back to the broker and is delivered again
/// once the database is back.
///
/// **A claim has a lease** ([#claimLease]: the job's delivery timeout, capped at the
/// client's 2 minutes, plus 30 s). A copy that loses the claim to a `PROCESSING` job inside
/// its lease is deferred (`200 {"ack":false,"delaySeconds":n}`, the rest of the lease) so the
/// router keeps the message and comes back; past the lease the attempt that held the claim
/// is taken for dead (its process died, or it could not write its outcome), and this call
/// takes the claim over ([ProcessingTransitions#reclaimStaleDelivery]) and delivers the
/// reloaded job, resolving its payload again. At-least-once: after such a death the
/// subscriber may see the job twice. A router that hangs up mid-call does not cut the
/// attempt short: nothing here follows the connection.
///
/// Public route — registered OUTSIDE the platform JWT middleware
/// (`Platform.isPublicPath`), like
/// [io.flowcatalyst.platform.dispatchjob.settled.SettledApi]: the router
/// carries no platform JWT and self-verifies the scheduler-signed per-job
/// HMAC bearer instead ([HmacTokenVerifier]).
///
/// | Condition | HTTP | `ack` |
/// |---|---|---|
/// | request body over [#MAX_REQUEST_BODY_BYTES] (4 KiB, Go's own guard) | 400 | `true` |
/// | malformed/empty `messageId` | 400 | `true` |
/// | bad/missing bearer token | 401 | `false` — the one deliberate NACK |
/// | DB error loading the job | 503 | `false`, `"load failed"` |
/// | job row gone | 200 | `true` |
/// | job already terminal | 200 | `true`, no delivery |
/// | `groupHeldBefore` DB error | 503 | `false`, `"blocked check failed"` |
/// | group held | 200 | `true`, `"message":"group blocked"` |
/// | `reschedule` fails while held | 503 | `false`, `"revert failed"` |
/// | payload store unavailable / not configured (an offloaded payload, read before the claim) | 503 | `false`, `"payload store unavailable"` / `"payload store not configured"`; no attempt, job not moved |
/// | payload missing | 200 | `true`, `"payload missing"`; job `FAILED` with `PAYLOAD_MISSING`, no attempt, nothing sent |
/// | failing the job with a missing payload fails | 503 | `false`, `"status update failed"` |
/// | claim DB error | 503 | `false`, `"claim failed"` |
/// | claim lost; the job reloaded is gone | 200 | `true`, `"job not found"` |
/// | claim lost; the job is not `PROCESSING` (finished, or `PENDING` waiting for a retry the poller owns) | 200 | `true`, `"already claimed"`, no delivery |
/// | claim lost; `PROCESSING` inside its lease | 200 | `false`, `"delivery in progress"`, `delaySeconds` = the rest of the lease (at least 1); no delivery |
/// | claim lost; `PROCESSING` past its lease, and another copy took it over first | 200 | `false`, `"delivery in progress"`, `delaySeconds` 1; no delivery |
/// | claim lost; `PROCESSING` past its lease, taken over | as a won claim, below, after the payload is resolved again |
/// | after a takeover: payload store unavailable / not configured | 503 | `false`, as before the claim; the job stays `PROCESSING` and the claim taken over lapses |
/// | after a takeover: payload missing | 200 | `true`, `"payload missing"`; job `FAILED`, as before the claim |
/// | reload or takeover DB error after a lost claim | 503 | `false`, `"load failed"` / `"claim failed"` |
/// | any delivery attempt (delivered/deferred/failed) whose outcome was written | 200 | `true` |
/// | any delivery attempt whose outcome could not be written | 503 | `false`, `"status update failed"`; the job stays `PROCESSING`, the queue redelivers and the copy takes the claim over once the lease has run out |
/// | any exception (or error) nothing above caught | 503 | `false`, `"internal error"`; logged at ERROR with its stack; if the job was claimed, its next copy takes the claim over once the lease has run out |
public final class ProcessingApi {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessingApi.class);

    /// Backoff between delivery attempts (spec §3's timing table): index
    /// `attemptNumber - 1`, clamped to the last rung.
    private static final int[] BACKOFF_LADDER_SECONDS = {5, 15, 30, 60, 120};

    /// Request body size cap (Go's own guard on this endpoint) — the body is
    /// always a tiny `{"messageId":"…"}`, so anything past a few hundred
    /// bytes is already pathological; 4 KiB leaves generous headroom without
    /// letting a caller make this handler buffer an arbitrarily large body.
    static final int MAX_REQUEST_BODY_BYTES = 4 * 1024;

    /// Starts the `last_error` of a job failed because its payload is gone (payload-store
    /// spec, "Delivery"); the wire contract's prefix.
    public static final String PAYLOAD_MISSING_PREFIX = "PAYLOAD_MISSING";

    /// One "payload store unavailable" line per minute at most: it fires per message while
    /// the store is down.
    private static final LogThrottle STORE_UNAVAILABLE_LOG = new LogThrottle(Duration.ofMinutes(1));

    /// The slack on top of a delivery's own bound before its claim counts as dead
    /// ([#claimLease]): the credential lookup before the delivery, and the attempt and status
    /// writes after it.
    static final Duration CLAIM_LEASE_MARGIN = Duration.ofSeconds(30);

    private ProcessingApi() {
    }

    /// How long a claimed attempt may hold its job before a redelivered copy may take the claim
    /// over: the attempt's own bound ([SubscriberDelivery#attemptTimeout]: the job's
    /// `timeout_seconds` when positive, else 30 s, at most 2 minutes) plus
    /// [#CLAIM_LEASE_MARGIN]. The same clamp as the delivery's request timeout. That timeout
    /// starts once a connection exists: a subscriber slow to accept the connection (up to the
    /// client's 30 s connect timeout) and then slow to answer can outlast the lease, and a copy
    /// arriving then delivers a second time.
    static Duration claimLease(int timeoutSeconds) {
        return SubscriberDelivery.attemptTimeout(timeoutSeconds).plus(CLAIM_LEASE_MARGIN);
    }

    /// The handler's dependencies. `transitions` is the lifecycle's callback
    /// transitions (the only writer of a job's status). `repo` is typed as [ProcessingRepository]
    /// — the handful of methods this handler actually calls — rather than
    /// the concrete `DispatchJobRepository`, so a test can inject a failure
    /// at exactly one call without mocking the whole repository (audit
    /// finding, test-gap). `credentials` defaults to
    /// [DeliveryCredentials#none] and `clock` to [Clock#systemUTC] — both
    /// overridable for tests. `payloads` resolves an offloaded payload before the claim;
    /// [PayloadService#none] (no store: legacy jobs and payloads held in the database
    /// deliver, an offloaded one answers 503 "payload store not configured") where a
    /// caller does not give the platform's.
    public record State(ProcessingRepository repo, ProcessingTransitions transitions, HmacTokenVerifier verifier,
                         SubscriberDelivery delivery, DeliveryCredentials credentials, Clock clock,
                         PayloadService payloads) {
        public State {
            Objects.requireNonNull(repo, "repo");
            Objects.requireNonNull(transitions, "transitions");
            Objects.requireNonNull(verifier, "verifier");
            Objects.requireNonNull(delivery, "delivery");
            Objects.requireNonNull(credentials, "credentials");
            Objects.requireNonNull(clock, "clock");
            Objects.requireNonNull(payloads, "payloads");
        }

        public State(ProcessingRepository repo, ProcessingTransitions transitions, HmacTokenVerifier verifier,
                     SubscriberDelivery delivery, DeliveryCredentials credentials, Clock clock) {
            this(repo, transitions, verifier, delivery, credentials, clock, PayloadService.none());
        }

        public State(ProcessingRepository repo, ProcessingTransitions transitions, HmacTokenVerifier verifier,
                     SubscriberDelivery delivery) {
            this(repo, transitions, verifier, delivery, DeliveryCredentials.none(), Clock.systemUTC());
        }
    }

    public static void register(Routes routes, State s) {
        routes.post("/api/dispatch/process", ctx -> serve(ctx, s));
    }

    /// [#serveUnguarded] under a guard: whatever it throws (a defect, an
    /// unexpected runtime failure, an `Error`) answers 503 `{"ack":false,"message":"internal
    /// error"}` and is logged at ERROR, never reaching the listener's mapper, which answers
    /// 500: the router would ack the message away (R-57) with the job possibly already
    /// claimed. 503 keeps the message; if the job was claimed, its next copy takes the claim
    /// over once the lease has run out (Go `serve`'s deferred `recover`).
    private static void serve(Exchange ctx, State s) {
        try {
            serveUnguarded(ctx, s);
        } catch (Throwable t) {
            LOG.atError().setMessage("dispatch process: unexpected failure; answering 503 so the message is kept")
                    .setCause(t)
                    .log();
            ack(ctx, 503, false, "internal error");
        }
    }

    private static void serveUnguarded(Exchange ctx, State s) {
        // Reject on the declared Content-Length BEFORE buffering the body — same reasoning as
        // SettledApi's cap (audit finding); `contentLength()` is -1 for a chunked body with no
        // declared length, so the post-read check below still catches that case.
        if (ctx.contentLength() > MAX_REQUEST_BODY_BYTES) {
            ack(ctx, 400, true, "invalid messageId");
            return;
        }
        byte[] requestBody = ctx.bodyAsBytes();
        if (requestBody.length > MAX_REQUEST_BODY_BYTES) {
            ack(ctx, 400, true, "invalid messageId");
            return;
        }
        ProcessRequest req;
        try {
            req = Json.MAPPER.readValue(requestBody, ProcessRequest.class);
        } catch (JacksonException e) {
            ack(ctx, 400, true, "invalid messageId");
            return;
        }
        String jobId = req.messageId() == null ? "" : req.messageId().trim();
        if (jobId.isEmpty()) {
            ack(ctx, 400, true, "invalid messageId");
            return;
        }

        String token = bearerToken(ctx);
        if (token == null || !s.verifier().verify(jobId, token)) {
            // The one deliberate NACK: a forged callback must not be able to
            // trigger a delivery, and the router (which always carries a
            // valid token) never hits this branch.
            LOG.atWarn().setMessage("dispatch process: bad auth token")
                    .addKeyValue("job_id", jobId)
                    .log();
            ack(ctx, 401, false, "unauthorized");
            return;
        }

        DispatchJob job;
        try {
            job = s.repo().findById(jobId).orElse(null);
        } catch (RuntimeException e) {
            // Transient DB error — 503 so the router returns the message to the broker.
            LOG.atError().setMessage("dispatch process: load job failed")
                    .addKeyValue("job_id", jobId)
                    .setCause(e)
                    .log();
            ack(ctx, 503, false, "load failed");
            return;
        }
        if (job == null) {
            ack(ctx, 200, true, "job not found");
            return;
        }
        if (job.isTerminal()) {
            emit(jobId, "AlreadyTerminal", 0, false);
            ack(ctx, 200, true, null);
            return;
        }

        GroupHoldOutcome hold = heldByGroup(s, job);
        switch (hold) {
            case GroupHoldOutcome.NotHeld ignored -> deliver(ctx, s, job);
            case GroupHoldOutcome.Blocked ignored -> {
                emit(job.id(), "Held", 0, true);
                ack(ctx, 200, true, "group blocked");
            }
            case GroupHoldOutcome.CheckFailed ignored -> ack(ctx, 503, false, "blocked check failed");
            case GroupHoldOutcome.RevertFailed ignored -> ack(ctx, 503, false, "revert failed");
        }
    }

    /// The delivery-time `GroupHeldBefore` gate's outcome (spec §5, §9).
    private sealed interface GroupHoldOutcome {
        record NotHeld() implements GroupHoldOutcome {
        }

        record Blocked() implements GroupHoldOutcome {
        }

        record CheckFailed() implements GroupHoldOutcome {
        }

        record RevertFailed() implements GroupHoldOutcome {
        }
    }

    /// For `BLOCK_ON_ERROR` jobs with a non-empty group only — `IMMEDIATE`
    /// and `NEXT_ON_ERROR` skip the query entirely (spec §5), matching the
    /// scheduler's own claim-time filter.
    private static GroupHoldOutcome heldByGroup(State s, DispatchJob job) {
        if (job.mode() != DispatchMode.BLOCK_ON_ERROR
                || job.messageGroup() == null || job.messageGroup().isEmpty()) {
            return new GroupHoldOutcome.NotHeld();
        }
        boolean blocked;
        try {
            blocked = s.repo().groupHeldBefore(job);
        } catch (RuntimeException e) {
            LOG.atError().setMessage("dispatch process: blocked-group check failed")
                    .addKeyValue("job_id", job.id())
                    .setCause(e)
                    .log();
            return new GroupHoldOutcome.CheckFailed();
        }
        if (!blocked) {
            return new GroupHoldOutcome.NotHeld();
        }
        try {
            // Revert to PENDING, immediately re-eligible once the group
            // unblocks — no retry budget spent (spec §9's second invariant).
            s.transitions().reschedule(job.id(), job.createdAt(), Instant.now(s.clock()));
        } catch (RuntimeException e) {
            // Revert failed: NACK, not ack, or the job would sit QUEUED with
            // no queue message until stale recovery (spec §5, §9's first
            // invariant).
            LOG.atError().setMessage("dispatch process: blocked-group revert failed")
                    .addKeyValue("job_id", job.id())
                    .setCause(e)
                    .log();
            return new GroupHoldOutcome.RevertFailed();
        }
        return new GroupHoldOutcome.Blocked();
    }

    private static void deliver(Exchange ctx, State s, DispatchJob job) {
        // The payload, read BEFORE the claim (payload-store spec, "Delivery"): a store that
        // cannot be read leaves the job exactly as it was (no attempt, no retry budget, not
        // moved) for the queue to redeliver, and a payload that is gone fails the job
        // without a delivery. Only an offloaded payload calls the store.
        ResolvedJob resolved;
        switch (ResolvedJob.resolve(job, s.payloads())) {
            case Result.Ok<ResolvedJob, ReadFailure>(ResolvedJob r) -> resolved = r;
            case Result.Err<ResolvedJob, ReadFailure>(ReadFailure why) -> {
                unresolvable(ctx, s, job, why);
                return;
            }
        }

        // The claim, not the earlier isTerminal() read, is what decides whether
        // this call owns the delivery: the read is unlocked and a concurrent
        // redelivery can pass it too. A claim that changes no row means another
        // delivery of this job is in flight (or it finished, or died), or the job
        // is not due yet — a stale copy racing a scheduled retry. [#lostClaim]
        // decides which: the subscriber must not see a live delivery twice, nor a
        // retry before its backoff, but a delivery whose attempt died must not be
        // acked away either. A not-yet-due job is still PENDING, and the poller
        // publishes it again once it is due.
        boolean claimed;
        try {
            claimed = s.transitions().claimForDelivery(job.id(), job.createdAt());
        } catch (RuntimeException e) {
            // NOT best-effort any more: a failed claim leaves ownership
            // unknown, and delivering anyway is exactly the duplicate this
            // guard exists to prevent. NACK and let the queue redeliver.
            LOG.atError().setMessage("dispatch process: claim failed")
                    .addKeyValue("job_id", job.id())
                    .setCause(e)
                    .log();
            ack(ctx, 503, false, "claim failed");
            return;
        }
        if (!claimed) {
            switch (lostClaim(s, job.id())) {
                case LostClaim.TookOver(DispatchJob reloaded) -> {
                    // The job was reloaded with the claim taken over: its payload too, with the
                    // same outcomes as before the claim. A store that cannot be read leaves the
                    // claim taken over to lapse and the next copy to take it over, as a dying
                    // attempt would; a payload that is gone fails the (live) job undelivered.
                    switch (ResolvedJob.resolve(reloaded, s.payloads())) {
                        case Result.Ok<ResolvedJob, ReadFailure>(ResolvedJob r) -> resolved = r;
                        case Result.Err<ResolvedJob, ReadFailure>(ReadFailure why) -> {
                            unresolvable(ctx, s, reloaded, why);
                            return;
                        }
                    }
                }
                case LostClaim.Gone ignored -> {
                    ack(ctx, 200, true, "job not found");
                    return;
                }
                case LostClaim.NotProcessing ignored -> {
                    emit(job.id(), "AlreadyClaimed", 0, false);
                    ack(ctx, 200, true, "already claimed");
                    return;
                }
                case LostClaim.InProgress(int delaySeconds) -> {
                    emit(job.id(), "InProgress", 0, false);
                    deferred(ctx, delaySeconds, "delivery in progress");
                    return;
                }
                case LostClaim.LoadFailed ignored -> {
                    ack(ctx, 503, false, "load failed");
                    return;
                }
                case LostClaim.ReclaimFailed ignored -> {
                    ack(ctx, 503, false, "claim failed");
                    return;
                }
            }
        }

        // From here the job is the resolved one: the claimed job, or the job reloaded when its
        // claim was taken over.
        DispatchJob owned = resolved.job();
        int attemptNumber = owned.attemptCount() + 1;
        Instant attemptStart = Instant.now(s.clock());
        DeliveryCredentials.Resolved credentials = resolveCredentials(s, owned);
        DeliveryResult result = s.delivery().deliver(resolved, credentials, attemptStart);
        Instant completedAt = Instant.now(s.clock());
        long durationMillis = Duration.between(attemptStart, completedAt).toMillis();

        recordAttempt(s, owned.id(), attemptNumber, result, attemptStart, completedAt, durationMillis);
        boolean written = advance(s, owned, attemptNumber, result, durationMillis);

        emit(owned.id(), resultKind(result), attemptNumber, false);
        if (!written) {
            // The job is still PROCESSING with its outcome unwritten. Keep the message (a 503
            // the router returns to the broker): its next copy takes the claim over once the
            // lease has run out (at-least-once), instead of the job staying PROCESSING for good.
            ack(ctx, 503, false, "status update failed");
            return;
        }
        ack(ctx, 200, true, null);
    }

    /// What a call that lost the claim does ([#lostClaim]).
    private sealed interface LostClaim {
        /// The claim was stale and this call took it over: deliver `job`, the job as reloaded.
        record TookOver(DispatchJob job) implements LostClaim {
        }

        /// The job is gone.
        record Gone() implements LostClaim {
        }

        /// The job is not `PROCESSING`: it finished, or it is `PENDING` waiting for a retry the
        /// poller owns. Ack without delivering.
        record NotProcessing() implements LostClaim {
        }

        /// A delivery may be live elsewhere: come back in `delaySeconds` (at least 1).
        record InProgress(int delaySeconds) implements LostClaim {
        }

        /// The reload failed.
        record LoadFailed() implements LostClaim {
        }

        /// The takeover failed: ownership unknown, so no delivery.
        record ReclaimFailed() implements LostClaim {
        }
    }

    /// Decides what a call that lost the claim does. Before the lease, a lost claim was always
    /// acked away without delivering: right while another attempt is live, and the job's end
    /// when that attempt died with its process (the webhook may have gone out, the outcome was
    /// never written, and every later copy was acked away). Now, on the job reloaded:
    ///
    ///   - not `PROCESSING` (finished, or back to `PENDING` for a retry the poller owns): ack
    ///     without delivering, as before;
    ///   - `PROCESSING` and its claim (`last_attempt_at`, else `updated_at`) inside
    ///     [#claimLease]: an attempt may be live, so the router is asked to come back when the
    ///     lease ends (whole seconds, rounded up, at least 1);
    ///   - past the lease: that attempt is dead. Take the claim over
    ///     ([ProcessingTransitions#reclaimStaleDelivery], cutoff now minus the lease); if
    ///     another copy took it first, it is the live attempt now, so come back in 1 second.
    private static LostClaim lostClaim(State s, String jobId) {
        DispatchJob job;
        try {
            job = s.repo().findById(jobId).orElse(null);
        } catch (RuntimeException e) {
            LOG.atError().setMessage("dispatch process: reload after a lost claim failed")
                    .addKeyValue("job_id", jobId)
                    .setCause(e)
                    .log();
            return new LostClaim.LoadFailed();
        }
        if (job == null) {
            return new LostClaim.Gone();
        }
        if (job.status() != DispatchJobStatus.PROCESSING) {
            LOG.atDebug().setMessage("dispatch process: already claimed, skipping duplicate delivery")
                    .addKeyValue("job_id", jobId)
                    .addKeyValue("status", job.status())
                    .log();
            return new LostClaim.NotProcessing();
        }
        Duration lease = claimLease(job.timeoutSeconds());
        Instant claimedAt = job.lastAttemptAt() != null ? job.lastAttemptAt() : job.updatedAt();
        Instant now = Instant.now(s.clock());
        Instant leaseEnds = claimedAt.plus(lease);
        // Inside the lease up to and including its last instant: the takeover's guard is
        // strictly "claimed before now minus the lease", so the two agree at the boundary.
        if (!now.isAfter(leaseEnds)) {
            int delaySeconds = wholeSecondsAtLeastOne(Duration.between(now, leaseEnds));
            LOG.atInfo().setMessage("dispatch process: delivery in progress elsewhere; asking the router to retry")
                    .addKeyValue("job_id", jobId)
                    .addKeyValue("delay_seconds", delaySeconds)
                    .log();
            return new LostClaim.InProgress(delaySeconds);
        }
        boolean took;
        try {
            took = s.transitions().reclaimStaleDelivery(jobId, job.createdAt(), now.minus(lease));
        } catch (RuntimeException e) {
            LOG.atError().setMessage("dispatch process: reclaim failed")
                    .addKeyValue("job_id", jobId)
                    .setCause(e)
                    .log();
            return new LostClaim.ReclaimFailed();
        }
        if (!took) {
            // Another copy took it over first; it is now the live attempt.
            return new LostClaim.InProgress(1);
        }
        LOG.atWarn().setMessage("dispatch process: the previous attempt never finished; delivering again")
                .addKeyValue("job_id", jobId)
                .addKeyValue("claimed_at", claimedAt)
                .addKeyValue("lease", lease)
                .log();
        return new LostClaim.TookOver(job);
    }

    /// `d` in whole seconds, rounded up, at least 1 (a deferral of 0 would not ask the router
    /// to wait at all).
    static int wholeSecondsAtLeastOne(Duration d) {
        long seconds = d.getSeconds() + (d.getNano() > 0 ? 1 : 0);
        return Math.clamp(seconds, 1, Integer.MAX_VALUE);
    }

    /// Answers a job whose payload could not be produced, before any claim:
    ///
    ///   - missing (its row or object is gone, or does not match its reference): the job
    ///     becomes `FAILED` with a `last_error` starting [#PAYLOAD_MISSING_PREFIX] and no
    ///     attempt counted ([ProcessingTransitions#failUndelivered]); nothing is sent and the
    ///     message is acked, `200 "payload missing"`. Retrying cannot bring it back. Like any
    ///     `FAILED` job it holds a `BLOCK_ON_ERROR` group until an operator resolves it.
    ///   - the store failed, or none is configured: a platform fault, not the subscriber's.
    ///     No attempt is recorded and the job is not moved; `503 ack:false`, so the queue
    ///     redelivers.
    private static void unresolvable(Exchange ctx, State s, DispatchJob job, ReadFailure why) {
        switch (why) {
            case ReadFailure.Missing missing -> {
                String reason = PAYLOAD_MISSING_PREFIX + ": the payload could not be read from the payload store ("
                        + missing.message() + "); not retried";
                try {
                    s.transitions().failUndelivered(job.id(), job.createdAt(), reason);
                } catch (RuntimeException e) {
                    LOG.atError().setMessage("dispatch process: failing a job with a missing payload failed")
                            .addKeyValue("job_id", job.id())
                            .setCause(e)
                            .log();
                    ack(ctx, 503, false, "status update failed");
                    return;
                }
                // Per job, unthrottled: each one names a job an operator must resolve.
                LOG.atError().setMessage("dispatch failed: payload missing (not retried)")
                        .addKeyValue("job_id", job.id())
                        .addKeyValue("payload_id", missing.payloadId())
                        .addKeyValue("reason", missing.message())
                        .log();
                emit(job.id(), "PayloadMissing", 0, false);
                ack(ctx, 200, true, "payload missing");
            }
            case ReadFailure.StoreUnavailable unavailable -> {
                logStoreFailure("dispatch process: payload store read failed; not delivered, the queue will redeliver",
                        job, unavailable);
                emit(job.id(), "PayloadUnavailable", 0, false);
                ack(ctx, 503, false, "payload store unavailable");
            }
            case ReadFailure.StoreNotConfigured notConfigured -> {
                logStoreFailure("dispatch process: the job's payload is in the payload store but no payload store is"
                        + " configured (FC_PAYLOAD_STORE); not delivered, the queue will redeliver", job, notConfigured);
                emit(job.id(), "PayloadUnavailable", 0, false);
                ack(ctx, 503, false, "payload store not configured");
            }
        }
    }

    private static void logStoreFailure(String message, DispatchJob job, ReadFailure why) {
        var held = STORE_UNAVAILABLE_LOG.admit();
        if (held.isPresent()) {
            LOG.atError().setMessage(message)
                    .addKeyValue("job_id", job.id())
                    .addKeyValue("payload_id", why.payloadId())
                    .addKeyValue("reason", why.message())
                    .addKeyValue("held_back", held.getAsLong())
                    .log();
        }
    }

    private static DeliveryCredentials.Resolved resolveCredentials(State s, DispatchJob job) {
        DeliveryCredentials.Resolved resolved;
        try {
            resolved = s.credentials().resolve(job);
            if (resolved == null) {
                resolved = DeliveryCredentials.Resolved.NONE;
            }
        } catch (RuntimeException e) {
            // Resolver failure degrades to bare delivery with a warning, not
            // a hard failure (spec §3) — a distinct log line from the "bare
            // with a reason" WARN below: this one means the lookup itself
            // never answered, that one means it answered "no credentials".
            LOG.atWarn().setMessage("dispatch process: delivery-creds lookup failed; delivering unsigned")
                    .addKeyValue("job_id", job.id())
                    .setCause(e)
                    .log();
            return DeliveryCredentials.Resolved.bare("credential lookup failed: " + Failures.describe(e));
        }
        // Never unsigned silently (hand-off 2026-09-22): a resolver that
        // actually explained why it is bare (a non-empty reason — every real
        // resolution path sets one) gets a WARN naming it, so an operator
        // sees why a delivery is about to go out unsigned instead of finding
        // out from the subscriber's 401 three retries later. [DeliveryCredentials#none]'s
        // deliberate "no lookups at all" sentinel carries no reason and is
        // NOT this case — a test fixture that wants no credentials at all is
        // not "a resolver found nothing".
        if (resolved.isBare() && resolved.reason() != null && !resolved.reason().isEmpty()) {
            LOG.atWarn().setMessage("dispatch process: delivering unsigned")
                    .addKeyValue("job_id", job.id())
                    .addKeyValue("subscription_id", job.subscriptionId())
                    .addKeyValue("reason", resolved.reason())
                    .log();
        }
        return resolved;
    }

    private static void recordAttempt(State s, String jobId, int attemptNumber, DeliveryResult result,
                                       Instant attemptedAt, Instant completedAt, long durationMillis) {
        try {
            switch (result) {
                case DeliveryResult.Delivered delivered -> s.repo().recordAttempt(jobId, attemptNumber, true,
                        delivered.status(), delivered.body(), null, null, delivered.request(), attemptedAt,
                        completedAt, durationMillis);
                case DeliveryResult.Deferred deferred -> s.repo().recordAttempt(jobId, attemptNumber, false,
                        deferred.status(), null, "subscriber deferred delivery", null, deferred.request(),
                        attemptedAt, completedAt, durationMillis);
                // The response body is kept on a failed attempt too (2026-09-22 addendum):
                // the subscriber's stated reason, not just the status that earned it.
                case DeliveryResult.Failed failed -> s.repo().recordAttempt(jobId, attemptNumber, false,
                        failed.status(), failed.body(), failed.message(), failed.errorType(), failed.request(),
                        attemptedAt, completedAt, durationMillis);
            }
        } catch (RuntimeException e) {
            // Best-effort, same as MarkInProgress above — a recording
            // failure must not change the delivery decision (spec §5).
            LOG.atWarn().setMessage("dispatch process: record attempt failed")
                    .addKeyValue("job_id", jobId)
                    .setCause(e)
                    .log();
        }
    }

    /// Advances the job's status per spec §5's outcome table.
    ///
    /// @return whether the outcome was written; `false` when its status write failed, which
    ///         leaves the job `PROCESSING` (a write that matched no row, because the job moved on,
    ///         is written as far as this call is concerned)
    private static boolean advance(State s, DispatchJob job, int attemptNumber, DeliveryResult result,
                                   long durationMillis) {
        return switch (result) {
            case DeliveryResult.Delivered ignored -> write(job, "dispatch process: mark completed failed",
                    () -> s.transitions().markCompleted(job.id(), job.createdAt(), Instant.now(s.clock()), durationMillis));
            // No retry budget spent: cooperative back-pressure, not a failure (spec §4, §9's
            // second invariant).
            case DeliveryResult.Deferred deferred -> write(job, "dispatch process: reschedule failed",
                    () -> s.transitions().reschedule(job.id(), job.createdAt(),
                            Instant.now(s.clock()).plusSeconds(deferred.delaySeconds())));
            case DeliveryResult.Failed failed -> {
                if (failed.status() != null && (failed.status() == 401 || failed.status() == 403)) {
                    // Fail fast (hand-off 2026-09-22 addendum): a retry sends the SAME
                    // credentials, so three attempts only delay the same answer — this is
                    // terminal on the FIRST attempt, never subject to the retry ladder or
                    // maxRetries below. attempt_count is left as the ordinary Failed path
                    // would leave it (not bumped by markFailed) — a requeue does not reset
                    // it, so bumping here would make a requeued job fail immediately.
                    boolean written = write(job, "dispatch process: mark failed failed",
                            () -> s.transitions().markFailed(job.id(), job.createdAt(), failed.message()));
                    LOG.atWarn().setMessage("dispatch failed (subscriber refused credentials; not retried)")
                            .addKeyValue("job_id", job.id())
                            .addKeyValue("status", failed.status())
                            .addKeyValue("attempt", attemptNumber)
                            .log();
                    yield written;
                } else if (attemptNumber >= job.maxRetries()) {
                    yield write(job, "dispatch process: mark failed failed",
                            () -> s.transitions().markFailed(job.id(), job.createdAt(), failed.message()));
                } else {
                    Instant scheduledFor = Instant.now(s.clock()).plusSeconds(backoffFor(attemptNumber));
                    yield write(job, "dispatch process: schedule retry failed",
                            () -> s.transitions().scheduleRetry(job.id(), job.createdAt(), scheduledFor, attemptNumber,
                                    failed.message()));
                }
            }
        };
    }

    /// Runs one status write of [#advance]; a failure is logged at warn under `failedMessage`.
    ///
    /// @return whether it ran without throwing
    private static boolean write(DispatchJob job, String failedMessage, Runnable statusWrite) {
        try {
            statusWrite.run();
            return true;
        } catch (RuntimeException e) {
            LOG.atWarn().setMessage(failedMessage)
                    .addKeyValue("job_id", job.id())
                    .setCause(e)
                    .log();
            return false;
        }
    }

    /// Index `attemptNumber - 1`, clamped to the ladder's last rung (spec
    /// §3's timing table, Go `backoffFor`).
    private static int backoffFor(int attemptNumber) {
        int index = Math.max(attemptNumber - 1, 0);
        index = Math.min(index, BACKOFF_LADDER_SECONDS.length - 1);
        return BACKOFF_LADDER_SECONDS[index];
    }

    private static String resultKind(DeliveryResult result) {
        return switch (result) {
            case DeliveryResult.Delivered ignored -> "Delivered";
            case DeliveryResult.Deferred ignored -> "Deferred";
            case DeliveryResult.Failed ignored -> "Failed";
        };
    }

    private static void emit(String jobId, String result, int attempt, boolean held) {
        var event = new DispatchProcessedEvent();
        event.jobId = jobId;
        event.result = result;
        event.attempt = attempt;
        event.held = held;
        event.commit();
    }

    /// `TrimPrefix(Authorization, "Bearer ")`: `null` when the header is
    /// absent or the (trimmed) token is empty — Go's `token == ""` check.
    private static String bearerToken(Exchange ctx) {
        String header = ctx.header("Authorization");
        if (header == null) {
            return null;
        }
        String prefix = "Bearer ";
        String token = header.startsWith(prefix) ? header.substring(prefix.length()) : header;
        return token.isEmpty() ? null : token;
    }

    private static void ack(Exchange ctx, int status, boolean ackValue, String message) {
        ctx.status(status).json(new ProcessResponse(ackValue, message, null));
    }

    /// `200 {"ack":false,"message":…,"delaySeconds":n}`: come back in `delaySeconds`. The
    /// router takes a 2xx `ack:false` as a deferral (`MediationResponse.resolve`): it returns the
    /// message to the broker with that delay (a broker that cannot delay a return retries it in
    /// place instead), its group waiting behind it.
    private static void deferred(Exchange ctx, int delaySeconds, String message) {
        ctx.status(200).json(new ProcessResponse(false, message, delaySeconds));
    }

    // ── Wire DTOs (spec §5) ────────────────────────────────────────────────

    /// `{"messageId": "<dispatch-job id>"}`.
    private record ProcessRequest(String messageId) {
    }

    /// `{"ack": bool, "message"?: string, "delaySeconds"?: int}`; `delaySeconds` only on a
    /// deferral.
    private record ProcessResponse(boolean ack, String message, Integer delaySeconds) {
    }
}
