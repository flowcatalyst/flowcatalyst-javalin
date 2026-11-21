package io.flowcatalyst.platform.ingestion;

import java.util.Objects;
import java.util.Optional;

/// How a database poll tells rows read from rows not yet read
/// (`docs/spec/ingestion.md` §2.4).
public sealed interface Track {

    /// The `kind` the track is written with.
    String wireKind();

    /// Rows in the order of a column that only grows; the highest value read is
    /// kept outside the table (the ingestion's state).
    ///
    /// @param type `NUMBER` or `TIMESTAMP` as written ([Type]); `""` when not given
    record Watermark(String column, String type) implements Track {
        public Watermark {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(type, "type");
        }

        @Override
        public String wireKind() {
            return "watermark";
        }

        /// The column's kind of value.
        public enum Type {
            NUMBER, TIMESTAMP;

            public static Optional<Type> fromWire(String s) {
                return switch (s) {
                    case "NUMBER" -> Optional.of(NUMBER);
                    case "TIMESTAMP" -> Optional.of(TIMESTAMP);
                    default -> Optional.empty();
                };
            }
        }
    }

    /// Rows whose `column` holds `pending`; set to `processed` once they are
    /// dispatch jobs, by `keyColumn`.
    record Status(String column, String keyColumn, String pending, String processed) implements Track {
        public Status {
            Objects.requireNonNull(column, "column");
            Objects.requireNonNull(keyColumn, "keyColumn");
            Objects.requireNonNull(pending, "pending");
            Objects.requireNonNull(processed, "processed");
        }

        @Override
        public String wireKind() {
            return "status";
        }
    }
}
