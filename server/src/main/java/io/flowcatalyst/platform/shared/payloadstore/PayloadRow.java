package io.flowcatalyst.platform.shared.payloadstore;

import java.time.Instant;
import java.util.Objects;

/// One `msg_payloads` row to insert, as [PayloadService#prepare] returns it: inserted once
/// and never updated.
///
/// @param id a new untyped TSID
/// @param createdAt the owner's `created_at` (the partition key)
/// @param content the payload itself, or its reference when it was offloaded: exactly one
///                of the table's `data` and `ref`
/// @param size the payload's length in bytes as sent, before compression
public record PayloadRow(String id, Instant createdAt, Content content, int size) {

    public PayloadRow {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(content, "content");
        if (size < 0) {
            throw new IllegalArgumentException("size " + size);
        }
    }

    /// What the row holds.
    public sealed interface Content {

        /// The payload as text, byte for byte as received (valid UTF-8 with no NUL, which a
        /// Postgres `TEXT` holds unchanged). `msg_payloads.data`.
        record Inline(String data) implements Content {
            public Inline {
                Objects.requireNonNull(data, "data");
            }

            /// Never the payload.
            @Override
            public String toString() {
                return "Inline[" + data.length() + " chars]";
            }
        }

        /// Where the compressed payload is in the store. `msg_payloads.ref`.
        record Offloaded(PayloadRef ref) implements Content {
            public Offloaded {
                Objects.requireNonNull(ref, "ref");
            }
        }
    }

    /// Whether the row holds a reference instead of the bytes.
    public boolean offloaded() {
        return switch (content) {
            case Content.Inline _ -> false;
            case Content.Offloaded _ -> true;
        };
    }

    /// `msg_payloads.data`: the payload, or `null` when it was offloaded.
    public String dataColumn() {
        return switch (content) {
            case Content.Inline(String data) -> data;
            case Content.Offloaded _ -> null;
        };
    }

    /// `msg_payloads.ref`: the stored reference, or `null` when the bytes are in the row.
    public String refColumn() {
        return switch (content) {
            case Content.Inline _ -> null;
            case Content.Offloaded(PayloadRef ref) -> ref.stored();
        };
    }
}
