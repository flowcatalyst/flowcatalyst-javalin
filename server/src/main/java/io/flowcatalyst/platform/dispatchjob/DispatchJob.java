package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.payloadstore.JoinedPayload;
import io.flowcatalyst.sdk.usecase.HasId;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/// The dispatch-job aggregate root — a row of the partitioned write table
/// `msg_dispatch_jobs` (spec §1.1). One delivery of one message to one
/// target URL. Jobs are created by ingest / fan-out and driven through their
/// lifecycle by the scheduler and the processing endpoint (other units); the
/// only transition this unit owns is the operator's [#requeue] (spec §2).
///
/// Immutable record: the transition returns a copy. `createdAt` is the
/// partition key and half the primary key — it never changes. `attempts`
/// are never hydrated onto the job (spec §1.1); they are read separately.
///
/// @param id                 13-char untyped TSID (no prefix — the column is `varchar(13)`)
/// @param externalId         optional caller-supplied id
/// @param kind               `EVENT` | `TASK`
/// @param code               the message code (`app:subdomain:aggregate:event` by convention, unvalidated)
/// @param source             optional origin
/// @param subject            optional subject
/// @param targetUrl          delivery URL
/// @param protocol           always `HTTP_WEBHOOK`
/// @param payload            optional body text (not on the projection): the payload
///                            column for a job of the legacy shape; for a job of the new
///                            shape the payload row's text when the row holds it in the
///                            database, `null` when it is offloaded (or the row is gone)
///                            until [ResolvedJob#resolve] reads it
/// @param payloadContentType body content type, `application/json` by default
/// @param dataOnly           whether only the data payload is delivered
/// @param eventId            optional source event
/// @param correlationId      optional trace id
/// @param clientId           tenant, `null` = platform-scoped
/// @param subscriptionId     optional subscription
/// @param serviceAccountId   optional delivering service account
/// @param dispatchPoolId     optional pool
/// @param messageGroup       optional FIFO key
/// @param mode               ordering mode within the group
/// @param sequence           order within the group
/// @param timeoutSeconds     delivery timeout
/// @param schemaId           optional schema (not on the projection)
/// @param maxRetries         retry budget
/// @param retryStrategy      backoff strategy
/// @param status             lifecycle state
/// @param attemptCount       attempts consumed
/// @param lastError          last failure message, `null` when none
/// @param metadata           SDK key/value tags, never `null`
/// @param idempotencyKey     optional dedup key
/// @param descriptor         optional human-readable label — the raising
///                            subscription's name at fan-out, or the caller's
///                            own value on a direct create; `null` is the
///                            legacy state (catch-up-2026-09-22.md C1)
/// @param queue              the job's OWN dispatch priority claim — `DEFAULT` /
///                            `HIGH_PRIORITY` / unrecognised legacy text, or
///                            `null` for the legacy state (dispatch-job-priority
///                            spec R1). Set at ingest (directly, or copied
///                            verbatim from the raising subscription by
///                            fan-out, R2) and never mutated afterward; wins
///                            over the subscription's own priority at publish
///                            time when it names a recognised value (R4)
/// @param connectionId       optional connection the job is delivered through when it
///                            names one itself (`connectionId` on the SDK create,
///                            checked by `IngestJobConnections`);
///                            pausing it holds the job, and with no subscription its
///                            service account signs the delivery. `null` for every
///                            other job, whose connection (if any) is its subscription's.
///                            Not on the job's API representation
/// @param createdAt          creation time — the partition key
/// @param updatedAt          last change
/// @param scheduledFor       earliest (re)dispatch time, `null` = now
/// @param expiresAt          optional expiry
/// @param lastAttemptAt      optional last attempt time
/// @param completedAt        optional terminal time
/// @param durationMillis     optional end-to-end duration
/// @param payloadSource      where the payload is kept: the payload column (legacy) or the
///                            `msg_payloads` row `payload_id` names (payload-store spec, V37).
///                            A read never calls the payload store; delivery, the delivery
///                            plan and the reads of one job that return the payload go
///                            through [ResolvedJob]
public record DispatchJob(
        String id,
        String externalId,
        DispatchJobKind kind,
        String code,
        String source,
        String subject,
        String targetUrl,
        Protocol protocol,
        String payload,
        String payloadContentType,
        boolean dataOnly,
        String eventId,
        String correlationId,
        String clientId,
        String subscriptionId,
        String serviceAccountId,
        String dispatchPoolId,
        String messageGroup,
        DispatchMode mode,
        int sequence,
        int timeoutSeconds,
        String schemaId,
        int maxRetries,
        RetryStrategy retryStrategy,
        DispatchJobStatus status,
        int attemptCount,
        String lastError,
        List<Metadata> metadata,
        String idempotencyKey,
        String descriptor,
        String queue,
        String connectionId,
        Instant createdAt,
        Instant updatedAt,
        Instant scheduledFor,
        Instant expiresAt,
        Instant lastAttemptAt,
        Instant completedAt,
        Long durationMillis,
        PayloadSource payloadSource) implements HasId {

    /// The content type a job reads with when the column is `NULL` (spec §8).
    public static final String DEFAULT_PAYLOAD_CONTENT_TYPE = "application/json";

    /// The shape every caller had before `connectionId` existed: a job with no connection of its own.
    public DispatchJob(String id, String externalId, DispatchJobKind kind, String code, String source, String subject,
                       String targetUrl, Protocol protocol, String payload, String payloadContentType,
                       boolean dataOnly, String eventId, String correlationId, String clientId, String subscriptionId,
                       String serviceAccountId, String dispatchPoolId, String messageGroup, DispatchMode mode,
                       int sequence, int timeoutSeconds, String schemaId, int maxRetries, RetryStrategy retryStrategy,
                       DispatchJobStatus status, int attemptCount, String lastError, List<Metadata> metadata,
                       String idempotencyKey, String descriptor, String queue, Instant createdAt, Instant updatedAt,
                       Instant scheduledFor, Instant expiresAt, Instant lastAttemptAt, Instant completedAt,
                       Long durationMillis) {
        this(id, externalId, kind, code, source, subject, targetUrl, protocol, payload, payloadContentType, dataOnly,
                eventId, correlationId, clientId, subscriptionId, serviceAccountId, dispatchPoolId, messageGroup, mode,
                sequence, timeoutSeconds, schemaId, maxRetries, retryStrategy, status, attemptCount, lastError,
                metadata, idempotencyKey, descriptor, queue, null, createdAt, updatedAt, scheduledFor, expiresAt,
                lastAttemptAt, completedAt, durationMillis);
    }

    /// The shape every caller had before the payload table: a job of the legacy shape,
    /// its payload in its own column.
    public DispatchJob(String id, String externalId, DispatchJobKind kind, String code, String source, String subject,
                       String targetUrl, Protocol protocol, String payload, String payloadContentType,
                       boolean dataOnly, String eventId, String correlationId, String clientId, String subscriptionId,
                       String serviceAccountId, String dispatchPoolId, String messageGroup, DispatchMode mode,
                       int sequence, int timeoutSeconds, String schemaId, int maxRetries, RetryStrategy retryStrategy,
                       DispatchJobStatus status, int attemptCount, String lastError, List<Metadata> metadata,
                       String idempotencyKey, String descriptor, String queue, String connectionId, Instant createdAt,
                       Instant updatedAt, Instant scheduledFor, Instant expiresAt, Instant lastAttemptAt,
                       Instant completedAt, Long durationMillis) {
        this(id, externalId, kind, code, source, subject, targetUrl, protocol, payload, payloadContentType, dataOnly,
                eventId, correlationId, clientId, subscriptionId, serviceAccountId, dispatchPoolId, messageGroup, mode,
                sequence, timeoutSeconds, schemaId, maxRetries, retryStrategy, status, attemptCount, lastError,
                metadata, idempotencyKey, descriptor, queue, connectionId, createdAt, updatedAt, scheduledFor,
                expiresAt, lastAttemptAt, completedAt, durationMillis, PayloadSource.Column.INSTANCE);
    }

    public DispatchJob {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(targetUrl, "targetUrl");
        Objects.requireNonNull(protocol, "protocol");
        Objects.requireNonNull(payloadContentType, "payloadContentType");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(retryStrategy, "retryStrategy");
        Objects.requireNonNull(status, "status");
        metadata = metadata == null ? List.of() : List.copyOf(metadata);
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        Objects.requireNonNull(payloadSource, "payloadSource");
    }

    /// Where a job's payload is kept (payload-store spec, "Readers"). Every reader accepts
    /// both; [ResolvedJob#resolve] is the one place that turns either into the bytes.
    public sealed interface PayloadSource {

        /// The legacy shape (`payload_id` `NULL`): the payload is [DispatchJob#payload], the
        /// job's own column.
        record Column() implements PayloadSource {
            public static final Column INSTANCE = new Column();
        }

        /// The new shape: the `msg_payloads` row `payload_id` names under the job's own
        /// `created_at`, as the read joined it. The job's own payload column is not used.
        record Row(JoinedPayload joined) implements PayloadSource {
            public Row {
                Objects.requireNonNull(joined, "joined");
            }
        }
    }

    /// The payload's length in bytes (`payloadLength` of the debug list): the payload row's
    /// `size` for a job of the new shape, whether or not its payload has been read; the
    /// UTF-8 length of the payload column for a legacy one; 0 when there is none.
    public int payloadLength() {
        return switch (payloadSource) {
            case PayloadSource.Row(JoinedPayload joined) -> joined.size();
            case PayloadSource.Column _ -> payload == null ? 0 : payload.getBytes(StandardCharsets.UTF_8).length;
        };
    }

    /// One SDK tag. The JSONB column stores the list as an **array of
    /// `{key, value}` pairs** — the SDK wire shape; an object would break
    /// drop-in parity (spec §1.1).
    public record Metadata(String key, String value) {
        public Metadata {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }
    }

    /// This job delivered through `connection` (`null` clears it) — set once, at ingest, after the connection has been checked.
    public DispatchJob withConnectionId(String connection) {
        return new DispatchJob(id, externalId, kind, code, source, subject, targetUrl, protocol, payload,
                payloadContentType, dataOnly, eventId, correlationId, clientId, subscriptionId, serviceAccountId,
                dispatchPoolId, messageGroup, mode, sequence, timeoutSeconds, schemaId, maxRetries, retryStrategy,
                status, attemptCount, lastError, metadata, idempotencyKey, descriptor, queue, connection, createdAt,
                updatedAt, scheduledFor, expiresAt, lastAttemptAt, completedAt, durationMillis, payloadSource);
    }

    /// This job with a retry budget of `retries`: a function's `dispatch.create` with an explicit
    /// `maxRetries` of 0, which the ingest mapping would read as "the default" (Go's dispatch
    /// route sets it the same way after `NewJobFromItem`).
    public DispatchJob withMaxRetries(int retries) {
        return new DispatchJob(id, externalId, kind, code, source, subject, targetUrl, protocol, payload,
                payloadContentType, dataOnly, eventId, correlationId, clientId, subscriptionId, serviceAccountId,
                dispatchPoolId, messageGroup, mode, sequence, timeoutSeconds, schemaId, retries, retryStrategy,
                status, attemptCount, lastError, metadata, idempotencyKey, descriptor, queue, connectionId, createdAt,
                updatedAt, scheduledFor, expiresAt, lastAttemptAt, completedAt, durationMillis, payloadSource);
    }

    public boolean isTerminal() {
        return status.isTerminal();
    }

    // ── Transitions (spec §2) ──────────────────────────────────────────────

    /// The operator's "resend": any status → `PENDING` with immediate
    /// eligibility (`scheduledFor` cleared), a full retry budget
    /// (`attemptCount` 0) and the terminal stamps cleared. Total — no
    /// precondition (spec §2, open question 2).
    public DispatchJob requeue() {
        return new DispatchJob(id, externalId, kind, code, source, subject, targetUrl, protocol, payload,
                payloadContentType, dataOnly, eventId, correlationId, clientId, subscriptionId, serviceAccountId,
                dispatchPoolId, messageGroup, mode, sequence, timeoutSeconds, schemaId, maxRetries, retryStrategy,
                DispatchJobStatus.PENDING, 0, null, metadata, idempotencyKey, descriptor, queue, connectionId, createdAt, Instant.now(),
                null, expiresAt, lastAttemptAt, null, null, payloadSource);
    }

    /// The operator's "ignore" (dispatch-seam spec §8): `FAILED` → `CANCELLED`.
    /// Stamps `completedAt`/`updatedAt`; everything else — `lastError`,
    /// `attemptCount`, `scheduledFor` — is left as the failure left it. The
    /// `status == FAILED` precondition is the operation's, not this method's
    /// (`operations.CancelDispatchJob`, 409 `NOT_FAILED` otherwise).
    public DispatchJob cancel() {
        return terminal(DispatchJobStatus.CANCELLED);
    }

    /// The operator's "mark handled out of band" (dispatch-seam spec §8):
    /// `FAILED` → `COMPLETED`. Same shape as [#cancel].
    public DispatchJob complete() {
        return terminal(DispatchJobStatus.COMPLETED);
    }

    /// The operator's payload edit (spec §2.5): this job with `newPayload` as its payload
    /// and `contentType` as its content type, and nothing else changed (status, attempts,
    /// schedule and `lastError` stay; the operator requeues afterwards). Only while the job
    /// is not being delivered and is not history ([DispatchJobStatus#payloadEditable]).
    /// The copy holds the new payload in [#payload] whatever shape the lifecycle then
    /// writes it in (`DispatchJobLifecycle#editPayloadWriter`), so its [#payloadSource] is
    /// the column.
    ///
    /// @param contentType the effective content type: the operator's, else the job's own
    /// @throws UseCaseException conflict `NOT_EDITABLE` in any other status
    public DispatchJob editPayload(String newPayload, String contentType) {
        Objects.requireNonNull(newPayload, "newPayload");
        Objects.requireNonNull(contentType, "contentType");
        if (!status.payloadEditable()) {
            throw UseCaseException.conflict("NOT_EDITABLE", "dispatch job is " + status
                    + "; a payload can be edited only while the job is PENDING or FAILED");
        }
        return new DispatchJob(id, externalId, kind, code, source, subject, targetUrl, protocol, newPayload,
                contentType, dataOnly, eventId, correlationId, clientId, subscriptionId, serviceAccountId,
                dispatchPoolId, messageGroup, mode, sequence, timeoutSeconds, schemaId, maxRetries, retryStrategy,
                status, attemptCount, lastError, metadata, idempotencyKey, descriptor, queue, connectionId, createdAt,
                Instant.now(), scheduledFor, expiresAt, lastAttemptAt, completedAt, durationMillis,
                PayloadSource.Column.INSTANCE);
    }

    private DispatchJob terminal(DispatchJobStatus newStatus) {
        Instant now = Instant.now();
        return new DispatchJob(id, externalId, kind, code, source, subject, targetUrl, protocol, payload,
                payloadContentType, dataOnly, eventId, correlationId, clientId, subscriptionId, serviceAccountId,
                dispatchPoolId, messageGroup, mode, sequence, timeoutSeconds, schemaId, maxRetries, retryStrategy,
                newStatus, attemptCount, lastError, metadata, idempotencyKey, descriptor, queue, connectionId, createdAt, now,
                scheduledFor, expiresAt, lastAttemptAt, now, durationMillis, payloadSource);
    }
}
