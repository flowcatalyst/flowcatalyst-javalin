package io.flowcatalyst.platform.shared.payloadstore;

/// Why a stored payload could not be produced (Go hand-off sections 4.4 and 6).
public sealed interface ReadFailure {

    String payloadId();

    /// What happened, for the log. Never payload bytes.
    String message();

    /// The row or object is gone, or the bytes read do not match the reference (range,
    /// checksum, decompression, size), or the reference is malformed. Never retried
    /// (`PAYLOAD_MISSING`); counted and logged at error.
    ///
    /// @param key the object key, `null` when the failure came before a key was known
    record Missing(String payloadId, String key, String reason) implements ReadFailure {
        @Override
        public String message() {
            return key == null
                    ? "payload missing: payload " + payloadId + ": " + reason
                    : "payload missing: payload " + payloadId + " (key " + key + "): " + reason;
        }
    }

    /// The store could not be read. Retryable.
    record StoreUnavailable(String payloadId, String cause) implements ReadFailure {
        @Override
        public String message() {
            return "payload store unavailable: payload " + payloadId + ": " + cause;
        }
    }

    /// The row holds a reference but no store is configured. No error code of its own
    /// reaches a caller: delivery answers 503 "payload store not configured", reads show
    /// the record without its payload.
    record StoreNotConfigured(String payloadId) implements ReadFailure {
        @Override
        public String message() {
            return "payload store not configured: payload " + payloadId + " is offloaded";
        }
    }
}
