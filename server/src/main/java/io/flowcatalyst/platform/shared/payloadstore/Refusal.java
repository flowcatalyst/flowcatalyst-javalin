package io.flowcatalyst.platform.shared.payloadstore;

/// Why a payload was not prepared for storage (Go hand-off section 6). The code is what a
/// writer answers with; [#retryable()] says whether the same payload can succeed later.
public sealed interface Refusal {

    /// The error code a writer answers with (`PAYLOAD_TOO_LARGE`, `PAYLOAD_NOT_TEXT`,
    /// `PAYLOAD_STORE_UNAVAILABLE`).
    String code();

    /// What happened, for the answer and the log. Never payload bytes.
    String message();

    /// Whether the same payload can be stored by trying again.
    boolean retryable();

    /// Larger than the largest payload accepted. Permanent.
    record TooLarge(long size, long limit) implements Refusal {
        @Override
        public String code() {
            return "PAYLOAD_TOO_LARGE";
        }

        @Override
        public String message() {
            return size + " bytes, the largest accepted is " + limit;
        }

        @Override
        public boolean retryable() {
            return false;
        }
    }

    /// Not text the payload table can hold: not valid UTF-8, or a NUL byte. Checked for an
    /// offloaded payload too, so whether a payload is accepted never depends on its size.
    /// Permanent.
    record NotText(String reason) implements Refusal {
        @Override
        public String code() {
            return "PAYLOAD_NOT_TEXT";
        }

        @Override
        public String message() {
            return "payload is not UTF-8 text: " + reason;
        }

        @Override
        public boolean retryable() {
            return false;
        }
    }

    /// The store could not be written and the payload is too large for the database.
    /// Retryable: nothing is wrong with the payload.
    record StoreUnavailable(long size, long inlineMax, String cause) implements Refusal {
        @Override
        public String code() {
            return "PAYLOAD_STORE_UNAVAILABLE";
        }

        @Override
        public String message() {
            return "payload store unavailable: " + size + " bytes is over the " + inlineMax
                    + " the database takes: " + cause;
        }

        @Override
        public boolean retryable() {
            return true;
        }
    }
}
