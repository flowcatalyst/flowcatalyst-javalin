package io.flowcatalyst.platform.shared.payloadstore;

import java.io.IOException;
import java.util.Objects;

/// Where offloaded payloads are kept (Go hand-off section 4): whole objects written once
/// under a key, read back a byte range at a time. Keys are relative object keys
/// ([PayloadKeys]); the store adds its own prefix or directory.
///
/// Every method blocks on I/O: call it from a virtual thread or a request worker, never
/// from a Vert.x event loop.
///
/// An infrastructure failure (the store cannot be reached, access denied, a full disk) is
/// an [IOException]; the caller treats it as "store unavailable", retryable. An object
/// that does not exist is not a failure but an answer, [Range.NotFound]. A key outside
/// the grammar is a programming error ([IllegalArgumentException]): a reference is parsed
/// before its key reaches a store.
///
/// The platform never deletes from an S3 store (its bucket's lifecycle rule expires the
/// objects); the file store, whose directory the platform cleans itself, also implements
/// [PayloadExpirer].
public interface ObjectStore {

    /// Writes `data` as the object `key`, whole: a reader never observes a partly written
    /// object.
    void put(String key, byte[] data) throws IOException;

    /// Reads at most `length` bytes of the object `key` from `offset`. A range that runs
    /// past the end of the object answers the bytes there are (none when `offset` is past
    /// the end): the caller checks the length.
    Range getRange(String key, long offset, long length) throws IOException;

    /// The store's kind, for health and logs.
    StoreKind kind();

    /// Where the store is (bucket and prefix, or directory), for the start-up log only:
    /// never credentials, and never in health.
    String location();

    /// The one cheap check made when the service starts (Go hand-off section 13), whose
    /// outcome health records. Never fatal: a store that fails it is reported
    /// `DEGRADED` and its writes fall back to the database. Blocks: called once from
    /// start-up, never from an event loop.
    StartupCheck startupCheck();

    /// The outcome of [#startupCheck].
    sealed interface StartupCheck {

        /// The check used the store and it answered: recorded as a success.
        record Proven() implements StartupCheck {
        }

        /// The check passed but does not show the store reachable (the S3 store's
        /// credentials resolving says nothing of the bucket), or the store has no check:
        /// nothing is recorded, and health learns from the first real write or read.
        record Unproven() implements StartupCheck {
        }

        /// The check failed: recorded as a failure of the start-up check.
        record Failed(String reason) implements StartupCheck {
            public Failed {
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    /// The outcome of a range read that the store answered.
    sealed interface Range {

        /// The bytes of the range, at most the length asked for.
        record Bytes(byte[] bytes) implements Range {
            public Bytes {
                Objects.requireNonNull(bytes, "bytes");
            }
        }

        /// There is no object under the key.
        record NotFound(String key) implements Range {
        }
    }

    /// Checks `key` against the grammar.
    static void requireKey(String key) {
        PayloadKeys.problem(key).ifPresent(p -> {
            throw new IllegalArgumentException("payload store key refused: " + p);
        });
    }

    /// Checks a range: a non-negative offset and a positive length.
    static void requireRange(String key, long offset, long length) {
        if (offset < 0 || length <= 0) {
            throw new IllegalArgumentException("payload store range refused for " + key + ": " + offset + "+" + length);
        }
    }
}
