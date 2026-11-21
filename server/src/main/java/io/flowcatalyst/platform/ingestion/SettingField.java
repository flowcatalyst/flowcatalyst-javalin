package io.flowcatalyst.platform.ingestion;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/// One setting of an extension kind, as a runtime reports it in
/// [RuntimeKind#settings] (`docs/spec/ingestion.md` §2.7). The platform reads
/// which settings hold secrets from it ([SecretSlots#customSlots]); checking a
/// config entry's value against the fields comes with the config routes (a
/// later slice of the port).
///
/// @param type as the runtime wrote it ([Type]); a type the platform does not know is kept
public record SettingField(String name, String label, String description, String type, boolean required,
                           String defaultValue, List<String> choices, String pattern, String min, String max,
                           String rule) {

    public SettingField {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(type, "type");
        choices = List.copyOf(choices);
    }

    /// The setting types of the ingestor contract.
    public enum Type {
        TEXT, MULTILINE, CHOICE, INTEGER, BOOLEAN, DURATION, URL, SECRET, LIST
    }

    /// Whether the setting holds a secret's name.
    public boolean isSecret() {
        return type.equals(Type.SECRET.name());
    }

    /// The field list a runtime reported for a kind; empty when it reported
    /// none, or something that is not a non-empty list of fields: the platform
    /// then has no schema to check against. Read as Go reads it, leniently: a
    /// field it does not know is ignored, a name matches ignoring case, and a
    /// value of the wrong type makes the whole list unusable.
    public static Optional<List<SettingField>> parse(JsonNode raw) {
        if (raw == null || raw.isNull() || raw.isMissingNode() || !raw.isArray() || raw.isEmpty()) return Optional.empty();
        List<SettingField> out = new ArrayList<>();
        for (JsonNode f : raw) {
            if (f.isNull()) {
                out.add(new SettingField("", "", null, "", false, null, List.of(), null, null, null, null));
                continue;
            }
            if (!f.isObject()) return Optional.empty();
            String[] text = new String[3];
            String[] optional = new String[6];
            boolean required = false;
            List<String> choices = List.of();
            String[] texts = {"name", "label", "type"};
            String[] optionals = {"description", "defaultValue", "pattern", "min", "max", "rule"};
            for (var e : f.properties()) {
                String key = e.getKey();
                JsonNode v = e.getValue();
                int t = indexIgnoringCase(texts, key);
                int o = indexIgnoringCase(optionals, key);
                if (t >= 0) {
                    if (v.isNull()) continue;
                    if (!v.isString()) return Optional.empty();
                    text[t] = v.asString();
                } else if (o >= 0) {
                    if (v.isNull()) {
                        optional[o] = null;
                        continue;
                    }
                    if (!v.isString()) return Optional.empty();
                    optional[o] = v.asString();
                } else if (key.equalsIgnoreCase("required")) {
                    if (v.isNull()) continue;
                    if (!v.isBoolean()) return Optional.empty();
                    required = v.booleanValue();
                } else if (key.equalsIgnoreCase("choices")) {
                    if (v.isNull()) {
                        choices = List.of();
                        continue;
                    }
                    if (!v.isArray()) return Optional.empty();
                    List<String> cs = new ArrayList<>();
                    for (JsonNode c : v) {
                        if (c.isNull()) {
                            cs.add("");
                        } else if (c.isString()) {
                            cs.add(c.asString());
                        } else {
                            return Optional.empty();
                        }
                    }
                    choices = cs;
                }
            }
            out.add(new SettingField(orEmpty(text[0]), orEmpty(text[1]), optional[0], orEmpty(text[2]), required,
                    optional[1], choices, optional[2], optional[3], optional[4], optional[5]));
        }
        return Optional.of(List.copyOf(out));
    }

    private static int indexIgnoringCase(String[] names, String key) {
        for (int i = 0; i < names.length; i++) {
            if (names[i].equals(key)) return i;
        }
        for (int i = 0; i < names.length; i++) {
            if (names[i].equalsIgnoreCase(key)) return i;
        }
        return -1;
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }
}
