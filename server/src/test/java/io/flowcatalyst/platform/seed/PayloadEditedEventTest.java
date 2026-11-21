package io.flowcatalyst.platform.seed;

import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.operations.DispatchJobEvents;
import io.flowcatalyst.platform.dispatchjob.operations.DispatchJobEvents.DispatchJobPayloadEdited;
import io.flowcatalyst.platform.dispatchjob.operations.EditDispatchJobPayload;
import io.flowcatalyst.platform.dispatchjob.operations.EditPayloadCommand;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.database.Migrator;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.EventMetadata;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.server.EnvReader;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static org.assertj.core.api.Assertions.assertThat;

/// The audit event of the payload edit against its catalogued schema (Go
/// `seed/payload_edited_test.go` and `seed/payload_edited_pg_test.go`): the data validates
/// with the two payload ids present (both, or one) and absent, as each switch state and job
/// shape emits it, an unknown field still does not; and `V39__payload_edited_payload_ids.sql`
/// (Go 123) replaces a Go seed's 1.0 schema with the seed's only while it is still what that
/// seed wrote, changes nothing when run again, leaves a changed schema alone, and is a no-op
/// on a database this port seeded.
class PayloadEditedEventTest {

    private static final String CODE = DispatchJobEvents.PAYLOAD_EDITED;

    /// The 1.0 a Go seed wrote before Go 123 (Go `TestMigration123_PayloadEditedPayloadIDs`).
    private static final String GO_SEED_BEFORE_123 = "{\"$schema\":\"http://json-schema.org/draft-07/schema#\","
            + "\"additionalProperties\":false,\"properties\":{\"contentType\":{\"type\":\"string\"},\"dispatchJobId\":"
            + "{\"type\":\"string\"},\"previousContentType\":{\"type\":\"string\"},\"previousSha256\":{\"type\":\"string\"},"
            + "\"previousSize\":{\"minimum\":0,\"type\":\"integer\"},\"sha256\":{\"type\":\"string\"},\"size\":"
            + "{\"minimum\":0,\"type\":\"integer\"},\"status\":{\"type\":\"string\"}},\"required\":[\"dispatchJobId\","
            + "\"status\",\"previousSize\",\"previousSha256\",\"size\",\"sha256\",\"contentType\",\"previousContentType\"],"
            + "\"type\":\"object\"}";

    private static JsonNode schema() {
        return PlatformEventSchemas.all().get(CODE);
    }

    private static List<String> errors(JsonNode data) {
        List<String> out = new ArrayList<>();
        EmittedEventSchemaTest.validate("$", schema(), data, out);
        return out;
    }

    private static DispatchJobPayloadEdited event(String previousPayloadId, String payloadId) {
        var md = new EventMetadata("evt_1", null, "platform:messaging", CODE, "platform.dispatchjob.1", Instant.now(),
                null, null, null, null, null);
        return new DispatchJobPayloadEdited(md, "job-1", "FAILED", 10, "a", 12, "b", "application/json",
                "application/json", previousPayloadId, payloadId);
    }

    // ── the data against the schema (Go TestPayloadEditedDataValidatesAgainstTheSeededSchema) ─

    /// Mutants: either id required in the schema; either id written when `null`; the schema
    /// left open (`additionalProperties` true).
    @ParameterizedTest(name = "{0}")
    @CsvSource(nullValues = "-", value = {
            "legacy job switch off, -, -",
            "legacy job switch on, -, 0PAYLOADNEW01",
            "new-shape job switch on, 0PAYLOADOLD01, 0PAYLOADNEW01",
            "new-shape job switch off, 0PAYLOADOLD01, -"})
    void theDataValidatesInEveryShapeAndCarriesOnlyTheIdsSet(String name, String previous, String made) {
        JsonNode data = Json.MAPPER.readTree(Json.write(event(previous, made).data()));
        assertThat(errors(data)).as(name + ": " + data).isEmpty();
        assertThat(data.has("previousPayloadId")).as("previousPayloadId present only when set").isEqualTo(previous != null);
        assertThat(data.has("payloadId")).as("payloadId present only when set").isEqualTo(made != null);
        assertThat(data.propertyNames()).as("Go's field order").startsWith("dispatchJobId", "status", "previousSize",
                "previousSha256", "size", "sha256", "previousContentType", "contentType");
    }

    @Test
    void theSchemaStaysClosedSoThePayloadCannotBeAdded() {
        ObjectNode data = (ObjectNode) Json.MAPPER.readTree(Json.write(event(null, null).data()));
        data.put("payload", "{}");
        assertThat(errors(data)).as("the schema stays closed: no payload text").isNotEmpty();
    }

    /// What the operation actually stored, in each combination of the job's previous shape
    /// and the switch, validates against the seeded schema and never holds the payload.
    @ParameterizedTest(name = "previous shape {0}, switch on {1}")
    @CsvSource({"legacy, false", "legacy, true", "row, false", "row, true"})
    void theStoredEventValidatesInEveryCombination(String shape, boolean switchOn) {
        DataSource ds = DispatchJobFixture.DS;
        PayloadService service = PayloadFixtures.writes(switchOn, PayloadFixtures.Store.MEMORY).service();
        var repo = new DispatchJobRepository(ds, service);
        String previous = "{\"who\":\"old@example.com\"}";
        String id;
        if (shape.equals("legacy")) {
            id = DispatchJobFixture.seedWriteRow(Seed.of(DispatchJobFixture.code("pedschema")).withPayload(previous).failed(1, "x"));
        } else {
            Instant at = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
            PayloadRow row = PayloadFixtures.prepare(service, null, at, previous);
            PayloadFixtures.insert(DispatchJobFixture.DB, row);
            id = DispatchJobFixture.seedWriteRow(Seed.of(DispatchJobFixture.code("pedschema")).withCreatedAt(at).failed(1, "x"));
            DispatchJobFixture.DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.PAYLOAD_ID, row.id())
                    .setNull(MSG_DISPATCH_JOBS.PAYLOAD).where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        }
        var anchor = new AuthContext(EntityType.PRINCIPAL.generate(), Scope.ANCHOR, "a@x.io", List.of("*"), List.of(),
                List.of(), true, List.of());
        var uow = new UnitOfWork(ds, new PlatformSink(Json.MAPPER));
        String id0 = id;
        Auth.runAs(anchor, () -> EditDispatchJobPayload.of(repo).run(uow,
                new EditPayloadCommand(id0, "{\"who\":\"new@example.com\"}", null), ExecutionContext.of(anchor.principalId())));

        String stored = DispatchJobFixture.DB.fetchOne("SELECT data::text FROM msg_events WHERE subject = ? AND type = ?",
                DispatchJobEvents.subjectFor(id), CODE).get(0, String.class);
        assertThat(errors(Json.MAPPER.readTree(stored))).as(stored).isEmpty();
        assertThat(stored).doesNotContain("example.com");
    }

    // ── V39 (Go TestMigration123_PayloadEditedPayloadIDs) ─────────────────

    private static String migrationSql() throws IOException {
        try (var in = PayloadEditedEventTest.class.getResourceAsStream("/db/migration/V39__payload_edited_payload_ids.sql")) {
            assertThat(in).as("V39 on the classpath").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static JsonNode tree(String json) {
        return Json.MAPPER.readTree(json);
    }

    private static JsonNode stored(DSLContext db, String id) {
        return tree(db.fetchOne("SELECT schema_content::text FROM msg_event_type_spec_versions WHERE id = ?", id)
                .get(0, String.class));
    }

    /// The migration's two literals: the schema it writes is the seed's, the one it replaces
    /// what a Go seed wrote before 123. Mutant: either literal edited.
    @Test
    void theMigrationWritesTheSeedsSchemaOverWhatAGoSeedWrote() throws Exception {
        String sql = migrationSql();
        var literals = new ArrayList<String>();
        var m = java.util.regex.Pattern.compile("'(\\{\"\\$schema\"[^']+)'::jsonb").matcher(sql);
        while (m.find()) literals.add(m.group(1));
        assertThat(literals).hasSize(2);
        assertThat(tree(literals.get(0))).as("the schema written").isEqualTo(schema());
        assertThat(tree(literals.get(1))).as("the schema replaced").isEqualTo(tree(GO_SEED_BEFORE_123));
    }

    /// Mutants: the WHERE on the old schema dropped (a changed schema is overwritten); the
    /// code condition dropped.
    @Test
    void replacesAGoSeedsSchemaOnlyWhileItIsWhatThatSeedWrote() throws Exception {
        DataSource ds = TestPg.newDatabase("v39_payload_edited");
        Migrator.migrate(ds);
        DSLContext db = DSL.using(ds, SQLDialect.POSTGRES);
        String sql = migrationSql();
        db.execute("INSERT INTO msg_event_types (id, code, name, status, source, application, subdomain, aggregate) "
                + "VALUES ('evt_pe39_00001', ?, 'Seeded', 'CURRENT', 'UI', 'platform', 'messaging', 'dispatch-job')", CODE);
        db.execute("INSERT INTO msg_event_type_spec_versions (id, event_type_id, version, mime_type, schema_content, schema_type, status) "
                + "VALUES ('sch_pe39_00001', 'evt_pe39_00001', '1.0', 'application/schema+json', ?::jsonb, 'JSON_SCHEMA', 'CURRENT')",
                GO_SEED_BEFORE_123);
        // another code holding the same old schema is not this event's
        db.execute("INSERT INTO msg_event_types (id, code, name, status, source, application, subdomain, aggregate) "
                + "VALUES ('evt_pe39_00002', 'platform:messaging:dispatch-job:other-x', 'Other', 'CURRENT', 'UI', 'platform', 'messaging', 'dispatch-job')");
        db.execute("INSERT INTO msg_event_type_spec_versions (id, event_type_id, version, mime_type, schema_content, schema_type, status) "
                + "VALUES ('sch_pe39_00002', 'evt_pe39_00002', '1.0', 'application/schema+json', ?::jsonb, 'JSON_SCHEMA', 'CURRENT')",
                GO_SEED_BEFORE_123);

        assertThat(db.execute(sql)).as("the first run replaces it").isEqualTo(1);
        assertThat(stored(db, "sch_pe39_00001")).isEqualTo(schema());
        assertThat(db.execute(sql)).as("the second changes nothing").isZero();
        assertThat(stored(db, "sch_pe39_00001")).isEqualTo(schema());
        assertThat(stored(db, "sch_pe39_00002")).as("another code is untouched").isEqualTo(tree(GO_SEED_BEFORE_123));

        // a schema someone changed is theirs
        db.execute("UPDATE msg_event_type_spec_versions SET schema_content = '{\"type\":\"object\"}'::jsonb WHERE id = 'sch_pe39_00001'");
        assertThat(db.execute(sql)).isZero();
        assertThat(stored(db, "sch_pe39_00001")).isEqualTo(tree("{\"type\":\"object\"}"));
    }

    /// On a database this port seeded the schema is already the new one: a no-op, and the
    /// seeder attaches no second schema.
    @Test
    void isANoOpOnADatabaseThisPortSeeded() throws Exception {
        DataSource ds = TestPg.newDatabase("v39_java_seeded");
        Migrator.migrate(ds);
        new Seeder(ds, new EnvReader(Map.of())).run();
        DSLContext db = DSL.using(ds, SQLDialect.POSTGRES);
        assertThat(db.execute(migrationSql())).isZero();
        var rows = db.fetch("SELECT sv.schema_content::text AS s FROM msg_event_type_spec_versions sv "
                + "JOIN msg_event_types et ON et.id = sv.event_type_id WHERE et.code = ?", CODE);
        assertThat(rows).hasSize(1);
        assertThat(tree(rows.getFirst().get("s", String.class))).isEqualTo(schema());
    }
}
