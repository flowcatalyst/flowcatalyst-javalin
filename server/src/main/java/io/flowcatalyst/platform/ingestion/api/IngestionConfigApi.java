package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.ingestion.BuiltInKind;
import io.flowcatalyst.platform.ingestion.ConfigEntries;
import io.flowcatalyst.platform.ingestion.ConfigEntry;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.Problems;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.SecretFetch;
import io.flowcatalyst.platform.ingestion.SecretSlots;
import io.flowcatalyst.platform.ingestion.SettingsCheck;
import io.flowcatalyst.platform.ingestion.Source;
import io.flowcatalyst.platform.ingestion.operations.Access;
import io.flowcatalyst.platform.ingestion.operations.DeleteConfigCommand;
import io.flowcatalyst.platform.ingestion.operations.DeleteIngestionConfig;
import io.flowcatalyst.platform.ingestion.operations.SetConfigCommand;
import io.flowcatalyst.platform.ingestion.operations.SetIngestionConfig;
import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// The routes of the config entry an ingestion's source names, and of the
/// secrets it binds (`docs/spec/ingestion.md` §11.7; Go `api/config.go`,
/// `api/secrets.go`). The entry is the environment's settings, written only
/// through the ingestion. Its value, and the names of the secrets it binds,
/// are shown only to a caller who can update ingestions ([#canSeeEntries]):
/// a viewer is told the entry exists and where it stands. No route answers a
/// secret's value: names, and whether each is set.
///
/// | Method | Path | Permission | Status |
/// |---|---|---|---|
/// | GET | `/api/ingestions/{id}/config` | view | 200 |
/// | PUT | `/api/ingestions/{id}/config` | update | 200 |
/// | DELETE | `/api/ingestions/{id}/config` | update | 200 |
/// | GET | `/api/ingestions/{id}/secrets` | view | 200 |
public final class IngestionConfigApi {

    private IngestionConfigApi() {
    }

    static void register(Routes routes, IngestionApi.State s) {
        Routes write = routes.in(Group.API_WRITE);
        routes.get("/api/ingestions/{id}/config", Auth.scoped(ctx -> get(ctx, s)));
        write.put("/api/ingestions/{id}/config", Auth.scoped(ctx -> set(ctx, s)));
        write.delete("/api/ingestions/{id}/config", Auth.scoped(ctx -> delete(ctx, s)));
        routes.get("/api/ingestions/{id}/secrets", Auth.scoped(ctx -> secrets(ctx, s)));
    }

    /// The one decision on whether the caller reads what a config entry holds
    /// (Go `canSeeEntries`): the settings name accounts and endpoints, so only
    /// a caller who can update ingestions reads them.
    static boolean canSeeEntries(AuthContext ac) {
        return ac != null && ac.hasPermission(Permission.INGESTION_UPDATE);
    }

    // ── wire shapes ────────────────────────────────────────────────────────

    /// `IngestionConfigSecret`: one secret setting of an entry, never a value.
    /// `updatedAt` is RFC 3339 to the second.
    public record ConfigSecret(String field, String name, boolean set, String updatedAt) {
    }

    /// `IngestionConfigResponse`.
    public record ConfigResponse(String key, String status, List<Problems.FieldError> problems, Instant updatedAt,
                                 JsonNode value, Boolean valueHidden, boolean schemaChecked, List<ConfigSecret> secrets) {
    }

    /// `IngestionConfigWritten`.
    public record ConfigWritten(String key, String status, List<Problems.FieldError> problems, Instant updatedAt,
                                JsonNode value, Boolean valueHidden, boolean schemaChecked, List<ConfigSecret> secrets,
                                List<String> ingestions, List<String> warnings) {
        static ConfigWritten of(ConfigResponse r, List<String> ingestions, List<String> warnings) {
            return new ConfigWritten(r.key(), r.status(), r.problems(), r.updatedAt(), r.value(), r.valueHidden(),
                    r.schemaChecked(), r.secrets(), ingestions, warnings.isEmpty() ? null : warnings);
        }
    }

    /// `IngestionConfigDeletedResponse`.
    public record ConfigDeleted(String key, List<String> ingestions) {
    }

    /// `IngestionSecretFetchResponse`.
    public record SecretFetchResponse(String runtimeId, int version, String principalId, Instant lastFetchedAt, long fetchCount) {
    }

    /// `IngestionSecretResponse`.
    public record SecretResponse(String name, boolean bound, List<SecretFetchResponse> fetches) {
    }

    /// `IngestionSecretListResponse`.
    public record SecretListResponse(List<SecretResponse> secrets, Boolean namesHidden) {
    }

    // ── handlers ───────────────────────────────────────────────────────────

    private static void get(Exchange ctx, IngestionApi.State s) {
        Checks.require(Auth.current(), Permission.INGESTION_VIEW);
        Ingestion i = Access.load(s.repo(), ctx.pathParam("id"));
        ctx.json(configResponse(s, i));
    }

    private static void set(Exchange ctx, IngestionApi.State s) {
        Checks.require(Auth.current(), Permission.INGESTION_UPDATE);
        JsonNode body = ctx.bodyAsClass(JsonNode.class);
        String id = ctx.pathParam("id");
        JsonNode value = body.get("value");
        var cmd = new SetConfigCommand(id, value != null && value.isObject() ? (ObjectNode) value : null,
                stringMap(body, "secrets"), stringMap(body, "secretFields"));
        var event = SetIngestionConfig.of(s.services()).run(s.uow(), cmd, Auth.executionContext());
        Ingestion i = Access.load(s.repo(), id);
        ctx.json(ConfigWritten.of(configResponse(s, i), event.ingestions(), event.warnings()));
    }

    private static void delete(Exchange ctx, IngestionApi.State s) {
        Checks.require(Auth.current(), Permission.INGESTION_UPDATE);
        var event = DeleteIngestionConfig.of(s.services()).run(s.uow(), new DeleteConfigCommand(ctx.pathParam("id")),
                Auth.executionContext());
        ctx.json(new ConfigDeleted(event.key(), event.ingestions()));
    }

    /// The secret names the live definition binds and, for each, which runtime
    /// last fetched it and when (Go `secrets`). A runtime's fetch is security
    /// telemetry, not an audited reveal (owner ruling 2026-10-25). Names only.
    /// A caller who may not read the config entry a source names is not told
    /// which secrets its settings bind, nor which of them a runtime fetched.
    private static void secrets(Exchange ctx, IngestionApi.State s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, Permission.INGESTION_VIEW);
        Ingestion i = Access.load(s.repo(), ctx.pathParam("id"));
        if (i.definition().source() instanceof Source.Configured && !canSeeEntries(ac)) {
            ctx.json(new SecretListResponse(List.of(), true));
            return;
        }
        List<SecretFetch> fetches = s.repo().listSecretFetches(i.id());
        // The names of the effective live source; an entry that is not usable binds none (nothing runs).
        List<String> names = List.of();
        if (i.version() > 0) {
            Resolved res = s.services().configs().resolve(applicationCode(s, i), i.clientId(), i.code(), i.definition());
            if (res.runnable()) names = s.services().kinds().secretNamesOf(res.definition().source());
        }
        List<SecretResponse> out = new ArrayList<>();
        for (SecretFetch.Bound b : SecretFetch.bound(names, fetches)) {
            out.add(new SecretResponse(b.name(), b.bound(), b.fetches().stream()
                    .map(f -> new SecretFetchResponse(f.runtimeId(), f.version(), f.principalId(), f.lastFetchedAt(), f.fetchCount()))
                    .toList()));
        }
        ctx.json(new SecretListResponse(out, null));
    }

    // ── the entry as the caller may see it ─────────────────────────────────

    /// The entry the ingestion's source names, as the GET answers it (Go
    /// `configResponse`). Its value is left out unless the caller can update
    /// ingestions, and so are its secret settings.
    static ConfigResponse configResponse(IngestionApi.State s, Ingestion i) {
        Optional<ConfigEntries.Named> named = s.services().configs().configNamed(i);
        if (named.isEmpty()) {
            return new ConfigResponse(null, Resolved.ConfigStatus.INLINE.name(), null, null, null, null, false, null);
        }
        String app = applicationCode(s, i);
        Resolved res = s.services().configs().resolve(app, i.clientId(), i.code(), named.get().definition());
        boolean canSee = canSeeEntries(Auth.current());
        JsonNode value = null;
        Boolean hidden = null;
        Optional<ConfigEntry> entry = s.services().configs().entry(app, i.clientId(), res.key());
        if (entry.isPresent() && !entry.get().secret()) {
            if (!canSee) {
                hidden = true;
            } else {
                // An entry that is not a JSON object is left out; its problem says why.
                value = ConfigEntries.valueOf(entry.get()).orElse(null);
            }
        }
        boolean schemaChecked = true;
        SettingsCheck.KindSchema schema = SettingsCheck.KindSchema.unchecked();
        boolean custom = named.get().definition().source() instanceof Source.Configured c && c.base() == BuiltInKind.CUSTOM;
        if (custom) {
            schema = s.services().kinds().schemaOf(((Source.Configured) named.get().definition().source()).type());
            schemaChecked = schema.checked();
        }
        List<ConfigSecret> secrets = canSee ? secretStates(s, app, i, res, schema, custom) : List.of();
        var status = IngestionDtos.ConfigStatus.of(res);
        return new ConfigResponse(status.key(), status.status(), status.problems(), status.updatedAt(), value, hidden,
                schemaChecked, secrets.isEmpty() ? null : secrets);
    }

    private static final DateTimeFormatter RFC3339 = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssXXX").withZone(ZoneOffset.UTC);

    /// The secret settings of the entry as resolved (Go `secretStates`): for a
    /// built-in kind the secrets its effective source names, for an extension
    /// the settings its schema types `SECRET`. Names, and whether each has a
    /// value at the client: the row is looked up, never read.
    private static List<ConfigSecret> secretStates(IngestionApi.State s, String app, Ingestion i, Resolved res,
                                                   SettingsCheck.KindSchema schema, boolean custom) {
        List<SecretSlots.Slot> slots;
        if (custom) {
            slots = SecretSlots.customSlots(schema.fields(),
                    res.definition().source() instanceof Source.Custom c ? c.settings() : Map.of());
        } else if (res.runnable()) {
            slots = SecretSlots.of(res.definition().source());
        } else {
            slots = List.of();
        }
        List<ConfigSecret> out = new ArrayList<>();
        for (SecretSlots.Slot slot : slots) {
            boolean set = false;
            String at = null;
            if (!slot.name().isEmpty()) {
                Optional<PlatformConfig> c = s.services().platformConfig().configs()
                        .findByCoordinate(ConfigCoordinate.of(app, SecretSlots.SECRETS_SECTION, slot.name(), i.clientId()));
                if (c.isPresent() && c.get().isSecret()) {
                    set = true;
                    at = RFC3339.format(c.get().updatedAt().truncatedTo(ChronoUnit.SECONDS));
                }
            }
            out.add(new ConfigSecret(slot.path(), slot.name().isEmpty() ? null : slot.name(), set, at));
        }
        return out;
    }

    private static String applicationCode(IngestionApi.State s, Ingestion i) {
        return s.apps().findById(i.applicationId()).map(Application::code).orElseThrow(() ->
                UseCaseException.internal("REPO", "application lookup failed", null));
    }

    /// A `{name: text}` member of the request (the lockfile has checked its shape).
    private static Map<String, String> stringMap(JsonNode body, String field) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull() || !v.isObject()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : v.properties()) {
            if (!e.getValue().isString()) {
                throw UseCaseException.validation("INVALID_JSON", field + "." + e.getKey() + " must be a string");
            }
            out.put(e.getKey(), e.getValue().asString());
        }
        return out;
    }
}
