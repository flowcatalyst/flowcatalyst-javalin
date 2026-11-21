package io.flowcatalyst.platform.ingestion;

import java.util.Objects;
import java.util.Optional;

/// What each record becomes (`docs/spec/ingestion.md` §2.5): a dispatch job
/// (kind `DISPATCH_JOB`, the default when absent) or a platform event (kind
/// `EVENT`). The job's client is the ingestion's client, never a field here.
/// `pool`, `connection` and `serviceAccount` are codes, resolved to ids when
/// the definition is saved (a later slice), so a definition file ports between
/// environments. `connection` and `serviceAccount` exclude each other: a
/// connection's own service account signs, and neither is unsigned delivery.
///
/// An event target carries `code`, `batchSize` and `wrapNonJson` only: the
/// subscriptions decide where an event goes.
///
/// The text fields hold what was written (`""` when not given), so that
/// validation can say what is wrong with each.
///
/// @param kind           as written ([Kind]); `""` when not given, which is a dispatch job
/// @param code           a job's code `application:subdomain:aggregate:action`, or an event type's
/// @param targetUrl      the delivery URL; `""` only where a config entry gives it
/// @param pool           a dispatch pool's code
/// @param connection     a connection's code; `null` for none
/// @param serviceAccount a service account's code; `null` for none
/// @param mode           as written ([Mode]); `""` when not given
/// @param batchSize      records per batch request
/// @param dataOnly       dispatch job only: deliver the record as it is, not in the platform envelope
/// @param wrapNonJson    event only: deliver a record that is not JSON as `{contentType, body}`
public record Target(String kind, String code, String targetUrl, String pool, String connection,
                     String serviceAccount, String mode, long batchSize, boolean dataOnly, boolean wrapNonJson) {

    public Target {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(targetUrl, "targetUrl");
        Objects.requireNonNull(pool, "pool");
        Objects.requireNonNull(mode, "mode");
    }

    /// A target with nothing given: what a definition without one reads as.
    public static Target empty() {
        return new Target("", "", "", "", null, null, "", 0, false, false);
    }

    /// The kind the target runs as: a target without a kind (every definition
    /// stored before kinds) is a dispatch job one; an unknown kind is answered
    /// as written.
    public String effectiveKind() {
        return kind.isEmpty() ? Kind.DISPATCH_JOB.name() : kind;
    }

    /// Whether the target makes events.
    public boolean isEvent() {
        return kind.equals(Kind.EVENT.name());
    }

    /// What a target makes of each record.
    public enum Kind {
        /// A dispatch job, delivered to the target URL (the default).
        DISPATCH_JOB,
        /// A platform event, delivered by the subscriptions to its type.
        EVENT;

        public static Optional<Kind> fromWire(String s) {
            return switch (s) {
                case "DISPATCH_JOB" -> Optional.of(DISPATCH_JOB);
                case "EVENT" -> Optional.of(EVENT);
                default -> Optional.empty();
            };
        }
    }

    /// The delivery mode of a target's jobs, within one payload's records.
    public enum Mode {
        /// No order.
        IMMEDIATE,
        /// In order; a failed job is retried later and the rest go on.
        NEXT_ON_ERROR,
        /// In order; a failed job holds the rest.
        BLOCK_ON_ERROR;

        public static Optional<Mode> fromWire(String s) {
            return switch (s) {
                case "IMMEDIATE" -> Optional.of(IMMEDIATE);
                case "NEXT_ON_ERROR" -> Optional.of(NEXT_ON_ERROR);
                case "BLOCK_ON_ERROR" -> Optional.of(BLOCK_ON_ERROR);
                default -> Optional.empty();
            };
        }
    }
}
