package io.flowcatalyst.platform.seed;

import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/// V52..V56 are Go's 151 to 155 (Go `docs/mail-spec.md`, applications' mail), statement for
/// statement: either platform may run them first on a shared database, so each must be harmless when
/// run again. This port does not ingest, send or receive callbacks for applications' mail; the
/// tables are here so that Go can run against a database this port migrated.
class MailMigrationsTest {
    // TestPg.dataSource() is this class's own migrated database; no seeder has run in it.

    private static String migrationSql(String file) throws IOException {
        try (var in = MailMigrationsTest.class.getResourceAsStream("/db/migration/" + file)) {
            assertThat(in).as(file + " on the classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void v53GrantsMailToTheExistingServiceRoleOnlyIdempotently() throws Exception {
        DSLContext db = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
        db.execute("INSERT INTO iam_roles (id, name, display_name) VALUES ('rol_appsvc0ml001','platform:application-service','x')");
        db.execute("INSERT INTO iam_roles (id, name, display_name) VALUES ('rol_other00ml001','platform:viewer','y')");

        String sql = migrationSql("V53__mail_permissions.sql");
        db.execute(sql);
        db.execute(sql); // ON CONFLICT DO NOTHING

        assertThat(db.fetch("SELECT permission FROM iam_role_permissions WHERE role_id = 'rol_appsvc0ml001' ORDER BY permission")
                .getValues(0, String.class))
                .containsExactly("platform:application-service:mail-types:sync", "platform:messaging:batch:mail-write");
        assertThat(db.fetchCount(DSL.table("iam_role_permissions"), DSL.field("role_id").eq("rol_other00ml001")))
                .as("no other role is touched").isZero();
    }

    @Test
    void theOtherMailMigrationsRunAgainHarmlessly() throws Exception {
        DSLContext db = DSL.using(TestPg.dataSource(), SQLDialect.POSTGRES);
        for (String f : new String[] {"V52__mail_types.sql", "V54__mail_senders.sql", "V55__mail_record.sql", "V56__mail_controls.sql"}) {
            db.execute(migrationSql(f));
        }
        // The record is partitioned by month from the month before this one: a row of now lands.
        db.execute("INSERT INTO mail_messages (id, created_at, application_id, application_code, type_id, type_code, "
                + "subject, correlation_id, expires_at, received_by) VALUES ('0MLMIG000000001', now(), 'app_mlmig0000001', "
                + "'mlmig', 'mlt_mlmig0000001', 'mlmig:a:b:c', 'Subject', 'corr', now() + interval '1 day', 'prn_mlmig0000001')");
        assertThat(db.fetchCount(DSL.table("mail_messages"), DSL.field("id").eq("0MLMIG000000001"))).isOne();
        assertThat(db.fetchCount(DSL.table("pg_inherits").join(DSL.table("pg_class")).on("pg_class.oid = pg_inherits.inhparent"),
                DSL.field("pg_class.relname").eq("mail_deliveries")))
                .as("the previous month to the third ahead").isGreaterThanOrEqualTo(5);
    }
}
