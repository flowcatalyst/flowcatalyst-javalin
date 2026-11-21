package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.ingestion.IngestionTrace;
import io.flowcatalyst.platform.ingestion.IngestionTraceIngest;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/// The trace rules held to Go's own answers (`go-trace-vectors.jsonl.gz`, made
/// by `tools/ingestion-go-vectors/gen-traces.sh` from Go's `trace.go`,
/// `httptrace.go`, `runtimeapi/traces.go` and `api/trace.go` at 88b1914e;
/// `docs/spec/ingestion.md` §14.8): what a reader without view-bodies sees of a
/// record, byte for byte; how a runtime's record is stored; how a trace-log
/// read's times and cursors are read.
class IngestionTraceGoVectorsTest {

    private static final List<JsonNode> ALL = new ArrayList<>();

    @BeforeAll
    static void load() throws Exception {
        try (var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Objects.requireNonNull(
                IngestionTraceGoVectorsTest.class.getResourceAsStream("/ingestion/go-trace-vectors.jsonl.gz"))), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) ALL.add(Json.MAPPER.readTree(line));
        }
    }

    private static List<JsonNode> rule(String t) {
        List<JsonNode> out = ALL.stream().filter(v -> v.get("t").asString().equals(t)).toList();
        assertThat(out).as(t).isNotEmpty();
        return out;
    }

    private static String text(JsonNode v, String f) {
        JsonNode x = v.get(f);
        return x == null || x.isNull() ? null : x.asString();
    }

    /// Every kind over every data: the message, the data byte for byte, and whether anything was withheld.
    @Test
    void withholdingIsGos() {
        List<String> wrong = new ArrayList<>();
        int n = 0;
        for (JsonNode v : rule("withhold")) {
            var shown = IngestionTrace.withhold(v.get("kind").asString(), v.get("message").asString(), text(v, "in"));
            String want = text(v, "out");
            if (!Objects.equals(shown.data(), want) || !shown.message().equals(v.get("outMessage").asString())
                    || shown.redacted() != v.get("redacted").asBoolean()) {
                wrong.add(v + "\n   java: " + shown);
            }
            n++;
        }
        assertThat(wrong).as("%d of %d", wrong.size(), n).isEmpty();
        assertThat(n).isGreaterThan(1000);
    }

    @Test
    void storedDataIsGos() {
        for (JsonNode v : rule("data")) {
            String raw = v.get("in").asString();
            String got = IngestionTraceIngest.data(raw.isEmpty() ? null : raw, v.get("max").asInt());
            assertThat(got).as(v.toString().substring(0, Math.min(200, v.toString().length()))).isEqualTo(text(v, "out"));
        }
    }

    /// A text as the JSON reader hands it over (a lone surrogate escape included), cleaned and cut.
    @Test
    void cleanedTextIsGos() {
        for (JsonNode v : rule("clean")) {
            String decoded = Json.MAPPER.readTree(v.get("in").asString()).asString();
            assertThat(IngestionTraceIngest.cutRunes(IngestionTraceIngest.cleanText(decoded), v.get("n").asInt()))
                    .as(v.toString()).isEqualTo(v.get("out").asString());
        }
        for (JsonNode v : rule("record")) {
            var r = IngestionTraceIngest.newRecord("rt", new IngestionTraceIngest.Sent("", "i", v.get("version").asLong(), "w", "c", 1,
                    "poll", v.get("level").asString(), "", null), Instant.EPOCH, Instant.EPOCH);
            assertThat(r.version()).as(v.toString()).isEqualTo(v.get("outVersion").asInt());
            assertThat(r.level()).as(v.toString()).isEqualTo(v.get("outLevel").asString());
        }
    }

    @Test
    void recordTimesAreGos() {
        for (JsonNode v : rule("at")) {
            long nowNanos = v.get("nowNanos").asLong();
            Instant now = Instant.ofEpochSecond(Math.floorDiv(nowNanos, 1_000_000_000L), Math.floorMod(nowNanos, 1_000_000_000L));
            var at = IngestionTraceIngest.recordAt(v.get("ms").asLong(), now);
            assertThat(at.isPresent()).as(v.toString()).isEqualTo(v.get("ok").asBoolean());
            if (at.isPresent() && v.has("atNanos")) {
                long nanos = at.get().getEpochSecond() * 1_000_000_000L + at.get().getNano();
                assertThat(nanos).as(v.toString()).isEqualTo(v.get("atNanos").asLong());
            }
        }
    }

    @Test
    void recordIdsAreGos() {
        for (JsonNode v : rule("id")) {
            String got = IngestionTraceIngest.recordId(v.get("in").asString());
            if (v.get("kept").asBoolean()) {
                assertThat(got).as(v.toString()).isEqualTo(v.get("out").asString());
            } else {
                assertThat(got).as(v.toString()).startsWith("itr_").isNotEqualTo("itr_" + v.get("in").asString());
            }
        }
    }

    @Test
    void theRateCapIsGos() {
        for (JsonNode v : rule("limit")) {
            var l = new IngestionTraceIngest.RateLimiter();
            Instant t0 = Instant.parse("2026-10-30T12:00:00Z");
            List<Integer> got = new ArrayList<>();
            for (JsonNode s : v.get("steps")) {
                got.add(l.take(s.get(0).asString(), s.get(1).asInt(), t0.plusMillis(s.get(2).asLong())));
            }
            List<Integer> want = new ArrayList<>();
            v.get("granted").forEach(g -> want.add(g.asInt()));
            assertThat(got).as(v.toString()).isEqualTo(want);
        }
    }

    @Test
    void timesAndCursorsReadAsGoReadsThem() {
        for (JsonNode v : rule("time")) {
            String in = v.get("in").asString();
            if (v.has("error")) {
                try {
                    IngestionTraceApi.traceTime("since", in);
                    throw new AssertionError("read, Go refuses: " + v);
                } catch (UseCaseException e) {
                    assertThat(e.code() + ": " + e.error().message()).as(v.toString()).isEqualTo(v.get("error").asString());
                }
            } else if (v.has("none")) {
                assertThat(IngestionTraceApi.traceTime("since", in)).as(v.toString()).isNull();
            } else {
                assertThat(IngestionTraceApi.traceTime("since", in)).as(v.toString())
                        .isEqualTo(Instant.ofEpochSecond(v.get("sec").asLong(), v.get("nano").asLong()));
            }
        }
        for (JsonNode v : rule("encode")) {
            var c = new IngestionTrace.Cursor(Instant.ofEpochSecond(v.get("sec").asLong(), v.get("nano").asLong()), v.get("id").asString());
            assertThat(IngestionTraceApi.encodeCursor(c)).as(v.toString()).isEqualTo(v.get("out").asString());
        }
        for (JsonNode v : rule("decode")) {
            String in = v.get("in").asString();
            if (v.has("error")) {
                try {
                    IngestionTraceApi.decodeCursor(in);
                    throw new AssertionError("read, Go refuses: " + v);
                } catch (UseCaseException e) {
                    assertThat(e.code() + ": " + e.error().message()).as(v.toString()).isEqualTo(v.get("error").asString());
                }
            } else if (v.has("none")) {
                assertThat(IngestionTraceApi.decodeCursor(in)).isNull();
            } else {
                assertThat(IngestionTraceApi.decodeCursor(in)).as(v.toString()).isEqualTo(new IngestionTrace.Cursor(
                        Instant.ofEpochSecond(v.get("sec").asLong(), v.get("nano").asLong()), v.get("id").asString()));
            }
        }
    }
}
