package io.flowcatalyst.function;

import java.util.Objects;

/// The outcome of [Dispatcher#dispatch]. A refusal is a routine outcome a function branches on,
/// so it is returned, not thrown, as [EmitResult] is (owner ruling 2026-09-25, `docs/backlog.md`
/// §"Overnight review" item 11):
///
/// ```java
/// return switch (ctx.dispatcher().dispatch(job)) {
///     case DispatchResult.Dispatched d -> Result.ack();
///     case DispatchResult.Refused r when r.retryable() -> Result.retry(Duration.ofSeconds(5));
///     case DispatchResult.Refused r -> Result.fail("dispatch refused: " + r.code());
/// };
/// ```
public sealed interface DispatchResult permits DispatchResult.Dispatched, DispatchResult.Refused {

    /// The platform created the job. `jobId` is the id it answered (`""` when the answer could
    /// not be read: the job was created all the same, so a function must not try again).
    record Dispatched(String jobId) implements DispatchResult {
        public Dispatched {
            Objects.requireNonNull(jobId, "jobId");
        }
    }

    /// No job was created.
    ///
    /// @param code    the platform's own error code (`DISPATCH_NOT_DECLARED`,
    ///                `DISPATCH_TARGET_UNAVAILABLE`, `CONNECTION_NOT_FOUND`, `DISPATCH_PAYLOAD_NOT_JSON`,
    ///                …), or `UNAVAILABLE` when the platform could not be reached
    /// @param status  the HTTP status the platform answered, or `503` for `UNAVAILABLE`
    /// @param message what went wrong, for a log
    record Refused(String code, int status, String message) implements DispatchResult {
        public Refused {
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }

        /// Whether trying again later may succeed: the platform was unreachable or failed (5xx),
        /// rather than refusing the job itself.
        public boolean retryable() {
            return status >= 500;
        }
    }
}
