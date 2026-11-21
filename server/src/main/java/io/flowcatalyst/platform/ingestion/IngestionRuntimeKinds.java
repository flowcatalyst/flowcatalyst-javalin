package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.LogThrottle;
import io.flowcatalyst.platform.shared.json.Json;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record2;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

import static io.flowcatalyst.db.generated.Tables.ING_KIND_REQUIREMENTS;
import static io.flowcatalyst.db.generated.Tables.ING_RUNTIMES;

/// What the live runtimes say about source kinds (`docs/spec/ingestion.md`
/// §8.6), read from `ing_runtimes` and `ing_kind_requirements`; the poll
/// ([IngestionRuntimeRepository#poll]) writes both, the requirements through
/// [#rememberRequirements].
///
/// A runtime is live when it polled within one lease and has not said goodbye
/// since; the lease is `FC_INGESTION_LEASE_SECONDS` ([IngestionRuntimeSettings],
/// [#DEFAULT_LEASE] when not given). A row whose `kinds` do not read is skipped
/// and logged: one runtime's bad report must not hide the others.
public final class IngestionRuntimeKinds implements IngestionAuthoring.KindRequirements {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionRuntimeKinds.class);
    private static final LogThrottle UNREADABLE = new LogThrottle(Duration.ofMinutes(1));

    /// How long a runtime counts as live after its last poll (Go `DefaultLease`).
    public static final Duration DEFAULT_LEASE = IngestionRuntime.DEFAULT_LEASE;

    private final DSLContext dsl;
    private final Duration lease;
    private final Clock clock;

    public IngestionRuntimeKinds(DataSource dataSource, Duration lease, Clock clock) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
        this.lease = lease == null || lease.isNegative() || lease.isZero() ? DEFAULT_LEASE : lease;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public IngestionRuntimeKinds(DataSource dataSource) {
        this(dataSource, DEFAULT_LEASE, Clock.systemUTC());
    }

    /// One live runtime's report: the kinds it listed and the built-in kinds it
    /// declared (`null` when it declared none).
    private record Report(List<RuntimeKind> kinds, List<String> builtin) {
    }

    /// The live runtimes' reports, in runtime id order; a report that does not
    /// read is left out.
    private List<Report> liveReports() {
        var since = clock.instant().minus(lease).atOffset(ZoneOffset.UTC);
        List<Report> out = new ArrayList<>();
        for (Record2<JSONB, JSONB> row : dsl.select(ING_RUNTIMES.KINDS, ING_RUNTIMES.BUILTIN_KINDS)
                .from(ING_RUNTIMES)
                .where(ING_RUNTIMES.LAST_SEEN_AT.ge(since)
                        .and(ING_RUNTIMES.LEFT_AT.isNull().or(ING_RUNTIMES.LEFT_AT.lt(ING_RUNTIMES.LAST_SEEN_AT))))
                .orderBy(ING_RUNTIMES.RUNTIME_ID)
                .fetch()) {
            try {
                out.add(new Report(readKinds(row.value1()), readBuiltin(row.value2())));
            } catch (Unreadable e) {
                var held = UNREADABLE.admit();
                if (held.isPresent()) {
                    LOG.atWarn().setMessage("ingestion runtime reported kinds that do not parse")
                            .addKeyValue("reason", e.getMessage()).addKeyValue("count", held.getAsLong() + 1).log();
                }
            }
        }
        return out;
    }

    /// The lease these reads count a runtime as live for.
    public Duration lease() {
        return lease;
    }

    /// Records, for each extension kind the runtime reported, the permission
    /// it declared (`""` for none), Go `rememberRequirements`:
    /// [#requiredPermission] falls back to it while no runtime that reports the
    /// kind is live. Built-in kinds, unnamed kinds and a kind named twice are
    /// recorded once or not at all. Through `t`, the poll's transaction.
    static void rememberRequirements(DSLContext t, String runtimeId, List<RuntimeKind> reported, java.time.OffsetDateTime now) {
        var R = ING_KIND_REQUIREMENTS;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (RuntimeKind k : reported) {
            if (k.kind().isEmpty() || BuiltInKind.isBuiltIn(k.kind()) || !seen.add(k.kind())) continue;
            t.insertInto(R).set(R.KIND, k.kind()).set(R.REQUIRED_PERMISSION, k.requiredPermission())
                    .set(R.RUNTIME_ID, runtimeId).set(R.UPDATED_AT, now)
                    .onConflict(R.KIND).doUpdate()
                    .set(R.REQUIRED_PERMISSION, DSL.excluded(R.REQUIRED_PERMISSION))
                    .set(R.RUNTIME_ID, DSL.excluded(R.RUNTIME_ID))
                    .set(R.UPDATED_AT, DSL.excluded(R.UPDATED_AT))
                    .execute();
        }
    }

    /// What one `ing_runtimes` row says its runtime carries (Go `decodeCarried`).
    static List<String> decodeCarried(JSONB kinds, JSONB builtin) throws Unreadable {
        return SourceKinds.carriedKinds(readKinds(kinds), readBuiltin(builtin));
    }

    /// The kinds the live runtimes report, one entry per kind: the first
    /// runtime's description and settings win, a required permission from any
    /// runtime is kept, and a kind with a built-in requirement (camel-route)
    /// carries it whatever was reported.
    public List<RuntimeKind> liveKinds() {
        Map<String, RuntimeKind> out = new LinkedHashMap<>();
        for (Report r : liveReports()) {
            for (RuntimeKind k : r.kinds()) {
                if (k.kind().isEmpty()) continue;
                RuntimeKind seen = out.get(k.kind());
                if (seen == null) {
                    out.put(k.kind(), k);
                } else if (seen.requiredPermission().isEmpty()) {
                    out.put(k.kind(), new RuntimeKind(seen.kind(), seen.description(), k.requiredPermission(), seen.settings()));
                }
            }
        }
        return out.values().stream()
                .map(k -> SourceKinds.builtInRequirement(k.kind())
                        .map(perm -> new RuntimeKind(k.kind(), k.description(), perm, k.settings()))
                        .orElse(k))
                .toList();
    }

    /// The permission an ingestion of the extension kind `kind` needs, `""`
    /// for none: the built-in requirement, else what a live runtime reports,
    /// else what the last runtime to report the kind declared, so that a kind
    /// does not open up while every runtime that reports it is down.
    @Override
    public String requiredPermission(String kind) {
        Optional<String> builtIn = SourceKinds.builtInRequirement(kind);
        if (builtIn.isPresent()) return builtIn.get();
        for (RuntimeKind k : liveKinds()) {
            if (k.kind().equals(kind) && !k.requiredPermission().isEmpty()) return k.requiredPermission();
        }
        return dsl.select(ING_KIND_REQUIREMENTS.REQUIRED_PERMISSION).from(ING_KIND_REQUIREMENTS)
                .where(ING_KIND_REQUIREMENTS.KIND.eq(kind))
                .fetchOptional(ING_KIND_REQUIREMENTS.REQUIRED_PERMISSION)
                .orElse("");
    }

    /// What the live runtimes say of the extension kind `kind`'s settings (Go
    /// `SchemaOf`): the field list of the runtime whose report of the kind
    /// [#liveKinds] keeps, when it is one; unchecked while no live runtime
    /// reports the kind with fields. A built-in kind needs none: its
    /// definition, strictly read and validated, is its schema.
    public SettingsCheck.KindSchema schemaOf(String kind) {
        for (RuntimeKind k : liveKinds()) {
            if (!k.kind().equals(kind)) continue;
            var fields = SettingField.parse(k.settings());
            if (fields.isPresent()) return new SettingsCheck.KindSchema(fields.get(), true);
        }
        return SettingsCheck.KindSchema.unchecked();
    }

    /// The secrets a source needs set (Go `SecretNamesOf`): [SecretSlots#secretNames],
    /// except that for an extension kind a live runtime reports, only the
    /// settings its schema types `SECRET` name one (a URL or a user name is no
    /// secret). This says which secrets an ingestion needs and whether they are
    /// set; the authorship check keeps [SecretSlots#secretNames], which can
    /// only count too many, and that cautious count stands while no runtime
    /// reports the kind.
    public List<String> secretNamesOf(Source src) {
        if (!(src instanceof Source.Custom c)) return SecretSlots.secretNames(src);
        SettingsCheck.KindSchema schema = schemaOf(c.type());
        if (!schema.checked()) return SecretSlots.secretNames(src);
        List<String> names = new ArrayList<>();
        for (SecretSlots.Slot slot : SecretSlots.customSlots(schema.fields(), c.settings())) {
            if (!slot.name().isEmpty()) names.add(slot.name());
        }
        return List.copyOf(names);
    }

    /// Whether some live runtime carries each kind ([SourceKinds#carriedKinds]):
    /// false is "no runtime carries this kind", which is not a failure of the
    /// ingestion, only of there being nobody to run it yet.
    public Predicate<String> anyLiveRuntimeCarries() {
        List<String> carried = new ArrayList<>();
        for (Report r : liveReports()) carried.addAll(SourceKinds.carriedKinds(r.kinds(), r.builtin()));
        return carried::contains;
    }

    static final class Unreadable extends Exception {
        Unreadable(String message) {
            super(message, null, false, false);
        }
    }

    /// `ing_runtimes.kinds` as `encoding/json` reads it into `[]RuntimeKind`:
    /// an array of objects whose text fields are text (a missing one is `""`),
    /// keys matched ignoring case, anything else ignored. `null` is no kinds.
    static List<RuntimeKind> readKinds(JSONB column) throws Unreadable {
        return readKinds(tree(column));
    }

    /// The `kinds` of a poll, read as the stored column is ([#readKinds]); empty
    /// when they do not read so.
    public static Optional<List<RuntimeKind>> readReported(JsonNode kinds) {
        try {
            return Optional.of(readKinds(kinds));
        } catch (Unreadable e) {
            return Optional.empty();
        }
    }

    private static List<RuntimeKind> readKinds(JsonNode root) throws Unreadable {
        if (root == null || root.isNull()) return List.of();
        if (!root.isArray()) throw new Unreadable("kinds: not an array");
        List<RuntimeKind> out = new ArrayList<>();
        for (JsonNode item : root) {
            if (item.isNull()) {
                out.add(RuntimeKind.named(""));
                continue;
            }
            if (!item.isObject()) throw new Unreadable("kinds: an item is not an object");
            Map<String, JsonNode> fields = new HashMap<>();
            for (var e : item.properties()) {
                String key = GoText.toLower(e.getKey());
                fields.put(key, e.getValue()); // the last of two spellings wins, as encoding/json's does
            }
            out.add(new RuntimeKind(text(fields.get("kind")), text(fields.get("description")),
                    text(fields.get("requiredpermission")), fields.get("settings")));
        }
        return out;
    }

    /// `ing_runtimes.builtin_kinds`: `null` for SQL or JSON null (declared
    /// none), a list otherwise.
    static List<String> readBuiltin(JSONB column) throws Unreadable {
        if (column == null) return null;
        JsonNode root = tree(column);
        if (root == null || root.isNull()) return null;
        if (!root.isArray()) throw new Unreadable("builtin kinds: not an array");
        List<String> out = new ArrayList<>();
        for (JsonNode item : root) {
            if (item.isNull()) {
                out.add("");
                continue;
            }
            if (!item.isString()) throw new Unreadable("builtin kinds: an item is not text");
            out.add(item.asString());
        }
        return out;
    }

    private static JsonNode tree(JSONB column) throws Unreadable {
        if (column == null || column.data() == null) return null;
        try {
            return Json.MAPPER.readTree(column.data());
        } catch (JacksonException e) {
            throw new Unreadable("not JSON");
        }
    }

    private static String text(JsonNode v) throws Unreadable {
        if (v == null || v.isNull()) return "";
        if (!v.isString()) throw new Unreadable("kinds: a text field is not text");
        return v.asString();
    }
}
