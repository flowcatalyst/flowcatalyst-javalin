package io.flowcatalyst.platform.shared.database;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;

import io.flowcatalyst.testpg.TestPg;

/// The `ing_*` schema both platforms run against (`docs/spec/ingestion.md` §5):
/// V41..V47 adopt Go 088, 089, 090, 093, 094, 097 and the `ing_*` statements of
/// 114. The Go fixture (`go-schema.sql`) is captured at goose 57, before any of
/// them, so a Go database that has run them is stood for by that fixture plus
/// Go's own statements (`db/go-ingestion-migrations.sql`, copied verbatim from
/// the Go migrations). Against it this checks, line by line of the schema
/// fingerprint, that
///
/// - the Java migrations make exactly the `ing_*` schema Go's make (same tables,
///   columns, types, defaults, constraints, indexes; same foreign keys left after 114);
/// - adopting a database Go already took past 114 changes nothing in `ing_*`.
class IngestionSchemaAdoptionTest {

    static final String GO_SQL = "/db/go-ingestion-migrations.sql";

    /// The fingerprint lines of the `ing_*` relations.
    static List<String> ingLines(String fingerprint) {
        return fingerprint.lines().filter(IngestionSchemaAdoptionTest::isIngLine).toList();
    }

    static boolean isIngLine(String line) {
        String[] f = line.split("\t", -1);
        return f.length > 1 && f[1].startsWith("ing_");
    }

    private static String goSql() throws Exception {
        try (InputStream in = IngestionSchemaAdoptionTest.class.getResourceAsStream(GO_SQL)) {
            assertThat(in).as(GO_SQL).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /// A Go database at goose 57 that has then run Go's ingestion migrations.
    static DataSource goDatabaseWithIngestion(String name) throws Exception {
        DataSource ds = TestPg.newDatabase(name);
        GoSchema.load(ds);
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (0, true)");
            for (int v = 1; v <= 57; v++) {
                if (v == 23 || v == 50) continue;
                st.execute("INSERT INTO public.goose_db_version (version_id, is_applied) VALUES (" + v + ", true)");
            }
            st.execute(goSql());
        }
        return ds;
    }

    private static List<String> goLines;

    /// The `ing_*` lines of the schema Go's own migrations make (computed once per JVM).
    static synchronized List<String> goIngestionLines() throws Exception {
        if (goLines == null) goLines = ingLines(SchemaFingerprint.compute(goDatabaseWithIngestion("ing_go_lines")));
        return goLines;
    }

    @Test
    void theJavaMigrationsMakeTheIngestionSchemaGosMake() throws Exception {
        DataSource java = TestPg.newDatabase("ing_java_schema");
        Migrator.migrate(java);
        List<String> javaLines = ingLines(SchemaFingerprint.compute(java));
        List<String> goLines = goIngestionLines();

        assertThat(goLines).as("Go's statements make the ing_ tables").hasSizeGreaterThan(150);
        assertThat(javaLines).containsExactlyInAnyOrderElementsOf(goLines);
        // Spot checks that the comparison sees what matters.
        assertThat(javaLines).contains(
                "CONSTRAINT\ting_ingestions\tuq_ing_ingestions_code\tu\tUNIQUE (application_id, client_id, code)",
                "CONSTRAINT\ting_failures\tchk_ing_failures_category\tc\tCHECK (((category) = ANY (ARRAY['payload', 'rejected'])))");
        assertThat(javaLines.stream().filter(l -> l.startsWith("TABLE\ting_")).count()).as("sixteen tables").isEqualTo(16);
        assertThat(javaLines).noneMatch(l -> l.contains("ing_leases_ingestion_id_fkey") || l.contains("ing_route_states_ingestion_id_fkey")
                || l.contains("ing_secret_fetches_ingestion_id_fkey"));
        assertThat(javaLines).noneMatch(l -> l.contains("idx_ing_failures_occurred") || l.contains("idx_ing_exchange_metrics_window"));
    }

    @Test
    void adoptingADatabaseGoTookPast114ChangesNothingInIngestion() throws Exception {
        DataSource ds = goDatabaseWithIngestion("ing_go_adoption");
        List<String> before = ingLines(SchemaFingerprint.compute(ds));
        MigrateResult result = Migrator.migrate(ds);
        assertThat(result.success).isTrue();
        assertThat(result.migrations).extracting(m -> m.version).contains("41", "42", "43", "44", "45", "46", "47");
        List<String> after = ingLines(SchemaFingerprint.compute(ds));
        assertThat(after).containsExactlyElementsOf(before);
    }

    @Test
    void theCategoryCheckHoldsWhatTheFailureCategoriesAre() throws Exception {
        DataSource ds = TestPg.dataSource();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("""
                     SELECT pg_get_constraintdef(oid) FROM pg_constraint
                      WHERE conname = 'chk_ing_failures_category' AND conrelid = 'public.ing_failures'::regclass""")) {
            assertThat(rs.next()).isTrue();
            List<String> members = new ArrayList<>();
            var m = java.util.regex.Pattern.compile("'([a-z]+)'").matcher(rs.getString(1));
            while (m.find()) members.add(m.group(1));
            // The failures slice gives these a Java type; until then the members are pinned here.
            assertThat(members).containsExactly("payload", "rejected");
        }
    }
}
