package io.flowcatalyst.platform.ingestion;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/// A value in an extension source's `settings` (`docs/spec/ingestion.md`
/// §2.4): whatever JSON the definition wrote, held as the Go platform holds
/// it, so the two write it back alike. A number is a double (Go's
/// `float64`): `1` and `1.0` are the same value. The keys of an object are
/// in Go's order, by their UTF-8 bytes.
///
/// The platform knows nothing of an extension's settings beyond this; which
/// values it allows is [DefinitionValidator]'s (text, a number, a boolean,
/// or a list of text).
public sealed interface SettingValue {

    /// Orders keys as Go sorts the keys of a map it writes: by their UTF-8 bytes.
    Comparator<String> GO_KEY_ORDER = (a, b) ->
            Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));

    /// A sorted, unmodifiable copy of `values`.
    static SortedMap<String, SettingValue> sorted(Map<String, SettingValue> values) {
        TreeMap<String, SettingValue> out = new TreeMap<>(GO_KEY_ORDER);
        values.forEach((k, v) -> out.put(Objects.requireNonNull(k, "key"), Objects.requireNonNull(v, "value")));
        return Collections.unmodifiableSortedMap(out);
    }

    record Text(String value) implements SettingValue {
        public Text {
            Objects.requireNonNull(value, "value");
        }
    }

    record Number(double value) implements SettingValue {
        public Number {
            if (Double.isNaN(value) || Double.isInfinite(value)) throw new IllegalArgumentException("not a JSON number: " + value);
        }
    }

    record Bool(boolean value) implements SettingValue {
    }

    /// JSON `null`, as written.
    record Null() implements SettingValue {
    }

    record ListOf(List<SettingValue> items) implements SettingValue {
        public ListOf {
            items = List.copyOf(items);
        }
    }

    record Obj(Map<String, SettingValue> members) implements SettingValue {
        public Obj {
            members = sorted(members);
        }
    }
}
