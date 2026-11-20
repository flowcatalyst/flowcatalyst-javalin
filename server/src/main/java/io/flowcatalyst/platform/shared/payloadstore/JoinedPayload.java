package io.flowcatalyst.platform.shared.payloadstore;

import java.util.Objects;
import java.util.Optional;

/// The `msg_payloads` row a reader joined beside an event or a dispatch job that has a
/// `payload_id` (the new shape), by primary key under the owner's own `created_at`
/// ([PayloadJoin]). A row without a `payload_id` (the legacy shape) has none: its payload
/// is its own column.
///
/// Joining never calls the payload store. A payload held in the database is here
/// ([#data]); an offloaded one is a reference that [PayloadService#resolve] reads, and a
/// payload_id whose row was not found is [StoredPayload.Absent], which resolves as missing.
///
/// @param stored what the row holds, for [PayloadService#resolve]
/// @param size   the payload's length in bytes as sent (`msg_payloads.size`); 0 when the
///               join found no row
public record JoinedPayload(StoredPayload stored, int size) {

    public JoinedPayload {
        Objects.requireNonNull(stored, "stored");
        if (size < 0) {
            throw new IllegalArgumentException("size " + size);
        }
    }

    /// The joined row of an owner whose `payload_id` is `payloadId`, from the three joined
    /// columns as selected (all `null` when the join found no row); empty when `payloadId`
    /// is `null` (the legacy shape).
    public static Optional<JoinedPayload> of(String payloadId, String data, String ref, Integer size) {
        if (payloadId == null) {
            return Optional.empty();
        }
        return Optional.of(new JoinedPayload(StoredPayload.of(payloadId, data, ref, size), size == null ? 0 : size));
    }

    /// The payload id.
    public String id() {
        return stored.id();
    }

    /// The payload, when the row holds it in the database; empty when it was offloaded or
    /// the row was not found.
    public Optional<String> data() {
        return switch (stored) {
            case StoredPayload.Inline(String _, String data) -> Optional.of(data);
            case StoredPayload.Offloaded _, StoredPayload.Absent _ -> Optional.empty();
        };
    }

    /// Whether the row holds a reference into the payload store instead of the bytes.
    public boolean offloaded() {
        return switch (stored) {
            case StoredPayload.Offloaded _ -> true;
            case StoredPayload.Inline _, StoredPayload.Absent _ -> false;
        };
    }
}
