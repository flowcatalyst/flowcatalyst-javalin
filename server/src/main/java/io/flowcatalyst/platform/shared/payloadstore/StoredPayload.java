package io.flowcatalyst.platform.shared.payloadstore;

import java.util.Objects;

/// A `msg_payloads` row as a reader selected it, by primary key or joined beside its
/// owner, for [PayloadService#resolve]. The id is the payload id, for the cache and the
/// log.
public sealed interface StoredPayload {

    String id();

    /// The payload is in the row.
    record Inline(String id, String data) implements StoredPayload {
        public Inline {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(data, "data");
        }

        /// Never the payload.
        @Override
        public String toString() {
            return "Inline[id=" + id + ", " + data.length() + " chars]";
        }
    }

    /// The row holds a reference (unparsed: a malformed one is a missing payload) and the
    /// payload's size as sent.
    record Offloaded(String id, String ref, int size) implements StoredPayload {
        public Offloaded {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(ref, "ref");
        }
    }

    /// No row under the owner's `(payload_id, created_at)`, or one with neither `data`
    /// nor `ref`.
    record Absent(String id, String reason) implements StoredPayload {
        public Absent {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(reason, "reason");
        }
    }

    /// The row a reader selected: `data`, `ref` and `size` as the columns hold them (all
    /// `null` when a join found no row).
    static StoredPayload of(String id, String data, String ref, Integer size) {
        if (ref != null) {
            return new Offloaded(id, ref, size == null ? 0 : size);
        }
        if (data != null) {
            return new Inline(id, data);
        }
        return size == null
                ? new Absent(id, "no payload row under its created_at")
                : new Absent(id, "row has neither data nor ref");
    }
}
