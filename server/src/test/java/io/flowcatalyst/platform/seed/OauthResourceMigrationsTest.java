package io.flowcatalyst.platform.seed;

import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// V57, V58 and V59 are Go's 170, 171 and 172 (Go `docs/mcp-auth-spec.md` §2, §3.4), statement for
/// statement: either platform may run them first on a shared database, so each must leave what Go
/// expects and be harmless when run again. The schema they make is pinned line by line in
/// [io.flowcatalyst.platform.shared.database.SchemaFingerprintTest] (`OAUTH_RESOURCE_LINES_GO_170_172`).
class OauthResourceMigrationsTest {
    // TestPg.dataSource() is this class's own migrated database; no seeder has run in it, so it holds
    // no role until a test inserts one.

    private static final String GRANT = "platform:application-service:resources:sync";

    private static String migrationSql(String file) throws IOException {
        try (var in = OauthResourceMigrationsTest.class.getResourceAsStream("/db/migration/" + file)) {
            assertThat(in).as(file + " on the classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /// V58 = Go 171: one method, because its first half needs a database with no
    /// `platform:application-service` role and its second half makes one.
    @Test
    void v53GrantsResourcesSyncToTheExistingServiceRoleOnlyAndOnce() throws Exception {
        DSLContext db = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
        String sql = migrationSql("V58__oauth_resource_permissions.sql");

        // Without the role: nothing is written.
        assertThat(db.fetchCount(DSL.table("iam_roles"), DSL.field("name").eq("platform:application-service")))
                .as("the premise: no application-service role yet").isZero();
        List<String> before = grants(db);
        db.execute(sql);
        assertThat(grants(db)).as("a database without the role is unchanged").isEqualTo(before);

        // With the role: it gains the grant and keeps what it had; no other role is touched.
        db.execute("INSERT INTO iam_roles (id, name, display_name) VALUES ('rol_appsvc0rs001','platform:application-service','x')");
        db.execute("INSERT INTO iam_roles (id, name, display_name) VALUES ('rol_other00rs001','platform:viewer','y')");
        db.execute("INSERT INTO iam_role_permissions (role_id, permission) VALUES ('rol_appsvc0rs001','platform:application-service:event:create')");
        db.execute(sql);

        assertThat(permissionsOf(db, "rol_appsvc0rs001"))
                .containsExactly("platform:application-service:event:create", GRANT);
        assertThat(permissionsOf(db, "rol_other00rs001")).as("no other role is touched").isEmpty();

        // Run again: ON CONFLICT DO NOTHING, so nothing changes and nothing fails.
        List<String> once = grants(db);
        db.execute(sql);
        assertThat(grants(db)).as("running it twice changes nothing").isEqualTo(once);
    }

    /// V57 and V59 are `IF NOT EXISTS` throughout: run again on a database that has them, they do
    /// nothing and do not fail.
    @Test
    void v57AndV59RunAgainWithoutEffect() throws Exception {
        DSLContext db = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
        db.execute(migrationSql("V57__oauth_resources.sql"));
        db.execute(migrationSql("V59__oidc_login_state_resource.sql"));

        var column = db.fetchOne("SELECT data_type, character_maximum_length, is_nullable, column_default "
                + "FROM information_schema.columns "
                + "WHERE table_name = 'oauth_oidc_login_states' AND column_name = 'oauth_resource'");
        assertThat(column).as("the login state keeps the resource parameter").isNotNull();
        assertThat(column.get("character_maximum_length", Integer.class)).isEqualTo(1000);
        assertThat(column.get("is_nullable", String.class)).as("absent for the platform itself").isEqualTo("YES");
        assertThat(column.get("column_default", String.class)).isNull();
    }

    private static List<String> grants(DSLContext db) {
        return db.fetch("SELECT role_id || ' ' || permission FROM iam_role_permissions ORDER BY 1")
                .getValues(0, String.class);
    }

    private static List<String> permissionsOf(DSLContext db, String roleId) {
        return db.fetch("SELECT permission FROM iam_role_permissions WHERE role_id = ? ORDER BY permission", roleId)
                .getValues(0, String.class);
    }
}
