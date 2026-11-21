package io.flowcatalyst.platform.ingestion;

import java.util.Objects;

/// How a source names the platform config entry that holds its settings
/// (`docs/spec/ingestion.md` §2.7): `config: true` is the ingestion's own
/// code, `config: <key>` an explicit key. A key follows the rules of a code,
/// so several ingestions of one application and client may share an entry.
public sealed interface ConfigRef {

    /// The entry's key for the ingestion with this code.
    String keyFor(String code);

    /// `config: true`: the key is the ingestion's code, known only where the
    /// code is (a definition alone keeps the reference as it is).
    record Own() implements ConfigRef {
        @Override
        public String keyFor(String code) {
            return code;
        }
    }

    /// `config: "<key>"`; the key may be anything a definition wrote, which
    /// validation then judges.
    record Key(String key) implements ConfigRef {
        public Key {
            Objects.requireNonNull(key, "key");
        }

        @Override
        public String keyFor(String code) {
            return key;
        }
    }
}
