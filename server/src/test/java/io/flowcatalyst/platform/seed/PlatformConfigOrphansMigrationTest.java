package io.flowcatalyst.platform.seed;

import io.flowcatalyst.platform.shared.database.Migrator;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/// V48 (Go migration 091, owner ruling 2026-11-22): removes the platform
/// configuration of applications that no longer exist, keeps the platform's own
/// and the ambiguous rows (a code that matches an application only when case and
/// surrounding spaces are ignored), replaces the seeded `application:deleted`
/// schema with the seed's (which carries the deletion's two counts), leaves an
/// edited schema alone and changes nothing when run again. Go
/// `TestMigration091_PlatformConfigOrphans`; its Down half has no counterpart
/// (Flyway runs no Down). Runs on a scratch database: V48 already ran (as a
/// no-op) when it was migrated, so the rows are inserted afterwards and the
/// migration's SQL is executed again over them.
class PlatformConfigOrphansMigrationTest {

    private static final String OLD_SCHEMA = "{\"$schema\":\"http://json-schema.org/draft-07/schema#\",\"additionalProperties\":false,"
            + "\"properties\":{\"applicationId\":{\"type\":\"string\"},\"code\":{\"type\":\"string\"}},"
            + "\"required\":[\"applicationId\",\"code\"],\"type\":\"object\"}";

    private static String migrationSql() throws IOException {
        try (var in = PlatformConfigOrphansMigrationTest.class.getResourceAsStream("/db/migration/V48__platform_config_orphans.sql")) {
            assertThat(in).as("V48 migration on the classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static JsonNode tree(String json) {
        return Json.MAPPER.readTree(json);
    }

    private static List<String> ids(DSLContext db, String table) {
        return db.fetch("SELECT id FROM " + table + " WHERE id LIKE '%pc091%' ORDER BY id").getValues(0, String.class);
    }

    /// The schema V48 writes is the seed's, and the one it replaces is what every seed before it wrote.
    @Test
    void theNewSchemaIsTheSeedsAndTheOldOneWhatTheSeedWrote() throws Exception {
        var m = Pattern.compile("SET schema_content = '([^']+)'::jsonb[\\s\\S]*?AND sv.schema_content::jsonb = '([^']+)'::jsonb")
                .matcher(migrationSql());
        assertThat(m.find()).isTrue();
        assertThat(tree(m.group(1))).isEqualTo(PlatformEventSchemas.all().get("platform:iam:application:deleted"));
        assertThat(tree(m.group(2))).isEqualTo(tree(OLD_SCHEMA));
    }

    @Test
    void removesTheOrphansKeepsThePlatformsAndTheAmbiguousAndReplacesTheSeededSchema() throws Exception {
        DataSource ds = TestPg.newDatabase("v48_pc_orphans");
        Migrator.migrate(ds);
        DSLContext db = DSL.using(ds, SQLDialect.POSTGRES);
        String sql = migrationSql();

        db.execute("INSERT INTO app_applications (id, code, name) VALUES ('app_pc091_live01', 'live', 'Live')");
        for (String[] row : List.of(
                new String[]{"cfg_pc091_live01", "live"},       // its application exists
                new String[]{"cfg_pc091_gone01", "gone"},       // orphan
                new String[]{"cfg_pc091_gsec01", "gone"},       // orphan, a sealed secret: removed as stored
                new String[]{"cfg_pc091_plat01", "platform"},   // the platform's own
                new String[]{"cfg_pc091_case01", "LIVE "})) {   // ambiguous: case and space
            boolean secret = row[0].contains("sec");
            db.execute("INSERT INTO app_platform_configs (id, application_code, section, property, scope, value_type, value, created_at, updated_at) "
                    + "VALUES (?, ?, 's', ?, 'GLOBAL', ?, ?, now(), now())", row[0], row[1], row[0],
                    secret ? "SECRET" : "PLAIN", secret ? "encrypted:v2:not-decrypted" : "v");
        }
        db.execute("INSERT INTO app_platform_config_access (id, application_code, role_code, can_read, can_write, created_at) "
                + "VALUES ('pca_pc091_gone01', 'gone', 'r', true, false, now()), ('pca_pc091_live01', 'live', 'r', true, false, now())");

        db.execute("DELETE FROM msg_event_type_spec_versions sv USING msg_event_types et "
                + "WHERE et.id = sv.event_type_id AND et.code = 'platform:iam:application:deleted'");
        db.execute("DELETE FROM msg_event_types WHERE code = 'platform:iam:application:deleted'");
        db.execute("INSERT INTO msg_event_types (id, code, name, status, source, application, subdomain, aggregate) "
                + "VALUES ('etc_pc091_000001', 'platform:iam:application:deleted', 'Seeded', 'CURRENT', 'UI', 'platform', 'iam', 'application')");
        db.execute("INSERT INTO msg_event_type_spec_versions (id, event_type_id, version, mime_type, schema_content, schema_type, status) "
                + "VALUES ('sch_pc091_000001', 'etc_pc091_000001', '1.0', 'application/schema+json', ?::jsonb, 'JSON_SCHEMA', 'CURRENT')", OLD_SCHEMA);

        for (int run = 0; run < 2; run++) { // the second run changes nothing
            db.execute(sql);
            assertThat(ids(db, "app_platform_configs")).as("run %d", run + 1)
                    .containsExactly("cfg_pc091_case01", "cfg_pc091_live01", "cfg_pc091_plat01");
            assertThat(ids(db, "app_platform_config_access")).containsExactly("pca_pc091_live01");
            assertThat(tree(db.fetchOne("SELECT schema_content::text FROM msg_event_type_spec_versions WHERE id = 'sch_pc091_000001'")
                    .get(0, String.class))).isEqualTo(PlatformEventSchemas.all().get("platform:iam:application:deleted"));
        }

        // A schema someone edited is theirs: V48 leaves it alone (V27's rule).
        String edited = "{\"type\":\"object\"}";
        db.execute("UPDATE msg_event_type_spec_versions SET schema_content = ?::jsonb WHERE id = 'sch_pc091_000001'", edited);
        db.execute(sql);
        assertThat(tree(db.fetchOne("SELECT schema_content::text FROM msg_event_type_spec_versions WHERE id = 'sch_pc091_000001'")
                .get(0, String.class))).isEqualTo(tree(edited));
    }
}
