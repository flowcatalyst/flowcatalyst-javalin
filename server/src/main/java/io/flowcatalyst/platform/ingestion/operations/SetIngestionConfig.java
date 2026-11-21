package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.BuiltInKind;
import io.flowcatalyst.platform.ingestion.ConfigEntries;
import io.flowcatalyst.platform.ingestion.ConfigEntry;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionAuthoring;
import io.flowcatalyst.platform.ingestion.Problems;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.SecretSlots;
import io.flowcatalyst.platform.ingestion.SecretSteering;
import io.flowcatalyst.platform.ingestion.SettingValue;
import io.flowcatalyst.platform.ingestion.SettingsCheck;
import io.flowcatalyst.platform.ingestion.Source;
import io.flowcatalyst.platform.ingestion.operations.IngestionEvents.IngestionConfigSet;
import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.ConfigValueType;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository;
import io.flowcatalyst.platform.platformconfig.operations.PlatformConfigEvents.PropertySet;
import io.flowcatalyst.platform.platformconfig.operations.SetProperty;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.SyncSave;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/// Writes the config entry the ingestion names and emits [IngestionConfigSet]
/// on the ingestion (`docs/spec/ingestion.md` §11.6; Go `SetIngestionConfig`).
///
/// The entry is shared by every ingestion of the application and client whose
/// live or latest saved version names its key, so the new value must suit each
/// of them: for each, the effective definition under the new value validates,
/// its delivery URL resolves, an extension kind's settings pass the fields a
/// live runtime reports for the kind, and the caller may save it over what is
/// live under the old value ([IngestionAuthoring#checkAuthor]: the kind's
/// permission, the runtime identity, bind-secrets where it points secrets
/// somewhere new). Nothing is written unless all of them pass. The entry is
/// written through the platform config repository in the same unit of work
/// (not through [SetProperty], which refuses its section), and is not a
/// version of any ingestion.
///
/// The values of the secrets the entry names may be written in the same unit
/// of work (the command's `secrets` and `secretFields`): `SECRET` values of the
/// application's `secrets` section at the ingestion's client, each through
/// [SetProperty#validSecretValue] for that row (the mask and empty refused, an
/// external reference held to the allow-list for the ingestion's application
/// and client), stored encrypted. A secret the write gives a value is the
/// author's own and needs no bind-secrets, unless it already has a value that
/// no ingestion of the entry binds now. No refusal, event, audit row or log
/// line holds a value.
public final class SetIngestionConfig {

    private SetIngestionConfig() {
    }

    private static final String INVALID = "INGESTION_CONFIG_INVALID";

    public static Operation<SetConfigCommand, IngestionConfigSet> of(IngestionServices s) {
        return Operation.<SetConfigCommand, IngestionConfigSet>named("SetIngestionConfig")
                .validate(cmd -> {
                    Access.requireId(cmd.id());
                    if (cmd.value() == null) {
                        throw UseCaseException.validation(INVALID, "value is required: a JSON object of the kind's settings");
                    }
                    // The refusals name the secret, never its value.
                    for (var e : cmd.secrets().entrySet()) {
                        if (!SecretSlots.validSecretName(e.getKey())) {
                            throw UseCaseException.validation(INVALID,
                                    "secrets: " + e.getKey() + " is not a secret name (lowercase letters, digits and '-')");
                        }
                        precheck("secrets: " + e.getKey(), e.getValue(), s);
                    }
                    for (var e : cmd.secretFields().entrySet()) {
                        if (!SecretSlots.validSecretPath(e.getKey())) {
                            throw UseCaseException.validation(INVALID, "secretFields: " + e.getKey()
                                    + " is not the path of a setting, such as password or auth.clientSecret");
                        }
                        precheck("secretFields: " + e.getKey(), e.getValue(), s);
                    }
                })
                // Reach, the kind's permission and the bind-secrets rule need the
                // ingestions the entry serves: execute. The coarse update permission is the route's.
                .authorize(Operation.Authorize.publicAccess())
                .execute((cmd, ec) -> {
                    Loaded l = loadConfigured(s, cmd.id());
                    Access.Identity who = l.who();
                    String key = l.named().key();
                    Optional<ConfigEntry> old = s.configs().entry(who.application(), who.clientId(), key);
                    // A secret reference is held to the allow-list for this ingestion's own application and client.
                    for (var e : cmd.secrets().entrySet()) {
                        checkWrite("secrets: " + e.getKey(), e.getValue(), secretRow(who, e.getKey()), s);
                    }
                    for (var e : cmd.secretFields().entrySet()) {
                        checkWrite("secretFields: " + e.getKey(), e.getValue(), secretRow(who, e.getKey()), s);
                    }
                    boolean plain = l.named().definition().source() instanceof Source.Configured c && c.base() == BuiltInKind.CUSTOM;
                    Bound bound = bindSecretFields(cmd, old.orElse(null), key, plain);
                    String raw = ConfigEntries.marshalValue(bound.value());
                    ConfigEntry next = ConfigEntry.plain(raw, s.clock().instant());

                    List<Ingestion> affected = new ArrayList<>(s.configs().namingConfig(l.ingestion().applicationId(),
                            l.ingestion().clientId(), key));
                    if (affected.stream().noneMatch(a -> a.id().equals(l.ingestion().id()))) affected.add(l.ingestion());
                    Judged judged = judgeEntry(s, who, key, affected, old.orElse(null), next, bound.secrets());

                    PlatformConfigRepository configs = s.platformConfig().configs();
                    ConfigCoordinate at = ConfigCoordinate.of(who.application(), ConfigEntries.SECTION, key, who.clientId());
                    PlatformConfig c = configs.findByCoordinate(at)
                            .map(existing -> existing.set(raw, ConfigValueType.PLAIN, existing.description()))
                            .orElseGet(() -> PlatformConfig.create(at, raw));

                    List<String> settings = new ArrayList<>(bound.value().propertyNames());
                    settings.sort(SettingValue.GO_KEY_ORDER);
                    List<String> secretsSet = new ArrayList<>(bound.secrets().keySet());
                    IngestionConfigSet event = IngestionConfigSet.of(ec, l.ingestion(), key, settings, secretsSet,
                            judged.codes(), judged.warnings());
                    if (bound.secrets().isEmpty()) return Plan.save(c, configs, event);
                    if (!configs.storesSecrets()) {
                        throw UseCaseException.validation("ENCRYPTION_NOT_CONFIGURED",
                                "a SECRET value cannot be stored: no encryption key is configured (FLOWCATALYST_APP_KEY)");
                    }
                    // The entry and its secrets are one change: one transaction, a row event for
                    // each config row written (names, never values), the ingestion's event as the rollup.
                    List<SyncSave<PlatformConfig>> saves = new ArrayList<>();
                    saves.add(new SyncSave<>(c, PropertySet.of(ec, c)));
                    for (String name : secretsSet) {
                        String value = bound.secrets().get(name);
                        ConfigCoordinate sat = secretRow(who, name);
                        PlatformConfig sc = configs.findByCoordinate(sat)
                                .map(existing -> existing.set(value, ConfigValueType.SECRET, existing.description()))
                                .orElseGet(() -> PlatformConfig.create(sat, value).set(value, ConfigValueType.SECRET, null));
                        saves.add(new SyncSave<>(sc, PropertySet.of(ec, sc)));
                    }
                    return Plan.sync(configs, saves, List.of(), event);
                });
    }

    /// The row a secret of the ingestion's client is written to.
    private static ConfigCoordinate secretRow(Access.Identity who, String name) {
        return ConfigCoordinate.of(who.application(), SecretSlots.SECRETS_SECTION, name, who.clientId());
    }

    /// The checks of a secret's value that need no row (Go `ValidSecretShape`, `PrecheckWrite`).
    private static void precheck(String which, String value, IngestionServices s) {
        try {
            SetProperty.validSecretShape(value);
            s.platformConfig().secretReferences().precheckWrite(value);
        } catch (UseCaseException e) {
            throw secretValueRefused(which, e);
        }
    }

    /// Every check of a secret's value before it is written to `row`.
    private static void checkWrite(String which, String value, ConfigCoordinate row, IngestionServices s) {
        try {
            SetProperty.validSecretValue(value, row, s.platformConfig().secretReferences());
        } catch (UseCaseException e) {
            throw secretValueRefused(which, e);
        }
    }

    /// Says which secret a refused value is about, with the refusal's code; the
    /// refusal itself never holds the value.
    private static UseCaseException secretValueRefused(String which, UseCaseException e) {
        return UseCaseException.validation(e.error().code(), which + ": " + e.error().message());
    }

    /// The ingestion an entry is written through, the key its source names and its identity.
    record Loaded(Ingestion ingestion, ConfigEntries.Named named, Access.Identity who) {
    }

    /// The ingestion the caller writes an entry through, which the caller
    /// reaches, and the entry its source names (the live version's, else the
    /// latest saved one's): 400 `INGESTION_CONFIG_NOT_NAMED` while its settings
    /// are inline. A set-owned ingestion is not refused: the entry is the
    /// environment's part of it, not the set's.
    static Loaded loadConfigured(IngestionServices s, String id) {
        Ingestion i = Access.load(s.repo(), id);
        ConfigEntries.Named named = s.configs().configNamed(i).orElseThrow(() -> UseCaseException.validation(
                "INGESTION_CONFIG_NOT_NAMED", "the ingestion's source holds its settings inline; name an entry with source.config first"));
        return new Loaded(i, named, Access.identityOf(s, i));
    }

    /// The value to write and the secrets, by name, to write beside it.
    record Bound(ObjectNode value, Map<String, String> secrets) {
    }

    /// Resolves the command's `secretFields` into names (Go `bindSecretFields`):
    /// for each path, in path order, the secret's name is the one the value
    /// gives there, else the one the entry has now, else one derived from the
    /// key and the path; the name is written into a copy of the value (plain
    /// text for an extension kind, a reference for a built-in one) and the
    /// value under it added to the secrets.
    static Bound bindSecretFields(SetConfigCommand cmd, ConfigEntry old, String key, boolean plain) {
        if (cmd.secretFields().isEmpty()) return new Bound(cmd.value(), new TreeMap<>(cmd.secrets()));
        ObjectNode value = cmd.value().deepCopy();
        JsonNode current = null;
        if (old != null && !old.secret()) {
            try {
                current = Json.MAPPER.readTree(old.value());
            } catch (JacksonException e) {
                current = null;
            }
        }
        Map<String, String> secrets = new TreeMap<>(cmd.secrets());
        List<String> paths = new ArrayList<>(cmd.secretFields().keySet());
        paths.sort(SettingValue.GO_KEY_ORDER);
        for (String path : paths) {
            String name = switch (SecretSlots.secretNameFor(value, current, key, path)) {
                case Result.Ok<String, SecretSlots.NoName>(String n) -> n;
                case Result.Err<String, SecretSlots.NoName>(SecretSlots.NoName why) ->
                        throw UseCaseException.validation(INVALID, "secretFields: " + path + ": " + why.message());
            };
            String given = cmd.secretFields().get(path);
            String prev = secrets.get(name);
            if (prev != null && !prev.equals(given)) {
                throw UseCaseException.validation(INVALID, "secrets: " + name + " is given two different values");
            }
            value = SecretSlots.bindSecretName(value, path, name, plain);
            secrets.put(name, given);
        }
        return new Bound(value, secrets);
    }

    /// What [#judgeEntry] found out about a new value.
    record Judged(List<String> codes, List<String> warnings) {
    }

    /// Holds the new value against every ingestion that names the entry (the
    /// live and the latest saved version of each that does, Go `judgeEntry`):
    /// the effective definition must validate, pass the kind's fields and
    /// resolve its delivery URL, and the caller may save it over the live one
    /// under the old value. The problems of all of them are refused together,
    /// each naming its ingestion; any other refusal names the ingestion it is
    /// about.
    ///
    /// `secrets` are the values the write supplies, by name: each must be a
    /// name the new value binds. The bind-secrets rule treats a supplied name
    /// as the author's own, unless it already has a value which no ingestion
    /// of the entry binds now.
    static Judged judgeEntry(IngestionServices s, Access.Identity who, String key, List<Ingestion> affected, ConfigEntry old,
                             ConfigEntry next, Map<String, String> secrets) {
        List<Problems.FieldError> problems = new ArrayList<>();
        Set<String> warned = new HashSet<>();
        List<String> warnings = new ArrayList<>();
        List<String> bound = new ArrayList<>();
        // The live version under the old value is what runtimes run now: the save is judged against it.
        Map<String, Definition> lives = new HashMap<>();
        List<String> boundNow = new ArrayList<>();
        for (Ingestion a : affected) {
            if (a.version() == 0) continue;
            Resolved res = resolveUnder(s, new Access.Identity(who.application(), who.clientId(), a.code()), key, a.definition(), old);
            if (res.runnable()) {
                lives.put(a.id(), res.definition());
                boundNow.addAll(s.kinds().secretNamesOf(res.definition().source()));
            }
        }
        List<String> authored = authoredSecrets(s, who, secrets, boundNow);
        List<String> codes = new ArrayList<>();
        for (Ingestion a : affected) {
            codes.add(a.code());
            Definition live = lives.get(a.id());
            for (Definition def : namingDefinitions(s, a, key)) {
                Resolved res = ConfigEntries.apply(def, a.code(), next);
                if (res.status() == Resolved.ConfigStatus.INVALID) {
                    for (var p : res.problems().errors()) problems.add(about(a, p));
                    continue;
                }
                bound.addAll(s.kinds().secretNamesOf(res.definition().source()));
                if (def.source() instanceof Source.Configured c && c.base() == BuiltInKind.CUSTOM) {
                    SettingsCheck.KindSchema schema = s.kinds().schemaOf(c.type());
                    if (!schema.checked()) {
                        if (warned.add(c.type())) {
                            warnings.add(ConfigEntries.WARN_SCHEMA_UNCHECKED + ": no live runtime reports the settings of " + c.type()
                                    + ", so the value was not checked against them; the runtime checks it before it builds the route");
                        }
                    } else {
                        Map<String, SettingValue> settings = res.definition().source() instanceof Source.Custom custom
                                ? custom.settings() : Map.of();
                        for (var p : SettingsCheck.check(schema.fields(), settings).errors()) problems.add(about(a, p));
                    }
                }
                try {
                    if (!res.definition().target().targetUrl().equals(def.target().targetUrl())) {
                        // The value gave the delivery URL: it is resolved as a target in the definition is.
                        s.resolver().target(who.application(), who.clientId(), res.definition().target());
                    }
                    IngestionAuthoring.checkAuthor(Auth.current(),
                            new SecretSteering.Change(a.definition(), live, res.definition(), authored), s.kinds());
                } catch (UseCaseException e) {
                    throw withIngestion(a.code(), e);
                }
            }
        }
        List<String> names = new ArrayList<>(secrets.keySet());
        names.sort(SettingValue.GO_KEY_ORDER);
        for (String name : names) {
            if (!bound.contains(name) && problems.isEmpty()) {
                problems.add(new Problems.FieldError("secrets." + name, Problems.Code.INVALID, "not a secret this entry uses"));
            }
        }
        if (!problems.isEmpty()) throw new Problems(problems).toException();
        return new Judged(codes, warnings);
    }

    private static Problems.FieldError about(Ingestion a, Problems.FieldError p) {
        return new Problems.FieldError(p.field(), p.code(), "ingestion " + a.code() + ": " + p.message());
    }

    /// The supplied secrets that are the author's own: those with no value
    /// yet, and those an ingestion of the entry binds now (rotating a secret
    /// the entry uses).
    private static List<String> authoredSecrets(IngestionServices s, Access.Identity who, Map<String, String> secrets,
                                                List<String> boundNow) {
        if (secrets.isEmpty()) return List.of();
        List<String> names = new ArrayList<>(secrets.keySet());
        names.sort(SettingValue.GO_KEY_ORDER);
        List<String> missing = s.configs().missingSecrets(who.application(), who.clientId(), names);
        return names.stream().filter(n -> missing.contains(n) || boundNow.contains(n)).toList();
    }

    /// The definitions of the ingestion, live and latest saved (once when they
    /// are one version), that name the key.
    private static List<Definition> namingDefinitions(IngestionServices s, Ingestion a, String key) {
        List<Definition> out = new ArrayList<>();
        if (ConfigEntries.keyOf(a.definition(), a.code()).filter(key::equals).isPresent()) out.add(a.definition());
        if (a.latestVersion() > a.version()) {
            s.repo().findVersion(a.id(), a.latestVersion())
                    .filter(v -> ConfigEntries.keyOf(v.definition(), a.code()).filter(key::equals).isPresent())
                    .ifPresent(v -> out.add(v.definition()));
        }
        return out;
    }

    /// `def` resolved with the entry of `key` taken to be `entry` (`null`: not
    /// set) instead of what is stored; a definition that names another entry
    /// reads that one as it is.
    private static Resolved resolveUnder(IngestionServices s, Access.Identity who, String key, Definition def, ConfigEntry entry) {
        if (ConfigEntries.keyOf(def, who.code()).filter(key::equals).isPresent()) {
            return ConfigEntries.apply(def, who.code(), entry);
        }
        return s.configs().resolve(who.application(), who.clientId(), who.code(), def);
    }

    /// The refusal `e`, saying which ingestion it is about, its kind and code kept.
    static UseCaseException withIngestion(String code, UseCaseException e) {
        UseCaseError err = e.error();
        String m = "ingestion " + code + ": " + err.message();
        UseCaseError at = switch (err) {
            case UseCaseError.Validation v -> new UseCaseError.Validation(v.code(), m, v.details());
            case UseCaseError.BusinessRule b -> new UseCaseError.BusinessRule(b.code(), m, b.details());
            case UseCaseError.Authorization a -> new UseCaseError.Authorization(a.code(), m, a.details());
            case UseCaseError.NotFound n -> new UseCaseError.NotFound(n.code(), m, n.details());
            case UseCaseError.Conflict c -> new UseCaseError.Conflict(c.code(), m, c.details());
            case UseCaseError.Internal i -> new UseCaseError.Internal(i.code(), m, i.details(), i.cause());
        };
        return new UseCaseException(at);
    }
}
