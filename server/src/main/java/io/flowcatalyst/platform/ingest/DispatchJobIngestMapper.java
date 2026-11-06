package io.flowcatalyst.platform.ingest;

import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobKind;
import io.flowcatalyst.platform.dispatchjob.DispatchJobStatus;
import io.flowcatalyst.platform.dispatchjob.Protocol;
import io.flowcatalyst.platform.dispatchjob.RetryStrategy;
import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.dispatch.QueuePriority;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.time.Instant;
import java.util.List;

/// Applies the ingest defaults for one dispatch-job item (sdk-ingest spec
/// §4.1, §4.2) in the domain, so the singular create and one batch item
/// persist identically (Go `jobFromItem`). `clientId` is passed through
/// unresolved — the tenant guard is the API handler's job, checked against
/// the mapped job's own `clientId()` after this returns.
public final class DispatchJobIngestMapper {

    private DispatchJobIngestMapper() {
    }

    /// One inbound item. `sequence` mirrors the batch wire's value-typed
    /// field (0 = unspecified, defaults to 99); `sequenceOverride` is the
    /// singular contract's pointer-typed field (`null` = unspecified, any
    /// other value — including an explicit `0` — wins over the default).
    /// `retryStrategy` is singular-only on the wire; the batch route always
    /// passes `null` for it, taking the exponential default.
    public record RawItem(
            String id,
            String externalId,
            String kind,
            String code,
            String source,
            String subject,
            String targetUrl,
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
            String mode,
            int sequence,
            Integer sequenceOverride,
            int timeoutSeconds,
            int maxRetries,
            String retryStrategy,
            List<DispatchJob.Metadata> metadata,
            String idempotencyKey,
            String descriptor,
            String queue) {
    }

    /// @throws UseCaseException validation `INVALID_KIND` | `INVALID_RETRY_STRATEGY` | `INVALID_QUEUE` | `INVALID_IDEMPOTENCY_KEY`
    public static DispatchJob toJob(RawItem it) {
        DispatchJobKind kind = DispatchJobKind.parseStrict(it.kind());
        DispatchMode mode = DispatchMode.parse(it.mode());
        RetryStrategy retryStrategy = RetryStrategy.parseStrict(it.retryStrategy());
        // dispatch-job-priority spec R3: validated the same way a subscription's is
        // (QueuePriority.parse) — DEFAULT | HIGH_PRIORITY only, case-insensitive; absent/blank
        // stores null so "not asked for" stays distinguishable from an explicit DEFAULT.
        QueuePriority queuePriority = QueuePriority.parse(it.queue());
        String queue = queuePriority == null ? null : queuePriority.name();
        String idempotencyKey = idempotencyKey(it.idempotencyKey());
        String payloadContentType = blank(it.payloadContentType()) == null
                ? DispatchJob.DEFAULT_PAYLOAD_CONTENT_TYPE
                : it.payloadContentType();
        int sequence = it.sequence() == 0 ? 99 : it.sequence();
        if (it.sequenceOverride() != null) sequence = it.sequenceOverride();
        int timeoutSeconds = it.timeoutSeconds() == 0 ? 30 : it.timeoutSeconds();
        int maxRetries = it.maxRetries() == 0 ? 3 : it.maxRetries();
        String id = blank(it.id()) == null ? Tsid.generate() : it.id();
        // code/targetUrl are wire-optional on the batch item (Go's batch loop performs no
        // presence check on them, unlike the singular contract, which validates before ever
        // reaching this mapper); the aggregate's invariant forbids null, matching the NOT NULL
        // columns, so an absent value reads as "" rather than throwing (Go's zero-value behaviour).
        String code = it.code() == null ? "" : it.code();
        String targetUrl = it.targetUrl() == null ? "" : it.targetUrl();

        Instant now = Instant.now();
        return new DispatchJob(
                id, it.externalId(), kind, code, it.source(), it.subject(), targetUrl,
                Protocol.HTTP_WEBHOOK, it.payload(), payloadContentType, it.dataOnly(), it.eventId(),
                it.correlationId(), it.clientId(), it.subscriptionId(), it.serviceAccountId(), it.dispatchPoolId(),
                it.messageGroup(), mode, sequence, timeoutSeconds, null, maxRetries, retryStrategy,
                DispatchJobStatus.PENDING, 0, null, it.metadata(), idempotencyKey, descriptor(it.descriptor()),
                queue, null, now, now, null, null, null, null, null);
    }

    /// The widest an idempotency key may be: the width of `msg_dispatch_jobs.idempotency_key`
    /// and `msg_dispatch_job_keys.idempotency_key`.
    public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 100;

    /// A caller-supplied idempotency key, trimmed; blank is none. Over
    /// [#MAX_IDEMPOTENCY_KEY_LENGTH] is refused, not truncated (Go `jobFromItem`).
    private static String idempotencyKey(String raw) {
        if (blank(raw) == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw UseCaseException.validation("INVALID_IDEMPOTENCY_KEY",
                    "idempotencyKey is over " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return trimmed;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /// A caller-supplied descriptor (spec catch-up-2026-09-22.md C1: optional
    /// on `POST /api/dispatch-jobs`(`/batch`)), same rule as fan-out's
    /// `descriptorFor` — trimmed, `null` when blank, clipped to the
    /// `VARCHAR(255)` column.
    private static String descriptor(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 255 ? trimmed.substring(0, 255) : trimmed;
    }
}
