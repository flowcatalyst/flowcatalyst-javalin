package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.db.generated.tables.AppPlatformConfigs;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;

import static io.flowcatalyst.db.generated.Tables.APP_PLATFORM_CONFIGS;

/// The config entries ingestions name (`docs/spec/ingestion.md` §11; Go
/// `config.go`): the per-environment settings of a source that names an entry,
/// held as platform config of the ingestion's application, section
/// [#SECTION], scope `CLIENT` at its client, under the key the source names.
/// They are written only through an ingestion (`SetIngestionConfig`), which
/// persists them with the platform config repository; this class reads them,
/// and reads a definition against its entry ([#apply]).
///
/// An entry's value is read as `encoding/json` reads it: nested up to 10,000
/// deep, where Jackson's own reader stops at 500. A value nested deeper than
/// 500 is read with a reader without that limit and resolved on a thread
/// with a deep stack, so an entry Go wrote reads here as it reads there.
public final class ConfigEntries {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigEntries.class);
    private static final AppPlatformConfigs C = APP_PLATFORM_CONFIGS;

    /// The platform config section of the entries (Go `ConfigSection`), which
    /// platform config reserves: its generic write surfaces refuse it.
    public static final String SECTION = SecretSlots.CONFIG_SECTION;

    /// The warning of a value stored without a check against the kind's fields.
    public static final String WARN_SCHEMA_UNCHECKED = "SCHEMA_UNCHECKED";

    /// `encoding/json`'s nesting limit.
    static final int GO_MAX_DEPTH = 10_000;
    /// Jackson's default nesting limit: an entry deeper is resolved on a deep stack.
    static final int SHALLOW_DEPTH = 500;

    /// The reader of an entry's value: no Jackson nesting limit, and a
    /// fraction kept as a decimal, so a number beyond a double is told as written.
    private static final JsonMapper ENTRY_READER = JsonMapper.builder(IngestionFile.DEEP)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();

    private final DSLContext dsl;
    private final IngestionRepository repo;

    public ConfigEntries(DataSource dataSource, IngestionRepository repo) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
        this.repo = Objects.requireNonNull(repo, "repo");
    }

    // ── the effective definition (pure) ────────────────────────────────────

    /// Reads `def`, the definition of the ingestion with this code, against the
    /// value of the entry it names (`null`: there is none), Go `ApplyConfig`:
    ///
    /// - settings inline: the definition itself, INLINE;
    /// - no entry: MISSING;
    /// - an entry whose value, read as an inline source holds its settings
    ///   (strictly) and with the delivery URL in the definition or in the
    ///   value's `targetUrl` (exactly one of them), makes a definition that
    ///   validates: that effective definition, SET;
    /// - otherwise INVALID, with what is wrong.
    public static Resolved apply(Definition def, String code, ConfigEntry entry) {
        if (!(def.source() instanceof Source.Configured c)) return Resolved.inline(def);
        String key = c.config().keyFor(code);
        if (entry == null) return Resolved.missing(key, def);
        Effective eff = effective(def, c, entry);
        if (!eff.problems().isEmpty()) {
            return new Resolved(key, Resolved.ConfigStatus.INVALID, def, eff.problems(), entry.updatedAt());
        }
        return new Resolved(key, Resolved.ConfigStatus.SET, eff.definition(), Problems.none(), entry.updatedAt());
    }

    /// The key of the entry `d` names for the ingestion with this code (Go
    /// `ConfigKeyOf`); empty while its settings are inline.
    public static Optional<String> keyOf(Definition d, String code) {
        return d.source() instanceof Source.Configured c ? Optional.of(c.config().keyFor(code)) : Optional.empty();
    }

    private record Effective(Definition definition, Problems problems) {
    }

    private record EntrySettings(String targetUrl, ObjectNode settings, List<Problems.FieldError> problems) {
    }

    private static Problems.FieldError invalid(String field, String message) {
        return new Problems.FieldError(field, Problems.Code.INVALID, message);
    }

    /// Splits an entry's value into the delivery URL it may carry and the
    /// kind's settings, with what is wrong with the shape of the value.
    private static EntrySettings entrySettings(ConfigEntry entry) {
        List<Problems.FieldError> p = new ArrayList<>();
        if (entry.secret()) {
            p.add(invalid("config", "the entry is a secret value; an ingestion's settings are a PLAIN entry holding a JSON object"));
            return new EntrySettings("", null, p);
        }
        int depth = depthOf(entry.value());
        JsonNode root = null;
        if (depth >= 0 && depth <= GO_MAX_DEPTH) {
            try {
                root = ENTRY_READER.readTree(entry.value());
            } catch (JacksonException e) {
                root = null;
            }
        }
        if (root == null || !root.isObject()) {
            p.add(invalid("config", "must be a JSON object: the kind's settings, and optionally targetUrl"));
            return new EntrySettings("", null, p);
        }
        ObjectNode settings = (ObjectNode) wellFormed(root);
        String targetUrl = "";
        if (settings.has("targetUrl")) {
            JsonNode t = settings.get("targetUrl");
            if (t.isString()) {
                targetUrl = t.asString();
            } else if (!t.isNull()) {
                p.add(invalid("config.targetUrl", "must be text: the delivery URL"));
            }
            settings.remove("targetUrl");
        }
        for (String name : List.of("kind", "config")) {
            if (settings.has(name)) p.add(invalid("config." + name, "is not a setting: the definition names the kind and the entry"));
        }
        return new EntrySettings(targetUrl, settings, p);
    }

    /// `v` with every lone surrogate of its text (an escape such as `\ud800`,
    /// which JSON allows) replaced by U+FFFD, as `encoding/json` reads it.
    static JsonNode wellFormed(JsonNode v) {
        var nodes = tools.jackson.databind.node.JsonNodeFactory.instance;
        if (v.isString()) {
            String t = v.asString();
            String w = wellFormed(t);
            return w.equals(t) ? v : nodes.stringNode(w);
        }
        if (v.isArray()) {
            var out = nodes.arrayNode();
            for (JsonNode item : v) out.add(wellFormed(item));
            return out;
        }
        if (v.isObject()) {
            ObjectNode out = nodes.objectNode();
            for (var e : v.properties()) out.set(wellFormed(e.getKey()), wellFormed(e.getValue()));
            return out;
        }
        return v;
    }

    private static String wellFormed(String s) {
        StringBuilder b = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean lone = Character.isHighSurrogate(c) ? i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))
                    : Character.isLowSurrogate(c) && (i == 0 || !Character.isHighSurrogate(s.charAt(i - 1)));
            if (lone && b == null) b = new StringBuilder(s.substring(0, i));
            if (b != null) b.append(lone ? '\uFFFD' : c);
        }
        return b == null ? s : b.toString();
    }

    /// The deepest nesting of a JSON text, `-1` when it does not read as JSON
    /// tokens; reading stops past [#GO_MAX_DEPTH].
    static int depthOf(String text) {
        try (JsonParser p = IngestionFile.DEEP.createParser(tools.jackson.core.ObjectReadContext.empty(), text)) {
            int depth = 0;
            int max = 0;
            JsonToken t;
            while ((t = p.nextToken()) != null) {
                if (t == JsonToken.START_OBJECT || t == JsonToken.START_ARRAY) {
                    max = Math.max(max, ++depth);
                    if (max > GO_MAX_DEPTH) return max;
                } else if (t == JsonToken.END_OBJECT || t == JsonToken.END_ARRAY) {
                    depth--;
                }
            }
            return max;
        } catch (JacksonException e) {
            return -1;
        }
    }

    /// Why a value does not read as the kind's settings, without quoting it
    /// (Go `settingsProblem`): a problem is shown to every viewer of the
    /// ingestion, who may not read the entry. A wrong type is told as the field
    /// and the type it wants, an unknown field by its name; anything else
    /// generically.
    static String settingsProblem(DefinitionCodec.Failure f) {
        if (f.typeField != null && !f.typeField.isEmpty()) {
            return "settings." + f.typeField + " must be of type " + f.goType;
        }
        String m = f.getMessage();
        int at = m.indexOf("json: unknown field ");
        if (at >= 0) return "settings has an unknown field " + m.substring(at + "json: unknown field ".length());
        return "the settings do not fit the kind: a field has the wrong type or shape";
    }

    /// `def` with the entry's settings in its source, and its delivery URL
    /// when the definition gives none.
    private static Effective effective(Definition def, Source.Configured c, ConfigEntry entry) {
        if (!entry.secret() && depthOf(entry.value()) > SHALLOW_DEPTH) return GoYaml.onDeepStack(() -> effectiveOf(def, c, entry));
        return effectiveOf(def, c, entry);
    }

    private static Effective effectiveOf(Definition def, Source.Configured c, ConfigEntry entry) {
        EntrySettings es = entrySettings(entry);
        if (!es.problems().isEmpty()) return new Effective(def, new Problems(es.problems()));
        return effective(def, c, es);
    }

    private static Effective effective(Definition def, Source.Configured c, EntrySettings es) {
        Source src;
        try {
            src = switch (c.base()) {
                case CUSTOM -> DefinitionCodec.entryCustom(c.type(), es.settings());
                case HTTP, SFTP, S3, SQS, RABBITMQ, DATABASE_POLL, API_POLL -> DefinitionCodec.entrySource(c.base(), es.settings());
            };
        } catch (DefinitionCodec.Failure f) {
            // An extension's settings are Go's any: only a number beyond a double fails, in encoding/json's words.
            String message = c.base() == BuiltInKind.CUSTOM ? f.getMessage() : settingsProblem(f);
            return new Effective(def, new Problems(List.of(invalid("config", message))));
        }
        Target t = def.target();
        List<Problems.FieldError> p = new ArrayList<>();
        if (t.isEvent()) {
            // An event has no delivery URL: the entry's does not apply.
        } else if (!t.targetUrl().isEmpty() && !es.targetUrl().isEmpty()) {
            p.add(invalid("target.targetUrl", "is given in the definition and in the config entry: give the delivery URL in one of them"));
        } else if (t.targetUrl().isEmpty() && es.targetUrl().isEmpty()) {
            p.add(invalid("target.targetUrl", "is required: give the delivery URL in the definition or as targetUrl in the config entry"));
        } else if (t.targetUrl().isEmpty()) {
            t = new Target(t.kind(), t.code(), es.targetUrl(), t.pool(), t.connection(), t.serviceAccount(), t.mode(),
                    t.batchSize(), t.dataOnly(), t.wrapNonJson());
        }
        Definition eff = new Definition(def.name(), def.keepFailedPayloads(), src, def.split(), t);
        p.addAll(eff.validate().errors());
        return new Effective(eff, new Problems(p));
    }

    /// The text an entry is stored as: Go's `json.Marshal` of the value held as
    /// a `map[string]any` (every object's keys in Go's order, every number a
    /// float64, HTML characters escaped), so Go and this port store the same
    /// bytes for the same value.
    public static String marshalValue(ObjectNode value) {
        return GoJson.write(goAny(value));
    }

    private static JsonNode goAny(JsonNode v) {
        if (v.isObject()) {
            List<String> keys = new ArrayList<>(v.propertyNames());
            keys.sort(SettingValue.GO_KEY_ORDER);
            ObjectNode out = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            for (String k : keys) out.set(k, goAny(v.get(k)));
            return out;
        }
        if (v.isArray()) {
            var out = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            for (JsonNode item : v) out.add(goAny(item));
            return out;
        }
        if (v.isNumber()) return tools.jackson.databind.node.JsonNodeFactory.instance.numberNode(v.doubleValue());
        return v;
    }

    /// The value an entry holds, for the caller who may read it: its text read
    /// as Go reads it into a `map[string]any`; empty when it is not a JSON object,
    /// and when it is nested deeper than the answer's writer goes (such an
    /// entry is always invalid, and its problem says why).
    public static Optional<ObjectNode> valueOf(ConfigEntry entry) {
        if (entry.secret()) return Optional.empty();
        int depth = depthOf(entry.value());
        if (depth < 0 || depth > SHALLOW_DEPTH) return Optional.empty();
        try {
            JsonNode root = ENTRY_READER.readTree(entry.value());
            if (root == null || !root.isObject()) return Optional.empty();
            return Optional.of((ObjectNode) goAny(root));
        } catch (JacksonException e) {
            return Optional.empty();
        }
    }

    /// The problems of an entry in one line, for a message (Go `DescribeProblems`).
    public static String describeProblems(Problems p) {
        return GoText.trimSpace(p.toString());
    }

    // ── reads ──────────────────────────────────────────────────────────────

    /// Reads the entry `def`'s source names for the ingestion of this
    /// application (by code), client and code, and applies it (Go `Resolve`).
    /// Settings inline: nothing is read.
    public Resolved resolve(String applicationCode, String clientId, String code, Definition def) {
        if (!(def.source() instanceof Source.Configured c)) return Resolved.inline(def);
        return apply(def, code, entry(applicationCode, clientId, c.config().keyFor(code)).orElse(null));
    }

    /// The entry of `key` for the application at the client; empty when there is none.
    public Optional<ConfigEntry> entry(String applicationCode, String clientId, String key) {
        return dsl.select(C.VALUE_TYPE, C.VALUE, C.UPDATED_AT).from(C)
                .where(C.APPLICATION_CODE.eq(applicationCode).and(C.SECTION.eq(SECTION)).and(C.SCOPE.eq("CLIENT"))
                        .and(C.CLIENT_ID.eq(clientId)).and(C.PROPERTY.eq(key)))
                .fetchOptional()
                .map(r -> entryOf(r.value1(), r.value2(), r.value3()));
    }

    private static ConfigEntry entryOf(String valueType, String value, OffsetDateTime updatedAt) {
        return "PLAIN".equals(valueType) ? ConfigEntry.plain(value, updatedAt.toInstant()) : ConfigEntry.secretRow(updatedAt.toInstant());
    }

    /// Those of `names` that have no value for the application at the client,
    /// in name order, each once (Go `MissingSecrets`). It looks where the
    /// runtime's fetch of a bound secret looks: `SECRET` values of the
    /// application's [SecretSlots#SECRETS_SECTION] at the client, no global
    /// fallback, so a name reported present is one the runtime can fetch.
    public List<String> missingSecrets(String applicationCode, String clientId, Collection<String> names) {
        if (names.isEmpty()) return List.of();
        List<String> present = dsl.select(C.PROPERTY).from(C)
                .where(C.APPLICATION_CODE.eq(applicationCode).and(C.SECTION.eq(SecretSlots.SECRETS_SECTION))
                        .and(C.SCOPE.eq("CLIENT")).and(C.CLIENT_ID.eq(clientId)).and(C.VALUE_TYPE.eq("SECRET"))
                        .and(C.PROPERTY.in(names)))
                .fetch(C.PROPERTY);
        TreeSet<String> missing = new TreeSet<>(SettingValue.GO_KEY_ORDER);
        for (String n : names) {
            if (!present.contains(n)) missing.add(n);
        }
        return List.copyOf(missing);
    }

    /// The ingestions of the application and client whose live or latest saved
    /// version names the entry of `key` (by that key, or as `config: true` with
    /// the ingestion's own code), in id order (Go `NamingConfig`). The string
    /// `"true"` is a key, not `config: true`.
    public List<Ingestion> namingConfig(String applicationId, String clientId, String key) {
        List<String> ids = dsl.resultQuery("""
                        SELECT DISTINCT i.id FROM ing_ingestions i
                        JOIN ing_versions v ON v.ingestion_id = i.id AND (v.version = i.version OR v.version = i.latest_version)
                        WHERE i.application_id = ? AND i.client_id = ?
                          AND ((jsonb_typeof(v.definition->'source'->'config') = 'string' AND v.definition->'source'->>'config' = ?)
                            OR (v.definition->'source'->'config' = 'true'::jsonb AND i.code = ?))
                        ORDER BY i.id""", applicationId, clientId, key, key)
                .fetch(0, String.class);
        List<Ingestion> out = new ArrayList<>();
        for (String id : ids) repo.findById(id).ifPresent(out::add);
        return out;
    }

    /// The definition of an ingestion that names an entry, and the key.
    public record Named(Definition definition, String key) {
    }

    /// What the entry endpoints act on (Go `ConfigNamed`): the live version's
    /// definition when it names an entry (what runs), otherwise the latest saved
    /// version's (a draft that will); empty when neither does.
    public Optional<Named> configNamed(Ingestion i) {
        Optional<String> live = keyOf(i.definition(), i.code());
        if (live.isPresent()) return Optional.of(new Named(i.definition(), live.get()));
        if (i.latestVersion() > i.version()) {
            Optional<IngestionVersion> v = repo.findVersion(i.id(), i.latestVersion());
            if (v.isPresent()) {
                Optional<String> k = keyOf(v.get().definition(), i.code());
                if (k.isPresent()) return Optional.of(new Named(v.get().definition(), k.get()));
            }
        }
        return Optional.empty();
    }

    /// An ingestion a poll lists, with its application's code.
    public record Listed(Ingestion ingestion, String applicationCode) {
    }

    private record Coordinate(String application, String client, String key) {
    }

    /// The ingestions of a poll with their settings resolved, with one read of
    /// the entries (Go `resolveListed`): one that names an entry is given its
    /// effective definition, and is left out while the entry is missing or
    /// invalid. A runtime never sees a reference. For the runtime API.
    public List<Listed> resolveListed(List<Listed> items) {
        return resolveListed(dsl, items);
    }

    /// [#resolveListed(List)] read through `t`: the poll reads the entries in
    /// its own transaction, as Go's does, so what it lists and leases is what
    /// one snapshot of the entries says.
    public List<Listed> resolveListed(DSLContext t, List<Listed> items) {
        if (items.stream().noneMatch(l -> l.ingestion().definition().source() instanceof Source.Configured)) return items;
        Map<Coordinate, ConfigEntry> entries = new HashMap<>();
        for (var r : t.select(C.APPLICATION_CODE, C.CLIENT_ID, C.PROPERTY, C.VALUE_TYPE, C.VALUE, C.UPDATED_AT).from(C)
                .where(C.SECTION.eq(SECTION).and(C.SCOPE.eq("CLIENT")).and(C.CLIENT_ID.isNotNull())).fetch()) {
            entries.put(new Coordinate(r.value1(), r.value2(), r.value3()), entryOf(r.value4(), r.value5(), r.value6()));
        }
        List<Listed> out = new ArrayList<>();
        for (Listed l : items) {
            Ingestion i = l.ingestion();
            if (!(i.definition().source() instanceof Source.Configured c)) {
                out.add(l);
                continue;
            }
            String key = c.config().keyFor(i.code());
            Resolved res = apply(i.definition(), i.code(), entries.get(new Coordinate(l.applicationCode(), i.clientId(), key)));
            if (!res.runnable()) {
                LOG.atDebug().setMessage("ingestion not listed: its config entry is not usable")
                        .addKeyValue("ingestion_id", i.id()).addKeyValue("key", key).addKeyValue("status", res.status()).log();
                continue;
            }
            out.add(new Listed(new Ingestion(i.id(), i.applicationId(), i.clientId(), i.code(), i.active(), i.version(),
                    i.latestVersion(), res.definition(), i.managedBy(), i.createdAt(), i.updatedAt(), i.origin(), i.pending()),
                    l.applicationCode()));
        }
        return out;
    }
}
