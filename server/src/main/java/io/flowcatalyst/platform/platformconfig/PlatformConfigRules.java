package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.platform.audit.AuditLog;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.platform.shared.auth.PrincipalType;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.secretref.ResolvedSecret;
import io.flowcatalyst.platform.shared.secretref.SecretOwner;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceError;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static io.flowcatalyst.platform.shared.auth.Permission.APP_SVC_CONFIG_MANAGE;
import static io.flowcatalyst.platform.shared.auth.Permission.APP_SVC_CONFIG_REVEAL;
import static io.flowcatalyst.platform.shared.auth.Permission.APP_SVC_CONFIG_VIEW;
import static io.flowcatalyst.platform.shared.auth.Permission.CONFIG_MANAGE;
import static io.flowcatalyst.platform.shared.auth.Permission.CONFIG_REVEAL;
import static io.flowcatalyst.platform.shared.auth.Permission.CONFIG_VIEW;

/// Who may read, write, delete and reveal platform config, and the audited
/// reveal itself (`docs/spec/platformconfig.md` §3; Go `platformconfig.Service`).
/// The HTTP surface and both use cases ([io.flowcatalyst.platform.platformconfig.operations.SetProperty],
/// [io.flowcatalyst.platform.platformconfig.operations.DeleteProperty]) run
/// these, so the routes and the use cases cannot drift.
///
/// Every refusal is a thrown `UseCaseException` (the envelope's boundary,
/// `CONVENTIONS.md` §8: a route's check or an operation's authorize phase).
/// Two rules hold throughout: the application half of a rule (permission
/// and application confinement) is decided **before** a client reference is
/// resolved, so a caller without access cannot learn which clients exist;
/// and nothing here ever logs, returns in an error or audits a secret's
/// plaintext.
public final class PlatformConfigRules {

    /// The longest `X-On-Behalf-Of` the platform records (Go `MaxOnBehalfOf`).
    public static final int MAX_ON_BEHALF_OF = 256;

    private final PlatformConfigRepository configs;
    private final ClientRepository clients;
    private final Optional<AuditLogRepository> audit;
    private final Clock clock;
    private final SecretReferences references;

    /// With secret references off ([SecretReferences#disabled]).
    public PlatformConfigRules(PlatformConfigRepository configs, ClientRepository clients,
                               Optional<AuditLogRepository> audit, Clock clock) {
        this(configs, clients, audit, clock, SecretReferences.disabled());
    }

    /// `audit` empty: every reveal is refused (a reveal that cannot be
    /// recorded is not made). `references` resolves a `SECRET` that is an
    /// external secret reference when it is revealed, and checks one when it
    /// is written.
    public PlatformConfigRules(PlatformConfigRepository configs, ClientRepository clients,
                               Optional<AuditLogRepository> audit, Clock clock, SecretReferences references) {
        this.configs = Objects.requireNonNull(configs, "configs");
        this.clients = Objects.requireNonNull(clients, "clients");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.references = Objects.requireNonNull(references, "references");
    }

    public PlatformConfigRepository configs() {
        return configs;
    }

    /// The resolver a `SECRET`'s reference is resolved and checked through.
    public SecretReferences secretReferences() {
        return references;
    }

    /// The owner a scoped `FC_SECRET_REFERENCE_ALLOW` entry is matched against
    /// for the value at `c`: its application's code and its client's id
    /// (`null` for the application-wide value).
    public static SecretOwner ownerOf(ConfigCoordinate c) {
        return new SecretOwner(c.applicationCode(), c.clientId());
    }

    // ── The reserved section (spec §1.3) ──────────────────────────────────

    /// The section that holds the per-environment settings of ingestions (Go
    /// `ReservedSection`, `docs/spec/ingestion.md` §11). Its entries are
    /// written only through the ingestion that names them, which checks them
    /// against every ingestion that does: the generic writes refuse it
    /// ([#requireWritableSection]). A read is as for any section, except that
    /// an entry's value is shown only to a caller who can update ingestions
    /// ([#shownValue(AuthContext, PlatformConfig)]).
    public static final String RESERVED_SECTION = "ingest";

    /// Whether `section` is [#RESERVED_SECTION], as Go's `strings.EqualFold`
    /// compares it: case ignored by Unicode's simple folding (the long s
    /// counts as an s; the dotted and dotless i do not count as an i).
    public static boolean isReserved(String section) {
        int[] cps = section.codePoints().toArray();
        if (cps.length != RESERVED_SECTION.length()) return false;
        for (int n = 0; n < cps.length; n++) {
            int want = RESERVED_SECTION.charAt(n);
            int c = cps[n];
            boolean same = c == want || c == Character.toUpperCase(want) || (want == 's' && c == 0x17F);
            if (!same) return false;
        }
        return true;
    }

    /// 400 `CONFIG_SECTION_RESERVED` for a write or delete of the reserved
    /// section (Go `RequireWritableSection`; surrounding white space ignored).
    public static void requireWritableSection(String section) {
        if (isReserved(io.flowcatalyst.platform.ingestion.GoText.trimSpace(section))) {
            throw UseCaseException.validation("CONFIG_SECTION_RESERVED", "section '" + RESERVED_SECTION
                    + "' holds ingestion settings, which are changed on the ingestion (PUT /api/ingestions/{id}/config), not here");
        }
    }

    /// [#shownValue(PlatformConfig)] for the caller `ac` of a list or get: the
    /// value of a reserved-section entry is `***` to a caller who cannot update
    /// ingestions (owner ruling 2026-10-27): the settings name accounts and
    /// endpoints, and who merely views is told the entry exists, not its content.
    public String shownValue(AuthContext ac, PlatformConfig c) {
        if (isReserved(c.section()) && (ac == null || !ac.hasPermission(Permission.INGESTION_UPDATE))) {
            return PlatformConfig.MASKED_VALUE;
        }
        return shownValue(c);
    }

    /// What a list, get or PUT answer shows as `c`'s value (spec §4): a
    /// `PLAIN` value as it is; a `SECRET` as [PlatformConfig#MASKED_VALUE],
    /// unless its plaintext is an external secret reference, which is shown
    /// (a reference is not a secret). A `SECRET` that cannot be opened here
    /// (no key, no key opens it) stays masked; the reveal says why.
    public String shownValue(PlatformConfig c) {
        if (!c.isSecret()) return c.value();
        return switch (configs.readSecret(c)) {
            case PlatformConfigRepository.SecretRead.Plaintext(var value, _) ->
                    SecretReferences.isReference(value) ? value : PlatformConfig.MASKED_VALUE;
            case PlatformConfigRepository.SecretRead.NoKey _, PlatformConfigRepository.SecretRead.Unreadable _ ->
                    PlatformConfig.MASKED_VALUE;
        };
    }

    // ── The application half (spec §3.1) ─────────────────────────────────

    /// The rule for listing and reading `app`'s config: [#authorizeApplication]
    /// with `CONFIG_VIEW` / `APP_SVC_CONFIG_VIEW`. Which clients' values the
    /// caller sees is [#reachFor]'s.
    public void authorizeRead(AuthContext ac, String app) {
        authorizeApplication(ac, app, CONFIG_VIEW, APP_SVC_CONFIG_VIEW);
    }

    /// The rule for setting or deleting `app`'s config as a whole:
    /// [#authorizeApplication] with `CONFIG_MANAGE` / `APP_SVC_CONFIG_MANAGE`.
    /// Which clients' values the caller may write is [#authorizeClientWrite]'s.
    public void authorizeWrite(AuthContext ac, String app) {
        authorizeApplication(ac, app, CONFIG_MANAGE, APP_SVC_CONFIG_MANAGE);
    }

    /// The whole rule for setting or deleting the value of `app` scoped to
    /// `clientId` (canonical id, `null` for the application-wide value): the
    /// application rule, then the client rule. Both use cases run it in
    /// their authorize phase.
    public void authorizeSet(AuthContext ac, String app, String clientId) {
        authorizeWrite(ac, app);
        authorizeClientWrite(ac, app, clientId);
    }

    /// The application confinement, then the permission (spec §3.1):
    ///
    /// 1. an anchor-tier caller restricted to some applications (an
    ///    application's service account) touches only those: an application
    ///    code it is not bound to, or that names no application, is 403
    ///    `FORBIDDEN` (one answer for both, so codes cannot be probed);
    /// 2. the caller holds `admin`, or `appService` while application-scoped
    ///    (an all-applications account is not "its own application" and
    ///    needs `admin`); anchor scope grants nothing (`permissions-from-roles.md`);
    /// 3. a caller admitted by `appService` alone is bound to `app` at any tier.
    ///
    /// Callers below anchor tier with `admin` keep config-permissions.md
    /// §A.2's "no per-application restriction"; their client reach is
    /// [#reachFor]'s.
    private void authorizeApplication(AuthContext ac, String app, Permission admin, Permission appService) {
        if (ac == null) throw HttpError.unauthenticated();
        if (ac.isAnchor() && ac.isApplicationScoped()) requireBound(ac, app);
        if (ac.hasPermission(admin)) return;
        if (ac.isApplicationScoped() && ac.hasPermission(appService)) {
            requireBound(ac, app);
            return;
        }
        throw UseCaseException.authorization("PERMISSION_REQUIRED", "permission required: " + admin.code());
    }

    /// 403 `FORBIDDEN` unless `app` names an application the caller is bound to.
    private void requireBound(AuthContext ac, String app) {
        var id = configs.applicationIdByCode(app);
        if (id.isEmpty() || !ac.canAccessApplication(id.get())) {
            throw HttpError.forbidden("Not authorised for application '" + app + "'");
        }
    }

    /// 404 `Application_NOT_FOUND` for a code that names no application:
    /// config rows are keyed by code without a foreign key, and a value set
    /// for a code nobody owns would wait for a future application of that code.
    public void requireApplication(String app) {
        if (configs.applicationIdByCode(app).isEmpty()) throw HttpError.notFound("Application", app);
    }

    // ── The client half (spec §3.2, §3.3) ──────────────────────────────────

    /// A request's client reference (the client's `clt_` id or its
    /// identifier, any case) as the client id, so a client has one scope
    /// however it is named; `null` for an absent or blank reference (the
    /// application-wide value). An unknown client is 404 `Client_NOT_FOUND`,
    /// never a row keyed by a string that is no client. Call it only after
    /// the application half has passed.
    public String resolveClientId(String ref) {
        if (ref == null || ref.isBlank()) return null;
        String trimmed = ref.strip();
        return clients.findById(trimmed)
                .or(() -> clients.findByIdentifier(trimmed.toLowerCase(Locale.ROOT)))
                .map(Client::id)
                .orElseThrow(() -> HttpError.notFound("Client", trimmed));
    }

    /// `id → identifier` for the client ids among `ids`; an id with no client is absent.
    public Map<String, String> clientIdentifiers(Collection<String> ids) {
        return clients.identifiersByIds(ids.stream().filter(Objects::nonNull).distinct().toList());
    }

    /// Which of one application's values a caller may touch, by client
    /// (spec §3.3). The application-wide value is readable by everyone who
    /// passed the application half.
    ///
    /// @param all         every client's values and the global value (an anchor administrator)
    /// @param clients     the client ids reachable when not `all`
    /// @param globalWrite the application-wide value may be set and deleted when not `all`
    ///                    (an application's own service account; never below anchor tier)
    public record Reach(boolean all, Set<String> clients, boolean globalWrite) {
        public Reach {
            clients = Set.copyOf(clients);
        }

        static Reach everything() {
            return new Reach(true, Set.of(), true);
        }

        /// A value scoped to `clientId` (`null` for the global value) may be read.
        public boolean canRead(String clientId) {
            return clientId == null || all || clients.contains(clientId);
        }

        /// A value scoped to `clientId` (`null` for the global value) may be set or deleted.
        public boolean canWrite(String clientId) {
            if (clientId == null) return all || globalWrite;
            return all || clients.contains(clientId);
        }
    }

    /// The client confinement of `ac` on `app`'s config (Go `ReachFor`):
    ///
    /// - below anchor tier: its own clients (the `clients` claim, an
    ///   `id:identifier` pair counting as its id); the global value is
    ///   readable, never writable;
    /// - an anchor administrator with all-applications access, or a person
    ///   confined only to some applications: everything;
    /// - an application's service account (anchor, application-scoped): the
    ///   clients it is linked to — its explicit client ids when it has any,
    ///   otherwise the clients its application is enabled for — plus its
    ///   application's global value.
    public Reach reachFor(AuthContext ac, String app) {
        if (!ac.isAnchor()) return new Reach(false, clientSet(ac.clients()), false);
        if (!ac.isApplicationScoped()) return Reach.everything();
        var linked = configs.serviceAccountClients(ac.principalId());
        if (linked.isEmpty()) return Reach.everything();
        List<String> ids = linked.get();
        if (ids.isEmpty()) {
            ids = configs.applicationIdByCode(app).map(configs::applicationEnabledClients).orElse(List.of());
        }
        return new Reach(false, clientSet(ids), true);
    }

    /// The client ids of a list in the `clients` claim's shape: `id:identifier`
    /// counts as its id; blanks and the anchor wildcard `*` are dropped.
    static Set<String> clientSet(Collection<String> claim) {
        var out = new HashSet<String>();
        for (var c : claim) {
            if (c == null) continue;
            int colon = c.indexOf(':');
            String id = (colon < 0 ? c : c.substring(0, colon)).strip();
            if (!id.isEmpty() && !id.equals("*")) out.add(id);
        }
        return out;
    }

    /// 403 `FORBIDDEN` for reading a value scoped to `clientId` outside the caller's reach.
    public void authorizeClientRead(AuthContext ac, String app, String clientId) {
        if (!reachFor(ac, app).canRead(clientId)) {
            throw HttpError.forbidden("Not authorised for client '" + clientId + "'");
        }
    }

    /// 403 `FORBIDDEN` for setting or deleting a value scoped to `clientId`
    /// (`null`: the application-wide value) outside the caller's reach.
    public void authorizeClientWrite(AuthContext ac, String app, String clientId) {
        if (reachFor(ac, app).canWrite(clientId)) return;
        if (clientId == null) {
            throw HttpError.forbidden("only an anchor-tier caller or the application's own service account may set or "
                    + "delete the application-wide value; pass clientId");
        }
        throw HttpError.forbidden("Not authorised for client '" + clientId + "'");
    }

    // ── Reads ──────────────────────────────────────────────────────────────

    /// `app`'s values the caller's reach includes (the global values and its
    /// clients'), by `section, property`. `SECRET` values come back in their
    /// stored form: the response masks them.
    public List<PlatformConfig> list(AuthContext ac, String app) {
        authorizeRead(ac, app);
        var reach = reachFor(ac, app);
        return configs.findByApplication(app).stream().filter(c -> reach.canRead(c.clientId())).toList();
    }

    /// One value, with [#list]'s rules: the application is authorised before
    /// the client is resolved, and a client outside the caller's reach is
    /// refused. 404 `Config_NOT_FOUND` naming `app/section/property`.
    public PlatformConfig get(AuthContext ac, String app, String section, String property, String clientRef) {
        authorizeRead(ac, app);
        String clientId = resolveClientId(clientRef);
        authorizeClientRead(ac, app, clientId);
        var coordinate = ConfigCoordinate.of(app, section, property, clientId);
        return configs.findByCoordinate(coordinate).orElseThrow(() -> HttpError.notFound("Config", coordinate.path()));
    }

    // ── Reveal (spec §3.4) ─────────────────────────────────────────────────

    /// The reveal rule (Go `AuthorizeReveal`). Reveal is always a permission,
    /// never implied by being an application's service account or by view
    /// and manage:
    ///
    /// - a platform administrator holds `CONFIG_REVEAL` at anchor tier;
    /// - otherwise the caller holds `APP_SVC_CONFIG_REVEAL`, is
    ///   application-scoped and bound to `app`;
    /// - below anchor tier only a client-scoped value of one of the caller's
    ///   own clients ([AuthContext#canAccessClient]) — never the
    ///   application-wide value;
    /// - and every caller is held to [#reachFor] (an application's service
    ///   account to its linked clients).
    ///
    /// Answers the canonical client id of the requested scope (`null`: the
    /// global value), resolved only after the permission and application
    /// checks.
    public String authorizeReveal(AuthContext ac, String app, String clientRef) {
        authorizeRevealApplication(ac, app);
        String clientId = resolveClientId(clientRef);
        if (clientId != null && !ac.canAccessClient(clientId)) {
            throw HttpError.forbidden("Not authorised for client '" + clientId + "'");
        }
        if (clientId == null && !ac.isAnchor()) {
            throw HttpError.forbidden("a caller below anchor tier can reveal only a client's own value; pass clientId");
        }
        authorizeClientRead(ac, app, clientId);
        return clientId;
    }

    private void authorizeRevealApplication(AuthContext ac, String app) {
        if (ac == null) throw HttpError.unauthenticated();
        if (ac.isAnchor() && ac.isApplicationScoped()) requireBound(ac, app);
        if (ac.isAnchor() && ac.hasPermission(CONFIG_REVEAL)) return;
        if (!ac.hasPermission(APP_SVC_CONFIG_REVEAL)) {
            if (!ac.isAnchor()) throw UseCaseException.authorization("ANCHOR_REQUIRED", "anchor scope required");
            throw UseCaseException.authorization("PERMISSION_REQUIRED", "permission required: " + CONFIG_REVEAL.code());
        }
        if (!ac.isApplicationScoped()) {
            throw HttpError.forbidden(APP_SVC_CONFIG_REVEAL.code()
                    + " reaches only the account's own applications; this account is not bound to one");
        }
        requireBound(ac, app);
    }

    /// A `SECRET`'s plaintext with the row it belongs to. `toString` masks the value.
    public record Revealed(PlatformConfig config, String value) {
        public Revealed {
            Objects.requireNonNull(config, "config");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public String toString() {
            return "Revealed[" + config.id() + ", ***]";
        }
    }

    /// Reveals one `SECRET` (Go `RevealFor`): [#authorizeReveal], then the
    /// lookup (404 `Config_NOT_FOUND`), `400 NOT_A_SECRET` for a `PLAIN`
    /// value, the plaintext, and one `aud_logs` row (`PLATFORM_CONFIG`, the
    /// config id, `SECRET_REVEALED`, the principal, the client; never the
    /// value). A reveal whose audit row cannot be written is refused (500
    /// `AUDIT`). `onBehalfOf` is what [#onBehalfOf] accepted, or `null`.
    ///
    /// A `SECRET` whose plaintext is an external secret reference is resolved
    /// ([#handedOut]) before the audit row: one that does not resolve revealed
    /// nothing, so it writes no row and is refused with
    /// [SecretReferenceError#toUseCase] (`409` with the code, or the
    /// `SECRET_REFERENCE_UNAVAILABLE` the route answers `503`).
    public Revealed reveal(AuthContext ac, String app, String section, String property, String clientRef,
                           String onBehalfOf) {
        String clientId = authorizeReveal(ac, app, clientRef);
        var coordinate = ConfigCoordinate.of(app, section, property, clientId);
        PlatformConfig c = configs.findByCoordinate(coordinate)
                .orElseThrow(() -> HttpError.notFound("Config", coordinate.path()));
        if (!c.isSecret()) {
            throw HttpError.badRequest("NOT_A_SECRET",
                    "this property is not a SECRET; read it with GET /api/config/{app}/{section}/{property}");
        }
        AuditLogRepository log = audit.orElseThrow(
                () -> HttpError.internal("AUDIT", "secret reveal is not wired to the audit log", null));
        String plaintext = switch (configs.reveal(c)) {
            case PlatformConfigRepository.SecretRead.Plaintext(var value, _) -> handedOut(c, value);
            case PlatformConfigRepository.SecretRead.NoKey() ->
                    throw HttpError.internal("REVEAL", "secret could not be decrypted: no encryption key is configured", null);
            case PlatformConfigRepository.SecretRead.Unreadable(var reason) ->
                    throw HttpError.internal("REVEAL", "secret could not be decrypted (" + reason + ")", null);
        };
        ObjectNode fields = Json.MAPPER.createObjectNode()
                .put("applicationCode", c.applicationCode())
                .put("section", c.section())
                .put("property", c.property());
        if (onBehalfOf != null) fields.put("onBehalfOf", onBehalfOf);
        try {
            log.insertBatch(List.of(new AuditLog(EntityType.AUDIT_LOG.generate(), "PLATFORM_CONFIG", c.id(),
                    "SECRET_REVEALED", fields, ac.principalId(), null, null, c.clientId(), clock.instant())));
        } catch (RuntimeException e) {
            throw HttpError.internal("AUDIT", "secret reveal could not be audited", e);
        }
        return new Revealed(c, plaintext);
    }

    /// The plaintext of a `SECRET` for the ingestion runtime, which fetches the
    /// secrets its ingestion's live definition binds (Go
    /// `FetchBoundSecretForIngestionRuntime`, owner ruling 2026-10-25). It is
    /// **not** a reveal: no reveal permission is asked and no `aud_logs` row is
    /// written. A runtime re-reads each bound secret about once a minute per
    /// route; that read is security telemetry instead (a log line, a counter and
    /// a last-fetched record, written by the caller).
    ///
    /// One caller, by convention: the runtime API's secret call, which has
    /// already decided the caller's right to this value (the runtime's identity,
    /// the lease, the live definition naming the secret, the client being
    /// active). Nothing else may call it; a person or an application reads a
    /// secret's value only through [#reveal], which is audited. The lookup is at
    /// `clientId`'s scope only (no global fallback). A reference is resolved for
    /// the row's own application and client ([#handedOut]).
    ///
    /// @return empty when nothing is set at that coordinate
    /// @throws UseCaseException validation `NOT_A_SECRET` for a `PLAIN` value; internal `REVEAL` when it cannot be
    ///                          decrypted (no key: this port's rule is that without an app key no secret is handed
    ///                          out); [SecretReferenceError#toUseCase] when a reference does not resolve
    public Optional<Revealed> fetchBoundSecretForIngestionRuntime(String app, String section, String property, String clientId) {
        var coordinate = ConfigCoordinate.of(app, section, property, clientId);
        Optional<PlatformConfig> found = configs.findByCoordinate(coordinate);
        if (found.isEmpty()) return Optional.empty();
        PlatformConfig c = found.get();
        if (!c.isSecret()) throw UseCaseException.validation("NOT_A_SECRET", "this property is not a SECRET");
        String plaintext = switch (configs.reveal(c)) {
            case PlatformConfigRepository.SecretRead.Plaintext(var value, _) -> handedOut(c, value);
            case PlatformConfigRepository.SecretRead.NoKey() ->
                    throw UseCaseException.internal("REVEAL", "secret could not be decrypted: no encryption key is configured", null);
            case PlatformConfigRepository.SecretRead.Unreadable(var reason) ->
                    throw UseCaseException.internal("REVEAL", "secret could not be decrypted (" + reason + ")", null);
        };
        return Optional.of(new Revealed(c, plaintext));
    }

    /// The value a caller is handed for the `SECRET` `c` whose stored
    /// plaintext is `plaintext`. **The one place a decrypted secret leaves
    /// this package** (through [#reveal], audited, and
    /// [#fetchBoundSecretForIngestionRuntime], the runtime's telemetry-only fetch): the plaintext itself, or, for an external secret
    /// reference (`aws-sm://`, `aws-ps://`), the secret it points at, resolved
    /// for `c`'s own application and client (resolution after decryption: a
    /// config secret is sealed at rest whatever its value).
    ///
    /// @throws UseCaseException [SecretReferenceError#toUseCase] when the reference does not resolve
    private String handedOut(PlatformConfig c, String plaintext) {
        if (!SecretReferences.isReference(plaintext)) return plaintext;
        return switch (references.resolve(plaintext, ownerOf(c.coordinate()))) {
            case Result.Ok<ResolvedSecret, SecretReferenceError>(var secret) -> secret.value();
            case Result.Err<ResolvedSecret, SecretReferenceError>(var e) -> throw e.toUseCase();
        };
    }

    // ── X-On-Behalf-Of ─────────────────────────────────────────────────────

    /// Who a service account says it acts for (`X-On-Behalf-Of`, recorded in
    /// the audit row of a set, delete or reveal). Honoured only from a
    /// service account; from anyone else `null` (a person acts for
    /// themselves). Longer than [#MAX_ON_BEHALF_OF] characters or holding a
    /// control character: 400 `INVALID_ON_BEHALF_OF`.
    public static String onBehalfOf(AuthContext ac, String raw) {
        String v = raw == null ? "" : raw.strip();
        if (v.isEmpty() || ac == null || ac.principalType() != PrincipalType.SERVICE) return null;
        if (v.codePointCount(0, v.length()) > MAX_ON_BEHALF_OF || v.codePoints().anyMatch(Character::isISOControl)) {
            throw HttpError.badRequest("INVALID_ON_BEHALF_OF", "X-On-Behalf-Of is at most 256 printable characters");
        }
        return v;
    }
}
