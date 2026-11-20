package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;

import java.util.Objects;

/// The payload of one job as a read that returns it shows it (a detail route, the reload
/// after cancel or complete; payload-store spec, "Readers"): the payload, or why it could
/// not be produced. Such a read never fails for it: the job is returned either way, with
/// `payloadUnavailable` on the wire for [Unavailable].
public sealed interface PayloadView {

    /// The payload text, byte for byte; `payload` is `null` when the job has none.
    record Shown(String payload) implements PayloadView {

        /// Never the payload.
        @Override
        public String toString() {
            return "Shown[" + (payload == null ? "no payload" : payload.length() + " chars") + "]";
        }
    }

    /// The payload store could not produce it (failed, not configured, or the payload is
    /// missing).
    record Unavailable(ReadFailure why) implements PayloadView {
        public Unavailable {
            Objects.requireNonNull(why, "why");
        }
    }
}
