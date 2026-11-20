package io.flowcatalyst.platform.shared.payloadstore;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/// The payload store's health (Go hand-off section 13): derived from the outcomes of the
/// store operations [PayloadService] makes and from one check at start-up, never from a
/// store call of its own. `GET /health/payload-store` ([PayloadHealthRoute]) and the
/// metrics listener's `/ready` read it.
///
/// A store that is down is reported, never a reason to take the instance out of service:
/// ingest keeps payloads that fit in the database while the store cannot be written.
///
/// Safe for concurrent use.
public final class PayloadHealth {

    /// How long a failed write or read keeps the store [Status#DEGRADED].
    public static final Duration WINDOW = Duration.ofMinutes(5);

    /// The store's state, as health reports it. A closed set.
    public enum Status {
        /// No store is configured, so every payload is kept in the database. Healthy.
        NOT_CONFIGURED,
        /// A store is configured and no write or read of it failed within [#WINDOW].
        UP,
        /// Within [#WINDOW] a write of the store failed (its payloads were kept in the
        /// database, or refused when too large for it), a read failed, or the start-up
        /// check failed. A warning, never a readiness failure.
        DEGRADED
    }

    /// The store operation whose outcome was recorded.
    public enum Operation {
        /// A segment write.
        PUT("put"),
        /// A range read.
        GET("get"),
        /// The one check made when the service starts.
        STARTUP("startup");

        private final String wireName;

        Operation(String wireName) {
            this.wireName = wireName;
        }

        /// The name in `lastFailure`.
        public String wireName() {
            return wireName;
        }
    }

    /// The report as served (`GET /health/payload-store`). A component that is `null` is
    /// left out of the JSON: `kind` with no store, `reachable` while nothing has been
    /// tried, the times and `lastFailure` while there was none. `kind` is the store's kind
    /// only, never its bucket, prefix or directory.
    ///
    /// @param status        the state at the time of the report
    /// @param configured    whether a store is configured
    /// @param kind          `s3`, `file` (or `memory` in tests); `null` with no store
    /// @param reachable     whether the last store operation was answered (a missing object
    ///                      or a damaged one is an answer); `null` while none was made
    /// @param offloading    the writers' switch on, a store, and a threshold that is not 0
    /// @param lastSuccessAt the last operation the store answered
    /// @param lastFailureAt the last operation that failed
    /// @param lastFailure   `put`, `get` or `startup`: the operation that failed last
    /// @param windowSeconds [#WINDOW] in seconds
    public record Report(Status status, boolean configured, String kind, Boolean reachable, boolean offloading,
                         Instant lastSuccessAt, Instant lastFailureAt, String lastFailure, long windowSeconds) {
        public Report {
            Objects.requireNonNull(status, "status");
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    /// `null` until the store first answers.
    private Instant lastSuccess;
    /// `null` until an operation first fails.
    private Instant lastFailure;
    private Operation failedOperation;

    /// The store answered an operation at `at`.
    void success(Instant at) {
        lock.lock();
        try {
            if (lastSuccess == null || at.isAfter(lastSuccess)) {
                lastSuccess = at;
            }
        } finally {
            lock.unlock();
        }
    }

    /// `operation` failed at `at`. Of two failures at one instant the later call wins.
    void failure(Instant at, Operation operation) {
        Objects.requireNonNull(operation, "operation");
        lock.lock();
        try {
            if (lastFailure == null || !at.isBefore(lastFailure)) {
                lastFailure = at;
                failedOperation = operation;
            }
        } finally {
            lock.unlock();
        }
    }

    /// The report of a configured store at `now`: [Status#DEGRADED] while the last
    /// failure is less than [#WINDOW] old, [Status#UP] otherwise.
    Report report(Instant now, String kind, boolean offloading) {
        Instant success;
        Instant failure;
        Operation op;
        lock.lock();
        try {
            success = lastSuccess;
            failure = lastFailure;
            op = failedOperation;
        } finally {
            lock.unlock();
        }
        Status status = failure != null && Duration.between(failure, now).compareTo(WINDOW) < 0
                ? Status.DEGRADED : Status.UP;
        Boolean reachable;
        if (success == null && failure == null) {
            reachable = null; // nothing tried yet
        } else if (failure != null && (success == null || failure.isAfter(success))) {
            reachable = false;
        } else {
            reachable = true;
        }
        return new Report(status, true, kind, reachable, offloading, success, failure,
                op == null ? null : op.wireName(), WINDOW.toSeconds());
    }

    /// The report of a process with no store: [Status#NOT_CONFIGURED].
    static Report notConfigured() {
        return new Report(Status.NOT_CONFIGURED, false, null, null, false, null, null, null, WINDOW.toSeconds());
    }
}
