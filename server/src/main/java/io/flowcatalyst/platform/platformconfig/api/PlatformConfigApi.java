package io.flowcatalyst.platform.platformconfig.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.platformconfig.operations.DeleteProperty;
import io.flowcatalyst.platform.platformconfig.operations.DeletePropertyCommand;
import io.flowcatalyst.platform.platformconfig.operations.SetProperty;
import io.flowcatalyst.platform.platformconfig.operations.SetPropertyCommand;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceError;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/// The platform-config surface (`docs/spec/platformconfig.md` §4): the
/// `/api/platform-config/{app}` list route, the SPA's and SDKs'
/// `/api/config/{app}/{section}/{property}` single-property routes, and the
/// audited reveal of a `SECRET`. Every rule — the permission, the
/// application and client confinement, the reveal's — is
/// [PlatformConfigRules]'s; this class binds the wire to it. Every handler
/// runs inside [Auth#scoped] so the use cases can read [Auth#current()].
///
/// | Method | Path | Status | Requires |
/// |---|---|---|---|
/// | GET | `/api/platform-config/{app}` | 200 [ConfigListResponse] | config view |
/// | GET | `/api/config/{app}/{section}/{property}` | 200 [ConfigResponse] | config view |
/// | GET | `/api/config/{app}/{section}/{property}/secret` | 200 [SecretResponse], `no-store` | config reveal |
/// | PUT | `/api/config/{app}/{section}/{property}` | 200 [ConfigResponse] | config manage |
/// | DELETE | `/api/config/{app}/{section}/{property}` | 204 | config manage |
///
/// A `SECRET`'s value is `***` in every list, get and PUT answer, for every
/// caller, unless it is an external secret reference, which is shown
/// ([PlatformConfigRules#shownValue]); the reveal is the only route that
/// answers its plaintext (a reference resolved to the secret it points at).
/// The value of an entry of the reserved section `ingest` (an ingestion's
/// settings) is `***` to a caller who cannot update ingestions, and the
/// section is refused by the PUT and the DELETE (`CONFIG_SECTION_RESERVED`).
public final class PlatformConfigApi {

    private static final Logger LOG = LoggerFactory.getLogger(PlatformConfigApi.class);

    /// The header a service account names who it acts for with (spec §4).
    public static final String ON_BEHALF_OF = "X-On-Behalf-Of";

    private PlatformConfigApi() {
    }

    /// The handlers' dependencies.
    public record State(PlatformConfigRules rules, UnitOfWork uow) {
        public State {
            Objects.requireNonNull(rules, "rules");
            Objects.requireNonNull(uow, "uow");
        }
    }

    /// Mounts the endpoints; paths, methods and status codes are the lockfile's.
    /// The reveal is a read: its one write is its audit row, outside a use case.
    public static void register(Routes routes, State s) {
        Routes write = routes.in(Group.API_WRITE);
        routes.get("/api/platform-config/{app}", Auth.scoped(ctx -> list(ctx, s)));
        routes.get("/api/config/{app}/{section}/{property}", Auth.scoped(ctx -> get(ctx, s)));
        routes.get("/api/config/{app}/{section}/{property}/secret", Auth.scoped(ctx -> reveal(ctx, s)));
        write.put("/api/config/{app}/{section}/{property}", Auth.scoped(ctx -> set(ctx, s)));
        write.delete("/api/config/{app}/{section}/{property}", Auth.scoped(ctx -> delete(ctx, s)));
    }

    // ── Handlers ───────────────────────────────────────────────────────────

    /// The values the caller's reach includes; a client row names the
    /// client's identifier beside its id.
    private static void list(Exchange ctx, State s) {
        var rows = s.rules().list(Auth.current(), ctx.pathParam("app"));
        var identifiers = s.rules().clientIdentifiers(rows.stream().map(PlatformConfig::clientId).toList());
        AuthContext ac = Auth.current();
        ctx.json(new ConfigListResponse(rows.stream()
                .map(c -> ConfigResponse.from(c, c.clientId() == null ? null : identifiers.get(c.clientId()),
                        s.rules().shownValue(ac, c)))
                .toList()));
    }

    private static void get(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        var c = s.rules().get(ac, ctx.pathParam("app"), ctx.pathParam("section"), ctx.pathParam("property"),
                ctx.queryParam("clientId"));
        ctx.json(ConfigResponse.from(c, null, s.rules().shownValue(ac, c)));
    }

    /// The application rule runs before the client is resolved (no
    /// client-existence oracle); the use case runs it again with the client
    /// rule. A non-empty `clientId` query parameter overrides the body's.
    /// Answers the value as re-read after the write (a `SECRET` masked).
    private static void set(Exchange ctx, State s) {
        var body = ctx.bodyAsClass(SetPropertyRequest.class);
        AuthContext ac = Auth.current();
        String app = ctx.pathParam("app");
        s.rules().authorizeWrite(ac, app);
        String onBehalfOf = PlatformConfigRules.onBehalfOf(ac, ctx.header(ON_BEHALF_OF));
        String query = blankToNull(ctx.queryParam("clientId"));
        String clientId = s.rules().resolveClientId(query != null ? query : body.clientId());
        var cmd = new SetPropertyCommand(app, ctx.pathParam("section"), ctx.pathParam("property"), body.value(),
                body.valueType(), body.description(), clientId, onBehalfOf);
        SetProperty.of(s.rules()).run(s.uow(), cmd, Auth.executionContext());
        var written = s.rules().configs().findByCoordinate(cmd.coordinate())
                .orElseThrow(() -> HttpError.internal("REPO", "config missing after set", null));
        ctx.json(ConfigResponse.from(written, null, s.rules().shownValue(written)));
    }

    /// An audited use case ([DeleteProperty]); a value that is not there is
    /// not an error (204 either way).
    private static void delete(Exchange ctx, State s) {
        AuthContext ac = Auth.current();
        String app = ctx.pathParam("app");
        s.rules().authorizeWrite(ac, app);
        String onBehalfOf = PlatformConfigRules.onBehalfOf(ac, ctx.header(ON_BEHALF_OF));
        String clientId = s.rules().resolveClientId(ctx.queryParam("clientId"));
        s.rules().authorizeClientWrite(ac, app, clientId);
        var cmd = new DeletePropertyCommand(app, ctx.pathParam("section"), ctx.pathParam("property"), clientId, onBehalfOf);
        try {
            DeleteProperty.of(s.rules()).run(s.uow(), cmd, Auth.executionContext());
        } catch (UseCaseException e) {
            if (!(e.error() instanceof UseCaseError.NotFound nf && DeleteProperty.CONFIG_NOT_FOUND.equals(nf.code()))) throw e;
        }
        ctx.status(204);
    }

    /// The plaintext of one `SECRET` ([PlatformConfigRules#reveal]: the
    /// permission, the confinement, the audit row or a refusal), never cached.
    /// A secret reference whose store cannot be reached is `503
    /// SECRET_REFERENCE_UNAVAILABLE` (retryable, not a refusal); the other
    /// reference failures are `409` with their code.
    private static void reveal(Exchange ctx, State s) {
        ctx.header("Cache-Control", "no-store");
        AuthContext ac = Auth.current();
        String onBehalfOf = PlatformConfigRules.onBehalfOf(ac, ctx.header(ON_BEHALF_OF));
        PlatformConfigRules.Revealed r;
        try {
            r = s.rules().reveal(ac, ctx.pathParam("app"), ctx.pathParam("section"), ctx.pathParam("property"),
                    ctx.queryParam("clientId"), onBehalfOf);
        } catch (UseCaseException e) {
            if (!SecretReferenceError.isUnavailable(e)) throw e;
            LOG.atWarn().setMessage("secret reveal: the secret store behind a reference could not be reached")
                    .addKeyValue("code", e.error().code())
                    .addKeyValue("reason", e.error().message())
                    .log();
            HttpError.write(ctx, 503, e.error().code(), e.error().message(), Map.of());
            return;
        }
        ctx.json(SecretResponse.from(r));
    }

    /// The wire's "absent" for optional strings is `null` or `""`; inside the JVM it is `null`.
    private static String blankToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    // ── Wire DTOs (lockfile components) ────────────────────────────────────

    /// Body of `PUT /api/config/{app}/{section}/{property}`. The path names
    /// the coordinate; a non-empty `clientId` **query** parameter overrides
    /// the body's `clientId` (either may be the client's id or identifier).
    /// `toString` never prints the value (it may be a secret).
    public record SetPropertyRequest(String value, String valueType, String description, String clientId) {
        @Override
        public String toString() {
            return "SetPropertyRequest[value=***, valueType=" + valueType + ", description=" + description
                    + ", clientId=" + clientId + "]";
        }
    }

    /// One config value on the wire; `clientId`, `clientIdentifier` (list
    /// answers only) and `description` are omitted when `null`. A `SECRET`'s
    /// `value` is [PlatformConfig#MASKED_VALUE], or the external secret
    /// reference it holds ([PlatformConfigRules#shownValue]).
    public record ConfigResponse(
            String id,
            String applicationCode,
            String section,
            String property,
            String scope,
            String clientId,
            String clientIdentifier,
            String valueType,
            String value,
            String description,
            Instant createdAt,
            Instant updatedAt) {

        /// `c` on the wire with `shown` as its value ([PlatformConfigRules#shownValue]:
        /// a `SECRET` masked whoever asks, or the reference it holds); `clientIdentifier` may be `null`.
        public static ConfigResponse from(PlatformConfig c, String clientIdentifier, String shown) {
            return new ConfigResponse(c.id(), c.applicationCode(), c.section(), c.property(), c.scope().name(),
                    c.clientId(), clientIdentifier, c.valueType().name(), shown, c.description(), c.createdAt(),
                    c.updatedAt());
        }
    }

    /// `{"items": [...]}` — no pagination.
    public record ConfigListResponse(List<ConfigResponse> items) {
        public ConfigListResponse {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /// Body of the reveal: the one place a `SECRET`'s plaintext leaves the
    /// platform. `updatedAt` is the value's version (it changes whenever the
    /// secret is set). `toString` masks the value.
    public record SecretResponse(String applicationCode, String section, String property, String clientId, String value,
                                 Instant updatedAt) {

        static SecretResponse from(PlatformConfigRules.Revealed r) {
            var c = r.config();
            return new SecretResponse(c.applicationCode(), c.section(), c.property(), c.clientId(), r.value(), c.updatedAt());
        }

        @Override
        public String toString() {
            return "SecretResponse[" + applicationCode + "/" + section + "/" + property + ", clientId=" + clientId
                    + ", value=***, updatedAt=" + updatedAt + "]";
        }
    }
}
