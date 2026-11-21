package io.flowcatalyst.platform.shared.secretref;

import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.util.Objects;

/// Why a secret reference did not resolve (`docs/spec/secret-references.md`
/// §5). Each case names the reference and says what went wrong **without a
/// value**: these are logged and answered to callers. A reference is not a
/// secret; a resolved value never appears here.
///
/// `cause` is the underlying failure (an AWS SDK exception), `null` when
/// there is none.
public sealed interface SecretReferenceError {

    String NOT_FOUND = "SECRET_REFERENCE_NOT_FOUND";
    String DENIED = "SECRET_REFERENCE_DENIED";
    String KEY_MISSING = "SECRET_REFERENCE_KEY_MISSING";
    String UNAVAILABLE = "SECRET_REFERENCE_UNAVAILABLE";
    String NOT_ALLOWED = "SECRET_REFERENCE_NOT_ALLOWED";
    /// Only from the write check (and from a resolve of something that is
    /// not an `aws-sm://` / `aws-ps://` reference, which callers never ask for).
    String UNSUPPORTED = "SECRET_REFERENCE_UNSUPPORTED";

    /// The reference that failed.
    String reference();

    /// What went wrong, without a value.
    String detail();

    /// The underlying failure, or `null`.
    Throwable cause();

    /// The wire code, one of the constants above.
    String code();

    /// The same failure for another reference to the same AWS object (the
    /// `#key` forms share one fetch and one remembered failure).
    SecretReferenceError withReference(String reference);

    /// `secret reference <ref>: <code>: <detail>` — for logs and errors.
    default String message() {
        return "secret reference " + reference() + ": " + code() + ": " + detail();
    }

    /// The use-case error an endpoint that hands a secret out answers
    /// (`docs/spec/secret-references.md` §6): `409` with the code for a
    /// refusal the caller can act on (not found, denied, key missing, not
    /// allowed, unsupported); for [Unavailable] an internal error carrying
    /// [#UNAVAILABLE], which those endpoints answer `503` ([#isUnavailable]).
    default UseCaseException toUseCase() {
        String msg = "the secret reference " + reference() + " did not resolve: " + detail();
        return switch (this) {
            case Unavailable u -> UseCaseException.internal(UNAVAILABLE, msg, u.cause());
            case NotFound _, Denied _, KeyMissing _, NotAllowed _, Unsupported _ ->
                    UseCaseException.conflict(code(), msg);
        };
    }

    /// Whether `e` is [#toUseCase] of an [Unavailable]: retryable, the `503`.
    static boolean isUnavailable(UseCaseException e) {
        return e != null && e.error() instanceof UseCaseError.Internal i && UNAVAILABLE.equals(i.code());
    }

    /// `ResourceNotFoundException`, `ParameterNotFound`, a secret with no
    /// string value, a reference that names nothing.
    record NotFound(String reference, String detail, Throwable cause) implements SecretReferenceError {
        public NotFound {
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(detail, "detail");
        }

        @Override
        public String code() {
            return NOT_FOUND;
        }

        @Override
        public SecretReferenceError withReference(String reference) {
            return new NotFound(reference, detail, cause);
        }
    }

    /// `AccessDenied*`, `DecryptionFailure`, KMS access.
    record Denied(String reference, String detail, Throwable cause) implements SecretReferenceError {
        public Denied {
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(detail, "detail");
        }

        @Override
        public String code() {
            return DENIED;
        }

        @Override
        public SecretReferenceError withReference(String reference) {
            return new Denied(reference, detail, cause);
        }
    }

    /// A `#key` the secret does not have as a string, number or bool.
    record KeyMissing(String reference, String detail) implements SecretReferenceError {
        public KeyMissing {
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(detail, "detail");
        }

        @Override
        public Throwable cause() {
            return null;
        }

        @Override
        public String code() {
            return KEY_MISSING;
        }

        @Override
        public SecretReferenceError withReference(String reference) {
            return new KeyMissing(reference, detail);
        }
    }

    /// Everything else: network, throttling, 5xx, credentials, a client that
    /// could not be built, a wait that was interrupted. Retryable.
    record Unavailable(String reference, String detail, Throwable cause) implements SecretReferenceError {
        public Unavailable {
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(detail, "detail");
        }

        @Override
        public String code() {
            return UNAVAILABLE;
        }

        @Override
        public SecretReferenceError withReference(String reference) {
            return new Unavailable(reference, detail, cause);
        }
    }

    /// Outside `FC_SECRET_REFERENCE_ALLOW` for the owner, or the list is empty.
    record NotAllowed(String reference, String detail) implements SecretReferenceError {
        public NotAllowed {
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(detail, "detail");
        }

        @Override
        public Throwable cause() {
            return null;
        }

        @Override
        public String code() {
            return NOT_ALLOWED;
        }

        @Override
        public SecretReferenceError withReference(String reference) {
            return new NotAllowed(reference, detail);
        }
    }

    /// Not an `aws-sm://` or `aws-ps://` reference: nothing resolves it.
    record Unsupported(String reference, String detail) implements SecretReferenceError {
        public Unsupported {
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(detail, "detail");
        }

        @Override
        public Throwable cause() {
            return null;
        }

        @Override
        public String code() {
            return UNSUPPORTED;
        }

        @Override
        public SecretReferenceError withReference(String reference) {
            return new Unsupported(reference, detail);
        }
    }
}
