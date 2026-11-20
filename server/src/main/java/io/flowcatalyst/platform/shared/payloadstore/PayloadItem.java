package io.flowcatalyst.platform.shared.payloadstore;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;

/// One payload to store: the bytes as the producer sent them, the client of the event or
/// job it is stored for, and that row's `created_at`, under which the payload row is
/// stored (the payload row's `created_at` is always its owner's, so it is read by primary
/// key from the owner and dropped by retention in the owner's month).
///
/// @param clientId the owner's client id; `null` for none
/// @param createdAt the owner's `created_at`
/// @param data the payload's bytes as sent (copied in and out)
public record PayloadItem(String clientId, Instant createdAt, byte[] data) {

    public PayloadItem {
        Objects.requireNonNull(createdAt, "createdAt");
        data = Objects.requireNonNull(data, "data").clone();
    }

    /// A copy of the payload's bytes.
    @Override
    public byte[] data() {
        return data.clone();
    }

    /// The bytes themselves, for this package's readers, which never change them.
    byte[] bytes() {
        return data;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PayloadItem(String c, Instant t, byte[] d)
                && Objects.equals(clientId, c) && createdAt.equals(t) && Arrays.equals(data, d);
    }

    @Override
    public int hashCode() {
        return Objects.hash(clientId, createdAt, Arrays.hashCode(data));
    }

    /// Never the payload.
    @Override
    public String toString() {
        return "PayloadItem[clientId=" + clientId + ", createdAt=" + createdAt + ", size=" + data.length + "]";
    }
}
