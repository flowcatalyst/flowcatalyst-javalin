package io.flowcatalyst.server;

import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.client.api.ClientApi;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.application.ClientConfigRepository;
import io.flowcatalyst.platform.application.api.ApplicationApi;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.audit.api.AuditLogApi;
import io.flowcatalyst.platform.auth.claims.DbClaimsResolver;
import io.flowcatalyst.platform.auth.token.TokenIssuer;
import io.flowcatalyst.platform.auth.login.SessionCookie;
import io.flowcatalyst.platform.auth.login.LoginApi;
import io.flowcatalyst.platform.auth.mfa.DomainPolicy;
import io.flowcatalyst.platform.auth.mfa.LoginMfaGate;
import io.flowcatalyst.platform.auth.mfa.MailSender;
import io.flowcatalyst.platform.auth.mfa.Mfa;
import io.flowcatalyst.platform.auth.mfa.MfaRepository;
import io.flowcatalyst.platform.auth.mfa.MfaToken;
import io.flowcatalyst.platform.auth.mfa.TrustedDeviceCookie;
import io.flowcatalyst.platform.auth.mfa.api.ChangePasswordApi;
import io.flowcatalyst.platform.auth.mfa.api.TwoFactorApi;
import io.flowcatalyst.platform.auth.clientselection.ClientSelectionApi;
import io.flowcatalyst.platform.auth.grant.GrantStore;
import io.flowcatalyst.platform.auth.grant.RefreshRotation;
import io.flowcatalyst.platform.auth.oidc.LoginStateRepository;
import io.flowcatalyst.platform.auth.oidc.OidcBridgeApi;
import io.flowcatalyst.platform.auth.oidc.OidcClients;
import io.flowcatalyst.platform.auth.oidc.OidcIpLimit;
import io.flowcatalyst.platform.mail.MailOutboxRepository;
import io.flowcatalyst.platform.mail.OutboxMailService;
import io.flowcatalyst.platform.notify.Notifications;
import io.flowcatalyst.platform.passkey.CeremonyRepository;
import io.flowcatalyst.platform.passkey.PasskeyRepository;
import io.flowcatalyst.platform.passkey.PasskeyService;
import io.flowcatalyst.platform.passkey.api.PasskeyApi;
import io.flowcatalyst.platform.passwordreset.PasswordResetApi;
import io.flowcatalyst.platform.passwordreset.PortalPasswords;
import io.flowcatalyst.platform.passwordreset.ResetLinks;
import io.flowcatalyst.platform.passwordreset.ResetTokenRepository;
import io.flowcatalyst.platform.resetapproval.ResetApprovalQueue;
import io.flowcatalyst.platform.resetapproval.ResetApprovalRepository;
import io.flowcatalyst.platform.resetapproval.api.ResetApprovalApi;
import io.flowcatalyst.platform.auth.oauth.AccessTokenReader;
import io.flowcatalyst.platform.auth.oauth.AuthRefreshApi;
import io.flowcatalyst.platform.auth.oauth.OAuthAuthorizeApi;
import io.flowcatalyst.platform.auth.oauth.OAuthDiscoveryApi;
import io.flowcatalyst.platform.auth.oauth.OAuthIntrospectionApi;
import io.flowcatalyst.platform.auth.oauth.OAuthIpLimits;
import io.flowcatalyst.platform.auth.oauth.OAuthState;
import io.flowcatalyst.platform.auth.oauth.OAuthTokenApi;
import io.flowcatalyst.platform.auth.oauth.OAuthUserinfoApi;
import io.flowcatalyst.platform.auth.ratelimit.Governor;
import io.flowcatalyst.platform.auth.ratelimit.RateLimit;
import io.flowcatalyst.platform.auth.ratelimit.RateLimitStores;
import io.flowcatalyst.platform.auth.token.ClaimLabels;
import io.flowcatalyst.platform.auth.login.BackoffPolicy;
import io.flowcatalyst.platform.auth.login.BackoffCheck;
import io.flowcatalyst.platform.bff.DashboardRepository;
import io.flowcatalyst.platform.bff.api.AuditLogsBff;
import io.flowcatalyst.platform.bff.api.DashboardBff;
import io.flowcatalyst.platform.bff.api.DebugBff;
import io.flowcatalyst.platform.bff.api.DeveloperBff;
import io.flowcatalyst.platform.bff.api.EventTypesBff;
import io.flowcatalyst.platform.bff.api.FilterOptionsBff;
import io.flowcatalyst.platform.bff.api.MeApi;
import io.flowcatalyst.platform.bff.api.RolesBff;
import io.flowcatalyst.platform.bff.api.ScheduledJobsBff;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.event.api.EventApi;
import io.flowcatalyst.platform.ingest.api.IngestApi;
import io.flowcatalyst.platform.eventtype.EventTypeRepository;
import io.flowcatalyst.platform.cors.CorsOriginRepository;
import io.flowcatalyst.platform.cors.api.CorsOriginApi;
import io.flowcatalyst.platform.cors.filter.CorsAllowlist;
import io.flowcatalyst.platform.cors.filter.CorsFilter;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.connection.api.ConnectionApi;
import io.flowcatalyst.platform.ingestion.api.IngestionApi;
import io.flowcatalyst.platform.dispatch.DispatchQueueSettings;
import io.flowcatalyst.platform.dispatch.RouterConfigDocumentBuilder;
import io.flowcatalyst.platform.dispatch.api.RouterConfigApi;
import io.flowcatalyst.platform.dispatchjob.DispatchJobReaper;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.api.DispatchJobApi;
import io.flowcatalyst.platform.dispatchjob.processing.ClientCodeResolver;
import io.flowcatalyst.platform.dispatchjob.processing.DeliveryCredentials;
import io.flowcatalyst.platform.dispatchjob.processing.ProcessingApi;
import io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.dispatchjob.settled.SettledApi;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolRepository;
import io.flowcatalyst.platform.dispatchpool.api.DispatchPoolApi;
import io.flowcatalyst.platform.docs.AppDocRepository;
import io.flowcatalyst.platform.docs.PublishedDocs;
import io.flowcatalyst.platform.docs.api.DocsApi;
import io.flowcatalyst.platform.eventtype.api.EventTypeApi;
import io.flowcatalyst.platform.emaildomainmapping.EmailDomainMappingRepository;
import io.flowcatalyst.platform.emaildomainmapping.api.EmailDomainMappingApi;
import io.flowcatalyst.platform.authadmin.AnchorDomainRepository;
import io.flowcatalyst.platform.authadmin.ClientAuthConfigRepository;
import io.flowcatalyst.platform.authadmin.IdpRoleMappingRepository;
import io.flowcatalyst.platform.authadmin.api.AuthAdminConfigApi;
import io.flowcatalyst.platform.identityprovider.IdentityProviderRepository;
import io.flowcatalyst.platform.identityprovider.api.ClientSecretEncryption;
import io.flowcatalyst.platform.identityprovider.api.IdentityProviderApi;
import io.flowcatalyst.platform.oauthclient.OAuthClientRepository;
import io.flowcatalyst.platform.oauthclient.api.OAuthClientApi;
import io.flowcatalyst.platform.portalapp.PortalAppRepository;
import io.flowcatalyst.platform.portalapp.api.PortalAppApi;
import io.flowcatalyst.platform.portalauth.PortalLoginFlowRepository;
import io.flowcatalyst.platform.portalauth.PortalSso;
import io.flowcatalyst.platform.portalidentity.PortalIdentityAccess;
import io.flowcatalyst.platform.portalauth.api.PortalAuthApi;
import io.flowcatalyst.platform.portalidentity.PortalIdentityRepository;
import io.flowcatalyst.platform.portalidentity.PortalInviteEmailer;
import io.flowcatalyst.platform.portalidentity.api.PortalUserApi;
import io.flowcatalyst.platform.loginattempt.LoginAttemptRepository;
import io.flowcatalyst.platform.loginattempt.api.LoginAttemptApi;
import io.flowcatalyst.platform.role.PermissionRepository;
import io.flowcatalyst.platform.role.RoleRepository;
import io.flowcatalyst.platform.role.api.RoleApi;
import io.flowcatalyst.platform.principal.AnchorDomains;
import io.flowcatalyst.platform.principal.ClientAccessGrantRepository;
import io.flowcatalyst.platform.principal.PrincipalRepository;
import io.flowcatalyst.platform.principal.api.PrincipalApi;
import io.flowcatalyst.platform.principal.operations.DeveloperSecrets;
import io.flowcatalyst.platform.openapispecs.OpenApiSpecRepository;
import io.flowcatalyst.platform.process.ProcessRepository;
import io.flowcatalyst.platform.process.api.ProcessApi;
import io.flowcatalyst.platform.publicapi.Branding;
import io.flowcatalyst.platform.publicapi.api.PublicApi;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.CredentialCsrf;
import io.flowcatalyst.platform.shared.auth.ProfileOnlyGate;
import io.flowcatalyst.platform.shared.auth.SessionCsrf;
import io.flowcatalyst.platform.scheduledjob.ScheduledJobInstanceRepository;
import io.flowcatalyst.platform.scheduledjob.ScheduledJobRepository;
import io.flowcatalyst.platform.sdksync.api.SdkSyncApi;
import io.flowcatalyst.platform.scheduledjob.api.ScheduledJobApi;
import io.flowcatalyst.platform.serviceaccount.OutboundCredentials;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountRepository;
import io.flowcatalyst.platform.serviceaccount.api.ServiceAccountApi;
import io.flowcatalyst.platform.serviceaccount.operations.RsaServiceAccountTokenMinter;
import io.flowcatalyst.platform.serviceaccount.operations.ServiceAccountTokenMinter;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.platform.subscription.api.SubscriptionApi;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.platformconfig.api.PlatformConfigApi;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.CorrelationId;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.openapi.FunctionManifestSchemaRoutes;
import io.flowcatalyst.platform.shared.openapi.FunctionOpenApiRoutes;
import io.flowcatalyst.platform.shared.openapi.Lockfile;
import io.flowcatalyst.platform.shared.openapi.SchemaValidation;
import io.flowcatalyst.platform.shared.openapi.SpecRoutes;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Handler;
import io.flowcatalyst.http.Routes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/// `WirePlatform`: instantiates every subdomain's repository + operations +
/// HTTP routes against the pool and registers them. The resulting routes are
/// the platform's complete public API surface.
///
/// Mirrors the Go phase split:
///
///   - `repos`    — one repository per subdomain (built here as aggregates land)
///   - `services` — auth provider, OAuth token service, webauthn, email/2FA, login
///   - public routes — everything OUTSIDE the auth middleware (login, public API,
///     password reset, `/oauth/authorize`, `/api/dispatch/process`)
///   - platform API — the authenticated surface: every `XxxApi.register(routes, state)`
///   - spec routes — unauthenticated OpenAPI/Swagger
///
/// Adding a subdomain is the same four-line ritual as in Go: build the repo,
/// build the use cases, build the api `State`, register it.
public final class Platform {

    private static final Logger LOG = LoggerFactory.getLogger(Platform.class);

    private final Env env;
    /// **The pool is chosen by the request, not by the handler class**
    /// (`docs/spec/admission.md` §11.7 part B). Every request-path repository
    /// below is built ONCE over [io.flowcatalyst.platform.shared.database.Pools#routed()]:
    /// its `getConnection()` resolves the physical pool from the current
    /// request's [io.flowcatalyst.http.Group] — `Admission.CURRENT`, bound by
    /// the Vert.x adapter around the whole before → handler → after chain —
    /// so the SAME repository instance correctly lands on `api`, `bff` or
    /// `dispatch` depending on which mount (`/api/**`, `/bff/**`, or the
    /// message router's own calls) is calling it right now. A checkout
    /// outside a request scope is a programming error and throws; background
    /// subsystems (the dispatch-job reaper below) hold `pools.background()`
    /// explicitly instead.
    private final DataSource pool;
    private final io.flowcatalyst.platform.shared.database.Pools pools;
    private final SigningKeys signingKeys;
    private final UnitOfWork uow;
    /// The payload store service (Go hand-off `docs/java-handoff-2026-11-20-payload-table.md`),
    /// built once by [Server]. The event and dispatch-job readers and the delivery callback
    /// resolve offloaded payloads through it; the writers (event ingest, the platform sink,
    /// directly created jobs) follow its switch, `FC_PAYLOAD_TABLE_WRITES`.
    private final PayloadService payloads;
    /// The external secret reference resolver (`docs/spec/secret-references.md`), built once by
    /// [Server]: the function secrets' desired document and the config secret reveal resolve
    /// through it, and their writes are checked against its allow-list.
    private final SecretReferences secretReferences;

    public Platform(Env env, io.flowcatalyst.platform.shared.database.Pools pools, SigningKeys signingKeys,
                    PayloadService payloads, SecretReferences secretReferences) {
        this.env = Objects.requireNonNull(env, "env");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.pool = pools.routed();
        this.signingKeys = Objects.requireNonNull(signingKeys, "signingKeys");
        this.payloads = Objects.requireNonNull(payloads, "payloads");
        this.secretReferences = Objects.requireNonNull(secretReferences, "secretReferences");
        // The platform's own events follow the writers' switch (payload rows held in the
        // database, never the store, inside a use case's transaction).
        this.uow = new UnitOfWork(pool, new PlatformSink(Json.MAPPER, payloads));
    }

    public UnitOfWork unitOfWork() {
        return uow;
    }

    /// Registers the whole platform surface on `routes`. Returns the started
    /// dispatch-job reaper (dispatch-seam spec §7) so the caller can stop it —
    /// `register` is the only place one gets constructed, so it is the only
    /// place that can hand the handle back.
    public DispatchJobReaper register(Routes routes) {
        // ── cross-cutting ────────────────────────────────────────────────
        CorrelationId.install(routes);
        HttpError.install(routes);
        // Built here, ahead of the authenticator, because the CORS filter (spec §9) must
        // answer a preflight before the bearer check ever runs; CorsOriginApi.register
        // below reuses the SAME repository instance and wires `onChange` to invalidate it.
        //
        // Over pools.api() EXPLICITLY, not the routed `pool` above: CorsAllowlist's
        // constructor loads its first snapshot eagerly, right here at boot — before any
        // request has ever bound an Admission scope — so a checkout over the routed
        // source would throw (admission.md §11.7 part B: no scope bound is a programming
        // error). CorsOriginApi's own routes are always under /api/, so this is the same
        // physical pool the routed source would have resolved for them anyway; only the
        // boot-time eager load actually needs the explicit pool.
        var corsOriginRepo = new CorsOriginRepository(pools.api());
        var corsAllowlist = new CorsAllowlist(corsOriginRepo::allowedOrigins, Duration.ofMillis(env.corsCacheTtlMs()), Clock.systemUTC());
        routes.before(cors(new CorsFilter(corsAllowlist)));
        // Cookie security (`docs/spec/cookie-hardening.md` §2, §3): ONE decision, computed
        // once here and passed both to the Authenticator (which cookie name extractToken
        // accepts) and to every SessionCookie this method mints below, so the mint side and
        // the enforcement side can never drift apart.
        var cookiesSecure = !env.authAllowTestHeaders();
        routes.before(authenticated(buildAuthenticator(cookiesSecure)));
        // An unsafe request the session cookie authenticated must come from this origin and
        // carry JSON (SessionCsrf, Go middleware.SessionCSRF); bearer callers are not affected.
        // Before the profile gate, so a refused request gets the same answer whatever the
        // caller's roles. The public base URL is trusted for a proxy that rewrites Host.
        routes.before(new SessionCsrf(SessionCsrf.publicOrigins(env.jwtIssuer())));
        // The public routes that sign a browser in or set its credentials (login CSRF;
        // CredentialCsrf, Go middleware.CredentialCSRF): JSON only for every caller, and
        // refused when a browser says another origin sent them. Exact paths, outside the
        // authenticator; every other public unsafe route is decided in
        // CredentialCsrfIntegrationTest.
        routes.before(new CredentialCsrf(SessionCsrf.publicOrigins(env.jwtIssuer())));
        // The profile-only gate (docs/spec/portal-apps.md §6): immediately after the
        // authenticator, so it sees exactly the AuthContext (or lack of one) the
        // authenticator bound, and before every other before-filter/handler.
        routes.before(ProfileOnlyGate.INSTANCE);
        // Request-schema validation (docs/spec/request-schema-validation.md §3): after the
        // authenticator (an unauthenticated caller is refused before its body is inspected)
        // and before every handler (a missing/malformed field never reaches a domain check).
        var lockfile = Lockfile.load(Json.MAPPER);
        routes.before(SchemaValidation.build(lockfile));

        // ── public routes (outside the bearer middleware) ────────────────
        // The session surface (auth-core §6.1): check-domain, login and logout
        // are public; /auth/me and /auth/login-history run inside the
        // authenticator (isPublicPath decides). /auth/refresh, change-password
        // and the 2FA routes land with the grant store and the MFA unit.
        var loginPrincipalRepo = new PrincipalRepository(pool);
        var loginAttemptRepo = new LoginAttemptRepository(pool);
        var loginMappingRepo = new EmailDomainMappingRepository(pool);
        var tokenIssuer = new TokenIssuer(signingKeys, new TokenIssuer.Config(env.jwtIssuer(), env.jwtIssuer(),
                env.jwtAccessTokenTtlSeconds(), TokenIssuer.ID_TOKEN_TTL_SECONDS, env.sessionTtlSeconds()));
        var backoff = new BackoffCheck(loginAttemptRepo, BackoffPolicy.fromEnv(env.reader()));
        // The second factor (auth-identity §6): TOTP secrets under the app key, e-mail
        // PINs through the mail transport, the pending /
        // enrol token derived from the session key, the trusted-device cookie secure
        // whenever the session cookie is (`cookiesSecure`, computed once above). The TOTP
        // label carries the live platform name.
        // Over pools.api() EXPLICITLY, not the routed `pool`: `mfaBranding.platformName()`
        // is read EAGERLY below (PasskeyService.Config.fromEnv), at boot, before any
        // Admission scope exists — same reasoning as corsOriginRepo above. Its own routes
        // (platform config) are always /api/, so this loses no pool-selection correctness
        // for its other, lazy (request-time) uses either.
        var mfaBranding = new Branding(new PlatformConfigRepository(pools.api()));
        // Outbound mail (auth-identity §9; mail-outbox §2): every caller here gets the
        // outbox — one PENDING row inserted in its own short transaction, returned at
        // once. MailSender (wired in Server, next to the reaper) is what actually
        // delivers, off this request path entirely, through SMTP-when-configured /
        // logging the same way MailService.fromEnv always resolved it.
        var mail = new OutboxMailService(new MailOutboxRepository(pool));
        var notices = new Notifications(mail, mfaBranding::platformName);
        var mfa = new Mfa(new MfaRepository(pool), Encryption.fromKeys(env.appKey(), env.appKeyPrevious()),
                MailSender.of(mail), mfaBranding::platformName, Mfa.Config.DEFAULT, Clock.systemUTC(), new AuditLogRepository(pool));
        var mfaTokens = new MfaToken(signingKeys.privateKey(), env.jwtIssuer());
        var trustedDeviceCookie = new TrustedDeviceCookie(cookiesSecure);
        var mfaGate = new LoginMfaGate(mfa, new DomainPolicy.Evaluator(loginMappingRepo), mfaTokens, trustedDeviceCookie);
        var loginState = new LoginApi.State(loginPrincipalRepo, loginMappingRepo,
                new IdentityProviderRepository(pool), loginAttemptRepo, backoff, tokenIssuer,
                new DbClaimsResolver(loginPrincipalRepo, new RoleRepository(pool)), mfaGate,
                new SessionCookie(cookiesSecure, (int) env.sessionTtlSeconds()), pool, Clock.systemUTC());
        LoginApi.register(routes, loginState);
        // The 2FA HTTP surface (auth-identity §6.3, §6.4, §6.6, §6.7) and
        // change-password's MFA interplay (§6.8) share LoginApi's own state
        // rather than duplicating principals/attempts/backoff/clock. GrantStore
        // is built here — earlier than the OAuth provider below — so
        // change-password can revoke every refresh token on a password change.
        var grantStore = new GrantStore(pool);
        // The mail-sending public routes' limiter (S2.7): the 2FA email
        // challenge and the password-reset request share its store and policies.
        var mailRateLimit = RateLimitStores.build(env.reader(), pool);
        var mailRateLimitPolicies = RateLimit.Policies.fromEnv(env.reader());
        TwoFactorApi.register(routes, new TwoFactorApi.State(loginState, mfa, new DomainPolicy.Evaluator(loginMappingRepo),
                mfaTokens, trustedDeviceCookie, new AuditLogRepository(pool), notices, mailRateLimit, mailRateLimitPolicies));
        ChangePasswordApi.register(routes, new ChangePasswordApi.State(loginState, mfa, trustedDeviceCookie, grantStore,
                notices));
        // Password reset (auth-identity §8): the link minter/mailer serves the public
        // /auth/password-reset/* flow here and the principal admin routes below. The
        // The approval queue (C4) is wired for real below — ruling I-Q19 keeps
        // requireStrongFactorForReset false, so it stays idle in production, but is
        // ported for feature parity. Portal confirm is late-bound (holder below).
        // Passkeys (auth-identity §7): the relying party from FC_WEBAUTHN_RP_ID / _ORIGINS
        // with the platform name read once at startup; registration and the credential
        // list are session-gated, authentication is public (isPublicPath) and shares the
        // login backoff budget.
        var passkeyRepo = new PasskeyRepository(pool);
        var passkeyService = new PasskeyService(PasskeyService.Config.fromEnv(env.reader(), mfaBranding.platformName()), passkeyRepo);
        PasskeyApi.register(routes, new PasskeyApi.State(passkeyService, passkeyRepo, new CeremonyRepository(pool), loginPrincipalRepo,
                uow, tokenIssuer, new SessionCookie(cookiesSecure, (int) env.sessionTtlSeconds()), notices, loginAttemptRepo, backoff, Clock.systemUTC()));
        // The portal identities are built later (after the OAuth-client store); the reset
        // confirm reaches them through this late-bound seam.
        var portalPasswordsHolder = new java.util.concurrent.atomic.AtomicReference<PortalPasswords>(PortalPasswords.notWired());
        PortalPasswords portalPasswords = new PortalPasswords() {
            @Override
            public java.util.Optional<Identity> find(String id) {
                return portalPasswordsHolder.get().find(id);
            }

            @Override
            public boolean setPasswordHash(String id, String hash) {
                return portalPasswordsHolder.get().setPasswordHash(id, hash);
            }
        };
        var resetTokenRepo = new ResetTokenRepository(pool);
        var resetLinks = new ResetLinks(resetTokenRepo, mail, mfaBranding::emailTheme, env.jwtIssuer(), Clock.systemUTC());
        var resetApprovalRepo = new ResetApprovalRepository(pool);
        var resetApprovalQueue = new ResetApprovalQueue(resetApprovalRepo, loginPrincipalRepo, notices, uow, env.jwtIssuer());
        // The confirm route signs an invited user in on success (app-managed-invitations §4):
        // the same tokenIssuer and a SessionCookie built from the same cookiesSecure/TTL the
        // login route uses above — the two cookies must never drift.
        PasswordResetApi.register(routes, new PasswordResetApi.State(resetLinks, resetTokenRepo, loginPrincipalRepo, uow, mfa,
                mfaTokens, new DomainPolicy.Evaluator(loginMappingRepo), grantStore, notices, portalPasswords,
                resetApprovalQueue, false, Clock.systemUTC(), tokenIssuer,
                new SessionCookie(cookiesSecure, (int) env.sessionTtlSeconds()), loginAttemptRepo,
                mailRateLimit, mailRateLimitPolicies));
        // /oauth/authorize and /auth/refresh are registered with the provider below, after the OAuth-client store.
        //   POST /api/dispatch/process (HMAC job-token auth) is registered below, alongside /api/dispatch/settled.

        // ── authenticated platform API ───────────────────────────────────
        // Registered in Go's wire_routes.go order.
        var eventTypeRepo = new EventTypeRepository(pool);
        EventTypeApi.register(routes, new EventTypeApi.State(eventTypeRepo, new ApplicationRepository(pool), uow));
        var connectionRepo = new ConnectionRepository(pool);
        // Who may name a service account on a connection/subscription, or ingest a job some
        // account will sign (docs/spec/security-fixes-2026-09-24.md S3.1/S3.2). Stateless over
        // the pool like every repository here, so built from its own instances.
        var signingReach = io.flowcatalyst.platform.serviceaccount.SigningReach.of(
                new ServiceAccountRepository(pool, Encryption.fromKeys(env.appKey(), env.appKeyPrevious())),
                new PrincipalRepository(pool), new ApplicationRepository(pool));
        ConnectionApi.register(routes, new ConnectionApi.State(connectionRepo, new ApplicationRepository(pool), uow, signingReach));
        var dispatchPoolRepo = new DispatchPoolRepository(pool);
        DispatchPoolApi.register(routes, new DispatchPoolApi.State(dispatchPoolRepo, uow));
        // R3′ (`docs/spec/router-config-auth.md`): the router-config document moved
        // here from the internal listener, behind ordinary bearer auth. Its own
        // repositories (not dispatchPoolRepo/subscriptionRepo above — those are
        // wired for other APIs) so this reads exactly as R3's Metrics wiring did.
        // Group.DISPATCH (admission.md §11.7): the router itself fetches this document —
        // over the routed source, which resolves to the DISPATCH physical pool for this
        // mount, exactly as pools.dispatch() would have.
        // The settings are resolved PER REQUEST, never here: an SQS deployment
        // without FC_DISPATCH_QUEUE_PREFIX must not stop the API tier booting —
        // nothing on it publishes (owner, 2026-09-14; the scheduler role keeps
        // its eager refusal in Server#schedulerPublisher). The route answers
        // 503 DISPATCH_QUEUE_UNCONFIGURED until the settings are usable, and
        // the boot says so once.
        try {
            DispatchQueueSettings.resolve(env);
        } catch (IllegalStateException e) {
            LOG.atWarn().setMessage("router-config document unavailable until the dispatch queue settings are fixed")
                    .addKeyValue("reason", e.getMessage())
                    .log();
        }
        RouterConfigApi.register(routes.in(Group.DISPATCH), new RouterConfigApi.State(
                () -> new RouterConfigDocumentBuilder(pool, DispatchQueueSettings.resolve(env))));
        var roleRepo = new RoleRepository(pool);
        var permissionRepo = new PermissionRepository(pool);
        RoleApi.register(routes, new RoleApi.State(roleRepo, permissionRepo, uow));
        var applicationRepo = new ApplicationRepository(pool);
        // Built here (ahead of the provisioning repositories below) because DeleteApplication's
        // APPLICATION_HAS_FUNCTIONS guard (function-api.md §4.2) needs it, and FunctionApi/
        // FunctionPolicyApi reuse this same instance at the end of this method (function-api.md §7 B1).
        var functionRepo = new io.flowcatalyst.platform.function.FunctionRepository(pool);
        // The provisioning routes (spec application.md §10) need the service-account,
        // principal and OAuth-client repositories plus the app-key encryption; these
        // repositories are stateless over the pool, so they are constructed again here
        // (and again below, where each aggregate's own API is wired) rather than
        // reordering this file to hoist a single shared instance.
        ApplicationApi.register(routes, new ApplicationApi.State(applicationRepo, new ClientConfigRepository(pool), roleRepo, uow,
                new ServiceAccountRepository(pool, Encryption.fromKeys(env.appKey(), env.appKeyPrevious())),
                new PrincipalRepository(pool), new OAuthClientRepository(pool, applicationRepo),
                Encryption.fromKeys(env.appKey(), env.appKeyPrevious()), functionRepo,
                // An integration that owns ingestions cannot stop being one (application.md §3.1).
                new io.flowcatalyst.platform.ingestion.IngestionRepository(pool)::countByApplication));
        var clientRepo = new ClientRepository(pool);
        ClientApi.register(routes, new ClientApi.State(clientRepo, new ApplicationRepository(pool), new ClientConfigRepository(pool), uow));
        var subscriptionRepo = new SubscriptionRepository(pool);
        SubscriptionApi.register(routes, new SubscriptionApi.State(subscriptionRepo, uow, connectionRepo, signingReach));
        // Ingestions (docs/spec/ingestion.md §8.13): mounted only while FC_INGESTION_ENABLED
        // is on, so off they answer 404. The permissions, roles and tables exist either way.
        // Platform config (docs/spec/platformconfig.md): the rules every write of a value runs,
        // shared by its own routes and by an ingestion's config entry and secrets (ingestion.md §11).
        // SECRET values are encrypted at rest under the app key (docs/spec/platformconfig.md §1.2).
        var platformConfigRepo = new PlatformConfigRepository(pool, Encryption.fromKeys(env.appKey(), env.appKeyPrevious()));
        var platformConfigRules = new PlatformConfigRules(platformConfigRepo, clientRepo,
                java.util.Optional.of(new AuditLogRepository(pool)), Clock.systemUTC(), secretReferences);
        // The runtime API's settings (FC_INGESTION_LEASE_SECONDS and the rest, ingestion.md §12.8)
        // are read whether or not the routes are mounted: a lease below two minutes is a startup
        // error either way, as Go's CheckIngestionLease is.
        var ingestionRuntime = io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings.fromEnv(env.reader());
        if (env.ingestionEnabled()) {
            var ingestions = ingestionState(pool, uow, applicationRepo, clientRepo, dispatchPoolRepo,
                    connectionRepo, new ServiceAccountRepository(pool, Encryption.fromKeys(env.appKey(), env.appKeyPrevious())),
                    eventTypeRepo, platformConfigRules, ingestionRuntime);
            // The trace routes (ingestion.md §14.4) with FC_INGESTION_TRACE_PICKUP_GRACE.
            IngestionApi.register(routes, ingestions,
                    io.flowcatalyst.platform.ingestion.IngestionTrace.Settings.fromEnv(env.reader()));
            // The runtime API (ingestion.md §12.7): poll, release, report, state, and (§13.1 to §13.3)
            // the jobs and events a runtime makes and the secrets it fetches. Its jobs and events go
            // through the payload table as the ingest routes' do (FC_PAYLOAD_TABLE_WRITES).
            io.flowcatalyst.platform.ingestion.api.IngestionRuntimeApi.register(routes,
                    io.flowcatalyst.platform.ingestion.api.IngestionRuntimeApi.State.of(
                            new io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository(pool, ingestions.services().repo(),
                                    ingestions.services().configs()),
                            ingestions.services(), ingestionRuntime, uow, new DispatchJobLifecycle(pool, payloads),
                            new EventRepository(pool, payloads), connectionRepo, new AuditLogRepository(pool)));
            // A set keeps what each apply was given in the artifact store (FC_FN_ARTIFACT_STORE,
            // beside the function artifacts; spec ingestion.md §10.4). Without one, an apply that
            // would record itself and every read of an archive answer 500
            // INGESTION_SET_ARCHIVE_UNAVAILABLE; a dry run still works.
            var setArchive = io.flowcatalyst.platform.function.artifact.ArtifactBlobStores.configure(env.fnArtifactStore())
                    .map(io.flowcatalyst.platform.ingestion.SetArchiveStore::over)
                    .orElseGet(io.flowcatalyst.platform.ingestion.SetArchiveStore::none);
            io.flowcatalyst.platform.ingestion.api.IngestionSetApi.register(routes, new io.flowcatalyst.platform.ingestion.api.IngestionSetApi.State(
                    ingestions.services(), new io.flowcatalyst.platform.ingestion.IngestionSetRepository(pool), setArchive, uow));
        }
        // Rows written before SECRET values were encrypted, or sealed before a secret was bound to
        // its row, are brought to the current form here, once per start (idempotent, compare-and-set
        // per row). Without a key it only logs the count: every SECRET read and write fails closed
        // until one is set. The conversion runs at boot, outside any admission scope, so over
        // pools.api() explicitly (same reasoning as mfaBranding above); the routes' repository uses
        // the routed pool.
        int convertedSecrets = new PlatformConfigRepository(pools.api(), Encryption.fromKeys(env.appKey(), env.appKeyPrevious()))
                .encryptLegacySecrets();
        if (convertedSecrets > 0) {
            LOG.atInfo().setMessage("platform config: secrets brought to the current storage")
                    .addKeyValue("count", convertedSecrets).log();
        }
        PlatformConfigApi.register(routes, new PlatformConfigApi.State(platformConfigRules, uow));
        var processRepo = new ProcessRepository(pool);
        ProcessApi.register(routes, new ProcessApi.State(processRepo, uow));
        CorsOriginApi.register(routes, new CorsOriginApi.State(corsOriginRepo, uow, corsAllowlist::invalidate));
        AuditLogApi.register(routes, new AuditLogApi.State(new AuditLogRepository(pool)));
        // Reset approvals (auth-identity §8.6, C4): the admin surface over the
        // queue wired above, alongside `PasswordResetApi`.
        ResetApprovalApi.register(routes, new ResetApprovalApi.State(resetApprovalRepo, loginPrincipalRepo, resetLinks, uow));

        var emailDomainMappingRepo = new EmailDomainMappingRepository(pool);
        EmailDomainMappingApi.register(routes, new EmailDomainMappingApi.State(emailDomainMappingRepo, uow));
        var anchorDomainRepo = new AnchorDomainRepository(pool);
        var authConfigRepo = new ClientAuthConfigRepository(pool);
        var idpRoleMappingRepo = new IdpRoleMappingRepository(pool);
        AuthAdminConfigApi.register(routes, new AuthAdminConfigApi.State(anchorDomainRepo, authConfigRepo, idpRoleMappingRepo, uow,
                ClientSecretEncryption.of(Encryption.fromKeys(env.appKey(), env.appKeyPrevious())),
                io.flowcatalyst.platform.role.RoleCeiling.RolePermissions.from(new RoleRepository(pool))));
        var identityProviderRepo = new IdentityProviderRepository(pool);
        // Built from `env`, not the process environment: fcdev loads its environment (and the app key it
        // generates) from a map, so reading System.getenv() here would silently disable encryption there.
        // The OIDC bridge's client cache (auth-identity §4.1, ruling Q1): the provider
        // API's change hook drops the cached client for an updated or deleted provider.
        var oidcClients = OidcClients.of(identityProviderRepo, emailDomainMappingRepo,
                Encryption.fromKeys(env.appKey(), env.appKeyPrevious()));
        IdentityProviderApi.register(routes, new IdentityProviderApi.State(identityProviderRepo, emailDomainMappingRepo, uow,
                ClientSecretEncryption.of(Encryption.fromKeys(env.appKey(), env.appKeyPrevious())), oidcClients::invalidate));
        LoginAttemptApi.register(routes, new LoginAttemptApi.State(new LoginAttemptRepository(pool)));
        // Reads a job's payload row beside it; resolves an offloaded payload through the
        // platform's payload service for delivery, the plan and the detail reads.
        var dispatchJobRepo = new DispatchJobRepository(pool, payloads);
        // The one owner of the dispatch-job status column (and of every insert into the table);
        // the repository above only reads. Over the same routed pool.
        // Creates the jobs of the ingest routes: their payloads follow the writers' switch.
        var dispatchJobLifecycle = new DispatchJobLifecycle(pool, payloads);
        // ClientCodeResolver over `clientRepo` (already built above for ClientApi) — the same
        // seam ProcessingApi's own SubscriberDelivery uses, wired here so the list DTOs'
        // `clientIdentifier` (catch-up-2026-09-22.md C1) is never a second implementation.
        DispatchJobApi.register(routes, new DispatchJobApi.State(dispatchJobRepo, uow, new ClientCodeResolver(clientRepo::findById)));
        // The reaper (dispatch-seam spec §7) is not leader-gated — every sweep is one
        // idempotent, status-guarded UPDATE — so it starts unconditionally here, unlike the
        // leader-gated loops Server starts. Returned below so Server.Running#stop() can
        // close it. It is a background sweep, not a request-path route, so its own
        // repository instance is built over pools.background() (admission.md §11.7's
        // BACKGROUND list names the dispatch-job reaper explicitly) — a second,
        // independent `DispatchJobRepository` over the same table as `dispatchJobRepo`
        // above (the repositories are stateless jOOQ wrappers, so a second instance is
        // just a different physical connection pool, not a different view of the data).
        var dispatchJobReaper = new DispatchJobReaper(new DispatchJobLifecycle(pools.background())).start();
        // /api/dispatch/settled and /api/dispatch/process (dispatch-seam spec §5, §6, §11):
        // public routes, registered below via Platform.isPublicPath; fail-closed on a missing
        // FLOWCATALYST_APP_KEY, matching Go's scheduler + processing/settled mount ("refuses to
        // start without it"). Both self-verify the same scheduler-signed per-job HMAC bearer, so
        // they share one HmacTokenVerifier instance.
        //
        // Group.DISPATCH (admission.md §11.7 part B): both routes are called only by the
        // message router. Part A gave them a second `DispatchJobRepository` instance built
        // over the DISPATCH physical pool explicitly; the routed source (§11.7 part B)
        // resolves the SAME physical pool for a Group.DISPATCH mount, so `dispatchJobRepo`
        // above — already built over `pool` — is reused here rather than duplicated: one
        // repository instance correctly serves both its `/api/dispatch-jobs*` (API_READ,
        // via the default) and these DISPATCH mounts.
        //
        // `deliveryCredentials`/`subscriberDelivery` are built UNCONDITIONALLY, unlike
        // `dispatchAuthVerifier` below: they need no app key of their own (a service
        // account's stored secret simply fails to decrypt without one, same as every other
        // `Encryption.fromKeys` consumer in this file — `ServiceAccountRepository` already
        // takes `Optional<Encryption>` for exactly this). `sign` (catch-up-2026-09-22.md
        // slice C3) is a lockfile-required, 100%-covered SDK route and must always be
        // registered; only `/api/dispatch/process` itself has a real reason to be
        // fail-closed on the app key (`dispatchAuthVerifier`, which verifies the router's
        // per-job HMAC bearer and has no meaning without it). Reusing these same two
        // instances for `ProcessingApi` below (rather than building a second copy) is what
        // makes `sign`'s answer and processing's real behaviour provably the same resolver
        // and the same request builder, not merely two implementations that happen to agree.
        //
        // DeliveryCredentials.resolve (docs/go-mirror/2026-09-22-delivery-credentials-handoff.md):
        // subscription.serviceAccountId -> subscription.connectionId -> connection.serviceAccountId
        // -> the application's oldest active service account's webhook credentials -> bare with a
        // reason. `subscriptionRepo`, `connectionRepo` and `applicationRepo` are already built
        // above (for SubscriptionApi/ConnectionApi/ApplicationApi); the service-account repository
        // is stateless over the pool like every other repository instance built more than once in
        // this file. The by-id (steps 1-2) and by-application (step 3, unchanged) resolvers share
        // `deliveryCredentialServiceAccounts`/`Clock.systemUTC()` but are two cache instances, each
        // behind its own one-minute memo (OutboundCredentials.cachedById / .cached).
        var deliveryCredentialServiceAccounts = new ServiceAccountRepository(pool,
                Encryption.fromKeys(env.appKey(), env.appKeyPrevious()));
        DeliveryCredentials deliveryCredentials = DeliveryCredentials.resolve(subscriptionRepo::findById,
                connectionRepo::findById, applicationRepo::findByCode,
                OutboundCredentials.cachedById(serviceAccountId ->
                        OutboundCredentials.resolveById(deliveryCredentialServiceAccounts, serviceAccountId), Clock.systemUTC()),
                OutboundCredentials.cached(applicationId ->
                        OutboundCredentials.resolve(deliveryCredentialServiceAccounts, applicationId), Clock.systemUTC()));
        var deliverySigningGuard = new io.flowcatalyst.platform.dispatchjob.processing.DeliverySigningGuard(
                subscriptionRepo::findById, connectionRepo::findById, signingReach);
        // ClientCodeResolver over `clientRepo` (already built above for ClientApi):
        // webhook-client-code spec R3 — the resolver caches a resolved identifier for the
        // process's life, so this shares the one repository instance rather than a second copy.
        SubscriberDelivery subscriberDelivery = new SubscriberDelivery(SubscriberDelivery.defaultClient(),
                new ClientCodeResolver(clientRepo::findById));
        // `sign`: a normal authenticated /api route (permission-gated, not router-facing),
        // so the default admission group — not Group.DISPATCH, reserved for the router's
        // own callback routes below.
        DispatchJobApi.registerSign(routes, "/api/dispatch-jobs",
                new DispatchJobApi.SignState(dispatchJobRepo, subscriberDelivery, deliveryCredentials, Clock.systemUTC(),
                        deliverySigningGuard));

        if (env.appKey() != null && !env.appKey().isBlank()) {
            var dispatchAuthVerifier = HmacTokenVerifier.fromAppKeys(env.appKey(), env.appKeyPrevious());
            SettledApi.register(routes.in(Group.DISPATCH), new SettledApi.State(dispatchJobLifecycle, dispatchAuthVerifier));
            ProcessingApi.register(routes.in(Group.DISPATCH), new ProcessingApi.State(dispatchJobRepo, dispatchJobLifecycle, dispatchAuthVerifier,
                    subscriberDelivery, deliveryCredentials, Clock.systemUTC(), payloads));
        } else {
            LOG.warn("FLOWCATALYST_APP_KEY not configured; /api/dispatch/settled and /api/dispatch/process are not mounted");
        }
        var appDocRepo = new AppDocRepository(pool);
        DocsApi.register(routes, new DocsApi.State(appDocRepo, applicationRepo, PublishedDocs.load()));
        var eventRepo = new EventRepository(pool, payloads);
        var eventApiState = new EventApi.State(eventRepo);
        EventApi.register(routes, eventApiState);
        // SDK ingest (docs/spec/sdk-ingest.md): infra batch inserts, no unit of work — the POSTs
        // alongside the GET-only EventApi/DispatchJobApi/AuditLogApi read surfaces above.
        // Group.DISPATCH (admission.md §11.7 part B): these are the "ingest" routes the
        // message router's own outbox processor calls, AND (below, `/bff/events/batch`)
        // a Group.BFF mount — exactly the case the routed source exists for: the SAME
        // repository instances (`eventRepo`, `dispatchJobRepo`, `clientRepo`,
        // `applicationRepo`, already built over `pool` above) correctly resolve DISPATCH's
        // physical pool for one mount and BFF's for the other, so nothing here needs its
        // own pools.dispatch()-bound copy any more.
        var ingestState = IngestApi.State.of(eventRepo, dispatchJobLifecycle,
                new AuditLogRepository(pool), clientRepo, applicationRepo, subscriptionRepo, connectionRepo, deliverySigningGuard);
        IngestApi.register(routes.in(Group.DISPATCH), ingestState);
        var principalRepo = new PrincipalRepository(pool);
        // Emailers, notifier and MFA are stubs until their subsystems land (docs/spec/principal.md §10);
        // the developer client-secret is encrypted under the app key from `env`, like the IdP secrets above.
        PrincipalApi.register(routes, new PrincipalApi.State(principalRepo, new ClientAccessGrantRepository(pool), roleRepo,
                applicationRepo, new ClientConfigRepository(pool), clientRepo, emailDomainMappingRepo, identityProviderRepo,
                AnchorDomains.inDatabase(pool), resetLinks, resetLinks, notices,
                mfa,
                Encryption.fromKeys(env.appKey(), env.appKeyPrevious()).map(DeveloperSecrets::withEncryption).orElseGet(DeveloperSecrets::unconfigured),
                uow));

        // serviceaccount (docs/spec/serviceaccount.md): webhook credentials are encrypted at rest
        // under the same app key as the developer secrets above. The token mint signs RS256 under
        // the platform signing key, exactly as the platform's own token service will, so a minted
        // bearer is accepted by this server's authenticator (issuer == audience, as buildAuthenticator).
        var serviceAccountRepo = new ServiceAccountRepository(pool, Encryption.fromKeys(env.appKey(), env.appKeyPrevious()));
        ServiceAccountTokenMinter serviceAccountTokenMinter =
                new RsaServiceAccountTokenMinter(signingKeys, env.jwtIssuer(), env.jwtIssuer());
        Function<List<String>, List<String>> flattenServiceAccountPermissions = roleNames -> roleNames.stream()
                .flatMap(name -> roleRepo.findByName(name).stream())
                .flatMap(role -> role.permissions().stream())
                .distinct()
                .sorted()
                .toList();
        // create() mints a CONFIDENTIAL OAuth client for the account (spec §4.1, §8) — its own
        // repository instance, stateless over the pool like the ApplicationApi.State ones above.
        ServiceAccountApi.register(routes, new ServiceAccountApi.State(serviceAccountRepo, principalRepo, uow,
                new OAuthClientRepository(pool, applicationRepo), clientRepo, Encryption.fromKeys(env.appKey(), env.appKeyPrevious()),
                serviceAccountTokenMinter, flattenServiceAccountPermissions, roleRepo));

        // oauthclient (docs/spec/auth-core.md §3.6, §6.3; A-22 secret-rotation grace;
        // portal-apps.md §4.5 portalAppId): client secrets are encrypted at rest under
        // the same app key as the developer and service-account secrets above. portalAppRepo
        // is built here (ahead of its own portal-identity wiring below) purely to resolve
        // portalAppId on OAuth-client create/update — read-only from this surface's view.
        // Registered in Go's wire_routes.go order — right after serviceaccount, ahead of
        // the /oauth/* token routes that do not exist yet (Phase 3, still TODO above).
        var oauthClientRepo = new OAuthClientRepository(pool, applicationRepo);
        var portalAppRepo = new PortalAppRepository(pool);
        OAuthClientApi.register(routes, new OAuthClientApi.State(oauthClientRepo, uow,
                Encryption.fromKeys(env.appKey(), env.appKeyPrevious()), portalAppRepo, principalRepo));

        // portal identity + portal apps + portal auth (auth-identity spec §3.2, §3.3,
        // §5.1-§5.5, §5.7, §11.2, §11.8; portal-apps.md §3, §4.4): the admin APIs
        // (`/api/portal-users*`, `/api/portal-apps*`, inside the authenticator) and the
        // portal plane's own public auth surface (`/portal/*`, isPublicPath below). The
        // portal SSO start/callback (§5.6) and the `/oauth/token` `ptu_` branch (§5.8)
        // are wired against these same repository instances by a later unit.
        var portalEnvReader = env.reader();
        var portalIdentityRepo = new PortalIdentityRepository(pool);
        var portalAccess = new PortalIdentityAccess(portalIdentityRepo, uow);
        portalPasswordsHolder.set(portalAccess);
        PortalUserApi.register(routes, new PortalUserApi.State(portalIdentityRepo, clientRepo, oauthClientRepo,
                identityProviderRepo, portalAppRepo, uow, new io.flowcatalyst.platform.portalidentity.PortalInvites(resetLinks)));
        PortalAppApi.register(routes, new PortalAppApi.State(portalAppRepo, oauthClientRepo, clientRepo, portalIdentityRepo, uow,
                Encryption.fromKeys(env.appKey(), env.appKeyPrevious())));
        var portalLoginFlowRepo = new PortalLoginFlowRepository(pool);
        PortalAuthApi.register(routes, new PortalAuthApi.State(portalLoginFlowRepo, oauthClientRepo, portalIdentityRepo,
                identityProviderRepo, grantStore, RateLimitStores.build(portalEnvReader, pool),
                RateLimit.Policies.fromEnv(portalEnvReader), new io.flowcatalyst.platform.portalidentity.PortalInvites(resetLinks),
                portalAppRepo));

        // The OAuth / OIDC provider (auth-core §6.2, §6.2a, §6.2b). /oauth/authorize
        // and /auth/refresh are public (isPublicPath); the token, introspection,
        // revocation, userinfo and discovery routes run INSIDE the authenticator, which
        // lets a request with no credentials through and 401s an explicit bad bearer
        // (ruling I-Q4). Per-IP throttles sit in front as `before` filters.
        var envReader = env.reader();
        // grantStore was built above, alongside the 2FA / change-password wiring.
        var oauthState = new OAuthState(oauthClientRepo, loginPrincipalRepo, serviceAccountRepo, grantStore,
                new RefreshRotation(grantStore, Clock.systemUTC(), env.refreshTokenTtlSeconds()), tokenIssuer, new AccessTokenReader(buildVerifier()),
                new DbClaimsResolver(loginPrincipalRepo, roleRepo), ClaimLabels.of(clientRepo, applicationRepo),
                Encryption.fromKeys(env.appKey(), env.appKeyPrevious()), loginAttemptRepo,
                RateLimitStores.build(envReader, pool), RateLimit.Policies.fromEnv(envReader),
                new Governor(Governor.Config.oauthTokenClient(envReader)), signingKeys, env.jwtIssuer(), Clock.systemUTC(),
                portalAccess, portalAppRepo, env.refreshTokenTtlSeconds());
        OAuthIpLimits.register(routes, oauthState, new Governor(Governor.Config.oauthTokenIp(envReader)));
        OAuthAuthorizeApi.register(routes, oauthState, new SessionCookie(cookiesSecure, (int) env.sessionTtlSeconds()));
        OAuthTokenApi.register(routes, oauthState);
        OAuthIntrospectionApi.register(routes, oauthState);
        OAuthUserinfoApi.register(routes, oauthState);
        OAuthDiscoveryApi.register(routes, oauthState);
        AuthRefreshApi.register(routes, oauthState);
        // Client selection (auth-core §6.5): the tenants a user may work in and a
        // switch that mints the same full-authority token /auth/refresh would.
        ClientSelectionApi.register(routes, new ClientSelectionApi.State(loginPrincipalRepo, clientRepo,
                new ClientAccessGrantRepository(pool), tokenIssuer, new DbClaimsResolver(loginPrincipalRepo, roleRepo),
                ClaimLabels.of(clientRepo, applicationRepo)));

        // The OIDC bridge, employee plane (auth-identity §4): start, callback, session
        // end, behind the §4.11 per-IP bucket that /portal/* shares. The portal sink
        // (§5.6) is a seam until the portal unit lands.
        OidcIpLimit.register(routes, new Governor(Governor.Config.oidcBridge(envReader)));
        var loginStateRepo = new LoginStateRepository(pool);
        // The portal SSO sink (§5.6) sits behind the bridge's callback; the bridge
        // state is built with the sink, and the sink's own state points back at it
        // for the callback URL. A holder breaks the construction cycle.
        var sinkHolder = new java.util.concurrent.atomic.AtomicReference<PortalSso>();
        var bridgeState = new OidcBridgeApi.State(oidcClients, loginStateRepo, loginPrincipalRepo,
                loginMappingRepo, identityProviderRepo, loginAttemptRepo, idpRoleMappingRepo, roleRepo, oauthClientRepo, uow,
                tokenIssuer, new SessionCookie(cookiesSecure, (int) env.sessionTtlSeconds()),
                (ctx, st, claims) -> sinkHolder.get().complete(ctx, st, claims), env.jwtIssuer(), Clock.systemUTC());
        OidcBridgeApi.register(routes, bridgeState);
        var portalSso = new PortalSso(new PortalSso.State(portalLoginFlowRepo, portalIdentityRepo, clientRepo, portalAppRepo, uow, grantStore,
                oidcClients, loginStateRepo, bridgeState, Clock.systemUTC()));
        sinkHolder.set(portalSso);
        portalSso.register(routes);

        var scheduledJobRepo = new ScheduledJobRepository(pool);
        ScheduledJobApi.register(routes, new ScheduledJobApi.State(scheduledJobRepo, new ScheduledJobInstanceRepository(pool), uow));
        // The SDK self-registration surface (docs/spec/sdksync.md). Registered
        // AFTER the aggregates because it assembles THEIR commands from the
        // SAME repository instances — a second set would read a different
        // connection's view of rows the aggregate had just written.
        // This is also where `openapispecs` reaches the router: the unit was
        // complete but unregistered, and `/openapi/sync` is its only route.
        var openApiSpecRepo = new OpenApiSpecRepository(pool);
        // function-invocation.md §4.2: the two generic syncs below (pools, scheduled
        // jobs) have no `source` column of their own, so they read the linked-object
        // ids from fn_trigger_objects to skip a function-owned row in their
        // remove/archive sweep — the operations themselves stay free of `fn_` knowledge.
        var triggerObjectRepo = new io.flowcatalyst.platform.function.TriggerObjectRepository(pool);
        SdkSyncApi.register(routes, new SdkSyncApi.State(applicationRepo, eventTypeRepo, roleRepo, subscriptionRepo,
                connectionRepo, clientRepo, processRepo, dispatchPoolRepo, scheduledJobRepo, openApiSpecRepo,
                appDocRepo, principalRepo, uow, triggerObjectRepo, new ClientConfigRepository(pool)));

        // function platform API (docs/spec/function-api.md, work package B, slices B1-B3): Java-first,
        // outside the lockfile (spec §0) — every route is named in parity/surface.json instead.
        // functionRepo/clientRepo/applicationRepo are the same instances built above.
        var functionVersionRepo = new io.flowcatalyst.platform.function.FunctionVersionRepository(pool);
        var functionHostRepo = new io.flowcatalyst.platform.function.FunctionHostRepository(pool);
        var functionPolicyRepo = new io.flowcatalyst.platform.function.ClientPolicyRepository(pool);
        // §5.1 step 5, §8 P9: chosen ONCE here, the composition root — `off` is refused
        // outright unless FLOWCATALYST_DEV_MODE=true, so it cannot reach a production
        // task definition by typo or by intent (Signatures#resolve's own doc).
        // FC_FN_TRUST_ROOT (function-host-reconciler.md §0, §1.4): blank uses the
        // committed Sigstore public-good root, same as before that variable existed;
        // set, it points at an operator-supplied trusted_root.json (a private Sigstore
        // instance) — the ONE resolution rule [Signatures#resolve(SignaturesMode,boolean,String)]
        // holds, the function host's own `HostEnv` calls the very same method.
        var functionSignatures = io.flowcatalyst.platform.function.artifact.Signatures.resolve(
                env.fnSignaturesMode(), env.routerDevMode(), env.fnTrustRootPath());
        // function-invocation.md §4 (slice I2): publish validation + promote/delete/status-change
        // reconciliation of the function's own dispatch pool, subscriptions and scheduled jobs.
        // `subscriptionRepo`/`dispatchPoolRepo`/`scheduledJobRepo`/`eventTypeRepo`/`applicationRepo`/
        // `serviceAccountRepo` are the SAME instances already built above for their own aggregates'
        // APIs — the reconciliation reads and writes through the one repository each aggregate uses
        // everywhere else, never a second connection's view of the same rows.
        // function-public-routes.md §1 (slice F1): domain claim/verify/release + route
        // sync. functionDomainRepo/functionRouteRepo are shared with FunctionDomainApi
        // below — the same instances FunctionTriggerSync reconciles fn_routes through.
        var functionDomainRepo = new io.flowcatalyst.platform.function.FunctionDomainRepository(pool);
        var functionRouteRepo = new io.flowcatalyst.platform.function.FunctionRouteRepository(pool);
        // function-context.md §1 (D4a): platform-stored config/secrets. Same
        // Encryption.fromKeys(...) resolution every other secret-at-rest repository uses
        // (ServiceAccountRepository, ClientSecretEncryption) — Optional.empty() when
        // FLOWCATALYST_APP_KEY is unset, never a fallback to plaintext. Built ahead of
        // functionTriggerSync below — its plan() needs it too (function-manifest-authoring.md M2.1).
        var functionSettingsRepo = new io.flowcatalyst.platform.function.FunctionSettingsRepository(
                pool, Encryption.fromKeys(env.appKey(), env.appKeyPrevious()), secretReferences);
        var functionTriggerSync = new io.flowcatalyst.platform.function.operations.FunctionTriggerSync(
                subscriptionRepo, dispatchPoolRepo, scheduledJobRepo, eventTypeRepo, triggerObjectRepo,
                applicationRepo, serviceAccountRepo, functionVersionRepo, env.functionLimits(),
                env.fnPoolUrlTemplate(), functionDomainRepo, functionRouteRepo, functionRepo, functionSettingsRepo);
        // function-artifact-upload.md §2: the composition root's single resolution rule —
        // a value-taking factory over the raw string, never the process environment read
        // directly (`fcdev start`'s own default is set through the SAME Env field).
        var functionArtifactStore =
                io.flowcatalyst.platform.function.artifact.ArtifactBlobStores.configure(env.fnArtifactStore());
        io.flowcatalyst.platform.function.api.FunctionApi.register(routes,
                new io.flowcatalyst.platform.function.api.FunctionApi.State(functionRepo, applicationRepo, clientRepo, uow,
                        functionVersionRepo, functionHostRepo, functionPolicyRepo, env.functionLimits(),
                        functionSignatures, functionTriggerSync, triggerObjectRepo, subscriptionRepo, dispatchPoolRepo,
                        scheduledJobRepo, functionSettingsRepo, Encryption.fromKeys(env.appKey(), env.appKeyPrevious()),
                        functionArtifactStore));
        io.flowcatalyst.platform.function.api.FunctionPolicyApi.register(routes,
                new io.flowcatalyst.platform.function.api.FunctionPolicyApi.State(
                        functionPolicyRepo, clientRepo, uow, env.functionLimits()));
        // B2 (spec §6): the control plane a function host calls — /control/functions/*, already
        // inside the authenticator (Platform#isPlatformPath).
        io.flowcatalyst.platform.function.api.FunctionControlApi.register(routes,
                new io.flowcatalyst.platform.function.api.FunctionControlApi.State(
                        functionRepo, functionVersionRepo, functionHostRepo, uow, serviceAccountRepo, functionSettingsRepo,
                        applicationRepo, eventTypeRepo, eventRepo, functionRouteRepo, functionArtifactStore,
                        // dispatch.create (function-context.md §3a): the jobs a function creates go
                        // through the same lifecycle (and payload switch) as the ingest routes' jobs.
                        java.util.Optional.of(new io.flowcatalyst.platform.function.api.FunctionDispatch.Wiring(
                                dispatchJobLifecycle, dispatchPoolRepo, connectionRepo, env.fnPoolUrlTemplate()))));
        // function-public-routes.md §1 (slice F1): domains + route sync's own routes.
        // Amended by function-domains-no-dns.md: a claim is verified by being made,
        // so there is no resolver and no dev-mode flag to wire here at all.
        io.flowcatalyst.platform.function.api.FunctionDomainApi.register(routes,
                new io.flowcatalyst.platform.function.api.FunctionDomainApi.State(functionDomainRepo, functionRouteRepo,
                        functionRepo, uow));

        // public, pre-login reads (spec docs/spec/publicapi.md): outside the authenticator via isPublicPath, outside the lockfile
        PublicApi.register(routes, new PublicApi.State(new Branding(platformConfigRepo), env.ingestionEnabled()));

        // ── spec + docs (unauthenticated) ────────────────────────────────
        // `lockfile` was already loaded above, ahead of the routes.before wiring,
        // so SchemaValidation and SpecRoutes serve the exact same parsed document.
        new SpecRoutes(lockfile).register(routes);
        // function-openapi.md §2: functions.openapi.json's own bytes, unauthenticated,
        // beside SpecRoutes for the same reason — tooling fetches it without a token.
        new FunctionOpenApiRoutes(Lockfile.load(Json.MAPPER, "openapi/functions.openapi.json")).register(routes);
        // function-manifest-authoring.md M1.3: the manifest's own JSON Schema, unauthenticated,
        // beside FunctionOpenApiRoutes for the same reason — an editor fetches it with no token.
        new FunctionManifestSchemaRoutes(Lockfile.load(Json.MAPPER, "schemas/function-manifest.schema.json"))
                .register(routes);

        // ── SPA's own BFF routes + /api/me (docs/spec/bff.md) ─────────────
        // Cookie- or bearer-authenticated, same Authenticator as /api (both
        // match `Platform.isPlatformPath`); `LockfileCoverageTest` excludes
        // `/bff/*` and `/api/me*` by design (bff spec §1). The aggregate
        // mounts reuse the SAME handlers/state as their `/api` registrations
        // above under a second base path (Go `registerBFF`/`registerAt`).
        // Every `/bff/**` registration carries Group.BFF flatly (admission.md
        // §11.7: "`/bff/**` → BFF", not split by read/write); `/api/me*` is
        // deliberately left ungrouped — it is under `/api/`, not `/bff/`, and
        // every route is a read, so it takes the API_READ default.
        Routes bff = routes.in(Group.BFF);
        // admission.md §11.7 part B: DashboardRepository (BFF-only) and every repository
        // shared with an `/api` sibling below are ALL built over the same routed `pool` —
        // the pool is chosen by the request's group, not by which repository instance a
        // handler happens to close over, so a `/bff/**` call lands on the BFF physical
        // pool and its `/api/**` sibling lands on the API pool through the exact same
        // repository object. Part A's separate pools.bff()-bound DashboardRepository copy
        // is retired in favour of this.
        DashboardBff.register(bff, new DashboardBff.State(new DashboardRepository(pool)));
        FilterOptionsBff.register(bff, new FilterOptionsBff.State(clientRepo, eventTypeRepo, applicationRepo));
        DeveloperBff.register(bff, new DeveloperBff.State(applicationRepo, openApiSpecRepo, eventTypeRepo, uow,
                lockfile::json));
        EventTypesBff.register(bff, new EventTypesBff.State(eventTypeRepo, applicationRepo, uow));
        RolesBff.register(bff, new RolesBff.State(roleRepo, permissionRepo, applicationRepo, uow));
        AuditLogsBff.register(bff, new AuditLogsBff.State(new AuditLogRepository(pool), uow));
        ScheduledJobsBff.register(bff, new ScheduledJobsBff.State(scheduledJobRepo,
                new ScheduledJobInstanceRepository(pool), clientRepo, applicationRepo));
        MeApi.register(routes, new MeApi.State(principalRepo, applicationRepo, clientRepo, new ClientConfigRepository(pool)));
        EventApi.registerAt(bff, "/bff/events", eventApiState);
        IngestApi.registerEventsBatchAt(bff, "/bff/events/batch", ingestState);
        DispatchJobApi.registerAt(bff, "/bff/dispatch-jobs",
                new DispatchJobApi.State(dispatchJobRepo, uow, new ClientCodeResolver(clientRepo::findById)));
        // The `sign` twin (catch-up-2026-09-22.md slice C3) — the SAME `deliveryCredentials`/
        // `subscriberDelivery` instances built above, unconditionally, reused here exactly as
        // for `/api/dispatch-jobs/{id}/sign`.
        DispatchJobApi.registerSign(bff, "/bff/dispatch-jobs",
                new DispatchJobApi.SignState(dispatchJobRepo, subscriberDelivery, deliveryCredentials, Clock.systemUTC(),
                        deliverySigningGuard));
        ProcessApi.registerAt(bff, "/bff/processes", new ProcessApi.State(processRepo, uow));
        DebugBff.register(bff, new DebugBff.State(eventRepo, dispatchJobRepo));

        LOG.info("platform API wired");
        return dispatchJobReaper;
    }

    /// RS256 over the current + previous public key, issuer == audience ==
    /// `FC_JWT_ISSUER`; shared by the authenticator and the provider's
    /// token reader so the two can never disagree about a token.
    private JwtVerifier buildVerifier() {
        var verificationKeys = signingKeys.rotation().verificationKeys().stream()
                .map(SigningKeys.PublicKeyEntry::publicKey)
                .toList();
        return new JwtVerifier(new JwtVerifier.Config(env.jwtIssuer(), JwtVerifier.RsaKeys.of(verificationKeys)));
    }

    /// The bearer/cookie authenticator over [#buildVerifier()]. `cookiesSecure` is the
    /// SAME decision [#register] computed once and used to mint every `SessionCookie`
    /// below — [SessionCookie#nameFor(boolean)] turns it into the ONE cookie name
    /// `extractToken` will accept (`docs/spec/cookie-hardening.md` §3).
    private Authenticator buildAuthenticator(boolean cookiesSecure) {
        var verifier = buildVerifier();
        // The store-backed resolver: a cookie session is re-resolved from the
        // principal and role stores on every request, and a bearer that
        // carries roles but no scope has its permissions flattened from them
        // (auth-core §3.5, Go provider.ResolveClaims / FlattenPermissions).
        var resolver = new DbClaimsResolver(new PrincipalRepository(pool), new RoleRepository(pool));
        return new Authenticator(verifier, resolver,
                Authenticator.Config.of(env.authAllowTestHeaders(), SessionCookie.nameFor(cookiesSecure)));
    }

    /// Go applies the Authenticator to the chi Group that holds every
    /// platform route, and mounts the public surface on the parent router.
    /// Javalin has no groups, so the same partition is expressed as a path
    /// predicate: the middleware runs for the platform prefixes and skips the
    /// routes Go registers outside the group.
    static Handler authenticated(Authenticator authenticator) {
        return ctx -> {
            // A NO_DB request (the SPA catch-all answering an unknown /api/*
            // path, the spec routes, the router's and metrics' own surfaces)
            // can never borrow a connection, and none of those routes read
            // a session — so the authenticator, whose session lookup needs
            // the principal table, must not run for it. Before this check a
            // signed-in browser hitting an unknown /api path made the lookup
            // fail against the NO_DB pool guard and logged a warning with a
            // stack trace per request (observability audit, 2026-09-14).
            if (ctx.group() == io.flowcatalyst.http.Group.NO_DB) {
                return;
            }
            if (isPlatformPath(ctx) && !isPublicPath(ctx)) {
                authenticator.handle(ctx);
            }
        };
    }

    /// Scopes the CORS filter (spec §9) to the platform surface, the same
    /// way [#authenticated] scopes the authenticator — the SPA's own static
    /// assets are same-origin and need no CORS headers.
    static Handler cors(CorsFilter filter) {
        return ctx -> {
            if (isPlatformPath(ctx)) {
                filter.handle(ctx);
            }
        };
    }

    static boolean isPlatformPath(Exchange ctx) {
        String p = ctx.path();
        return p.startsWith("/api/") || p.startsWith("/auth/") || p.startsWith("/oauth/")
                || p.startsWith("/bff/") || p.startsWith("/portal/") || p.startsWith("/.well-known/")
                // function-api.md §2: the control plane (B2) runs inside the authenticator like
                // every other platform route — it is not public — added now so B2 only adds routes.
                || p.startsWith("/control/");
    }

    /// `registerPublicRoutes` + `registerSpecRoutes` in Go.
    static boolean isPublicPath(Exchange ctx) {
        String p = ctx.path();
        return p.equals("/auth/login") || p.equals("/auth/logout") || p.equals("/auth/check-domain")
                || p.equals("/auth/refresh")
                // Go mounts userinfo on the public router (wire_public.go): an identity token
                // must reach the handler, which validates it itself (auth-core §6.2 O5).
                || p.equals("/oauth/userinfo")
                // The six token-gated 2FA routes (auth-identity §6.4, ruling I-Q20):
                // a pending or enrol MfaToken stands in for a session. Every other
                // /auth/2fa/* route and both change-password routes stay inside the
                // authenticator.
                || p.equals("/auth/2fa/verify") || p.equals("/auth/2fa/challenge/email")
                || p.equals("/auth/2fa/enroll/totp/begin") || p.equals("/auth/2fa/enroll/totp/confirm")
                || p.equals("/auth/2fa/enroll/email/begin") || p.equals("/auth/2fa/enroll/email/confirm")
                || p.startsWith("/auth/password-reset/") || p.equals("/auth/password-setup/request")
                || p.equals("/auth/webauthn/authenticate/begin") || p.equals("/auth/webauthn/authenticate/complete")
                || p.startsWith("/portal/")
                || p.startsWith("/api/public/") || p.equals("/api/config/platform")
                || p.equals("/oauth/authorize")
                || p.equals("/api/dispatch/process")
                || p.equals("/api/dispatch/settled")
                || p.equals("/api/openapi.json") || p.equals("/api/openapi.yaml");
    }

    /// The ingestion routes' dependencies over the routed pool: the definitions, failures and
    /// runtime reports are read and written there, with the platform's own repositories for what
    /// a definition names (docs/spec/ingestion.md §8.13).
    static IngestionApi.State ingestionState(javax.sql.DataSource pool, io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork uow,
                                             ApplicationRepository apps, ClientRepository clients,
                                             DispatchPoolRepository pools, ConnectionRepository connections,
                                             ServiceAccountRepository serviceAccounts, EventTypeRepository eventTypes,
                                             PlatformConfigRules platformConfig,
                                             io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings runtime) {
        // Live runtimes are those that polled within one lease (FC_INGESTION_LEASE_SECONDS).
        var runtimeKinds = new io.flowcatalyst.platform.ingestion.IngestionRuntimeKinds(pool, runtime.lease(), Clock.systemUTC());
        var resolver = new io.flowcatalyst.platform.ingestion.IngestionResolver(apps, clients, pools, connections,
                serviceAccounts, eventTypes);
        var repo = new io.flowcatalyst.platform.ingestion.IngestionRepository(pool);
        var services = new io.flowcatalyst.platform.ingestion.operations.IngestionServices(repo,
                new io.flowcatalyst.platform.ingestion.IngestionFailureRepository(pool), resolver, runtimeKinds,
                new io.flowcatalyst.platform.ingestion.ConfigEntries(pool, repo), platformConfig, Clock.systemUTC());
        return new IngestionApi.State(services, runtimeKinds, apps, clients, new AuditLogRepository(pool), uow);
    }
}
