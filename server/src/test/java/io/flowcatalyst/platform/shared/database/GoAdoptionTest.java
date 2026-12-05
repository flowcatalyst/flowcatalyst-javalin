package io.flowcatalyst.platform.shared.database;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import javax.sql.DataSource;

import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;

import io.flowcatalyst.testpg.TestPg;

/// A database created and migrated by the Go service (goose) is adopted by
/// Flyway: baselined at V1 without running V1, and `goose_db_version` is
/// left untouched.
class GoAdoptionTest {

    @Test
    void goDatabaseIsBaselinedAtV1AndGooseTableIsLeftAlone() throws Exception {
        DataSource ds = TestPg.newDatabase("go_adoption");
        GoSchema.load(ds);
        // go-schema.sql contains the (empty) goose_db_version table; give it the
        // rows goose would have written for the migrations up to 057 (a Go
        // database at HEAD, including 054_dispatch_job_queue.sql — the same
        // column V10 adds — 056_connection_application_scope.sql — the
        // same schema change V12 adds — and
        // 057_dispatch_job_descriptor_and_read_metadata.sql — the same
        // schema change V14 adds). There is no 023 or 050 in
        // flowcatalyst-go/internal/migrate/sql.
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (0, true)");
            for (int v = 1; v <= 57; v++) {
                if (v == 23 || v == 50) {
                    continue;
                }
                st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (" + v + ", true)");
            }
        }
        String before = SchemaFingerprint.compute(ds);

        MigrateResult result = Migrator.migrate(ds);
        assertThat(result.success).isTrue();
        // Flyway baselines at V1 (not executed) then MUST apply V2..V14 even
        // though the Go database already has V2..V7, V9's effect (053
        // portal_apps, spec `portal-apps.md`) AND V10's effect (054
        // dispatch_job_queue, spec `dispatch-job-priority.md`): each of those
        // is idempotent (IF NOT EXISTS / pg_constraint guards) and a no-op
        // here. Two are genuine additions, created here for the first time:
        // V8 (`mail_outbox`, spec `mail-outbox.md`, Go mirror item G9) and V13
        // (the ten `fn_` function-registry tables, spec
        // `function-registry.md` §2 — there is no Go for the function service
        // at all, spec §0).
        // V11 (Go 055, seeded schema versions v1 -> 1.0) is data-only and
        // changes no schema; V12 (Go 056, connection application scope, spec
        // `code-first-connections.md`) and V14 (Go 057, dispatch-job
        // descriptor/read-metadata/request_info, catch-up-2026-09-22.md) are
        // each idempotent and a no-op on this goose-57 database. V15
        // (fn_routes.alias_prefixes, spec `function-zones-and-aliases.md` §3,
        // package J slice J3) and V16 (fn_domains drops verification_token/
        // verified_at, spec `function-domains-no-dns.md`) have no Go
        // counterpart at all (like V13's own fn_ tables) — each is a genuine
        // addition here too. V17 (config-permissions.md §A.4, the
        // platform:admin:config:update -> :manage rename) is data-only and a
        // no-op here too: this fixture never seeds iam_role_permissions rows. V18
        // widens aud_logs.entity_id (17 -> 100) — a real change here too, and a
        // compatible one for Go, which only ever writes 17 characters.
        // V19 (oauth_identity_provider_allowed_tenants, backlog item 3) is a new
        // Java-only table, like V8's and V13's. V20 (Go 065, the dispatch-job
        // index set) is a real change on this goose-57 database: it replaces
        // three msg_dispatch_jobs indexes, exactly as Go 065 does. V25 (Go 070,
        // the client event-type renames) is data-only and a no-op here: this
        // fixture has no seeded event types. V26 (Go 071, the unemitted event
        // types pruned) creates msg_subscription_event_types_archive, which this
        // goose-57 database predates, and its data step is a no-op here, as is
        // V27 (Go 072, the seeded schema fixes) and V28 (the passkey event
        // codes renamed, Go 073's statements): no seeded event types.
        // V29 (Go 075, connection service-account principal ids re-pointed) is
        // data-only and a no-op here: this fixture has no connections.
        // V30 (Go 078, msg_dispatch_pools.application_id + its index) is a real change here: this
        // goose-57 database predates it. V31 (Go 079, the application-service role's dispatch-pool
        // sync grant) is data-only and a no-op here: this fixture never seeds iam_roles rows.
        // V32 (Go 076, whitespace role assignments normalised) and V33 (Go 077, iam_roles.application_id
        // backfilled) are data-only and no-ops here: this fixture has no assignments and no roles.
        // V34 (Go 082, msg_dispatch_jobs.connection_id) and V35 (Go 099, msg_dispatch_job_keys) are real
        // changes here: this goose-57 database predates both. V36 (Go 114) drops three transactional
        // foreign keys, which this database still has. V37 (Go 122) creates msg_payloads and adds
        // payload_id to msg_events, msg_events_read and msg_dispatch_jobs: real changes here too.
        // V38 (Go 085, the dispatch-job write grants to every role holding view) and V39 (Go 123,
        // the payload-edited schema with its two payload ids) are data-only and no-ops here: this
        // fixture has no roles and no event types. V40 (the application-service role's config
        // permissions, Java-first) is data-only and a no-op here for the same reason. V41..V47 (Go 088,
        // 089, 090, 093, 094, 097 and the ing_* statements of 114, the ingestion tables) are real changes
        // here: this goose-57 database predates them all; IngestionSchemaAdoptionTest shows they change
        // nothing on a database Go took past 114. V48 (Go 091, the platform config of deleted
        // applications and the application:deleted schema with its two counts) is data-only and a
        // no-op here: this fixture has no platform config rows and no event types. V49 and V50 (Go 137
        // and 138, the client lifecycle's revision table and msg_events.audience_application_code) are
        // real changes here: the fixture predates them; their lines are named below. V51 (Go 139, the
        // application bindings to the platform's events) is data-only and a no-op here: this fixture
        // has no subscriptions. V52..V56 (Go 151 to 155, applications' mail) are real changes here:
        // the fixture predates them; their lines are named below. V53's grants are a no-op here: this
        // fixture has no roles. V57 and V59 (Go 170 and 172, oauth_resources and
        // oauth_oidc_login_states.oauth_resource) are real changes here: the fixture predates them; their
        // lines are named below. V58 (Go 171, the application-service role's resources:sync grant) is
        // data-only and a no-op here: this fixture has no roles.
        assertThat(result.migrationsExecuted).isEqualTo(58);
        assertThat(result.migrations).extracting(m -> m.version)
                .containsExactly("2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23", "24", "25", "26", "27", "28", "29", "30", "31", "32", "33", "34", "35", "36", "37", "38", "39", "40", "41", "42", "43", "44", "45", "46", "47", "48", "49", "50", "51", "52", "53", "54", "55", "56", "57", "58", "59");

        MigrationInfo[] applied = Migrator.flyway(ds).info().applied();
        assertThat(applied).hasSize(59);
        assertThat(applied[0].getVersion().getVersion()).isEqualTo("1");
        assertThat(applied[0].getState()).isEqualTo(MigrationState.BASELINE);
        for (int i = 1; i < applied.length; i++) {
            assertThat(applied[i].getState()).isEqualTo(MigrationState.SUCCESS);
        }
        assertThat(Migrator.flyway(ds).info().pending()).isEmpty();

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT count(*), max(version_id) FROM public.goose_db_version")) {
                rs.next();
                assertThat(rs.getInt(1)).isEqualTo(56);
                assertThat(rs.getInt(2)).isEqualTo(57);
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT type, version, success FROM public.flyway_schema_history ORDER BY installed_rank")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("BASELINE");
                assertThat(rs.getString(2)).isEqualTo("1");
                assertThat(rs.getBoolean(3)).isTrue();
                for (int v = 2; v <= 59; v++) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(2)).isEqualTo(String.valueOf(v));
                    assertThat(rs.getBoolean(3)).isTrue();
                }
                assertThat(rs.next()).isFalse();
            }
            // V8 (`mail_outbox`) is genuinely new on a Go-HEAD database (Go mirror
            // item G9): unlike V2..V7 it is not a no-op, it creates the table.
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM information_schema.tables
                    WHERE table_schema = 'public' AND table_name = 'mail_outbox'""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("mail_outbox created exactly once").isEqualTo(1);
            }
            // V13's ten fn_ tables are genuinely new here too (Java-only,
            // spec `function-registry.md` §0/§2 and `function-invocation.md`
            // §3/§4: there is no Go for the function service at all).
            try (ResultSet rs = st.executeQuery("""
                    SELECT table_name FROM information_schema.tables
                    WHERE table_schema = 'public' AND table_name LIKE 'fn\\_%' ESCAPE '\\'
                    ORDER BY table_name""")) {
                List<String> fnTables = new java.util.ArrayList<>();
                while (rs.next()) {
                    fnTables.add(rs.getString(1));
                }
                assertThat(fnTables).as("V13 creates each fn_ table exactly once").containsExactly(
                        "fn_aliases", "fn_client_policies", "fn_config", "fn_domains", "fn_functions", "fn_hosts",
                        "fn_routes", "fn_secrets", "fn_trigger_objects", "fn_versions");
            }
            // V15: fn_routes.alias_prefixes is genuinely new here too — fn_routes
            // itself did not exist on a Go database until V13 just created it above.
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'fn_routes'
                      AND column_name = 'alias_prefixes'""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V15 adds fn_routes.alias_prefixes exactly once").isEqualTo(1);
            }
            // V16: fn_domains.verification_token/verified_at are gone — V13 created
            // fn_domains WITH them on this Go-HEAD database (Go never had this table
            // at all), and V16 drops them again in the very same adoption run.
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'fn_domains'
                      AND column_name IN ('verification_token', 'verified_at')""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V16 drops fn_domains.verification_token and verified_at").isZero();
            }
            // V2..V7, V9 and V10 are no-ops on a Go-HEAD database: the schema they
            // add is already there exactly once, not duplicated or altered.
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'oauth_clients'
                      AND column_name = 'previous_secret_ref'""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("previous_secret_ref exists exactly once").isEqualTo(1);
            }
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM information_schema.tables
                    WHERE table_schema = 'public' AND table_name = 'portal_apps'""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V9 (portal_apps) is a no-op: the table already exists exactly once").isEqualTo(1);
            }
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'oauth_clients'
                      AND column_name = 'portal_app_id'""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("oauth_clients.portal_app_id exists exactly once").isEqualTo(1);
            }
            try (ResultSet rs = st.executeQuery("""
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'msg_dispatch_jobs'
                      AND column_name = 'queue'""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V10 (msg_dispatch_jobs.queue) is a no-op: the column already exists exactly once").isEqualTo(1);
            }
            try (ResultSet rs = st.executeQuery("""
                    SELECT
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_connections' AND column_name = 'application_code'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_connections' AND column_name = 'source'),
                        (SELECT count(*) FROM pg_constraint
                          WHERE conname = 'chk_msg_connections_source' AND conrelid = 'public.msg_connections'::regclass),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_connections' AND indexname = 'uq_msg_connections_app_client_code'),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_subscriptions' AND indexname = 'uq_msg_subscriptions_app_client_code'),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_connections' AND indexname = 'idx_msg_connections_code_client'),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_subscriptions' AND indexname = 'idx_msg_subscriptions_code_client')""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V12 (msg_connections.application_code) is a no-op: the column already exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(2)).as("V12 (msg_connections.source) is a no-op: the column already exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(3)).as("chk_msg_connections_source exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(4)).as("uq_msg_connections_app_client_code exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(5)).as("uq_msg_subscriptions_app_client_code exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(6)).as("the old idx_msg_connections_code_client index stays gone").isEqualTo(0);
                assertThat(rs.getInt(7)).as("the old idx_msg_subscriptions_code_client index stays gone").isEqualTo(0);
            }
            try (ResultSet rs = st.executeQuery("""
                    SELECT
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_jobs' AND column_name = 'descriptor'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_jobs_read' AND column_name = 'descriptor'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_jobs_read' AND column_name = 'metadata'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_job_attempts' AND column_name = 'request_info')""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V14 (msg_dispatch_jobs.descriptor) is a no-op: the column already exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(2)).as("V14 (msg_dispatch_jobs_read.descriptor) is a no-op: the column already exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(3)).as("V14 (msg_dispatch_jobs_read.metadata) is a no-op: the column already exists exactly once").isEqualTo(1);
                assertThat(rs.getInt(4)).as("V14 (msg_dispatch_job_attempts.request_info) is a no-op: the column already exists exactly once").isEqualTo(1);
            }
            try (ResultSet rs = st.executeQuery("""
                    SELECT EXISTS (
                        SELECT 1 FROM pg_partitioned_table pt
                        JOIN pg_class c ON c.oid = pt.partrelid
                        WHERE c.relname = 'iam_login_attempts')""")) {
                rs.next();
                assertThat(rs.getBoolean(1)).as("iam_login_attempts is still partitioned").isTrue();
            }
            // Partitioned parents (iam_login_attempts, msg_dispatch_jobs) also carry
            // an inherited copy of the constraint under the same name on every
            // partition, so these are checked on the PARENT relation specifically
            // (conrelid), not by name alone across the whole catalog.
            try (ResultSet rs = st.executeQuery("""
                    SELECT
                        (SELECT count(*) FROM pg_constraint
                          WHERE conname = 'chk_iam_login_attempts_outcome'
                            AND conrelid = 'public.iam_login_attempts'::regclass),
                        (SELECT count(*) FROM pg_constraint
                          WHERE conname = 'chk_oauth_clients_client_type'
                            AND conrelid = 'public.oauth_clients'::regclass),
                        (SELECT count(*) FROM pg_constraint
                          WHERE conname = 'chk_msg_dispatch_jobs_status'
                            AND conrelid = 'public.msg_dispatch_jobs'::regclass),
                        (SELECT count(*) FROM pg_constraint
                          WHERE conname = 'chk_msg_dispatch_jobs_kind'
                            AND conrelid = 'public.msg_dispatch_jobs'::regclass)""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("chk_iam_login_attempts_outcome on the parent").isEqualTo(1);
                assertThat(rs.getInt(2)).as("chk_oauth_clients_client_type").isEqualTo(1);
                assertThat(rs.getInt(3)).as("chk_msg_dispatch_jobs_status on the parent").isEqualTo(1);
                assertThat(rs.getInt(4)).as("chk_msg_dispatch_jobs_kind on the parent").isEqualTo(1);
            }
        }
        // V2..V7, V9, V10, V12 and V14 still change nothing (flyway_schema_history is
        // ignored by the fingerprint); V8 (`mail_outbox`) and V13 (the eight
        // fn_ tables) are the genuine additions — assert the only lines the
        // fingerprint gained are theirs, plus V13's one named, exact widening
        // of the Go-shared chk_msg_subscriptions_source constraint
        // (function-invocation.md §4.1) — asserted to the exact definition,
        // not blanket-ignored, and excluded from the "nothing else changed" check.
        // One list of Java-only tables (V8's, V13's, V19's), shared with the fingerprint test.
        java.util.Set<String> javaOnlyTables = SchemaFingerprintTest.JAVA_ONLY_TABLES;
        List<String> afterLines = SchemaFingerprint.compute(ds).lines().toList();
        List<String> javaOnlyTableLines = afterLines.stream()
                .filter(l -> l.split("\t", -1).length > 1 && javaOnlyTables.contains(l.split("\t", -1)[1]))
                .toList();

        List<String> afterDivergent = afterLines.stream()
                .filter(SchemaFingerprintTest::isDivergentConstraintLine).toList();
        assertThat(afterDivergent).as("exactly one divergent-constraint line").hasSize(1);
        assertThat(afterDivergent.getFirst())
                .as("V13 widens chk_msg_subscriptions_source to exactly the Java definition, nothing else")
                .endsWith(SchemaFingerprintTest.DIVERGENT_CONSTRAINT_JAVA_DEF);
        List<String> beforeDivergent = before.lines()
                .filter(SchemaFingerprintTest::isDivergentConstraintLine).toList();
        assertThat(beforeDivergent).as("Go's own (un-widened) definition, present before V13 runs").hasSize(1);
        assertThat(beforeDivergent.getFirst()).isNotEqualTo(afterDivergent.getFirst());

        // V18 widens aud_logs.entity_id: exactly that line changes, from Go's to Java's.
        assertThat(before.lines().toList()).contains(SchemaFingerprintTest.WIDENED_COLUMN_GO);
        assertThat(afterLines).contains(SchemaFingerprintTest.WIDENED_COLUMN_JAVA);
        // V20 then V22 replace three msg_dispatch_jobs indexes with one: exactly those
        // three lines go, and exactly this one arrives (Go 065 and 067 make the same change).
        assertThat(before.lines().toList()).containsAll(SchemaFingerprintTest.SCHEDULER_INDEXES_GO_057);
        assertThat(afterLines).containsAll(SchemaFingerprintTest.SCHEDULER_INDEXES_V22)
                .doesNotContainAnyElementsOf(SchemaFingerprintTest.SCHEDULER_INDEXES_GO_057)
                .doesNotContainAnyElementsOf(SchemaFingerprintTest.SCHEDULER_INDEXES_V20);
        // V21 added msg_dispatch_queue and V23 dropped it: no line of it before or after.
        assertThat(before.lines().filter(SchemaFingerprintTest::isDispatchQueueLine).toList()).isEmpty();
        assertThat(afterLines.stream().filter(SchemaFingerprintTest::isDispatchQueueLine).toList()).isEmpty();
        // V26 (Go 071) creates msg_subscription_event_types_archive, which this
        // goose-57 database predates: exactly Go's lines arrive.
        assertThat(before.lines().filter(SchemaFingerprintTest::isArchiveTableLine).toList()).isEmpty();
        assertThat(afterLines.stream().filter(SchemaFingerprintTest::isArchiveTableLine).toList())
                .containsExactlyInAnyOrderElementsOf(SchemaFingerprintTest.ARCHIVE_TABLE_LINES_GO_071);
        // V30 (Go 078) adds msg_dispatch_pools.application_id and its index: exactly Go's two lines arrive.
        assertThat(before.lines().toList()).doesNotContainAnyElementsOf(SchemaFingerprintTest.DISPATCH_POOL_OWNER_LINES_GO_078);
        assertThat(afterLines).containsAll(SchemaFingerprintTest.DISPATCH_POOL_OWNER_LINES_GO_078);
        // V34 (Go 082) adds msg_dispatch_jobs.connection_id and V35 (Go 099) creates msg_dispatch_job_keys:
        // exactly Go's lines arrive.
        assertThat(before.lines().toList()).doesNotContainAnyElementsOf(SchemaFingerprintTest.DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099);
        assertThat(afterLines).containsAll(SchemaFingerprintTest.DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099);
        // V36 (Go 114) drops three foreign keys this goose-57 database still has.
        assertThat(before.lines().toList()).containsAll(SchemaFingerprintTest.FOREIGN_KEYS_DROPPED_GO_114);
        assertThat(afterLines).doesNotContainAnyElementsOf(SchemaFingerprintTest.FOREIGN_KEYS_DROPPED_GO_114);
        // V37 (Go 122) creates msg_payloads and the three payload_id columns: exactly Go's lines arrive.
        assertThat(before.lines().toList()).doesNotContainAnyElementsOf(SchemaFingerprintTest.PAYLOAD_TABLE_LINES_GO_122);
        assertThat(afterLines).containsAll(SchemaFingerprintTest.PAYLOAD_TABLE_LINES_GO_122);
        // V49 and V50 (Go 137 and 138): exactly Go's lines arrive.
        assertThat(before.lines().toList()).doesNotContainAnyElementsOf(SchemaFingerprintTest.CLIENT_LIFECYCLE_LINES_GO_137_138);
        assertThat(afterLines).containsAll(SchemaFingerprintTest.CLIENT_LIFECYCLE_LINES_GO_137_138);
        // V52..V56 (Go 151 to 155): exactly Go's lines arrive.
        assertThat(before.lines().toList()).doesNotContainAnyElementsOf(SchemaFingerprintTest.MAIL_LINES_GO_151_155);
        assertThat(afterLines).containsAll(SchemaFingerprintTest.MAIL_LINES_GO_151_155);
        // V57 and V59 (Go 170 and 172): exactly Go's lines arrive.
        assertThat(before.lines().toList()).doesNotContainAnyElementsOf(SchemaFingerprintTest.OAUTH_RESOURCE_LINES_GO_170_172);
        assertThat(afterLines).containsAll(SchemaFingerprintTest.OAUTH_RESOURCE_LINES_GO_170_172);
        // V41..V47 create the ing_* tables: exactly the lines Go's own migrations make.
        assertThat(IngestionSchemaAdoptionTest.ingLines(before)).isEmpty();
        assertThat(IngestionSchemaAdoptionTest.ingLines(String.join("\n", afterLines)))
                .containsExactlyInAnyOrderElementsOf(IngestionSchemaAdoptionTest.goIngestionLines());
        List<String> afterWithoutNewLines = afterLines.stream()
                .filter(l -> !IngestionSchemaAdoptionTest.isIngLine(l))
                .filter(l -> !javaOnlyTableLines.contains(l))
                .filter(l -> !SchemaFingerprintTest.DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099.contains(l))
                .filter(l -> !SchemaFingerprintTest.PAYLOAD_TABLE_LINES_GO_122.contains(l))
                .filter(l -> !SchemaFingerprintTest.CLIENT_LIFECYCLE_LINES_GO_137_138.contains(l))
                .filter(l -> !SchemaFingerprintTest.MAIL_LINES_GO_151_155.contains(l))
                .filter(l -> !SchemaFingerprintTest.OAUTH_RESOURCE_LINES_GO_170_172.contains(l))
                .filter(l -> !SchemaFingerprintTest.DISPATCH_POOL_OWNER_LINES_GO_078.contains(l))
                .filter(l -> !SchemaFingerprintTest.isArchiveTableLine(l))
                .filter(l -> !SchemaFingerprintTest.isDivergentConstraintLine(l))
                .filter(l -> !SchemaFingerprintTest.SCHEDULER_INDEXES_V22.contains(l))
                .map(l -> l.equals(SchemaFingerprintTest.WIDENED_COLUMN_JAVA) ? SchemaFingerprintTest.WIDENED_COLUMN_GO : l)
                .toList();
        List<String> beforeWithoutDivergent = before.lines()
                .filter(l -> !SchemaFingerprintTest.isDivergentConstraintLine(l))
                .filter(l -> !SchemaFingerprintTest.SCHEDULER_INDEXES_GO_057.contains(l))
                .filter(l -> !SchemaFingerprintTest.FOREIGN_KEYS_DROPPED_GO_114.contains(l))
                .toList();
        assertThat(afterWithoutNewLines)
                .as("V2..V7, V9, V10, V12 and V14 change nothing beyond V8's/V13's new Java-only tables, the one named divergent constraint, V18's one widened column, V20/V22's three replaced indexes and one new one, V26's archive table, V30's, V34/V35's, V37's, V41..V47's, V49/V50's, V52..V56's and V57/V59's Go-adopted lines, V36's three dropped foreign keys, and V23 leaves no queue table")
                .containsExactlyInAnyOrderElementsOf(beforeWithoutDivergent);
        assertThat(javaOnlyTableLines).as("V8 adds mail_outbox and V13 adds the fn_ tables").isNotEmpty();

        // And a second run is still a no-op.
        assertThat(Migrator.migrate(ds).migrationsExecuted).isZero();
    }

    /// A Go database at goose 55 (one migration behind 056) has genuine work
    /// for V12: the fixture (`go-schema.sql`) is captured at goose 56, so this
    /// test synthesises 55 by undoing 056's Up exactly as its own Down section
    /// specifies (Go mirror: `internal/migrate/sql/056_connection_application_scope.sql`)
    /// before baselining — spec `code-first-connections.md` §1, C3.
    @Test
    void goDatabaseAtGoose55CompletesV12() throws Exception {
        DataSource ds = TestPg.newDatabase("go_adoption_55");
        GoSchema.load(ds);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("DROP INDEX IF EXISTS uq_msg_subscriptions_app_client_code");
            st.execute("DROP INDEX IF EXISTS uq_msg_connections_app_client_code");
            st.execute("CREATE UNIQUE INDEX idx_msg_subscriptions_code_client ON msg_subscriptions (code, client_id)");
            st.execute("CREATE UNIQUE INDEX idx_msg_connections_code_client ON msg_connections (code, client_id)");
            st.execute("ALTER TABLE msg_connections DROP CONSTRAINT IF EXISTS chk_msg_connections_source");
            st.execute("ALTER TABLE msg_connections DROP COLUMN IF EXISTS source");
            st.execute("ALTER TABLE msg_connections DROP COLUMN IF EXISTS application_code");

            st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (0, true)");
            for (int v = 1; v <= 55; v++) {
                if (v == 23 || v == 50) {
                    continue;
                }
                st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (" + v + ", true)");
            }
        }

        MigrateResult result = Migrator.migrate(ds);
        assertThat(result.success).isTrue();
        assertThat(result.migrations).extracting(m -> m.version)
                .as("V12 is among the applied migrations")
                .contains("12");

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("""
                    SELECT
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_connections' AND column_name = 'application_code'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_connections' AND column_name = 'source'),
                        (SELECT count(*) FROM pg_constraint
                          WHERE conname = 'chk_msg_connections_source' AND conrelid = 'public.msg_connections'::regclass),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_connections' AND indexname = 'uq_msg_connections_app_client_code'),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_subscriptions' AND indexname = 'uq_msg_subscriptions_app_client_code'),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_connections' AND indexname = 'idx_msg_connections_code_client'),
                        (SELECT count(*) FROM pg_indexes
                          WHERE schemaname = 'public' AND tablename = 'msg_subscriptions' AND indexname = 'idx_msg_subscriptions_code_client')""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V12 adds msg_connections.application_code").isEqualTo(1);
                assertThat(rs.getInt(2)).as("V12 adds msg_connections.source").isEqualTo(1);
                assertThat(rs.getInt(3)).as("V12 adds chk_msg_connections_source").isEqualTo(1);
                assertThat(rs.getInt(4)).as("V12 adds uq_msg_connections_app_client_code").isEqualTo(1);
                assertThat(rs.getInt(5)).as("V12 adds uq_msg_subscriptions_app_client_code").isEqualTo(1);
                assertThat(rs.getInt(6)).as("V12 drops the old idx_msg_connections_code_client").isEqualTo(0);
                assertThat(rs.getInt(7)).as("V12 drops the old idx_msg_subscriptions_code_client").isEqualTo(0);
            }
        }

        assertThat(Migrator.migrate(ds).migrationsExecuted).isZero();
    }

    /// A Go database at goose 56 (one migration behind 057) has genuine work
    /// for V14: the fixture (`go-schema.sql`) is captured at goose 57, so this
    /// test synthesises 56 by undoing 057's Up exactly as its own Down section
    /// specifies (Go mirror: `internal/migrate/sql/057_dispatch_job_descriptor_and_read_metadata.sql`)
    /// before baselining — catch-up-2026-09-22.md slice C1, T14.
    @Test
    void goDatabaseAtGoose56CompletesV14() throws Exception {
        DataSource ds = TestPg.newDatabase("go_adoption_56");
        GoSchema.load(ds);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE msg_dispatch_job_attempts DROP COLUMN IF EXISTS request_info");
            st.execute("ALTER TABLE msg_dispatch_jobs_read DROP COLUMN IF EXISTS metadata");
            st.execute("ALTER TABLE msg_dispatch_jobs_read DROP COLUMN IF EXISTS descriptor");
            st.execute("ALTER TABLE msg_dispatch_jobs DROP COLUMN IF EXISTS descriptor");

            st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (0, true)");
            for (int v = 1; v <= 56; v++) {
                if (v == 23 || v == 50) {
                    continue;
                }
                st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (" + v + ", true)");
            }
        }

        MigrateResult result = Migrator.migrate(ds);
        assertThat(result.success).isTrue();
        assertThat(result.migrations).extracting(m -> m.version)
                .as("V14 is among the applied migrations")
                .contains("14");

        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            try (ResultSet rs = st.executeQuery("""
                    SELECT
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_jobs' AND column_name = 'descriptor'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_jobs_read' AND column_name = 'descriptor'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_jobs_read' AND column_name = 'metadata'),
                        (SELECT count(*) FROM information_schema.columns
                          WHERE table_schema = 'public' AND table_name = 'msg_dispatch_job_attempts' AND column_name = 'request_info')""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("V14 adds msg_dispatch_jobs.descriptor").isEqualTo(1);
                assertThat(rs.getInt(2)).as("V14 adds msg_dispatch_jobs_read.descriptor").isEqualTo(1);
                assertThat(rs.getInt(3)).as("V14 adds msg_dispatch_jobs_read.metadata").isEqualTo(1);
                assertThat(rs.getInt(4)).as("V14 adds msg_dispatch_job_attempts.request_info").isEqualTo(1);
            }
        }

        assertThat(Migrator.migrate(ds).migrationsExecuted).isZero();
    }

    /// Newer Go databases store `msg_event_type_spec_versions.schema_content` as `json`
    /// rather than `jsonb`. V25, V27, V39 and V48 compare it against seeded schemas and must
    /// cast to `jsonb` so adoption succeeds on both `json` and `jsonb` columns (and updates
    /// matching rows rather than throwing `operator does not exist: json = jsonb`).
    @Test
    void goDatabaseWithJsonSchemaContentCompletesSchemaUpdateMigrations() throws Exception {
        DataSource ds = TestPg.newDatabase("go_adoption_json_schema");
        GoSchema.load(ds);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("ALTER TABLE msg_event_type_spec_versions ALTER COLUMN schema_content TYPE json USING schema_content::json");
            st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (0, true)");
            st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (57, true)");
            // Seed one row matching V25's old schema so the UPDATE actually writes into the `json` column.
            st.execute("""
                    INSERT INTO msg_event_types (id, code, name, application, subdomain, aggregate, status, source, created_at, updated_at)
                    VALUES ('evt_v25jsontest01', 'platform:iam:client:activated', 'Client Activated', 'platform', 'iam', 'client', 'CURRENT', 'API', NOW(), NOW())""");
            st.execute("""
                    INSERT INTO msg_event_type_spec_versions (id, event_type_id, version, mime_type, schema_type, status, schema_content, created_at, updated_at)
                    VALUES ('sv_v25jsontest001', 'evt_v25jsontest01', '1.0', 'application/json', 'JSON_SCHEMA', 'CURRENT',
                            '{"$schema":"http://json-schema.org/draft-07/schema#","additionalProperties":false,"properties":{"clientId":{"type":"string"},"previousStatus":{"type":"string"}},"required":["clientId","previousStatus"],"type":"object"}'::json,
                            NOW(), NOW())""");
        }

        MigrateResult result = Migrator.migrate(ds);
        assertThat(result.success).isTrue();
        assertThat(result.migrations).extracting(m -> m.version).contains("25", "27", "39", "48");

        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT schema_content::text FROM msg_event_type_spec_versions WHERE id = 'sv_v25jsontest001'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).doesNotContain("previousStatus");
        }
    }
}
