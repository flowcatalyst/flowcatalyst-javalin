package io.flowcatalyst.platform.ingestion;

import java.util.Objects;

/// How a payload becomes records (`docs/spec/ingestion.md` §2.3).
public sealed interface Split {

    /// The `kind` the split is written with.
    String wireKind();

    /// One record of the whole payload.
    record None() implements Split {
        @Override
        public String wireKind() {
            return "none";
        }
    }

    /// One record per line; `header` drops the first line.
    record Csv(boolean header) implements Split {
        @Override
        public String wireKind() {
            return "csv";
        }
    }

    /// One record per element of the array at `arrayPath`: `$` for a top-level
    /// array, or `$.field.field` (fields only: the document is streamed).
    record Json(String arrayPath) implements Split {
        public Json {
            Objects.requireNonNull(arrayPath, "arrayPath");
        }

        @Override
        public String wireKind() {
            return "json";
        }
    }

    /// One record per occurrence of `element`.
    record Xml(String element) implements Split {
        public Xml {
            Objects.requireNonNull(element, "element");
        }

        @Override
        public String wireKind() {
            return "xml";
        }
    }
}
