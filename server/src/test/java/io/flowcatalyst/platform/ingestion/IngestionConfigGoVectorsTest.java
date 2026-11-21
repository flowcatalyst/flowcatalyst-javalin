package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/// The Go platform's own answers for a definition read against its config
/// entry (`ApplyConfig`), for the check of an extension's settings
/// (`CheckSettings`) and for the RE2 reading of a runtime's patterns, recorded
/// by `tools/ingestion-go-vectors/gen-config.sh` from Go's `config.go` and
/// `config_schema.go` at 88b1914e (`docs/spec/ingestion.md` §11.9).
class IngestionConfigGoVectorsTest {

    private static final Instant AT = Instant.parse("2026-10-26T09:00:00Z");
    private static final List<JsonNode> APPLY = new ArrayList<>();
    private static final List<JsonNode> CHECK = new ArrayList<>();
    private static final List<JsonNode> RE = new ArrayList<>();

    /// The patterns Go compiles that this port's RE2 reader does not read
    /// (a deviation: the value is left to the runtime, which Go would check).
    private static final Set<String> UNREAD = new TreeSet<>(List.of());

    @BeforeAll
    static void load() throws Exception {
        try (var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Objects.requireNonNull(
                IngestionConfigGoVectorsTest.class.getResourceAsStream("/ingestion/go-config-vectors.jsonl.gz"))), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                JsonNode rec = Json.MAPPER.readTree(line);
                switch (rec.get("kind").asString()) {
                    case "apply" -> APPLY.add(rec.get("v"));
                    case "check" -> CHECK.add(rec.get("v"));
                    case "re" -> RE.add(rec.get("v"));
                    default -> throw new AssertionError("unknown vector " + line);
                }
            }
        }
    }

    private static String problems(Problems p) {
        StringBuilder b = new StringBuilder();
        for (var e : p.errors()) b.append(e.field()).append('|').append(e.code().name()).append('|').append(loose(e.message())).append('\n');
        return b.toString();
    }

    private static String problems(JsonNode p) {
        StringBuilder b = new StringBuilder();
        for (JsonNode e : p) {
            b.append(e.get("field").asString()).append('|').append(e.get("code").asString()).append('|')
                    .append(loose(e.get("message").asString())).append('\n');
        }
        return b.toString();
    }

    /// `encoding/json`'s words for a number beyond a float64 quote the number as
    /// written, which this port keeps only as a decimal: compared without it.
    private static String loose(String m) {
        if (m.startsWith("json: cannot unmarshal number ")) return m.replaceFirst("number \\S+ into", "number N into");
        // The integer -0 reads as 0 here (slice 1's deviation), so a list item -0 is told as (0).
        return m.replace(" (-0) ", " (0) ");
    }

    /// Every definition reads against its entry to the status, key, problems
    /// (field, code and words, in order), effective definition (byte for byte
    /// as Go writes it) and warnings Go answers.
    @Test
    void everyEntryReadsAsGoReadsIt() {
        assertThat(APPLY).hasSizeGreaterThan(8000);
        int set = 0;
        List<String> failures = new ArrayList<>();
        for (JsonNode v : APPLY) {
            Definition def = switch (Definition.parse(v.get("def").asString())) {
                case Result.Ok<Definition, Definition.ParseError>(Definition d) -> d;
                case Result.Err<Definition, Definition.ParseError>(var why) -> throw new AssertionError(why.message());
            };
            JsonNode e = v.get("entry");
            ConfigEntry entry = e == null || e.isNull() ? null
                    : v.get("secret").asBoolean() ? ConfigEntry.secretRow(AT) : ConfigEntry.plain(e.asString(), AT);
            Resolved r = ConfigEntries.apply(def, v.get("code").asString(), entry);
            String want = v.get("status").asString() + "\n" + v.get("key").asString() + "\n" + problems(v.get("problems"))
                    + v.get("effective").asString() + "\n" + v.get("warnings") + "\n" + v.get("updatedAt").asBoolean();
            String got = r.status().name() + "\n" + (r.key() == null ? "" : r.key()) + "\n" + problems(r.problems())
                    + r.definition().toJsonText() + "\n" + Json.write(r.warnings()) + "\n" + (r.updatedAt() != null);
            // The integer -0 reads as 0 here (slice 1's deviation): its effective definition writes 0.
            if (e != null && e.isString() && e.asString().equals("{\"a\":-0}")) want = want.replace("{\"a\":-0}", "{\"a\":0}");
            if (!want.equals(got)) failures.add("def " + v.get("def") + "\nentry " + e + "\nGo:\n" + want + "\nJava:\n" + got);
            if (r.status() == Resolved.ConfigStatus.SET) set++;
        }
        assertThat(failures).as(failures.isEmpty() ? "" : failures.size() + " differ; first:\n" + failures.getFirst()).isEmpty();
        assertThat(set).isGreaterThan(1000);
    }

    /// Every value checks against every field list to the problems Go answers.
    @Test
    void everySettingChecksAsGoChecksIt() {
        assertThat(CHECK).hasSizeGreaterThan(2000);
        List<String> failures = new ArrayList<>();
        for (JsonNode v : CHECK) {
            Optional<List<SettingField>> fields = SettingField.parse(Json.MAPPER.readTree(v.get("fields").asString()));
            String got = "parsed " + fields.isPresent() + "\n";
            if (fields.isPresent()) {
                ObjectNode settings = (ObjectNode) Json.MAPPER.readTree(v.get("settings").asString());
                Map<String, SettingValue> values = DefinitionCodec.entryCustom("t", settings).settings();
                got += problems(SettingsCheck.check(fields.get(), values));
            }
            String want = "parsed " + v.get("parsed").asBoolean() + "\n" + problems(v.get("problems"));
            if (!want.equals(got)) failures.add(v.get("fields") + " " + v.get("settings") + "\nGo:\n" + want + "Java:\n" + got);
        }
        assertThat(failures).as(failures.isEmpty() ? "" : failures.size() + " differ; first:\n" + failures.getFirst()).isEmpty();
    }

    /// A pattern Go refuses is refused here; one Go compiles is read to the
    /// same matches, or is one of the [#UNREAD] few this port leaves to the runtime.
    @Test
    void everyPatternReadsAsRe2ReadsIt() {
        assertThat(RE).hasSizeGreaterThan(10000);
        List<String> failures = new ArrayList<>();
        Set<String> unread = new TreeSet<>();
        for (JsonNode v : RE) {
            String pattern = v.get("pattern").asString();
            String text = v.get("text").asString();
            boolean compiles = v.get("compiles").asBoolean();
            switch (Re2.compile("^(?:" + pattern + ")$")) {
                case Re2.Reading.Refused(String why) -> {
                    if (compiles) failures.add(pattern + ": Go compiles it, refused here (" + why + ")");
                }
                case Re2.Reading.Unread(String why) -> {
                    if (!compiles) failures.add(pattern + ": Go refuses it, unread here (" + why + ")");
                    else unread.add(pattern);
                }
                case Re2.Reading.Java(var p) -> {
                    if (!compiles) {
                        failures.add(pattern + ": Go refuses it, read here as " + p);
                    } else if (Re2.find(p, text).orElseThrow() != v.get("match").asBoolean()) {
                        failures.add(pattern + " on " + Json.write(text) + ": Go " + v.get("match").asBoolean() + ", here as " + p);
                    }
                }
            }
        }
        List<String> distinct = failures.stream().distinct().toList();
        assertThat(distinct).as(distinct.isEmpty() ? "" : distinct.size() + " differ:\n" + String.join("\n", distinct.subList(0, Math.min(60, distinct.size())))).isEmpty();
        assertThat(unread).isEqualTo(UNREAD);
    }
}
