package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.ingestion.IngestionRecords.EventData;
import io.flowcatalyst.platform.ingestion.IngestionRecords.JobRecord;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/// The jobs call's pure rules (`docs/spec/ingestion.md` §13.1): Go
/// `runtimeapi/jobs_test.go` (`TestJobTarget_ItemRefusesWhatDoesNotFit`; its
/// `_ItemTakesEverythingButTheRecordFromTheTarget` is over HTTP in
/// `IngestionRuntimeJobsApiTest#builtFromTheIngestionsTarget`, since the item
/// is built by the route here), and the Go platform's own answers recorded by
/// `tools/ingestion-go-vectors/gen-records.sh` from `runtimeapi/jobs.go` and
/// `events.go` at 88b1914e: a record's refusals in Go's words and order, the
/// event's data (JSON, wrapped, refused) byte for byte, `isJSONContentType`,
/// `encoding/json`'s `Valid`, the deduplication id.
class IngestionRecordsTest {

    private static final Map<String, List<JsonNode>> BY_RULE = new HashMap<>();

    @BeforeAll
    static void load() throws Exception {
        try (var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Objects.requireNonNull(
                IngestionRecordsTest.class.getResourceAsStream("/ingestion/go-records-vectors.jsonl.gz"))), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                JsonNode rec = Json.MAPPER.readTree(line);
                BY_RULE.computeIfAbsent(rec.get("t").asString(), _ -> new ArrayList<>()).add(rec);
            }
        }
    }

    private static List<JsonNode> rule(String t) {
        List<JsonNode> v = BY_RULE.getOrDefault(t, List.of());
        assertThat(v).as("vectors of " + t).isNotEmpty();
        return v;
    }

    private static String text(JsonNode r, String f) {
        return r.hasNonNull(f) ? r.get(f).asString() : null;
    }

    private static JobRecord record(JsonNode r) {
        return new JobRecord(text(r, "payload"), text(r, "payloadContentType"), text(r, "messageGroup"), text(r, "externalId"),
                text(r, "correlationId"), text(r, "subject"));
    }

    // ── jobs_test.go ───────────────────────────────────────────────────────

    /// A record that cannot be a job says why, field by field; the limits are in
    /// characters, and inclusive.
    @Test
    void itemRefusesWhatDoesNotFit() {
        Map<String, Object[]> cases = Map.of(
                "no payload", new Object[]{new JobRecord("", null, null, null, null, null), "payload is required"},
                "content type", new Object[]{new JobRecord("p", "é".repeat(101), null, null, null, null), "payloadContentType"},
                "message group", new Object[]{new JobRecord("p", null, "é".repeat(201), null, null, null), "messageGroup"},
                "blank external id", new Object[]{new JobRecord("p", null, null, "  ", null, null), "externalId may not be blank"},
                "external id", new Object[]{new JobRecord("p", null, null, "é".repeat(101), null, null), "externalId is longer"},
                "correlation id", new Object[]{new JobRecord("p", null, null, null, "é".repeat(101), null), "correlationId"},
                "subject", new Object[]{new JobRecord("p", null, null, null, null, "é".repeat(501)), "subject"});
        cases.forEach((name, c) -> assertThat(IngestionRecords.problem((JobRecord) c[0])).as(name).hasValueSatisfying(
                p -> assertThat(p).contains((String) c[1])));
        assertThat(IngestionRecords.problem(new JobRecord("p", null, "é".repeat(200), "é".repeat(100), "é".repeat(100), "é".repeat(500))))
                .as("the limits are in characters, and inclusive").isEmpty();
        assertThat(IngestionRecords.problem(new JobRecord("p", null, "😀".repeat(200), null, null, null)))
                .as("a character outside the BMP is one character").isEmpty();
        assertThat(IngestionRecords.MAX_RECORDS).isEqualTo(1000);
    }

    // ── Go's answers ───────────────────────────────────────────────────────

    @Test
    void aRecordIsRefusedAsGoRefusesIt() {
        for (JsonNode v : rule("problem")) {
            String want = v.get("problem").asString();
            assertThat(IngestionRecords.problem(record(v.get("record"))).orElse("")).as("%s", v.get("record")).isEqualTo(want);
        }
    }

    @Test
    void aContentTypeSaysJsonAsGoReadsIt() {
        for (JsonNode v : rule("isjson")) {
            assertThat(IngestionRecords.isJsonContentType(v.get("ct").asString())).as("%s", v.get("ct")).isEqualTo(v.get("json").asBoolean());
        }
    }

    /// The event's data byte for byte (the record itself, or the record wrapped
    /// as `encoding/json` writes it), or Go's refusal; `Valid` over every edge of
    /// the grammar and the nesting bound of 10,000.
    @Test
    void theEventsDataIsGos() {
        int json = 0, wrapped = 0, refused = 0;
        for (JsonNode v : rule("eventdata")) {
            var r = new JobRecord(v.get("payload").asString(), v.get("ct").asString(), null, null, null, null);
            String what = abbreviate(v.get("payload").asString()) + " " + v.get("ct") + " wrap=" + v.get("wrap");
            EventData got = IngestionRecords.eventData(r, v.get("wrap").asBoolean());
            if (v.hasNonNull("data")) {
                String data = v.get("data").asString();
                switch (got) {
                    case EventData.Json j -> {
                        assertThat(j.json()).as(what).isEqualTo(data);
                        json++;
                    }
                    case EventData.Wrapped w -> {
                        assertThat(w.json()).as(what).isEqualTo(data);
                        wrapped++;
                    }
                    case EventData.Refused x -> throw new AssertionError(what + ": refused " + x.problem() + ", Go made " + data);
                }
            } else {
                assertThat(got).as(what).isEqualTo(new EventData.Refused(v.get("problem").asString()));
                refused++;
            }
        }
        assertThat(json).isPositive();
        assertThat(wrapped).isPositive();
        assertThat(refused).isPositive();
    }

    @Test
    void theDeduplicationIdIsGos() {
        for (JsonNode v : rule("dedup")) {
            assertThat(IngestionRecords.eventDedupId(v.get("ingestion").asString(), v.get("external").asString())).isEqualTo(v.get("id").asString());
        }
    }

    private static String abbreviate(String s) {
        return s.length() > 60 ? s.substring(0, 60) + "…(" + s.length() + ")" : s;
    }
}
