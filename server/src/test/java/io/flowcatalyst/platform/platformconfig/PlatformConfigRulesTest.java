package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.PrincipalType;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.anchor;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.run;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.serviceAccount;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The access rules of platform config, as tables (`docs/spec/platformconfig.md` §3; Go
/// `config_gate_test.go`, `service_test.go`): the view/manage gate, the application
/// confinement, the reveal rule, the client reach, the client reference and `X-On-Behalf-Of`.
class PlatformConfigRulesTest {

    private static final String RUN = run();
    private static final String ORDERS = "orders" + RUN;
    private static final String BILLING = "billing" + RUN;
    private static final String ORDERS_ID = ConfigFixtures.application(ORDERS);
    private static final String BILLING_ID = ConfigFixtures.application(BILLING);
    private static final String ACME_IDENT = "acme" + RUN;
    private static final String ACME = ConfigFixtures.client(ACME_IDENT);
    private static final String OTHER = ConfigFixtures.client("other" + RUN);
    static {
        ConfigFixtures.clientConfig(ORDERS_ID, ACME, true);
        ConfigFixtures.clientConfig(BILLING_ID, OTHER, true);
        ConfigFixtures.clientConfig(BILLING_ID, ACME, false);
    }
    /// A service account with acme explicitly, and one with no explicit clients.
    private static final String SA_EXPLICIT = ConfigFixtures.serviceAccountPrincipal(BILLING_ID, List.of(ACME));
    private static final String SA_APP = ConfigFixtures.serviceAccountPrincipal(ORDERS_ID, List.of());

    private static final PlatformConfigRules RULES = ConfigFixtures.rules(Optional.of(ConfigFixtures.freshKey()));

    private static boolean allowed(ThrowingCallable call) {
        try {
            call.call();
            return true;
        } catch (UseCaseException e) {
            assertThat(e.error()).as("a refusal is an authorization or not-found error, not %s", e.error())
                    .isInstanceOfAny(UseCaseError.Authorization.class, UseCaseError.NotFound.class);
            return false;
        } catch (Throwable t) {
            throw new AssertionError(t);
        }
    }

    private static String code(ThrowingCallable call) {
        try {
            call.call();
            return "OK";
        } catch (UseCaseException e) {
            return e.error().code();
        } catch (Throwable t) {
            throw new AssertionError(t);
        }
    }

    private record GateCase(String name, AuthContext ac, boolean view, boolean manage) {
    }

    /// Go `TestRequireConfigGate`, in Java's terms: anchor scope grants nothing; the
    /// application-service permissions need an application-bound account; below anchor tier
    /// the admin permission is the gate (Java has no access grants, config-permissions.md
    /// §A.3). Mutants: an `isAnchor()` pass restored; the `isApplicationScoped()` condition
    /// dropped from the application-service path; view accepted for manage.
    @Test
    void theViewAndManageGate() {
        var cases = List.of(
                new GateCase("unauthenticated", null, false, false),
                new GateCase("anchor with no permission (scope is reach, not authority)", anchor(), false, false),
                new GateCase("anchor with config view only", anchor("platform:admin:config:view"), true, false),
                new GateCase("anchor with view and manage", anchor("platform:admin:config:view", "platform:admin:config:manage"), true, true),
                new GateCase("super-admin wildcard", anchor("platform:*:*:*"), true, true),
                new GateCase("application service account with the application-service permissions",
                        serviceAccount(SA_APP, List.of(ORDERS_ID), "platform:application-service:config:view",
                                "platform:application-service:config:manage"), true, true),
                new GateCase("application-service permissions need an application-bound account",
                        anchor("platform:application-service:config:view", "platform:application-service:config:manage"), false, false),
                new GateCase("application service account with an unrelated permission",
                        serviceAccount(SA_APP, List.of(ORDERS_ID), "platform:application-service:event-type:view"), false, false),
                new GateCase("below anchor tier with the admin permissions",
                        tenant(List.of(ACME), List.of(), true, "platform:admin:config:view", "platform:admin:config:manage"), true, true),
                new GateCase("below anchor tier without a permission", tenant(List.of(ACME), List.of(), true), false, false));
        var wrong = new ArrayList<String>();
        for (var c : cases) {
            boolean view = allowed(() -> RULES.authorizeRead(c.ac(), ORDERS));
            boolean manage = allowed(() -> RULES.authorizeWrite(c.ac(), ORDERS));
            if (view != c.view() || manage != c.manage()) {
                wrong.add(c.name() + ": view=" + view + " manage=" + manage);
            }
        }
        assertThat(wrong).isEmpty();
        // Below anchor tier the application-service permission is still bound to the application
        // (Go: the grants decide there; Java has none). Mutant: the binding check of the
        // application-service path dropped.
        var clientTierSa = tenant(List.of(ACME), List.of(ORDERS_ID), false, "platform:application-service:config:view");
        assertThat(allowed(() -> RULES.authorizeRead(clientTierSa, ORDERS))).isTrue();
        assertThat(code(() -> RULES.authorizeRead(clientTierSa, BILLING))).isEqualTo("FORBIDDEN");
        assertThat(code(() -> RULES.authorizeRead(anchor(), ORDERS))).isEqualTo("PERMISSION_REQUIRED");
        assertThat(code(() -> RULES.authorizeRead(null, ORDERS))).isEqualTo("UNAUTHENTICATED");
    }

    private record ConfineCase(String name, AuthContext ac, String app, boolean allowed) {
    }

    /// Go `TestConfineApp`: an anchor-tier caller restricted to some applications touches only
    /// those — another application and an unknown code are the same 403. Mutant: the
    /// confinement skipped for a holder of the admin permission.
    @Test
    void anApplicationScopedAnchorIsConfinedToItsApplications() {
        String view = "platform:admin:config:view";
        var scoped = new AuthContext(EntityType.PRINCIPAL.generate(), PrincipalType.USER, Scope.ANCHOR, null, null,
                List.of("*"), List.of(), List.of(ORDERS_ID), false, List.of(view), null);
        var none = new AuthContext(EntityType.PRINCIPAL.generate(), PrincipalType.USER, Scope.ANCHOR, null, null,
                List.of("*"), List.of(), List.of(), false, List.of(view), null);
        var cases = List.of(
                new ConfineCase("all-applications anchor reads any", anchor(view), BILLING, true),
                new ConfineCase("scoped anchor reads its own", scoped, ORDERS, true),
                new ConfineCase("scoped anchor refused another app", scoped, BILLING, false),
                new ConfineCase("scoped anchor refused an unknown code", scoped, "nope" + RUN, false),
                new ConfineCase("scoped anchor with no applications refused", none, ORDERS, false),
                new ConfineCase("non-anchor holder of the admin permission is not application-confined",
                        tenant(List.of(ACME), List.of(ORDERS_ID), false, view), BILLING, true));
        var wrong = new ArrayList<String>();
        for (var c : cases) {
            if (allowed(() -> RULES.authorizeRead(c.ac(), c.app())) != c.allowed()) wrong.add(c.name());
        }
        assertThat(wrong).isEmpty();
        assertThat(code(() -> RULES.authorizeRead(scoped, BILLING))).isEqualTo("FORBIDDEN");
        assertThat(code(() -> RULES.authorizeRead(scoped, "nope" + RUN))).as("unknown and unbound answer alike").isEqualTo("FORBIDDEN");
    }

    private record RevealCase(String name, AuthContext ac, String app, String clientRef, boolean allowed) {
    }

    /// Go `TestAuthorizeReveal` + `TestAuthorizeReveal_ServiceAccountLinkedClients`. Mutants:
    /// reveal implied by view+manage; the anchor requirement on the admin permission dropped;
    /// the application-service path not bound to the application; the "below anchor tier,
    /// client values only" rule dropped; the client check of a client-scoped value dropped.
    @Test
    void theRevealRule() {
        String admin = "platform:admin:config:reveal";
        String appSvc = "platform:application-service:config:reveal";
        var cases = List.of(
                new RevealCase("all-applications anchor with the admin permission", anchor(admin), ORDERS, "", true),
                new RevealCase("super-admin wildcard, a client named by identifier", anchor("platform:*:*:*"), ORDERS, ACME_IDENT, true),
                new RevealCase("admin without reveal, even with view and manage",
                        anchor("platform:admin:config:view", "platform:admin:config:manage"), ORDERS, "", false),
                new RevealCase("the admin permission needs anchor tier",
                        tenant(List.of(ACME), List.of(), true, admin), ORDERS, ACME_IDENT, false),
                new RevealCase("own application's service account with the permission",
                        serviceAccount(SA_APP, List.of(ORDERS_ID), appSvc), ORDERS, "", true),
                new RevealCase("own application's service account without the permission (no implicit grant)",
                        serviceAccount(SA_APP, List.of(ORDERS_ID)), ORDERS, "", false),
                new RevealCase("service account refused another application",
                        serviceAccount(SA_APP, List.of(ORDERS_ID), appSvc), BILLING, "", false),
                new RevealCase("the application-service permission does not reach every application",
                        anchor(appSvc), ORDERS, "", false),
                new RevealCase("service account: a client its application is enabled for",
                        serviceAccount(SA_APP, List.of(ORDERS_ID, BILLING_ID), appSvc), ORDERS, ACME_IDENT, true),
                new RevealCase("service account: a client its application is not enabled for",
                        serviceAccount(SA_APP, List.of(ORDERS_ID, BILLING_ID), appSvc), BILLING, ACME_IDENT, false),
                new RevealCase("service account: the application-wide value",
                        serviceAccount(SA_APP, List.of(ORDERS_ID, BILLING_ID), appSvc), BILLING, "", true),
                new RevealCase("client-tier service account: its client's value in its application",
                        tenant(List.of(ACME), List.of(ORDERS_ID), false, appSvc), ORDERS, ACME_IDENT, true),
                new RevealCase("client-tier service account: the application-wide value is refused",
                        tenant(List.of(ACME), List.of(ORDERS_ID), false, appSvc), ORDERS, "", false),
                new RevealCase("client-tier service account: another client is refused",
                        tenant(List.of(OTHER), List.of(ORDERS_ID), false, appSvc), ORDERS, ACME_IDENT, false),
                new RevealCase("client-tier service account: another application is refused",
                        tenant(List.of(ACME), List.of(ORDERS_ID), false, appSvc), BILLING, ACME_IDENT, false),
                new RevealCase("client-tier account bound to no application is refused",
                        tenant(List.of(ACME), List.of(), false, appSvc), ORDERS, ACME_IDENT, false));
        var wrong = new ArrayList<String>();
        for (var c : cases) {
            if (allowed(() -> RULES.authorizeReveal(c.ac(), c.app(), c.clientRef())) != c.allowed()) wrong.add(c.name());
        }
        assertThat(wrong).isEmpty();
    }

    /// Go `TestAuthorizeReveal_ClientResolution`: the reference resolves to the id, and only
    /// after the permission check — an unauthorised caller gets the same plain 403 for a real
    /// and an unknown client. Mutant: the client resolved before the permission check.
    @Test
    void theRevealResolvesTheClientOnlyForAnAuthorisedCaller() {
        assertThat(RULES.authorizeReveal(anchor("platform:admin:config:reveal"), ORDERS, ACME_IDENT)).isEqualTo(ACME);
        assertThat(RULES.authorizeReveal(anchor("platform:admin:config:reveal"), ORDERS, "")).isNull();
        assertThat(code(() -> RULES.authorizeReveal(anchor("platform:admin:config:reveal"), ORDERS, "nobody" + RUN)))
                .isEqualTo("Client_NOT_FOUND");
        for (String ref : List.of(ACME_IDENT, "nobody" + RUN)) {
            assertThat(code(() -> RULES.authorizeReveal(anchor(), ORDERS, ref))).as(ref).isEqualTo("PERMISSION_REQUIRED");
        }
    }

    /// Go `TestResolveClientID`: id, identifier and the identifier in another case name one
    /// client; blank is the global value; an unknown client is 404, never a row key.
    @Test
    void aClientReferenceResolvesToTheClientId() {
        assertThat(RULES.resolveClientId(null)).isNull();
        assertThat(RULES.resolveClientId("  ")).isNull();
        assertThat(RULES.resolveClientId(ACME)).isEqualTo(ACME);
        assertThat(RULES.resolveClientId(ACME_IDENT)).isEqualTo(ACME);
        assertThat(RULES.resolveClientId(ACME_IDENT.toUpperCase(java.util.Locale.ROOT))).isEqualTo(ACME);
        assertThat(RULES.resolveClientId(" " + ACME_IDENT + " ")).isEqualTo(ACME);
        assertThatThrownBy(() -> RULES.resolveClientId("nobody" + RUN)).isInstanceOf(UseCaseException.class)
                .extracting(e -> ((UseCaseException) e).error().code()).isEqualTo("Client_NOT_FOUND");
    }

    private record ReachCase(String name, AuthContext ac, String app, boolean readAcme, boolean readOther,
                             boolean writeAcme, boolean writeGlobal) {
    }

    /// Go `TestReachFor`. Mutants: an application's service account given everything; the
    /// explicit client list ignored; a caller below anchor tier allowed the global write.
    @Test
    void theClientReach() {
        var person = new AuthContext(EntityType.PRINCIPAL.generate(), PrincipalType.USER, Scope.ANCHOR, null, null,
                List.of("*"), List.of(), List.of(ORDERS_ID, BILLING_ID), false, List.of(), null);
        var cases = List.of(
                new ReachCase("all-applications administrator", anchor(), ORDERS, true, true, true, true),
                new ReachCase("person confined to applications", person, ORDERS, true, true, true, true),
                new ReachCase("service account with explicit clients", serviceAccount(SA_EXPLICIT, List.of(ORDERS_ID, BILLING_ID)),
                        BILLING, true, false, true, true),
                new ReachCase("service account, application enabled for acme", serviceAccount(SA_APP, List.of(ORDERS_ID, BILLING_ID)),
                        ORDERS, true, false, true, true),
                new ReachCase("service account, application enabled for another client",
                        serviceAccount(SA_APP, List.of(ORDERS_ID, BILLING_ID)), BILLING, false, true, false, true),
                new ReachCase("below anchor tier, own client (id:identifier claim)",
                        tenant(List.of(ACME + ":" + ACME_IDENT), List.of(), true), ORDERS, true, false, true, false));
        var wrong = new ArrayList<String>();
        for (var c : cases) {
            var r = RULES.reachFor(c.ac(), c.app());
            if (r.canRead(ACME) != c.readAcme() || r.canRead(OTHER) != c.readOther() || r.canWrite(ACME) != c.writeAcme()
                    || r.canWrite(null) != c.writeGlobal() || !r.canRead(null)) {
                wrong.add(c.name() + ": " + r);
            }
        }
        assertThat(wrong).isEmpty();
    }

    /// Go `TestOnBehalfOf`: honoured only from a service account, trimmed; a control character
    /// or more than 256 characters is 400.
    @Test
    void onBehalfOfIsHonouredOnlyFromAServiceAccount() {
        var sa = serviceAccount(SA_APP, List.of(ORDERS_ID));
        assertThat(PlatformConfigRules.onBehalfOf(sa, "  alice@example.com ")).isEqualTo("alice@example.com");
        assertThat(PlatformConfigRules.onBehalfOf(anchor(), "mallory")).as("a person's header is ignored").isNull();
        assertThat(PlatformConfigRules.onBehalfOf(sa, null)).isNull();
        assertThat(PlatformConfigRules.onBehalfOf(sa, "x".repeat(256))).hasSize(256);
        for (String bad : List.of("a\nb", "x".repeat(257))) {
            assertThatThrownBy(() -> PlatformConfigRules.onBehalfOf(sa, bad)).isInstanceOf(UseCaseException.class)
                    .extracting(e -> ((UseCaseException) e).error().code()).isEqualTo("INVALID_ON_BEHALF_OF");
        }
    }
}
