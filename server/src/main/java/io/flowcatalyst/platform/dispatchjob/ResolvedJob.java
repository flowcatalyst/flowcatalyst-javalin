package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.platform.dispatchjob.DispatchJob.PayloadSource;
import io.flowcatalyst.platform.shared.payloadstore.JoinedPayload;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;
import io.flowcatalyst.sdk.result.Result;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/// A dispatch job with its payload in hand (payload-store spec, "Readers" and
/// "Delivery"): what a delivery, a delivery plan and a read of one job that returns the
/// payload are built from.
///
/// A job loaded by [DispatchJobRepository] carries only where its payload is
/// ([DispatchJob.PayloadSource]); the load never calls the payload store, so the claim,
/// the status transitions and the operator actions cost no store read. The one way to get
/// a `ResolvedJob` is [#resolve], which reads an offloaded payload. The delivery and the
/// plan take this type, not a [DispatchJob], so a path that loaded a job without
/// resolving it cannot deliver it or sign it: it does not compile.
public final class ResolvedJob {

    private final DispatchJob job;
    /// The payload's bytes; `null` when the job has none.
    private final byte[] payload;

    private ResolvedJob(DispatchJob job, byte[] payload) {
        this.job = Objects.requireNonNull(job, "job");
        this.payload = payload;
    }

    /// `job` with its payload: the legacy column's text, or the payload row's bytes (from
    /// the row when it holds them, from the payload store through `payloads` when it was
    /// offloaded). The failure is the store's: [ReadFailure.Missing] (gone or not matching
    /// its reference; never retried), [ReadFailure.StoreUnavailable] (retryable),
    /// [ReadFailure.StoreNotConfigured]. Only an offloaded payload calls the store.
    public static Result<ResolvedJob, ReadFailure> resolve(DispatchJob job, PayloadService payloads) {
        Objects.requireNonNull(payloads, "payloads");
        return switch (job.payloadSource()) {
            case PayloadSource.Column _ -> Result.ok(new ResolvedJob(job,
                    job.payload() == null ? null : job.payload().getBytes(StandardCharsets.UTF_8)));
            case PayloadSource.Row(JoinedPayload joined) ->
                    payloads.resolve(joined.stored()).map(bytes -> new ResolvedJob(job, bytes));
        };
    }

    public DispatchJob job() {
        return job;
    }

    /// Whether the job has a payload.
    public boolean hasPayload() {
        return payload != null;
    }

    /// The payload's bytes, a copy (the producer's bytes for a job of the new shape);
    /// `null` when there is none.
    public byte[] payloadBytes() {
        return payload == null ? null : payload.clone();
    }

    /// The payload as text (it is UTF-8: the payload table holds only valid UTF-8);
    /// `null` when there is none.
    public String payloadText() {
        return payload == null ? null : new String(payload, StandardCharsets.UTF_8);
    }

    /// Never the payload.
    @Override
    public String toString() {
        return "ResolvedJob[" + job.id() + ", " + (payload == null ? "no payload" : payload.length + " bytes") + "]";
    }
}
