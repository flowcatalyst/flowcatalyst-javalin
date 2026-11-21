package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/// The Go platform's own answers, held against this port's
/// (`docs/spec/ingestion.md` §6). `ingestion/go-vectors.jsonl.gz` is written by
/// `tools/ingestion-go-vectors/gen.sh` from the Go code itself (Go 88b1914e,
/// toolchain 1.27): about 5,000 definitions (the Go tests' cases and
/// mechanical mutations of them: every field removed, nulled, given the wrong
/// type, renamed in capitals, and so on), and the hosts, URLs, addresses,
/// durations and floats the model's checks rest on. For each, Go's answer:
/// whether it parses, what Go writes back, every problem `Validate` reports
/// with its words, the warnings, and whether what it writes reads back the same.
///
/// Where a decoding error is `encoding/json`'s own wording (a value of the
/// wrong type, a syntax error) only the refusal is compared, not the words.
/// The problems of an extension's source are compared as a set: Go reports the
/// settings in map order, which varies from run to run.
class IngestionGoVectorsTest {

    static final List<JsonNode> VECTORS = new ArrayList<>();

    @BeforeAll
    static void load() throws Exception {
        try (InputStream in = IngestionGoVectorsTest.class.getResourceAsStream("/ingestion/go-vectors.jsonl.gz");
             var r = new BufferedReader(new InputStreamReader(new GZIPInputStream(in), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                VECTORS.add(Json.MAPPER.readTree(line));
            }
        }
    }

    static List<JsonNode> of(String kind) {
        return VECTORS.stream().filter(v -> v.get("kind").asString().equals(kind)).map(v -> v.get("v")).toList();
    }

    @Test
    void theVectorsAreAllThere() {
        assertThat(of("definition")).hasSizeGreaterThan(5000);
        assertThat(of("host")).hasSizeGreaterThan(100);
        assertThat(of("url")).hasSizeGreaterThan(90);
        assertThat(of("ip")).hasSizeGreaterThan(100);
        assertThat(of("duration")).hasSizeGreaterThan(30);
        assertThat(of("float")).hasSizeGreaterThan(20);
        assertThat(of("definition").stream().filter(v -> v.get("ok").asBoolean()).count()).as("some parse").isGreaterThan(2000);
        assertThat(of("definition").stream().filter(v -> !v.get("ok").asBoolean()).count()).as("some do not").isGreaterThan(1000);
        assertThat(of("definition").stream().filter(v -> v.get("ok").asBoolean() && v.get("problems").isEmpty()).count())
                .as("some are valid").isGreaterThan(50);
    }

    @Test
    void everyDefinitionParsesWritesAndValidatesAsGoDoes() {
        List<String> failures = new ArrayList<>();
        for (JsonNode v : of("definition")) {
            String in = v.get("in").asString();
            Result<Definition, Definition.ParseError> parsed = Definition.parse(in);
            boolean goOk = v.get("ok").asBoolean();
            switch (parsed) {
                case Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) -> {
                    if (goOk) {
                        failures.add("Go parses, Java refuses (" + why.message() + "): " + in);
                    } else {
                        String goErr = v.get("err").asString();
                        if (comparableMessage(goErr) && !goErr.equals(why.message())) {
                            failures.add("refusal differs\n  go:   " + goErr + "\n  java: " + why.message() + "\n  in:   " + in);
                        }
                    }
                }
                case Result.Ok<Definition, Definition.ParseError>(Definition d) -> {
                    if (!goOk) {
                        failures.add("Go refuses (" + v.get("err").asString() + "), Java parses: " + in);
                        continue;
                    }
                    String goJson = v.get("json").asString();
                    // The one named deviation (docs/go-mirror/2026-11-21-ingestion.md): an extension
                    // setting written as the integer -0 is read as 0 (the JSON reader keeps no sign
                    // on an integer zero). The database stores both as 0, so no row differs.
                    if (in.contains("\"neg\":-0,")) goJson = goJson.replace("\"neg\":-0,", "\"neg\":0,");
                    String javaJson = d.toJsonText();
                    if (!goJson.equals(javaJson)) {
                        failures.add("written differently\n  go:   " + goJson + "\n  java: " + javaJson + "\n  in:   " + in);
                    }
                    List<String> goProblems = new ArrayList<>();
                    for (JsonNode p : v.get("problems")) {
                        goProblems.add(p.get("field").asString() + "|" + p.get("code").asString() + "|" + p.get("message").asString());
                    }
                    List<String> javaProblems = d.validate().errors().stream()
                            .map(p -> p.field() + "|" + p.code().name() + "|" + p.message()).toList();
                    boolean custom = d.source() instanceof Source.Custom;
                    if (custom ? !sorted(goProblems).equals(sorted(javaProblems)) : !goProblems.equals(javaProblems)) {
                        failures.add("problems differ\n  go:   " + goProblems + "\n  java: " + javaProblems + "\n  in:   " + in);
                    }
                    List<String> goWarnings = new ArrayList<>();
                    v.get("warnings").forEach(w -> goWarnings.add(w.asString()));
                    if (!goWarnings.equals(d.warnings())) {
                        failures.add("warnings differ: " + goWarnings + " vs " + d.warnings() + ": " + in);
                    }
                    boolean goSame = v.get("equalToFirst").asBoolean();
                    boolean javaSame = Definition.parse(javaJson) instanceof Result.Ok<Definition, Definition.ParseError>(Definition back)
                            && back.sameAs(d);
                    if (goSame != javaSame) {
                        failures.add("round trip differs (go " + goSame + "): " + in);
                    }
                }
            }
        }
        assertThat(failures).as("%d of %d definitions differ from Go", failures.size(), of("definition").size()).isEmpty();
    }

    /// Go's own words: everything but `encoding/json`'s type and syntax errors.
    private static boolean comparableMessage(String goErr) {
        return !goErr.contains("cannot unmarshal") && !goErr.contains("invalid character") && !goErr.contains("unexpected end")
                && !goErr.contains("looking for beginning");
    }

    private static List<String> sorted(List<String> l) {
        return l.stream().sorted(Comparator.naturalOrder()).toList();
    }

    @Test
    void everyHostIsJudgedAsGoJudgesIt() {
        List<String> failures = new ArrayList<>();
        for (JsonNode v : of("host")) {
            String in = v.get("in").asString();
            String goErr = v.get("err").asString();
            String javaErr = switch (SourceAddressGuard.checkSourceHost(in)) {
                case Result.Ok<String, SourceAddressGuard.Refusal> ok -> "";
                case Result.Err<String, SourceAddressGuard.Refusal>(SourceAddressGuard.Refusal.NoHost r) -> r.reason();
                case Result.Err<String, SourceAddressGuard.Refusal>(SourceAddressGuard.Refusal.Blocked b) ->
                        "destination not allowed: " + b.reason();
            };
            if (!goErr.equals(javaErr)) failures.add(GoText.quote(in) + "\n  go:   " + goErr + "\n  java: " + javaErr);
        }
        assertThat(failures).isEmpty();
    }

    @Test
    void everyUrlReadsAsGoReadsIt() {
        List<String> failures = new ArrayList<>();
        for (JsonNode v : of("url")) {
            String in = v.get("in").asString();
            Optional<GoUrl> u = GoUrl.parse(in);
            if (!v.get("ok").asBoolean()) {
                if (u.isPresent()) failures.add("Go refuses, Java reads: " + GoText.quote(in) + " " + u.get());
                continue;
            }
            if (u.isEmpty()) {
                failures.add("Go reads, Java refuses: " + GoText.quote(in));
                continue;
            }
            GoUrl url = u.get();
            String go = v.get("scheme").asString() + "|" + v.get("user").asBoolean() + "|" + v.get("host").asString() + "|"
                    + v.get("hostname").asString() + "|" + v.get("fragment").asString() + "|" + v.get("escapedPath").asString()
                    + "|" + v.get("opaque").asString();
            String java = url.scheme() + "|" + url.hasUser() + "|" + url.host() + "|" + url.hostname() + "|" + url.fragment()
                    + "|" + url.escapedPath() + "|" + url.opaque();
            if (!go.equals(java)) failures.add(GoText.quote(in) + "\n  go:   " + go + "\n  java: " + java);
        }
        assertThat(failures).isEmpty();
    }

    @Test
    void everyAddressReadsAndClassifiesAsNetipDoes() {
        List<String> failures = new ArrayList<>();
        for (JsonNode v : of("ip")) {
            String in = v.get("in").asString();
            Optional<GoAddr> a = GoAddr.parse(in);
            if (!v.get("ok").asBoolean()) {
                if (a.isPresent()) failures.add("netip refuses, Java reads: " + GoText.quote(in) + " as " + a.get());
                continue;
            }
            if (a.isEmpty()) {
                failures.add("netip reads, Java refuses: " + GoText.quote(in));
                continue;
            }
            GoAddr ip = a.get();
            GoAddr u = ip.unmap();
            String go = v.get("string").asString() + "|" + v.get("unmapped").asString() + "|" + v.get("unspecified").asBoolean()
                    + "|" + v.get("multicast").asBoolean() + "|" + v.get("linkLocal").asBoolean() + "|" + v.get("loopback").asBoolean()
                    + "|" + v.get("private").asBoolean() + "|" + v.get("global").asBoolean();
            String java = ip + "|" + u + "|" + u.isUnspecified() + "|" + u.isMulticast() + "|" + u.isLinkLocalUnicast() + "|"
                    + u.isLoopback() + "|" + u.isPrivate() + "|" + u.isGlobalUnicast();
            if (!go.equals(java)) failures.add(GoText.quote(in) + "\n  go:   " + go + "\n  java: " + java);
        }
        assertThat(failures).isEmpty();
    }

    @Test
    void everyDurationReadsAndPrintsAsGoDoes() {
        List<String> failures = new ArrayList<>();
        for (JsonNode v : of("duration")) {
            String in = v.get("in").asString();
            String go = v.get("ok").asBoolean() ? v.get("nanos").asLong() + "|" + v.get("string").asString() : "err|" + v.get("err").asString();
            String java = switch (IsoDuration.parse(in)) {
                case Result.Ok<IsoDuration, IsoDuration.Invalid>(IsoDuration d) -> d.nanos() + "|" + d;
                case Result.Err<IsoDuration, IsoDuration.Invalid>(IsoDuration.Invalid why) -> "err|" + why.message();
            };
            if (!go.equals(java)) failures.add(GoText.quote(in) + " go " + go + " java " + java);
        }
        for (JsonNode v : of("durationString")) {
            String java = new IsoDuration(v.get("nanos").asLong()).toString();
            if (!v.get("string").asString().equals(java)) failures.add(v.get("nanos") + " go " + v.get("string") + " java " + java);
        }
        assertThat(failures).isEmpty();
    }

    @Test
    void everyFloatIsWrittenAsEncodingJsonWritesIt() {
        List<String> failures = new ArrayList<>();
        for (JsonNode v : of("float")) {
            double d = Double.longBitsToDouble(v.get("bits").bigIntegerValue().longValue());
            String java = GoJson.formatFloat(d);
            if (!v.get("text").asString().equals(java)) failures.add(d + " go " + v.get("text") + " java " + java);
        }
        assertThat(failures).isEmpty();
    }
}
