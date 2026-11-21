package io.flowcatalyst.platform.shared.database;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import io.flowcatalyst.testpg.TestPg;

/// `V40__application_service_config_permissions.sql` (Java-first; Go reaches the same state
/// through its role sync): the built-in `platform:application-service` role gains
/// `platform:application-service:config:{view,manage,reveal}` on a database seeded before
/// them, once each; no other role gains anything; running it again changes nothing.
class ApplicationServiceConfigPermissionsMigrationTest {

    private static final List<String> CONFIG = List.of(
            "platform:application-service:config:manage",
            "platform:application-service:config:reveal",
            "platform:application-service:config:view");
    private static final List<String> ROLES = List.of("platform:application-service", "platform:admin",
            "platform:super-admin", "shop:application-service");

    private static Flyway flywayTo(DataSource ds, String target) {
        return Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .table(Migrator.HISTORY_TABLE)
                .baselineOnMigrate(true)
                .baselineVersion(Migrator.BASELINE_VERSION)
                .baselineDescription("Go schema (goose 001-045)")
                .validateOnMigrate(true)
                .outOfOrder(false)
                .target(target)
                .load();
    }

    private static String sql() throws Exception {
        try (var in = ApplicationServiceConfigPermissionsMigrationTest.class
                .getResourceAsStream("/db/migration/V40__application_service_config_permissions.sql")) {
            assertThat(in).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void grant(Statement st, String role, String... permissions) throws Exception {
        for (String p : permissions) {
            st.execute("""
                    INSERT INTO iam_role_permissions (role_id, permission)
                    SELECT id, '%s' FROM iam_roles WHERE name = '%s' ON CONFLICT DO NOTHING""".formatted(p, role));
        }
    }

    private static List<String> perms(Statement st, String role) throws Exception {
        var out = new ArrayList<String>();
        try (ResultSet rs = st.executeQuery("""
                SELECT p.permission FROM iam_role_permissions p JOIN iam_roles r ON r.id = p.role_id
                 WHERE r.name = '%s' ORDER BY p.permission""".formatted(role))) {
            while (rs.next()) out.add(rs.getString(1));
        }
        return out;
    }

    private static Map<String, List<String>> snapshot(Statement st) throws Exception {
        var out = new LinkedHashMap<String, List<String>>();
        for (String r : ROLES) out.put(r, perms(st, r));
        return out;
    }

    /// Mutants: the role filter dropped (every role gains the three); a permission left out;
    /// `ON CONFLICT DO NOTHING` dropped (the second run fails on the primary key).
    @Test
    void grantsTheThreeConfigPermissionsToTheApplicationServiceRoleOnly() throws Exception {
        DataSource ds = TestPg.newDatabase("v40_app_service_config");
        flywayTo(ds, "39").migrate();
        Map<String, List<String>> before;
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    INSERT INTO iam_roles (id, name, display_name) VALUES
                      ('rol_v40r00001', 'platform:application-service', 'Application Service Account'),
                      ('rol_v40r00002', 'platform:admin', 'Platform Admin'),
                      ('rol_v40r00003', 'platform:super-admin', 'Super'),
                      ('rol_v40r00004', 'shop:application-service', 'Same short name, another application')""");
            grant(st, "platform:application-service", "platform:application-service:event:create",
                    "platform:application-service:config:view"); // one already held: kept once
            grant(st, "platform:admin", "platform:admin:config:view", "platform:admin:config:manage");
            grant(st, "platform:super-admin", "platform:*:*:*");
            grant(st, "shop:application-service", "shop:orders:order:view");
            before = snapshot(st);
        }

        flywayTo(ds, "40").migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            Map<String, List<String>> after = snapshot(st);
            var expected = new ArrayList<>(List.of("platform:application-service:event:create"));
            expected.addAll(CONFIG);
            expected.sort(String::compareTo);
            assertThat(after.get("platform:application-service")).as("the three, once each, beside what it had")
                    .isEqualTo(expected);
            for (String r : List.of("platform:admin", "platform:super-admin", "shop:application-service")) {
                assertThat(after.get(r)).as("%s gains nothing", r).isEqualTo(before.get(r));
            }
            st.execute(sql());
            st.execute(sql());
            assertThat(snapshot(st)).as("idempotent").isEqualTo(after);
        }
    }
}
