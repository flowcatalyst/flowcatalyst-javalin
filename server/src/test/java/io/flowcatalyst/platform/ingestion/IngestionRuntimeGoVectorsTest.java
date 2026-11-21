package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/// The Go platform's own answers for the runtime API's pure rules, recorded by
/// `tools/ingestion-go-vectors/gen-runtime.sh` from Go's `runtime.go`,
/// `report.go`, `failures.go`, `kinds.go`, `runtimeapi/api.go` and `wire.go` at
/// 88b1914e (`docs/spec/ingestion.md` §12.9): contract versions and the 426's
/// words, the fair share, liveness, the clock-skew clamp, `StripNUL`, the
/// built-in kinds a poll keeps, the kinds a runtime carries, and `leaseFor`.
class IngestionRuntimeGoVectorsTest {

    private static final Map<String, List<JsonNode>> BY_RULE = new HashMap<>();
    private static final Instant NOW = Instant.parse("2031-06-01T12:00:00Z");

    @BeforeAll
    static void load() throws Exception {
        try (var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Objects.requireNonNull(
                IngestionRuntimeGoVectorsTest.class.getResourceAsStream("/ingestion/go-runtime-vectors.jsonl.gz"))),
                StandardCharsets.UTF_8))) {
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

    private static List<String> strings(JsonNode v) {
        if (v == null || v.isNull()) return null;
        List<String> out = new ArrayList<>();
        v.forEach(x -> out.add(x.asString()));
        return out;
    }

    @Test
    void contractVersionsAndTheWordsOfTheRefusal() {
        for (JsonNode r : rule("contract")) {
            long v = r.get("v").asLong();
            assertThat(IngestionRuntime.supportedContract(v)).as("version %d", v).isEqualTo(r.get("ok").asBoolean());
            assertThat(IngestionRuntime.unsupportedContractMessage(v)).isEqualTo(r.get("message").asString());
        }
    }

    @Test
    void theFairShare() {
        for (JsonNode r : rule("fairshare")) {
            int polled = r.get("polled").asInt();
            int runtimes = r.get("runtimes").asInt();
            assertThat(IngestionRuntime.fairShare(polled, runtimes)).as("FairShare(%d, %d)", polled, runtimes)
                    .isEqualTo(r.get("share").asInt());
        }
    }

    @Test
    void liveness() {
        for (JsonNode r : rule("live")) {
            Duration lease = Duration.of(r.get("lease").asLong(), ChronoUnit.MICROS);
            Instant seen = NOW.plus(r.get("seen").asLong(), ChronoUnit.MICROS);
            Instant left = r.has("left") ? NOW.plus(r.get("left").asLong(), ChronoUnit.MICROS) : null;
            assertThat(IngestionRuntime.liveAt(seen, left, NOW, lease)).as("%s", r).isEqualTo(r.get("live").asBoolean());
        }
    }

    @Test
    void aTimeFromTheFutureIsNow() {
        for (JsonNode r : rule("clamp")) {
            Instant at = NOW.plus(r.get("ahead").asLong(), ChronoUnit.MICROS);
            assertThat(IngestionRuntime.clampFuture(at, NOW)).as("%s", r)
                    .isEqualTo(NOW.plus(r.get("at").asLong(), ChronoUnit.MICROS));
        }
    }

    @Test
    void nulCharactersAreDropped() {
        for (JsonNode r : rule("nul")) {
            assertThat(IngestionRuntime.stripNul(r.get("in").asString())).isEqualTo(r.get("out").asString());
        }
    }

    @Test
    void theBuiltInKindsAPollKeeps() {
        for (JsonNode r : rule("builtins")) {
            List<String> in = r.get("nil").asBoolean() ? null : strings(r.get("in"));
            List<String> got = IngestionRuntime.knownBuiltins(in);
            if (r.get("outNil").asBoolean()) {
                assertThat(got).as("%s", r).isNull();
            } else {
                assertThat(got).as("%s", r).isEqualTo(strings(r.get("out")));
            }
        }
    }

    @Test
    void theKindsARuntimeCarries() {
        for (JsonNode r : rule("carried")) {
            List<RuntimeKind> reported = new ArrayList<>();
            List<String> names = strings(r.get("reported"));
            if (names != null) names.forEach(n -> reported.add(RuntimeKind.named(n)));
            List<String> builtin = r.get("builtinNil").asBoolean() ? null : strings(r.get("builtin"));
            assertThat(SourceKinds.carriedKinds(reported, builtin)).as("%s", r).isEqualTo(strings(r.get("carried")));
        }
    }

    @Test
    void theLeaseAsThePollWritesIt() {
        for (JsonNode r : rule("leaseFor")) {
            assertThat(IngestionRuntime.leaseFor(Duration.ofSeconds(r.get("secs").asLong()))).isEqualTo(r.get("text").asString());
        }
    }
}
