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

/// `V38__dispatch_job_write_permissions.sql` (Go `085_dispatch_job_write_permissions.sql`;
/// Go `TestMigration085_GrantsDispatchJobWritePermissionsToViewHolders`): every role that
/// holds `platform:messaging:dispatch-job:view` is granted the four ordinary write
/// permissions so nobody loses an ability when the single view permission is split;
/// `platform:viewer` (read-only by intent) is not; a role without view gets nothing;
/// `redrive-completed` is granted to no one; running it again changes nothing.
class DispatchJobWritePermissionsMigrationTest {

    private static final String VIEW = "platform:messaging:dispatch-job:view";
    private static final List<String> WRITES = List.of(
            "platform:messaging:dispatch-job:requeue",
            "platform:messaging:dispatch-job:cancel",
            "platform:messaging:dispatch-job:complete",
            "platform:messaging:dispatch-job:edit-payload");
    private static final List<String> ROLES = List.of("platform:messaging-admin", "platform:viewer", "custom:ops",
            "shop:support", "platform:iam-admin", "platform:super-admin", "custom:raw-only");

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
        try (var in = DispatchJobWritePermissionsMigrationTest.class
                .getResourceAsStream("/db/migration/V38__dispatch_job_write_permissions.sql")) {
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

    /// The permission rows of `role`, as a list (a duplicate would show twice).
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

    private static List<String> plus(List<String> before, List<String> added) {
        var out = new ArrayList<>(before);
        out.addAll(added);
        out.sort(String::compareTo);
        return out;
    }

    /// Mutants: the viewer exclusion dropped (the viewer gains the four); the `view` filter
    /// dropped (iam-admin and the view-raw-only role gain them); `redrive-completed` added to
    /// the granted set; a write left out of it.
    @Test
    void grantsTheFourWritesToEveryViewHolderButTheViewerOnceAndRedriveToNoOne() throws Exception {
        DataSource ds = TestPg.newDatabase("v38_dispatch_job_writes");
        flywayTo(ds, "37").migrate();
        Map<String, List<String>> before;
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("""
                    INSERT INTO iam_roles (id, name, display_name) VALUES
                      ('rol_v38r00001', 'platform:messaging-admin', 'Messaging admin'),
                      ('rol_v38r00002', 'platform:viewer', 'Viewer'),
                      ('rol_v38r00003', 'custom:ops', 'Ops'),
                      ('rol_v38r00004', 'shop:support', 'App role'),
                      ('rol_v38r00005', 'platform:iam-admin', 'IAM admin'),
                      ('rol_v38r00006', 'platform:super-admin', 'Super'),
                      ('rol_v38r00007', 'custom:raw-only', 'Raw only')""");
            grant(st, "platform:messaging-admin", VIEW, "platform:messaging:dispatch-job:view-raw",
                    "platform:messaging:event:view");
            grant(st, "platform:viewer", VIEW, "platform:messaging:event:view");
            grant(st, "custom:ops", VIEW);
            grant(st, "shop:support", VIEW, "shop:orders:order:view");
            grant(st, "platform:iam-admin", "platform:iam:user:view");
            grant(st, "platform:super-admin", "platform:*:*:*");
            grant(st, "custom:raw-only", "platform:messaging:dispatch-job:view-raw");
            // already granted one of the four (a database Go took to 085, or an operator): kept once
            grant(st, "custom:ops", "platform:messaging:dispatch-job:cancel");
            before = snapshot(st);
        }

        flywayTo(ds, "38").migrate();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            Map<String, List<String>> after = snapshot(st);
            for (String r : List.of("platform:messaging-admin", "shop:support")) {
                assertThat(after.get(r)).as("%s keeps what it had and gains the four writes, once each", r)
                        .isEqualTo(plus(before.get(r), WRITES));
            }
            assertThat(after.get("custom:ops")).as("the write it already held is not doubled")
                    .isEqualTo(plus(before.get("custom:ops"), WRITES.stream()
                            .filter(w -> !w.endsWith(":cancel")).toList()));
            assertThat(after.get("platform:viewer")).as("the read-only built-in role gains nothing")
                    .isEqualTo(before.get("platform:viewer"));
            assertThat(after.get("platform:iam-admin")).as("a role without view gains nothing")
                    .isEqualTo(before.get("platform:iam-admin"));
            assertThat(after.get("custom:raw-only")).as("view-raw is not view").isEqualTo(before.get("custom:raw-only"));
            assertThat(after.get("platform:super-admin")).isEqualTo(before.get("platform:super-admin"));
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM iam_role_permissions
                     WHERE permission = 'platform:messaging:dispatch-job:redrive-completed'""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("redrive-completed is granted to no one").isZero();
            }

            // Idempotent: the migration's statement (Go's 085 Up, the same) again changes nothing.
            st.execute(sql());
            st.execute(sql());
            assertThat(snapshot(st)).isEqualTo(after);
        }
    }
}
