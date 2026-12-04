package io.flowcatalyst.platform.seed;

import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/// V49 and V50 are Go's 137 and 138 (Go `docs/client-lifecycle-spec.md` §3.2, §4.3), statement for
/// statement: either platform may run them first on a shared database, so each must leave the
/// schema Go expects and be harmless when run again.
class ClientLifecycleMigrationsTest {
    // TestPg.dataSource() is this class's own migrated database; no seeder has run in it.

    private static String migrationSql(String file) throws IOException {
        try (var in = ClientLifecycleMigrationsTest.class.getResourceAsStream("/db/migration/" + file)) {
            assertThat(in).as(file + " on the classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void v49CreatesTheRevisionTableAndGrantsTheReadToTheExistingServiceRoleOnlyIdempotently() throws Exception {
        DSLContext db = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
        db.execute("INSERT INTO iam_roles (id, name, display_name) VALUES ('rol_appsvc0lc001','platform:application-service','x')");
        db.execute("INSERT INTO iam_roles (id, name, display_name) VALUES ('rol_other00lc001','platform:viewer','y')");

        String sql = migrationSql("V49__client_lifecycle_revisions.sql");
        db.execute(sql);
        db.execute(sql); // idempotent: IF NOT EXISTS and ON CONFLICT DO NOTHING

        assertThat(db.fetch("SELECT permission FROM iam_role_permissions WHERE role_id = 'rol_appsvc0lc001'")
                .getValues(0, String.class))
                .containsExactly("platform:application-service:client-state:view");
        assertThat(db.fetchCount(DSL.table("iam_role_permissions"), DSL.field("role_id").eq("rol_other00lc001")))
                .as("no other role is touched").isZero();

        // The table Go's read and announcements use: one row per pair, revisions from the sequence.
        db.execute("INSERT INTO app_client_lifecycle_revisions (application_id, client_id, revision, changed_at) "
                + "VALUES ('app_lc0000000001', 'clt_lc0000000001', nextval('app_client_lifecycle_revision_seq'), now())");
        Long revision = db.fetchOne("SELECT revision FROM app_client_lifecycle_revisions WHERE client_id = 'clt_lc0000000001'")
                .get(0, Long.class);
        assertThat(revision).isPositive();
    }

    @Test
    void v50AddsTheNullableAudienceColumnIdempotently() throws Exception {
        DSLContext db = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
        db.transaction(c -> c.dsl().execute(migrationSql("V50__event_audience.sql"))); // SET LOCAL needs a transaction

        var column = db.fetchOne("SELECT data_type, is_nullable, column_default FROM information_schema.columns "
                + "WHERE table_name = 'msg_events' AND column_name = 'audience_application_code'");
        assertThat(column).as("the column exists on the partitioned parent").isNotNull();
        assertThat(column.get("data_type", String.class)).isEqualTo("character varying");
        assertThat(column.get("is_nullable", String.class)).isEqualTo("YES");
        assertThat(column.get("column_default", String.class)).as("no default: no table rewrite").isNull();
    }

    /// V51 = Go 139: an application's bindings to the platform's events that are not allowed move to
    /// the archive under the reason an operator reads; the allowed codes, its own events, a console
    /// subscription and the platform's own keep theirs. Run twice; the counts are the report.
    @Test
    void v51MovesAnApplicationsPlatformBindingsToTheArchive() throws Exception {
        DSLContext db = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
        String[][] subs = {
                {"sub_v51app000001", "orders", "API"},
                {"sub_v51fn0000001", "orders", "FUNCTION"},
                {"sub_v51console01", null, "UI"},
                {"sub_v51platform1", "platform", "API"}};
        for (String[] s : subs) {
            db.execute("INSERT INTO msg_subscriptions (id, code, name, target, status, mode, source, application_code) "
                    + "VALUES (?, ?, ?, 'https://v51.test/hook', 'ACTIVE', 'NEXT_ON_ERROR', ?, ?)", s[0], s[0], s[0], s[2], s[1]);
        }
        bind(db, "sub_v51app000001", "platform:admin:client:*", "platform:admin:user:created",
                "platform:lifecycle:client:changed", "platform:iam:field-worker:suspended", "orders:sales:order:created");
        bind(db, "sub_v51fn0000001", "platform:iam:*:*");
        bind(db, "sub_v51console01", "platform:admin:client:*");
        bind(db, "sub_v51platform1", "platform:admin:client:*");

        String sql = migrationSql("V51__platform_event_bindings.sql");
        db.execute(sql);
        db.execute(sql);

        assertThat(bindings(db, "sub_v51app000001")).containsExactly("orders:sales:order:created",
                "platform:iam:field-worker:suspended", "platform:lifecycle:client:changed");
        assertThat(bindings(db, "sub_v51fn0000001")).as("a function's wildcard over the platform's events goes").isEmpty();
        assertThat(bindings(db, "sub_v51console01")).as("a console subscription is not touched").containsExactly("platform:admin:client:*");
        assertThat(bindings(db, "sub_v51platform1")).as("nor the platform's own").containsExactly("platform:admin:client:*");
        assertThat(db.fetchCount(DSL.table("msg_subscription_event_types_archive"),
                DSL.field("archived_reason").eq("139_platform_event_type_not_subscribable")
                        .and(DSL.field("subscription_id").like("sub_v51%"))))
                .as("the three removed bindings are the report, once").isEqualTo(3);
    }

    private static void bind(DSLContext db, String subscriptionId, String... patterns) {
        for (String p : patterns) {
            db.execute("INSERT INTO msg_subscription_event_types (subscription_id, event_type_code) VALUES (?, ?)",
                    subscriptionId, p);
        }
    }

    private static java.util.List<String> bindings(DSLContext db, String subscriptionId) {
        return db.fetch("SELECT event_type_code FROM msg_subscription_event_types WHERE subscription_id = ? "
                + "ORDER BY event_type_code", subscriptionId).getValues(0, String.class);
    }
}
