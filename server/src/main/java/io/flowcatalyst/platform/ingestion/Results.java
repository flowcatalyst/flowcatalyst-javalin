package io.flowcatalyst.platform.ingestion;

import java.util.Objects;

/// How an api-poll tells that an answer had results, which decides the wait
/// before the next request (`docs/spec/ingestion.md` §2.4).
public sealed interface Results {

    /// The `kind` it is written with.
    String wireKind();

    /// Results when the split makes at least one record of the answer.
    record Records() implements Results {
        @Override
        public String wireKind() {
            return "records";
        }
    }

    /// Results when `path` (`$.items`) holds a non-empty array or a value that
    /// is not null, false or empty.
    record JsonPath(String path) implements Results {
        public JsonPath {
            Objects.requireNonNull(path, "path");
        }

        @Override
        public String wireKind() {
            return "json-path";
        }
    }

    /// Results when the answer carries the header, with the value `equals`
    /// (ignoring case) when that is given.
    ///
    /// @param equals `null` when any value counts
    record Header(String name, String equals) implements Results {
        public Header {
            Objects.requireNonNull(name, "name");
        }

        @Override
        public String wireKind() {
            return "header";
        }
    }
}
