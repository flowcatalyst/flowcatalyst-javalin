package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.ingestion.IngestionTrace.Window;
import io.flowcatalyst.platform.ingestion.IngestionTraceIngest.Sent;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.server.EnvReader;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// The pure trace rules (`docs/spec/ingestion.md` §14): Go `trace_test.go` and
/// `runtimeapi/traces_test.go` test for test, and what the vectors cannot say
/// (the acceptance rule over a batch, a body's raw data).
class IngestionTraceTest {

    private static IngestionTrace.Settings settings(Map<String, String> env) {
        return IngestionTrace.Settings.fromEnv(new EnvReader(env));
    }

    /// Go `TestTraceRetentionAndGraceSettings`: configurable and never non-positive.
    @Test
    void retentionAndGraceSettings() {
        assertThat(settings(Map.of()).retention()).isEqualTo(Duration.ofDays(7));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_RETENTION_DAYS", "")).retention()).isEqualTo(Duration.ofDays(7));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_RETENTION_DAYS", "2")).retention()).isEqualTo(Duration.ofHours(48));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_RETENTION_DAYS", "0")).retention()).isEqualTo(Duration.ofDays(7));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_RETENTION_DAYS", "-3")).retention()).isEqualTo(Duration.ofDays(7));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_RETENTION_DAYS", "soon")).retention()).isEqualTo(Duration.ofDays(7));

        assertThat(settings(Map.of()).pickupGrace()).isEqualTo(Duration.ofMinutes(2));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_PICKUP_GRACE", "")).pickupGrace()).isEqualTo(Duration.ofMinutes(2));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_PICKUP_GRACE", "90s")).pickupGrace()).isEqualTo(Duration.ofSeconds(90));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_PICKUP_GRACE", "1m30s")).pickupGrace()).isEqualTo(Duration.ofSeconds(90));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_PICKUP_GRACE", "soon")).pickupGrace()).isEqualTo(Duration.ofMinutes(2));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_PICKUP_GRACE", "-1m")).pickupGrace()).isEqualTo(Duration.ofMinutes(2));
        assertThat(settings(Map.of("FC_INGESTION_TRACE_PICKUP_GRACE", "90")).pickupGrace()).as("a Go duration needs its unit")
                .isEqualTo(Duration.ofMinutes(2));
    }

    /// Go `TestValidTraceWindowSecs`.
    @Test
    void validWindowSecs() {
        for (int n : new int[]{60, 300, 900}) assertThat(IngestionTrace.validWindowSecs(n)).as("%d", n).isTrue();
        for (long n : new long[]{0, 1, 59, 61, 120, 600, 901, 1800, -60, 60L + (1L << 32)}) {
            assertThat(IngestionTrace.validWindowSecs(n)).as("%d", n).isFalse();
        }
    }

    /// Go `TestTraceWindowLiveIsComparedWhenRead`.
    @Test
    void liveIsComparedWhenRead() {
        Instant now = Instant.parse("2026-10-30T12:00:00Z");
        assertThat(window(now.plusSeconds(1)).live(now)).isTrue();
        assertThat(window(now).live(now)).as("the hard stop itself is no longer live").isFalse();
        assertThat(window(now.minusSeconds(3600)).live(now)).isFalse();
    }

    private static Window window(Instant hardStop) {
        return new Window("ing_1", "itw_1", 60, 5, hardStop, null, hardStop, hardStop);
    }

    private static JsonNode data(String json) {
        return json == null ? null : Json.MAPPER.readTree(json);
    }

    /// Go `TestWithholdTraceDetail_Http`.
    @Test
    void withholdHttp() {
        var shown = IngestionTrace.withhold("http", "GET https://u:p@api.example.com/trips?token=abc -> 200", """
                {"client":"mix",
                 "request":{"method":"GET","url":"https://u:p@api.example.com/trips?token=abc","headers":{"X":["y"]},"body":"SECRET","bodyEncoding":"utf8","bodyBytes":6,"bodyTruncated":true},
                 "response":{"status":200,"headers":{"Set-Cookie":["s"]},"body":"SECRET-RESPONSE","bodyEncoding":"utf8","bodyBytes":15,"bodyTruncated":false},
                 "durationMs":85,"attempt":2,"failure":null}""");
        assertThat(shown.redacted()).isTrue();
        assertThat(shown.message()).as("rebuilt: the runtime's line can carry the query").isEqualTo("GET /trips -> 200");
        JsonNode d = data(shown.data());
        assertThat(d.get("client").asString()).isEqualTo("mix");
        assertThat(d.get("request")).isEqualTo(data("{\"method\":\"GET\",\"url\":\"/trips\",\"bodyBytes\":6,\"bodyTruncated\":true}"));
        assertThat(d.get("response")).isEqualTo(data("{\"status\":200,\"bodyBytes\":15,\"bodyTruncated\":false}"));
        assertThat(d.get("durationMs").asInt()).isEqualTo(85);
        assertThat(d.get("attempt").asInt()).isEqualTo(2);
        assertThat(shown.data()).doesNotContain("SECRET").doesNotContain("token=abc").doesNotContain("api.example.com");

        // A call that got no response keeps its failure.
        shown = IngestionTrace.withhold("http", "x", "{\"request\":{\"method\":\"POST\",\"url\":\"/p?q=1\"},\"response\":null,\"durationMs\":3,\"attempt\":1,\"failure\":\"TIMEOUT\"}");
        d = data(shown.data());
        assertThat(d.get("response").isNull()).isTrue();
        assertThat(d.get("failure").asString()).isEqualTo("TIMEOUT");
        assertThat(shown.message()).isEqualTo("POST /p");

        // Data that is not the expected shape is dropped, not passed through.
        shown = IngestionTrace.withhold("http", "m", "\"SECRET\"");
        assertThat(shown.redacted()).isTrue();
        assertThat(shown.data()).isNull();
        assertThat(shown.message()).isEmpty();
        shown = IngestionTrace.withhold("http", "m", "{\"request\":{\"method\":\"GET\",\"url\":\"/x\",\"body\":\"SECRET\"},\"attempt\":\"two\"}");
        assertThat(shown.data()).as("one field of the wrong type drops the whole of it").isNull();
    }

    /// Go `TestWithholdTraceDetail_ExchangePollError`, and a kind this version does not name.
    @Test
    void withholdExchangePollError() {
        var shown = IngestionTrace.withhold("exchange", "file SECRET.csv", "{\"source\":{\"file\":\"SECRET.csv\"},\"identity\":\"i\","
                + "\"payloadBytes\":120,\"payload\":\"SECRET\",\"records\":3,\"jobs\":2,\"outcome\":\"failed\",\"error\":\"SECRET\"}");
        assertThat(shown.redacted()).isTrue();
        assertThat(data(shown.data())).isEqualTo(data("{\"payloadBytes\":120,\"records\":3,\"jobs\":2,\"outcome\":\"failed\"}"));
        assertThat(shown.message()).isEqualTo("exchange: failed");

        shown = IngestionTrace.withhold("poll", "poll: 1 call, 0 payloads", "{\"durationMs\":9,\"httpCalls\":1,\"payloads\":0,\"outcome\":\"failed\",\"error\":\"SECRET\"}");
        assertThat(shown.redacted()).as("an error was withheld").isTrue();
        assertThat(data(shown.data())).isEqualTo(data("{\"durationMs\":9,\"httpCalls\":1,\"payloads\":0,\"outcome\":\"failed\"}"));
        assertThat(shown.message()).as("a poll keeps everything but its error").isEqualTo("poll: 1 call, 0 payloads");

        shown = IngestionTrace.withhold("poll", "poll", "{\"outcome\":\"ok\"}");
        assertThat(shown.redacted()).as("nothing to withhold from a poll without an error").isFalse();

        shown = IngestionTrace.withhold("error", "boom SECRET", "{\"error\":\"SECRET\"}");
        assertThat(shown.redacted()).isTrue();
        assertThat(shown.data()).as("an error record keeps nothing in data").isNull();
        assertThat(shown.message()).isEmpty();

        shown = IngestionTrace.withhold("from-a-newer-runtime", "SECRET", "{\"x\":\"SECRET\"}");
        assertThat(shown).as("a kind this version does not name is withheld as an error record is")
                .isEqualTo(new IngestionTrace.Shown("", null, true));
    }

    /// Go `TestTraceRecordAt`.
    @Test
    void recordAt() {
        Instant now = Instant.parse("2026-10-30T12:00:00Z");
        assertThat(IngestionTraceIngest.recordAt(now.minusSeconds(60).toEpochMilli(), now)).hasValue(now.minusSeconds(60));
        assertThat(IngestionTraceIngest.recordAt(now.plusSeconds(59).toEpochMilli(), now)).as("within the minute it stays")
                .hasValue(now.plusSeconds(59));
        assertThat(IngestionTraceIngest.recordAt(now.plusSeconds(300).toEpochMilli(), now)).as("more than a minute ahead is clamped to arrival")
                .hasValue(now);
        assertThat(IngestionTraceIngest.recordAt(now.minusSeconds(59 * 60).toEpochMilli(), now)).isPresent();
        assertThat(IngestionTraceIngest.recordAt(now.minusSeconds(61 * 60).toEpochMilli(), now)).as("more than an hour behind is dropped")
                .isEmpty();
    }

    /// Go `TestTraceRecordID`.
    @Test
    void recordId() {
        assertThat(IngestionTraceIngest.recordId("8d3c1f2e-aaaa-bbbb-cccc-0123456789ab")).as("stored as itr_<uuid>")
                .isEqualTo("itr_8d3c1f2e-aaaa-bbbb-cccc-0123456789ab");
        for (String bad : List.of("", "short", "a".repeat(65), "has space in it 123456", "semi;colon;colon;1234")) {
            String got = IngestionTraceIngest.recordId(bad);
            assertThat(got).as(bad).startsWith("itr_").doesNotContain(bad + "x");
            assertThat(got).as("a fresh platform id each time").isNotEqualTo(IngestionTraceIngest.recordId(bad));
        }
    }

    /// Go `TestTraceRateLimiter_FiftyASecondPerIngestion`.
    @Test
    void rateLimiterFiftyASecondPerIngestion() {
        var l = new IngestionTraceIngest.RateLimiter();
        Instant now = Instant.parse("2026-10-30T12:00:00Z");
        assertThat(l.take("ing_a", 120, now)).as("the burst is a second's worth").isEqualTo(50);
        assertThat(l.take("ing_a", 10, now)).isZero();
        assertThat(l.take("ing_b", 50, now)).as("another ingestion has its own bucket").isEqualTo(50);
        assertThat(l.take("ing_a", 100, now.plusMillis(500))).as("refills at 50 a second").isEqualTo(25);
        assertThat(l.take("ing_a", 100, now.plusSeconds(3600))).as("never more than a second's worth").isEqualTo(50);
        assertThat(l.take("ing_a", 10, now.plusSeconds(1800))).as("time running backwards refills nothing").isZero();
    }

    /// Go `TestNewTraceRecord_Truncations`.
    @Test
    void newRecordTruncations() {
        Instant now = Instant.now();
        var rec = IngestionTraceIngest.newRecord("rt\0-1", new Sent("8d3c1f2e-aaaa-bbbb-cccc-0123456789ab", "ing_1", -4, "itw_1",
                "c".repeat(300), 0, "poll", "loud", "é".repeat(1200) + "\0", "{\"a\":\"b\\u0000\"}"), now, now);
        assertThat(rec.runtimeId()).as("NUL stripped").isEqualTo("rt-1");
        assertThat(rec.version()).isZero();
        assertThat(rec.captureId()).hasSize(IngestionTrace.MAX_ID_LENGTH);
        assertThat(rec.level()).as("an unknown level reads as info").isEqualTo("info");
        assertThat(rec.message().codePointCount(0, rec.message().length())).isEqualTo(IngestionTrace.MAX_MESSAGE);
        assertThat(rec.data()).as("Postgres refuses it in jsonb").doesNotContain("\\u0000");

        String big = IngestionTraceIngest.data("{\"x\":\"" + "y".repeat(IngestionTrace.MAX_DATA) + "\"}", IngestionTrace.MAX_DATA);
        JsonNode stub = data(big);
        assertThat(stub.get("truncated").asBoolean()).isTrue();
        assertThat(stub.get("bytes").asLong()).isGreaterThan(IngestionTrace.MAX_DATA);
        assertThat(IngestionTraceIngest.data("null", 100)).isNull();
        assertThat(IngestionTraceIngest.data(null, 100)).isNull();
        // Emoji count as one character, and a lone surrogate (Go reads its escape as U+FFFD) is one too.
        assertThat(IngestionTraceIngest.cutRunes("😀😀😀", 2)).isEqualTo("😀😀");
        assertThat(IngestionTraceIngest.cleanText("a\uD800b")).isEqualTo("a�b");
    }

    private static Sent sent(String ingestion, String window, Instant at, String kind, String capture) {
        return new Sent("", ingestion, 1, window, capture, at.toEpochMilli(), kind, "info", kind, null);
    }

    /// The acceptance rule over one batch: the window's id, a positive time, a
    /// kind of the contract, a capture id, no later than the hard stop plus ten
    /// seconds; whatever is not kept is counted.
    @Test
    void acceptanceRuleOverABatch() {
        Instant now = Instant.parse("2026-10-30T12:00:00Z");
        Window w = new Window("ing_a", "itw_a", 60, 5, now.plusSeconds(180), "prn_x", now, now);
        Map<String, Window> windows = Map.of("ing_a", w);
        var out = IngestionTraceIngest.accept("rt-1", List.of(
                sent("ing_a", "itw_a", now, "poll", "c"),
                sent("ing_a", "itw_old", now, "poll", "c"),
                sent("ing_b", "itw_a", now, "poll", "c"),
                sent("ing_a", "itw_a", now, "mystery", "c"),
                sent("ing_a", "itw_a", now, "poll", " \t"),
                sent("ing_a", "itw_a", now, "poll", " "),
                new Sent("", "ing_a", 1, "itw_a", "c", 0, "poll", "info", "", null),
                new Sent("", "ing_a", 1, "itw_a", "c", -5, "poll", "info", "", null),
                sent("ing_a", "itw_a", now.minusSeconds(3601), "poll", "c")), windows, now, new IngestionTraceIngest.RateLimiter());
        assertThat(out.keep()).hasSize(1);
        assertThat(out.dropped()).isEqualTo(8);
        assertThat(out.keep().getFirst().createdAt()).isEqualTo(now);
        // The platform's time is the record's createdAt; the runtime's (bounded) is its at.
        var earlier = IngestionTraceIngest.accept("rt-1", List.of(sent("ing_a", "itw_a", now.minusSeconds(5), "poll", "c")), windows, now,
                new IngestionTraceIngest.RateLimiter()).keep().getFirst();
        assertThat(earlier.at()).isEqualTo(now.minusSeconds(5));
        assertThat(earlier.createdAt()).isEqualTo(now);

        // At the hard stop plus the slack, kept; a millisecond more, dropped. The clamp
        // moves a record from a runtime ahead of the platform back to its arrival first.
        Instant late = w.hardStop().plusSeconds(30);
        out = IngestionTraceIngest.accept("rt-1", List.of(
                sent("ing_a", "itw_a", w.hardStop().plus(IngestionTrace.ACCEPT_SLACK), "poll", "c"),
                sent("ing_a", "itw_a", w.hardStop().plus(IngestionTrace.ACCEPT_SLACK).plusMillis(1), "poll", "c")), windows, late,
                new IngestionTraceIngest.RateLimiter());
        assertThat(out.keep()).hasSize(1);
        assertThat(out.dropped()).isEqualTo(1);
    }

    /// The excess over an ingestion's rate is the later records of the batch, and
    /// another ingestion in the same batch is not held back by it.
    @Test
    void theRateCapDropsTheLaterRecordsOfAnIngestion() {
        Instant now = Instant.parse("2026-10-30T12:00:00Z");
        Map<String, Window> windows = Map.of("ing_a", new Window("ing_a", "itw_a", 60, 5, now.plusSeconds(180), null, now, now),
                "ing_b", new Window("ing_b", "itw_b", 60, 5, now.plusSeconds(180), null, now, now));
        List<Sent> batch = new java.util.ArrayList<>();
        for (int k = 0; k < 60; k++) batch.add(new Sent("", "ing_a", 1, "itw_a", "c" + k, now.toEpochMilli(), "poll", "info", "a" + k, null));
        batch.add(sent("ing_b", "itw_b", now, "poll", "b"));
        var out = IngestionTraceIngest.accept("rt-1", batch, windows, now, new IngestionTraceIngest.RateLimiter());
        assertThat(out.keep()).hasSize(51);
        assertThat(out.dropped()).isEqualTo(10);
        assertThat(out.keep().get(49).message()).isEqualTo("a49");
        assertThat(out.keep().get(50).ingestionId()).isEqualTo("ing_b");
    }

    /// The data of each record of a body exactly as sent, which the 80 KiB
    /// bound measures (not a re-serialised form).
    @Test
    void theRawDataOfABody() {
        String body = "{\"runtimeId\":\"rt\",\"records\":[{\"data\":{ \"a\" :  1 }},{\"x\":1},{\"data\":null},{\"data\":\"é\"},"
                + "{\"data\":[1,{\"b\":\"]\\\"}\"}],\"data\":{\"last\":true}}]}";
        assertThat(IngestionTraceIngest.rawData(body)).containsExactly("{ \"a\" :  1 }", null, "null", "\"é\"", "{\"last\":true}");
        assertThat(IngestionTraceIngest.data("{ \"a\" :  1 }", 11)).as("the spaces as sent count: 12 bytes").startsWith("{\"truncated\"");
        assertThat(IngestionTraceIngest.data("\"é\"", 3)).as("bytes, not characters: 4").startsWith("{\"truncated\"");
    }

    /// Found in Go and mirrored: the NUL replacement is textual, so the six
    /// characters inside an escaped backslash become a backslash before U+FFFD,
    /// which is not JSON (the insert then fails; see the ledger, "Found in Go").
    @Test
    void theNulReplacementIsTextualAsGos() {
        assertThat(IngestionTraceIngest.data("\"\\\\u0000\"", 100)).isEqualTo("\"\\�\"");
    }
}
