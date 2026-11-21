package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.PrincipalType;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [IngestionAuthoring] (`docs/spec/ingestion.md` §8.5; Go `hardening_test.go`'s
/// `TestCheckAuthor`, `TestCheckAuthor_SuppliedSecrets`,
/// `TestRequireKindPermission_*` and the authoring half of `TestSftpHostKey`).
class IngestionAuthoringTest {

    private static final String ROUTE = "platform:ingestion:ingestion:route";
    private static final String IDENTITY = "platform:ingestion:ingestion:runtime-identity";
    private static final String SECRETS = "platform:ingestion:ingestion:bind-secrets";
    private static final IngestionAuthoring.KindRequirements NO_KIND_PERMISSIONS = kind -> "";

    private static AuthContext who(Scope scope, PrincipalType type, String... perms) {
        return new AuthContext("prn_author000001", type, scope, null, null, scope == Scope.ANCHOR ? List.of() : List.of("clt_1"),
                List.of(), List.of(), true, List.of(perms), null);
    }

    private static AuthContext anchor(String... perms) {
        return who(Scope.ANCHOR, null, perms);
    }

    /// The code the check refuses with; `""` when it allows.
    private static String code(AuthContext ac, Definition current, Definition live, Definition next, List<String> supplied) {
        return code(ac, current, live, next, supplied, NO_KIND_PERMISSIONS);
    }

    private static String code(AuthContext ac, Definition current, Definition live, Definition next, List<String> supplied,
                               IngestionAuthoring.KindRequirements kinds) {
        try {
            IngestionAuthoring.checkAuthor(ac, new SecretSteering.Change(current, live, next, supplied), kinds);
            return "";
        } catch (UseCaseException e) {
            assertThat(e.error()).isInstanceOf(UseCaseError.Authorization.class);
            return e.code();
        }
    }

    private static Definition renamed(Definition d, String name) {
        return new Definition(name, d.keepFailedPayloads(), d.source(), d.split(), d.target());
    }

    private static Definition withSource(Definition d, Source s) {
        return new Definition(d.name(), d.keepFailedPayloads(), s, d.split(), d.target());
    }

    private static final Definition SQS = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders\"}", NONE));
    private static final Definition SQS_KEYED = parse(definition(
            "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders\",\"credential\":{\"accessKeyId\":\"AKIAORDERS\",\"secretAccessKey\":{\"name\":\"aws-key\"}}}", NONE));

    private static Definition sftpAt(String host, String secret, String extra) {
        return parse(definition("{\"kind\":\"sftp\",\"host\":\"" + host + "\",\"port\":22,\"directory\":\"/in\",\"username\":\"u\","
                + "\"credential\":{\"name\":\"" + secret + "\"},\"every\":\"PT5M\"" + extra + "}", NONE));
    }

    private static final Definition SFTP = sftpAt("sftp.example.com", "pw", "");

    /// Go `TestCheckAuthor`: R4a, the runtime's own AWS identity, and R4d, naming secrets.
    @Test
    void checkAuthor() {
        assertThat(code(anchor(), null, null, SQS, List.of())).isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");
        assertThat(code(anchor(IDENTITY), null, null, SQS, List.of())).isEmpty();
        assertThat(code(anchor(), SQS, SQS, renamed(SQS, "Renamed"), List.of()))
                .as("the live source already uses the identity: a change elsewhere needs nothing more").isEmpty();
        Definition otherQueue = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"payments\"}", NONE));
        assertThat(code(anchor(), SQS, SQS, otherQueue, List.of())).as("pointing the identity at another queue")
                .isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");
        assertThat(code(anchor(), SQS, null, renamed(SQS, "Renamed"), List.of())).as("nothing live yet: as a create")
                .isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");

        assertThat(code(anchor(), null, null, SFTP, List.of())).as("a create that names a secret")
                .isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(code(anchor(), null, null, SQS_KEYED, List.of())).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(code(anchor(SECRETS), null, null, SFTP, List.of())).isEmpty();
        var s = (Source.Sftp) SFTP.source();
        Definition sameHost = renamed(withSource(SFTP, new Source.Sftp(s.host(), s.port(), "/in/new", s.username(), s.credential(),
                s.knownHosts(), s.acceptAnyHostKey(), s.include(), s.every())), "Renamed");
        assertThat(code(anchor(), SFTP, SFTP, sameHost, List.of()))
                .as("same host, same secrets: a directory or a name changes nothing the secret is sent to").isEmpty();
        assertThat(code(anchor(), SFTP, SFTP, sftpAt("evil.example.net", "pw", ""), List.of()))
                .as("the same secret sent to another host").isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(code(anchor(), SFTP, SFTP, sftpAt("sftp.example.com", "payroll-password", ""), List.of()))
                .as("another secret sent to the same host").isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        Definition noSecret = parse(definition("{\"kind\":\"http\",\"auth\":{\"kind\":\"flowcatalyst-token\",\"application\":\"orders\"}}", NONE));
        assertThat(code(anchor(), null, null, noSecret, List.of())).as("naming no secret needs neither").isEmpty();
    }

    /// Go `TestCheckAuthor_SuppliedSecrets`: a secret whose value the same write
    /// supplies is the author's own.
    @Test
    void suppliedSecretsAreTheAuthorsOwn() {
        AuthContext none = anchor();
        Definition live = sftpAt("sftp.example.com", "pw", "");
        Definition renamedSecret = sftpAt("sftp.example.com", "feed-credential", "");
        assertThat(code(none, live, live, renamedSecret, List.of("feed-credential"))).isEmpty();
        assertThat(code(none, live, live, renamedSecret, List.of())).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(code(none, live, live, renamedSecret, List.of("another"))).as("a value for some other name does not cover this one")
                .isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(code(none, null, null, renamedSecret, List.of("feed-credential"))).as("a create too").isEmpty();

        Definition moved = sftpAt("other.example.net", "pw", "");
        assertThat(code(none, live, live, moved, List.of())).isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(code(none, live, live, moved, List.of("pw"))).isEmpty();
    }

    /// Go `TestSftpHostKey`, its authoring half: accepting any host key, newly,
    /// needs bind-secrets; already on, nothing more.
    @Test
    void acceptingAnyHostKeyNeedsBindSecrets() {
        Definition keyed = sftpAt("sftp.example.com", "pw", ",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"");
        Definition anyKey = sftpAt("sftp.example.com", "pw", ",\"acceptAnyHostKey\":true");
        assertThatThrownBy(() -> IngestionAuthoring.checkAuthor(anchor(), new SecretSteering.Change(keyed, keyed, anyKey, List.of()), NO_KIND_PERMISSIONS))
                .hasMessageContaining("accepting any sftp host key").hasMessageContaining("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
        assertThat(code(anchor(SECRETS), keyed, keyed, anyKey, List.of())).isEmpty();
        assertThat(code(anchor(), anyKey, anyKey, renamed(anyKey, "Renamed"), List.of())).as("already on: nothing more").isEmpty();
        assertThat(code(anchor(), null, null, anyKey, List.of())).as("a create").isEqualTo("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED");
    }

    /// Go `TestRequireKindPermission_RouteNeedsAnchor`.
    @Test
    void theRoutePermissionCountsOnlyAtAnchorTier() {
        AuthContext anchor = who(Scope.ANCHOR, PrincipalType.SERVICE, ROUTE, "x:y:z:w");
        AuthContext client = who(Scope.CLIENT, PrincipalType.SERVICE, ROUTE, "x:y:z:w");
        IngestionAuthoring.requireKindPermission(anchor, "camel-route", ROUTE);
        assertThatThrownBy(() -> IngestionAuthoring.requireKindPermission(client, "camel-route", ROUTE))
                .hasMessageContaining("INGESTION_ROUTE_ANCHOR_REQUIRED");
        assertThat(IngestionAuthoring.holdsKindPermission(client, ROUTE)).isFalse();
        IngestionAuthoring.requireKindPermission(client, "mix", "x:y:z:w"); // an extension's own permission is not tier-bound
        assertThatThrownBy(() -> IngestionAuthoring.requireKindPermission(who(Scope.ANCHOR, null), "camel-route", ROUTE))
                .hasMessageContaining("INGESTION_KIND_PERMISSION_REQUIRED")
                .hasMessageContaining("permission required for source kind camel-route: " + ROUTE);
        IngestionAuthoring.requireKindPermission(client, "plain", "");
        IngestionAuthoring.requireKindPermission(null, "plain", "");
        assertThatThrownBy(() -> IngestionAuthoring.requireKindPermission(null, "mix", "x:y:z:w"))
                .hasMessageContaining("INGESTION_KIND_PERMISSION_REQUIRED");
    }

    private record RouteCase(String name, AuthContext ac, String wants) {
    }

    /// Go `TestRequireKindPermission_RoutesArePipelineOrAdmin` (owner ruling 2026-10-25).
    @Test
    void routesAreWrittenByAPipelineOrAnAdministrator() {
        String p = "platform:ingestion:ingestion:";
        String[] routeAuthor = {p + "view", p + "create", p + "update", ROUTE, SECRETS};
        List<String> admin = new ArrayList<>(List.of(p + "delete", p + "promote"));
        admin.addAll(List.of(routeAuthor));
        List<RouteCase> cases = List.of(
                new RouteCase("a user with the route-author role", who(Scope.ANCHOR, PrincipalType.USER, routeAuthor), "INGESTION_ROUTE_PIPELINE_REQUIRED"),
                new RouteCase("a user with route only", who(Scope.ANCHOR, PrincipalType.USER, ROUTE), "INGESTION_ROUTE_PIPELINE_REQUIRED"),
                new RouteCase("a principal of no type with route only", who(Scope.ANCHOR, null, ROUTE), "INGESTION_ROUTE_PIPELINE_REQUIRED"),
                new RouteCase("a pipeline's service account with the route-author role", who(Scope.ANCHOR, PrincipalType.SERVICE, routeAuthor), ""),
                new RouteCase("an ingestion administrator (a user)", who(Scope.ANCHOR, PrincipalType.USER, admin.toArray(String[]::new)), ""),
                new RouteCase("super-admin's wildcard", who(Scope.ANCHOR, PrincipalType.USER, "platform:*:*:*"), ""),
                new RouteCase("an operator", who(Scope.ANCHOR, PrincipalType.USER, p + "view", p + "update", p + "test"), "INGESTION_KIND_PERMISSION_REQUIRED"),
                new RouteCase("a pipeline below anchor tier", who(Scope.CLIENT, PrincipalType.SERVICE, routeAuthor), "INGESTION_ROUTE_ANCHOR_REQUIRED"));
        for (RouteCase c : cases) {
            if (c.wants().isEmpty()) {
                IngestionAuthoring.requireKindPermission(c.ac(), "camel-route", ROUTE);
                assertThat(IngestionAuthoring.holdsKindPermission(c.ac(), ROUTE)).as(c.name()).isTrue();
                continue;
            }
            assertThatThrownBy(() -> IngestionAuthoring.requireKindPermission(c.ac(), "camel-route", ROUTE)).as(c.name())
                    .hasMessageContaining(c.wants());
            assertThat(IngestionAuthoring.holdsKindPermission(c.ac(), ROUTE)).as(c.name()).isFalse();
        }
        // Another kind's declared permission is not a route: a user may hold it.
        IngestionAuthoring.requireKindPermission(who(Scope.ANCHOR, PrincipalType.USER, "x:y:z:w"), "mix", "x:y:z:w");
    }

    /// The kind's permission is asked of the stored definition's kind and the
    /// new one's: changing a route, turning an ingestion into one, and turning
    /// one into something else all need it; a built-in kind asks nothing.
    @Test
    void aKindsPermissionCoversTheStoredAndTheNewDefinition() {
        Definition route = parse(definition("{\"kind\":\"custom\",\"type\":\"camel-route\",\"settings\":{\"yaml\":\"- from: direct:x\"}}", NONE));
        Definition mix = parse(definition("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"feed\":\"a\"}}", NONE));
        Map<String, String> declared = Map.of("camel-route", ROUTE, "mix", "platform:ingestion:ingestion:mix");
        IngestionAuthoring.KindRequirements kinds = k -> declared.getOrDefault(k, "");
        AuthContext admin = who(Scope.ANCHOR, PrincipalType.USER, SECRETS, IDENTITY, "platform:ingestion:ingestion:delete");
        assertThat(code(admin, null, null, route, List.of(), kinds)).isEqualTo("INGESTION_KIND_PERMISSION_REQUIRED");
        assertThat(code(admin, SQS, SQS, route, List.of(), kinds)).as("turning one into a route").isEqualTo("INGESTION_KIND_PERMISSION_REQUIRED");
        assertThat(code(admin, route, route, SQS, List.of(), kinds)).as("turning a route into something else").isEqualTo("INGESTION_KIND_PERMISSION_REQUIRED");
        assertThat(code(admin, null, null, mix, List.of(), kinds)).isEqualTo("INGESTION_KIND_PERMISSION_REQUIRED");
        AuthContext mixer = who(Scope.ANCHOR, PrincipalType.USER, SECRETS, "platform:ingestion:ingestion:mix");
        assertThat(code(mixer, null, null, mix, List.of(), kinds)).isEmpty();
        assertThat(code(anchor(SECRETS, IDENTITY), null, null, SQS, List.of(), kind -> {
            throw new AssertionError("a built-in kind declares no permission: " + kind);
        })).isEmpty();
        AuthContext routeAdmin = who(Scope.ANCHOR, PrincipalType.USER, SECRETS, IDENTITY, ROUTE, "platform:ingestion:ingestion:delete");
        assertThat(code(routeAdmin, route, route, SQS, List.of(), kinds)).isEmpty();
    }
}
