package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/// The secrets a source names, and where (`docs/spec/ingestion.md` §2.8).
/// The settings form, the API and fcdev address a secret by the path of its
/// setting, and the platform alone turns a path into a name
/// ([#secretNameFor]), so a person who enters a value never sees or types a
/// name.
public final class SecretSlots {

    /// The platform config section that holds the values of the secrets an
    /// ingestion names: the application's, at the ingestion's client, as
    /// `SECRET` values.
    public static final String SECRETS_SECTION = "secrets";

    /// The platform config section of an ingestion's per-environment settings.
    /// Its entries are written only through the ingestion that names them (the
    /// config routes, a later slice of the port).
    public static final String CONFIG_SECTION = "ingest";

    private static final Pattern PATH_SEGMENT = Pattern.compile("[a-zA-Z][a-zA-Z0-9]*");

    private SecretSlots() {
    }

    /// One secret setting: where it sits below the entry's root (`password`,
    /// `credential.secretAccessKey`, `auth.clientSecret`; an extension's
    /// setting name) and the name it holds there (`""` for none).
    public record Slot(String path, String name) {
        public Slot {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(name, "name");
        }
    }

    /// The secret settings a built-in source names, by walking the typed
    /// model. An extension's are known only from its schema ([#customSlots]);
    /// a reference holds none (its entry does).
    public static List<Slot> of(Source src) {
        List<Slot> slots = new ArrayList<>();
        switch (src) {
            case Source.Sftp s -> slots.add(new Slot("credential", s.credential().name()));
            case Source.S3 s -> {
                if (s.credential() != null) slots.add(new Slot("credential.secretAccessKey", s.credential().secretAccessKey().name()));
            }
            case Source.Sqs s -> {
                if (s.credential() != null) slots.add(new Slot("credential.secretAccessKey", s.credential().secretAccessKey().name()));
            }
            case Source.RabbitMq s -> slots.add(new Slot("password", s.password().name()));
            case Source.DatabasePoll s -> slots.add(new Slot("password", s.password().name()));
            case Source.Http s -> {
                switch (s.auth()) {
                    case HttpAuth.Basic a -> slots.add(new Slot("auth.password", a.password().name()));
                    case HttpAuth.Bearer a -> slots.add(new Slot("auth.token", a.token().name()));
                    case HttpAuth.FlowCatalystToken _ -> {
                        // the caller's own platform token: no secret
                    }
                    case null -> {
                    }
                }
            }
            case Source.ApiPoll s -> {
                switch (s.auth()) {
                    case ApiAuth.Basic a -> slots.add(new Slot("auth.password", a.password().name()));
                    case ApiAuth.Bearer a -> slots.add(new Slot("auth.token", a.token().name()));
                    case ApiAuth.ApiKey a -> slots.add(new Slot("auth.value", a.value().name()));
                    case ApiAuth.ClientCredentials a -> slots.add(new Slot("auth.clientSecret", a.clientSecret().name()));
                    case ApiAuth.Login a -> slots.add(new Slot("auth.password", a.password().name()));
                    case ApiAuth.None _ -> {
                    }
                    case null -> {
                    }
                }
            }
            case Source.Custom _, Source.Configured _ -> {
                // an extension's are its schema's; a reference's are its entry's
            }
            case null -> {
                // no source given
            }
        }
        return List.copyOf(slots);
    }

    /// The secret settings of an extension kind: the fields its schema types
    /// `SECRET`, with the name the settings hold for each (`""` when none, or
    /// when the value there is not text).
    public static List<Slot> customSlots(List<SettingField> fields, Map<String, SettingValue> settings) {
        List<Slot> slots = new ArrayList<>();
        for (SettingField f : fields) {
            if (!f.isSecret()) continue;
            String name = settings.get(f.name()) instanceof SettingValue.Text t ? t.value() : "";
            slots.add(new Slot(f.name(), name));
        }
        return List.copyOf(slots);
    }

    /// The secrets a source names (`""` dropped), by walking the typed model:
    /// the credentials of each built-in kind, the auth of an http or api-poll
    /// source, and for an extension's kind every text setting and every text
    /// in a list (the platform cannot tell which of them are secret names, and
    /// a name that is no secret reveals nothing). The runtime reads only these.
    public static List<String> secretNames(Source src) {
        List<String> names = new ArrayList<>();
        if (src instanceof Source.Custom c) {
            for (SettingValue v : c.settings().values()) {
                names.addAll(SourceAddressGuard.settingTexts(v));
            }
        } else {
            for (Slot s : of(src)) {
                names.add(s.name());
            }
        }
        names.removeIf(String::isEmpty);
        return List.copyOf(names);
    }

    /// Whether `path` addresses a setting: dotted names of letters and digits.
    public static boolean validSecretPath(String path) {
        for (String seg : path.split("\\.", -1)) {
            if (!PATH_SEGMENT.matcher(seg).matches()) return false;
        }
        return true;
    }

    /// Whether `s` is a name a definition may give a secret: `name` or
    /// `store:name`, lowercase words joined by `-`, each part at most 100 bytes.
    public static boolean validSecretName(String s) {
        return DefinitionValidator.validSecretName(s);
    }

    /// Why no name can be derived for a setting.
    public sealed interface NoName {

        String message();

        record BadPath(String key, String path) implements NoName {
            @Override
            public String message() {
                return "no secret name can be made for " + GoText.quote(path) + " of entry " + GoText.quote(key);
            }
        }

        record InvalidName(String name) implements NoName {
            @Override
            public String message() {
                return "the derived secret name " + GoText.quote(name) + " is not a valid secret name "
                        + "(lowercase letters, digits and '-', at most 100): name the secret in the value instead";
            }
        }
    }

    /// The name the platform gives the secret of a setting that has none yet:
    /// the entry's key and the setting's path in kebab case, joined by `-`
    /// (key `mix-positions`, setting `auth.clientSecret`:
    /// `mix-positions-auth-client-secret`). A name too long is refused, never cut.
    public static Result<String, NoName> deriveSecretName(String key, String path) {
        if (key.isEmpty() || !validSecretPath(path)) return Result.err(new NoName.BadPath(key, path));
        StringBuilder b = new StringBuilder(key);
        for (String seg : path.split("\\.", -1)) {
            b.append('-').append(kebab(seg));
        }
        String name = b.toString();
        if (!validSecretName(name)) return Result.err(new NoName.InvalidName(name));
        return Result.ok(name);
    }

    /// A camelCase word as lowercase words joined by `-`.
    static String kebab(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (Character.isUpperCase(cp) && i > 0) b.append('-');
            b.appendCodePoint(Character.toLowerCase(cp));
            i += Character.charCount(cp);
        }
        return b.toString();
    }

    /// The name of the secret an entry's value holds at `path`: a built-in
    /// kind's reference (`{"name": ...}`) or an extension's plain text; `""`
    /// when it holds none there.
    public static String secretNameAt(JsonNode entry, String path) {
        JsonNode cur = entry;
        for (String seg : path.split("\\.", -1)) {
            if (cur == null || !cur.isObject()) return "";
            cur = cur.get(seg);
        }
        if (cur == null) return "";
        if (cur.isString()) return cur.asString();
        if (cur.isObject() && cur.get("name") != null && cur.get("name").isString()) return cur.get("name").asString();
        return "";
    }

    /// The name of the secret of the setting at `path`: the one the value being
    /// written names there, else the one the entry holds now (existing entries
    /// keep their names), else the derived one.
    public static Result<String, NoName> secretNameFor(JsonNode next, JsonNode current, String key, String path) {
        String named = secretNameAt(next, path);
        if (!named.isEmpty()) return Result.ok(named);
        String held = secretNameAt(current, path);
        if (!held.isEmpty()) return Result.ok(held);
        return deriveSecretName(key, path);
    }

    /// A copy of `entry` that names the secret at `path`: a reference for a
    /// built-in kind, plain text for an extension's (`plain`). Missing objects
    /// on the way are made; what is there that is not an object is replaced.
    public static ObjectNode bindSecretName(JsonNode entry, String path, String name, boolean plain) {
        ObjectNode root = entry != null && entry.isObject() ? (ObjectNode) entry.deepCopy() : JsonNodeFactory.instance.objectNode();
        String[] segs = path.split("\\.", -1);
        ObjectNode cur = root;
        for (int i = 0; i < segs.length - 1; i++) {
            JsonNode next = cur.get(segs[i]);
            if (next == null || !next.isObject()) {
                ObjectNode made = JsonNodeFactory.instance.objectNode();
                cur.set(segs[i], made);
                cur = made;
            } else {
                cur = (ObjectNode) next;
            }
        }
        String last = segs[segs.length - 1];
        if (plain) {
            cur.put(last, name);
        } else {
            ObjectNode ref = JsonNodeFactory.instance.objectNode();
            ref.put("name", name);
            cur.set(last, ref);
        }
        return root;
    }
}
