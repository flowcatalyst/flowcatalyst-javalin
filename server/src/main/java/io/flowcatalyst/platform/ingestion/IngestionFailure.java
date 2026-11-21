package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.usecase.HasId;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

/// One failure a runtime reported for an ingestion (`ing_failures`,
/// `docs/spec/ingestion.md` §8.9). The runtime API writes them and retention
/// removes them; the one change made here is a dismissal.
///
/// @param runtimeId    the runtime that reported it; `null` when not known
/// @param version      the version it ran; `null` when not known
/// @param kind         what failed, as the runtime said (`SOURCE`, `NOT_DISPATCHED`, …)
/// @param afterRecords how many records had gone before it
/// @param excerpt      the start of the payload, kept only for an ingestion that keeps failed payloads
/// @param createdAt    when the platform recorded it; retention counts from it
/// @param dismissedAt  when someone dismissed it; `null` while not dismissed
/// @param dismissedBy  the principal who dismissed it; `null` while not dismissed
public record IngestionFailure(String id, String ingestionId, String runtimeId, Integer version, String kind,
                               Category category, String message, long afterRecords, String excerpt,
                               Instant occurredAt, Instant createdAt, Instant dismissedAt, String dismissedBy)
        implements HasId {

    public IngestionFailure {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(ingestionId, "ingestionId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(createdAt, "createdAt");
    }

    /// What a failure is (`chk_ing_failures_category`); the wire string is [#wire].
    public enum Category {
        /// A record or payload the runtime could not take.
        PAYLOAD("payload"),
        /// A notice: the platform refused the runtime's jobs permanently, and
        /// nothing more is made until someone acts; it shows on the ingestion
        /// until dismissed.
        REJECTED("rejected");

        private final String wire;

        Category(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /// The category written `s`; empty for anything else.
        public static Optional<Category> fromWire(String s) {
            for (Category c : values()) {
                if (c.wire.equals(s)) return Optional.of(c);
            }
            return Optional.empty();
        }
    }

    public boolean dismissed() {
        return dismissedAt != null;
    }

    /// Whether it is a notice that still shows: a rejected one nobody dismissed.
    public boolean notice() {
        return category == Category.REJECTED && !dismissed();
    }

    /// The failure dismissed by `by` at `at`.
    public IngestionFailure dismiss(String by, Instant at) {
        Objects.requireNonNull(by, "by");
        return new IngestionFailure(id, ingestionId, runtimeId, version, kind, category, message, afterRecords, excerpt,
                occurredAt, createdAt, at.truncatedTo(ChronoUnit.MICROS), by);
    }
}
