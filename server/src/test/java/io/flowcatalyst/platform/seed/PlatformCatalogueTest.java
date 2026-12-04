package io.flowcatalyst.platform.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

/// Port of `internal/platform/seed/event_types_test.go` plus the equivalent
/// shape checks for the role catalogue.
@SuppressWarnings("deprecation")
class PlatformCatalogueTest {

    @Test
    void eventTypeCatalogueShape() {
        List<PlatformEventTypes.Definition> defs = PlatformEventTypes.all();
        assertThat(defs).hasSizeGreaterThanOrEqualTo(41);
        assertThat(defs).hasSize(157);
        Set<String> seen = new HashSet<>();
        for (var d : defs) {
            assertThat(seen.add(d.code())).as("duplicate definition: %s", d.code()).isTrue();
            assertThat(d.code())
                    .as("unexpected code %s — must be platform:{iam|admin|messaging|developer|portal|function|ingestion}:…", d.code())
                    .matches("^platform:(iam|admin|messaging|developer|portal|function|ingestion):.*");
            assertThat(d.name()).as("%s: empty name", d.code()).isNotEmpty();
            assertThat(d.code().split(":", -1)).hasSize(4);
        }
    }

    @Test
    void schemasAlignedWithDefinitions() {
        Set<String> codes = new HashSet<>();
        for (var d : PlatformEventTypes.all()) {
            codes.add(d.code());
            assertThat(PlatformEventSchemas.all()).as("definition %s has no schema", d.code()).containsKey(d.code());
            assertThat(d.schema()).as("definition %s carries its schema", d.code()).isNotNull();
        }
        for (String code : PlatformEventSchemas.all().keySet()) {
            assertThat(codes).as("schema %s has no matching definition", code).contains(code);
        }
    }

    @Test
    void schemasAreValidJsonObjects() {
        Map<String, JsonNode> schemas = PlatformEventSchemas.all();
        assertThat(schemas).hasSizeGreaterThanOrEqualTo(41);
        for (var e : schemas.entrySet()) {
            JsonNode s = e.getValue();
            assertThat(s.isObject()).as("schema %s: must be a JSON object", e.getKey()).isTrue();
            assertThat(s.path("type").asText()).as("schema %s: type must be object", e.getKey()).isEqualTo("object");
            assertThat(s.has("properties")).as("schema %s: missing properties", e.getKey()).isTrue();
            assertThat(s.has("required")).as("schema %s: missing required", e.getKey()).isTrue();
            assertThat(s.path("$schema").asText()).isEqualTo("http://json-schema.org/draft-07/schema#");
        }
    }

    /// Each application delivers its own outbox with its own service-account credentials:
    /// the built-in application-service role holds the three batch-ingest permissions (Go
    /// 9c9986a). Existing deployments get them from V24 (the seeder never rewrites a role).
    @Test
    void applicationServiceRoleCarriesTheBatchIngestPermissions() {
        var role = PlatformRoles.all().stream().filter(r -> r.name().equals("platform:application-service"))
                .findFirst().orElseThrow();
        assertThat(role.permissions()).contains(
                "platform:messaging:batch:events-write",
                "platform:messaging:batch:dispatch-jobs-write",
                "platform:admin:batch:audit-logs-write");
    }

    /// Every permission a migration grants the built-in application-service role is in
    /// [Permissions#APPLICATION_SERVICE]. The anchor's sync of the built-in roles
    /// ([io.flowcatalyst.platform.role.operations.SyncPlatformRoles]) writes that list over the
    /// stored role, so a grant one of Go's migrations makes (mirrored here as a V-file) and the
    /// list lacks would be taken from every application's service account on a database Go also
    /// serves. Reads every file `db/migration.index` names; a statement counts when it inserts into
    /// `iam_role_permissions` for `r.name = 'platform:application-service'`. Mutant: a code left
    /// out of the list (the mail, resources and client-state grants were, before 2026-12-04).
    @Test
    void applicationServiceRoleHoldsEveryGrantTheMigrationsGive() throws IOException {
        Set<String> granted = new TreeSet<>();
        Set<String> files = new TreeSet<>();
        Pattern code = Pattern.compile("'(platform:[^':]+:[^':]+:[^']+)'");
        for (String file : resource("/db/migration.index").lines().map(String::strip).filter(l -> !l.isEmpty()).toList()) {
            for (String statement : resource("/db/migration/" + file).split(";")) {
                String sql = statement.lines().filter(l -> !l.strip().startsWith("--"))
                        .reduce("", (a, b) -> a + "\n" + b);
                if (!sql.contains("INSERT INTO iam_role_permissions")
                        || !sql.contains("r.name = 'platform:application-service'")) {
                    continue;
                }
                files.add(file);
                Matcher m = code.matcher(sql);
                while (m.find()) {
                    granted.add(m.group(1));
                }
            }
        }
        assertThat(files).as("the grant migrations the scan must find")
                .contains("V24__application_service_batch_permissions.sql", "V49__client_lifecycle_revisions.sql",
                        "V53__mail_permissions.sql", "V58__oauth_resource_permissions.sql");
        assertThat(granted).as("granted by %s", files).contains(
                "platform:application-service:client-state:view", "platform:messaging:batch:mail-write",
                "platform:application-service:mail-types:sync", "platform:application-service:resources:sync");
        assertThat(Permissions.APPLICATION_SERVICE).containsAll(granted);
        var role = PlatformRoles.all().stream().filter(r -> r.name().equals("platform:application-service"))
                .findFirst().orElseThrow();
        assertThat(role.permissions()).containsAll(granted);
    }

    /// Go's whole grant to the role (`permsApplicationService` in Go
    /// `internal/platform/seed/permissions.go` at flowcatalyst-go `63ea40c6`), which Go's own role
    /// sync writes: this port's list holds every code of it, so neither sync takes a code the other
    /// grants away from Go. Java's list may hold more (`:config:manage`, Java's name for Go's
    /// `:config:update`; the role definition adds `router:view`).
    @Test
    void applicationServiceRoleHoldsGosGrant() {
        assertThat(Permissions.APPLICATION_SERVICE).containsAll(List.of(
                "platform:application-service:event:create",
                "platform:application-service:event-type:view",
                "platform:application-service:event-type:create",
                "platform:application-service:event-type:update",
                "platform:application-service:event-type:delete",
                "platform:application-service:subscription:view",
                "platform:application-service:subscription:create",
                "platform:application-service:subscription:update",
                "platform:application-service:subscription:delete",
                "platform:application-service:connection:view",
                "platform:application-service:connection:create",
                "platform:application-service:connection:update",
                "platform:application-service:connection:delete",
                "platform:application-service:role:view",
                "platform:application-service:role:create",
                "platform:application-service:role:update",
                "platform:application-service:role:delete",
                "platform:application-service:permission:view",
                "platform:application-service:permission:sync",
                "platform:application-service:scheduled-job-instance:write",
                "platform:application-service:docs:sync",
                "platform:application-service:scheduled-job:sync",
                "platform:application-service:scheduled-job:fire",
                "platform:application-service:process:view",
                "platform:application-service:process:sync",
                "platform:application-service:config:view",
                "platform:application-service:config:update",
                "platform:application-service:config:reveal",
                "platform:application-service:application:view",
                "platform:application-service:application-openapi:sync",
                "platform:messaging:dispatch-pool:sync",
                "platform:messaging:batch:events-write",
                "platform:messaging:batch:dispatch-jobs-write",
                "platform:admin:batch:audit-logs-write",
                "platform:messaging:batch:push-write",
                "platform:messaging:batch:usage-write",
                "platform:application-service:meters:sync",
                "platform:application-service:usage:check",
                "platform:application-service:usage:view",
                "platform:messaging:batch:mail-write",
                "platform:application-service:mail-types:sync",
                "platform:application-service:resources:sync",
                "platform:application-service:push:sync",
                "platform:application-service:client-state:view",
                "platform:application-service:client-offboarding:claim",
                "platform:application-service:client-offboarding:report",
                "platform:application-service:event:view",
                "platform:application-service:dispatch-job:view",
                "platform:application-service:user:view",
                "platform:application-service:user:create",
                "platform:application-service:invitation:view",
                "platform:application-service:invitation:manage",
                "platform:app-update:update:view",
                "platform:app-update:update:publish",
                "platform:app-update:rollout:manage"));
        assertThat(new HashSet<>(Permissions.APPLICATION_SERVICE)).as("no code twice")
                .hasSameSizeAs(Permissions.APPLICATION_SERVICE);
    }

    private static String resource(String path) throws IOException {
        try (InputStream in = PlatformCatalogueTest.class.getResourceAsStream(path)) {
            assertThat(in).as(path).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /// The dispatch-job write permissions in the built-in roles (Go
    /// `TestDispatchJobWritePermissionsInBuiltInRoles`): messaging-admin holds view and the four
    /// ordinary writes; the read-only and application roles none; no built-in role holds
    /// `redrive-completed` by name (super-admin's wildcard does). Existing databases get the
    /// same from V38. Mutants: a write left out of messaging-admin; one given to the viewer;
    /// redrive-completed given to any role.
    @Test
    void dispatchJobWritePermissionsInBuiltInRoles() {
        List<String> writes = List.of(
                "platform:messaging:dispatch-job:requeue",
                "platform:messaging:dispatch-job:cancel",
                "platform:messaging:dispatch-job:complete",
                "platform:messaging:dispatch-job:edit-payload");
        String redrive = "platform:messaging:dispatch-job:redrive-completed";
        boolean seen = false;
        for (RoleDefinition r : PlatformRoles.all()) {
            assertThat(r.permissions()).as("%s holds %s; no built-in role should", r.name(), redrive).doesNotContain(redrive);
            switch (r.name()) {
                case "platform:messaging-admin" -> {
                    seen = true;
                    assertThat(r.permissions()).contains("platform:messaging:dispatch-job:view")
                            .containsAll(writes);
                }
                case "platform:viewer", "platform:admin-readonly", "platform:application-service" ->
                        assertThat(r.permissions()).as(r.name()).doesNotContainAnyElementsOf(writes);
                default -> {
                    // every other role: whatever it holds, never redrive-completed (checked above)
                }
            }
        }
        assertThat(seen).as("messaging-admin role found").isTrue();
        // The role editor's catalogue lists the built-in permissions from the enum: all five.
        assertThat(java.util.Arrays.stream(io.flowcatalyst.platform.shared.auth.Permission.values())
                .map(io.flowcatalyst.platform.shared.auth.Permission::code))
                .contains("platform:messaging:dispatch-job:view", redrive)
                .containsAll(writes);
    }

    /// The platform-config permissions in the built-in roles (Go 991a50c8, 44824486;
    /// `docs/spec/platformconfig.md` §3): reveal is held by name only by
    /// `platform:config-secrets-admin` (with view and manage; super-admin's wildcard covers
    /// it), never by `platform:admin`; the application-service role carries the three
    /// application-service config permissions. Existing databases get the latter from V40.
    /// Mutants: reveal given to platform:admin; a config permission left out of
    /// application-service; the secrets-admin role without manage.
    @Test
    void platformConfigPermissionsInBuiltInRoles() {
        String reveal = Permissions.ADMIN_CONFIG_REVEAL;
        boolean seenSecretsAdmin = false;
        boolean seenAppService = false;
        for (RoleDefinition r : PlatformRoles.all()) {
            switch (r.name()) {
                case "platform:config-secrets-admin" -> {
                    seenSecretsAdmin = true;
                    assertThat(r.permissions()).containsExactly(Permissions.ADMIN_CONFIG_READ,
                            Permissions.ADMIN_CONFIG_MANAGE, reveal);
                }
                case "platform:application-service" -> {
                    seenAppService = true;
                    assertThat(r.permissions()).contains("platform:application-service:config:view",
                            "platform:application-service:config:manage", "platform:application-service:config:reveal")
                            .doesNotContain(reveal, Permissions.ADMIN_CONFIG_READ, Permissions.ADMIN_CONFIG_MANAGE);
                }
                default -> assertThat(r.permissions()).as("%s must not hold %s by name", r.name(), reveal)
                        .doesNotContain(reveal);
            }
        }
        assertThat(seenSecretsAdmin).isTrue();
        assertThat(seenAppService).isTrue();
        assertThat(java.util.Arrays.stream(io.flowcatalyst.platform.shared.auth.Permission.values())
                .map(io.flowcatalyst.platform.shared.auth.Permission::code))
                .contains(reveal, "platform:application-service:config:view",
                        "platform:application-service:config:manage", "platform:application-service:config:reveal");
    }

    @Test
    void noWebhookOrDeliveryEvents() {
        for (var d : PlatformEventTypes.all()) {
            assertThat(d.code()).doesNotContain("webhook").doesNotContain("delivery");
        }
    }

    @Test
    void titleCase() {
        assertThat(PlatformEventTypes.titleCase("created")).isEqualTo("Created");
        assertThat(PlatformEventTypes.titleCase("roles-assigned")).isEqualTo("Roles Assigned");
        assertThat(PlatformEventTypes.titleCase("client-access")).isEqualTo("Client Access");
        assertThat(PlatformEventTypes.titleCase("")).isEqualTo("");
        assertThat(PlatformEventTypes.titleCase("already Done")).isEqualTo("Already Done");
    }

    @Test
    void roleCatalogueShape() {
        List<RoleDefinition> roles = PlatformRoles.all();
        assertThat(roles).hasSize(24);
        assertThat(roles).extracting(RoleDefinition::name).containsExactly(
                "platform:super-admin", "platform:admin", "platform:admin-readonly",
                "platform:iam-admin", "platform:iam-readonly", "platform:client-admin",
                "platform:auth-admin", "platform:auth-readonly", "platform:ai-agent-readonly",
                "platform:messaging-admin", "platform:viewer", "platform:portal-administrator",
                "platform:developer", "platform:application-service", "platform:router",
                "platform:function-publisher", "platform:function-host", "platform:router-operator",
                "platform:config-secrets-admin", "platform:ingestion-admin", "platform:ingestion-operator",
                "platform:ingestion-viewer", "platform:ingestion-route-author", "platform:ingestion-runtime");
        int total = 0;
        for (RoleDefinition r : roles) {
            assertThat(r.source()).isEqualTo("CODE");
            assertThat(r.applicationCode()).isEqualTo("platform");
            assertThat(r.name()).startsWith("platform:");
            assertThat(r.shortName()).doesNotContain(":");
            assertThat(r.permissions()).isNotEmpty().doesNotHaveDuplicates();
            total += r.permissions().size();
        }
        assertThat(total).isEqualTo(271);
        assertThat(roles.get(0).permissions()).containsExactly(Permissions.ADMIN_ALL);
        // router-api-auth.md rule 3: the application-service permissions, then router:view for
        // the SDK's in-flight check — and nothing that operates the router.
        assertThat(roles.get(13).permissions()).startsWith(Permissions.APPLICATION_SERVICE.toArray(String[]::new))
                .endsWith(Permissions.ROUTER_VIEW).hasSize(Permissions.APPLICATION_SERVICE.size() + 1);
        // Go F19: an application syncs its own dispatch pools.
        assertThat(roles.get(13).permissions()).contains("platform:messaging:dispatch-pool:sync");
        assertThat(roles.get(17).name()).isEqualTo("platform:router-operator");
        assertThat(roles.get(17).permissions()).containsExactly(Permissions.ROUTER_VIEW, Permissions.ROUTER_OPERATE);
        // Owner ruling 2026-09-25 (item 13): admin and iam-admin provision service accounts;
        // iam-readonly (4) and viewer (10) only read them.
        for (int i : new int[] {1, 3}) {
            assertThat(roles.get(i).permissions()).as(roles.get(i).name()).contains(
                    Permissions.ADMIN_SERVICE_ACCOUNT_READ, Permissions.ADMIN_SERVICE_ACCOUNT_CREATE,
                    Permissions.ADMIN_SERVICE_ACCOUNT_UPDATE, Permissions.ADMIN_SERVICE_ACCOUNT_DELETE,
                    Permissions.ADMIN_SERVICE_ACCOUNT_MANAGE);
        }
        for (int i : new int[] {4, 10}) {
            assertThat(roles.get(i).permissions()).as(roles.get(i).name()).contains(Permissions.ADMIN_SERVICE_ACCOUNT_READ)
                    .doesNotContain(Permissions.ADMIN_SERVICE_ACCOUNT_CREATE, Permissions.ADMIN_SERVICE_ACCOUNT_UPDATE);
        }
        assertThat(roles.get(10).permissions()).as("viewer reads the router, never operates it")
                .contains(Permissions.ROUTER_VIEW).doesNotContain(Permissions.ROUTER_OPERATE);
        // R3′ (`docs/spec/router-config-auth.md`): exactly the one permission
        // the router's client-credentials principal needs — never more, or a
        // client-scoped token minted for this role would see more than the
        // router-config document.
        assertThat(roles.get(14).name()).isEqualTo("platform:router");
        assertThat(roles.get(14).permissions()).containsExactly(Permissions.ADMIN_DISPATCH_POOL_READ);

        // function-api.md §2 + function-invocation.md §1 + function-context.md §1 (D4a)
        // + function-public-routes.md §1: messaging-admin gains the eight
        // (view/manage/publish/promote/policy-manage/version-invoke/secret-manage/
        // domain-manage), never host-control.
        RoleDefinition messagingAdmin = roles.get(9);
        assertThat(messagingAdmin.name()).isEqualTo("platform:messaging-admin");
        assertThat(messagingAdmin.permissions()).contains(
                Permissions.FUNCTION_VIEW, Permissions.FUNCTION_MANAGE, Permissions.FUNCTION_PUBLISH,
                Permissions.FUNCTION_PROMOTE, Permissions.FUNCTION_POLICY_MANAGE, Permissions.FUNCTION_VERSION_INVOKE,
                Permissions.FUNCTION_SECRET_MANAGE, Permissions.FUNCTION_DOMAIN_MANAGE)
                .doesNotContain(Permissions.FUNCTION_HOST_CONTROL);

        // Appended, not inserted: every pre-existing role above kept its index.
        assertThat(roles.get(15).name()).isEqualTo("platform:function-publisher");
        assertThat(roles.get(15).permissions()).containsExactly(
                Permissions.FUNCTION_VIEW, Permissions.FUNCTION_PUBLISH, Permissions.FUNCTION_PROMOTE,
                Permissions.FUNCTION_VERSION_INVOKE, Permissions.FUNCTION_SECRET_MANAGE);
        assertThat(roles.get(16).name()).isEqualTo("platform:function-host");
        assertThat(roles.get(16).permissions()).containsExactly(Permissions.FUNCTION_HOST_CONTROL);
    }

    /// The ingestion roles hold exactly Go's grants (seed/roles.go at 88b1914e,
    /// docs/spec/ingestion.md §8.2): the runtime's one permission is held by no
    /// human role, runtime-identity only by the administrator, bind-secrets by
    /// the administrator and the pipeline's route author, and the route
    /// author holds neither promote nor delete (its saves are drafts).
    @Test
    void ingestionRolesHoldGosGrants() {
        var byName = new java.util.HashMap<String, List<String>>();
        PlatformRoles.all().forEach(r -> byName.put(r.name(), r.permissions()));
        String p = "platform:ingestion:ingestion:";
        assertThat(byName.get("platform:ingestion-admin")).containsExactly(
                p + "view", p + "create", p + "update", p + "delete", p + "promote", p + "test",
                "platform:ingestion:set:apply", p + "route", p + "runtime-identity", p + "bind-secrets",
                "platform:ingestion:trace:manage", "platform:ingestion:trace:view", "platform:ingestion:trace:view-bodies");
        assertThat(byName.get("platform:ingestion-operator")).containsExactly(
                p + "view", p + "update", p + "test", "platform:ingestion:trace:view");
        assertThat(byName.get("platform:ingestion-viewer")).containsExactly(p + "view");
        assertThat(byName.get("platform:ingestion-route-author")).containsExactly(
                p + "view", p + "create", p + "update", p + "route", p + "bind-secrets");
        assertThat(byName.get("platform:ingestion-runtime")).containsExactly("platform:ingestion:runtime:operate");
        byName.forEach((role, perms) -> {
            if (!role.equals("platform:ingestion-runtime")) {
                assertThat(perms).as(role).doesNotContain("platform:ingestion:runtime:operate");
            }
            if (!role.equals("platform:ingestion-admin")) {
                assertThat(perms).as(role).doesNotContain(p + "runtime-identity");
            }
        });
    }
}
