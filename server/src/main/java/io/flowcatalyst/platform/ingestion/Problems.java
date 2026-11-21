package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/// Every field problem found in a definition, in the order the checks found
/// them (`docs/spec/ingestion.md` §4.1); empty means valid.
public record Problems(List<FieldError> errors) {

    /// The error code a refused definition answers.
    public static final String CODE = "INGESTION_INVALID";

    public Problems {
        errors = List.copyOf(errors);
    }

    public static Problems none() {
        return new Problems(List.of());
    }

    public boolean isEmpty() {
        return errors.isEmpty();
    }

    /// The field paths with a problem, in order.
    public List<String> fields() {
        return errors.stream().map(FieldError::field).toList();
    }

    /// `field message; field message`, the text of the refusal.
    @Override
    public String toString() {
        return errors.stream().map(e -> e.field() + " " + e.message()).collect(Collectors.joining("; "));
    }

    /// The refusal of a save: a 400 [#CODE] whose message is [#toString] and
    /// whose details carry the field errors (`{"fields": [...]}`). Only for a
    /// non-empty set.
    public UseCaseException toException() {
        if (errors.isEmpty()) throw new IllegalStateException("no problems to refuse with");
        return new UseCaseException(new UseCaseError.Validation(CODE, toString(), Map.of("fields", errors)));
    }

    /// One problem, at a dotted field path such as `source.auth.password`.
    public record FieldError(String field, Code code, String message) {
        public FieldError {
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(message, "message");
        }
    }

    /// What kind of problem a field has; the name is the wire string.
    public enum Code {
        /// Given, but not a value the field takes.
        INVALID,
        /// Required and not given.
        NOT_NULL
    }
}
