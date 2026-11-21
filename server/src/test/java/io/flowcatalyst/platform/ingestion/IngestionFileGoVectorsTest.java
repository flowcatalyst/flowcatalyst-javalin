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
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/// The Go platform's own answers for the definition file, held against this
/// port's (`docs/spec/ingestion.md` §9). `ingestion/go-file-vectors.jsonl.gz`
/// is written by `tools/ingestion-go-vectors/gen-files.sh` from Go's
/// `file.go` and go-yaml v3.0.6 themselves (Go 88b1914e): about 1,700 files
/// (the Go tests' files, YAML's edge cases put into each kind of field, the
/// shapes a file can take) with what `ParseFiles` answers (each file's JSON
/// form, or the error) and what `File.YAML` writes for each file read; and
/// what `File.YAML` writes for every definition the model vectors parse and
/// for text that needs quoting or a block.
///
/// An error is compared word for word where the words are the platform's own
/// or this port's emulation of Go's (the identity's types, the values
/// `encoding/json` refuses); where they are go-yaml's syntax errors or the
/// definition reader's `encoding/json` words, only the refusal and the
/// document it names are compared.
class IngestionFileGoVectorsTest {

    static final List<JsonNode> VECTORS = new ArrayList<>();

    /// Where this port knowingly answers otherwise, each a deviation in
    /// `docs/go-mirror/2026-11-21-ingestion.md` ("Slice 3"): which inputs, and
    /// how many of the vectors it excuses (exactly, so a fix or a new
    /// difference shows here).
    record Known(String why, java.util.function.Predicate<String> input, int files, int writes) {
    }

    static final List<Known> KNOWN = List.of(
            new Known("Y1: U+0085, U+2028 and U+2029 are line breaks to go-yaml (YAML 1.1), text to snakeyaml-engine",
                    in -> in.contains("\\u2028") || in.contains("\\u0085") || in.contains("\\u2029"), 0, 3),
            new Known("Y2: a tab as the separator after an indicator", in -> in.contains(":\t"), 1, 0),
            new Known("Y3: double-quoted escapes \\/ (go-yaml refuses) and \\L, \\P (snakeyaml-engine refuses)",
                    in -> in.contains("\\/") || in.contains("\\L"), 16, 0),
            new Known("Y4: an alias name ending in ':' inside a flow mapping", in -> in.contains("{*x: 1}"), 1, 0),
            new Known("1-0: an extension setting of -0 is read as 0 (slice 1's deviation)",
                    in -> in.contains("v: -0.0") || in.contains("\"neg\":-0"), 1, 1),
            new Known("Y5: an extension source with no settings is refused (Go writes one it holds as an empty map, refuses one it read back)",
                    in -> in.contains("  kind: mix\nsplit:") || in.contains("\"settings\":{}") || in.contains("\"type\":\"mix\"}")
                            || in.contains("\"kind\":\"custom\",\"type\":\"mix\",\"settings\":null"), 1, 3));

    /// Records a mismatch, or counts it against the deviation that explains it.
    static void mismatch(List<String> failures, int[] excused, String in, String what, boolean write) {
        for (int k = 0; k < KNOWN.size(); k++) {
            if (KNOWN.get(k).input().test(in)) {
                excused[k * 2 + (write ? 1 : 0)]++;
                return;
            }
        }
        failures.add(what);
    }

    static void assertKnown(int[] excused, boolean write) {
        for (int k = 0; k < KNOWN.size(); k++) {
            Known known = KNOWN.get(k);
            assertThat(excused[k * 2 + (write ? 1 : 0)]).as(known.why()).isEqualTo(write ? known.writes() : known.files());
        }
    }

    @BeforeAll
    static void load() throws Exception {
        try (InputStream in = IngestionFileGoVectorsTest.class.getResourceAsStream("/ingestion/go-file-vectors.jsonl.gz");
             var r = new BufferedReader(new InputStreamReader(new GZIPInputStream(in), StandardCharsets.UTF_8))) {
            String line;
            var deep = tools.jackson.databind.json.JsonMapper.builder(IngestionFile.DEEP).build();
            while ((line = r.readLine()) != null) VECTORS.add(deep.readTree(line));
        }
    }

    static List<JsonNode> of(String kind) {
        return VECTORS.stream().filter(v -> v.get("kind").asString().equals(kind)).map(v -> v.get("v")).toList();
    }

    @Test
    void theVectorsAreAllThere() {
        assertThat(of("file")).hasSizeGreaterThan(1500);
        assertThat(of("file").stream().filter(v -> v.get("ok").asBoolean()).count()).as("some read").isGreaterThan(500);
        assertThat(of("file").stream().filter(v -> !v.get("ok").asBoolean()).count()).as("some do not").isGreaterThan(1000);
        assertThat(of("write")).hasSizeGreaterThan(2400);
        assertThat(of("large")).hasSize(2);
    }

    private static final Pattern WORDS_EMULATED = Pattern.compile(
            "^((application|client|code|active): json: cannot unmarshal \\w+ into Go value of type \\w+"
                    + "|json: unsupported value: (NaN|\\+Inf|-Inf)|exceeded max depth"
                    + "|yaml: unmarshal errors:\\n.*|yaml: cannot decode .*|yaml: !!binary value contains invalid base64 data"
                    + "|yaml: unknown anchor .*|yaml: anchor .* value contains itself|yaml: map merge requires .*"
                    + "|yaml: invalid map key: .*|yaml: document contains excessive aliasing|yaml: found incompatible YAML document"
                    + "|yaml: line \\d+: exceeded max depth of 10000)$", Pattern.DOTALL);

    /// Whether Java's refusal is Go's: the same words where they are ours (or
    /// emulated), else the same document and the same reader refusing.
    static String errorMismatch(String go, String java) {
        String goDoc = go.substring(0, go.indexOf(": ") + 2);
        if (!java.startsWith(goDoc)) return "another document: Go " + go + " / Java " + java;
        String goRest = go.substring(goDoc.length());
        String javaRest = java.substring(goDoc.length());
        boolean ours = !goRest.contains("json:") && !goRest.contains("yaml:") && !goRest.equals("exceeded max depth");
        if (ours || WORDS_EMULATED.matcher(goRest).matches()) {
            return goRest.equals(javaRest) ? null : "other words: Go " + go + " / Java " + java;
        }
        if (goRest.startsWith("yaml:") && !javaRest.startsWith("yaml:")) return "not a YAML error: Go " + go + " / Java " + java;
        if (goRest.contains("json:") && !javaRest.contains("json:")) return "not a JSON error: Go " + go + " / Java " + java;
        return null;
    }

    @Test
    void everyFileReadsAsGoReadsItAndWritesBackAsGoWritesIt() {
        List<String> failures = new ArrayList<>();
        int[] excused = new int[KNOWN.size() * 2];
        for (JsonNode v : of("file")) {
            String in = v.get("in").asString();
            List<String> found = new ArrayList<>();
            Result<List<IngestionFile>, String> got = v.has("inBase64")
                    ? IngestionFile.parseFiles(Base64.getDecoder().decode(v.get("inBase64").asString()))
                    : IngestionFile.parseFiles(in);
            boolean goOk = v.get("ok").asBoolean();
            switch (got) {
                case Result.Err<List<IngestionFile>, String>(String why) -> {
                    if (goOk) {
                        found.add("Go reads, Java refuses (" + why + "): " + in);
                    } else {
                        String m = errorMismatch(v.get("err").asString(), why);
                        if (m != null) found.add(m + ": " + in);
                    }
                }
                case Result.Ok<List<IngestionFile>, String>(List<IngestionFile> files) -> {
                    if (!goOk) {
                        found.add("Go refuses (" + v.get("err").asString() + "), Java reads: " + in);
                        break;
                    }
                    JsonNode goFiles = v.get("files");
                    if (goFiles.size() != files.size()) {
                        found.add("Go reads " + goFiles.size() + " files, Java " + files.size() + ": " + in);
                        break;
                    }
                    for (int n = 0; n < files.size(); n++) {
                        String goJson = GoJson.write(goFiles.get(n));
                        String javaJson = files.get(n).toJsonText();
                        if (!goJson.equals(javaJson)) {
                            found.add("file " + n + " reads otherwise:\n  Go   " + goJson + "\n  Java " + javaJson + "\n  in " + in);
                            continue;
                        }
                        String goYaml = v.get("yaml").get(n).asString();
                        String mismatch = yamlMismatch(goYaml, files.get(n).yaml());
                        if (mismatch != null) found.add("file " + n + " writes otherwise: " + mismatch + "\n  in " + in);
                    }
                }
            }
            for (String f : found) mismatch(failures, excused, in, f, false);
        }
        assertThat(failures).as(failures.size() + " files").isEmpty();
        assertKnown(excused, false);
    }

    static String yamlMismatch(String go, Result<String, IngestionFile.RenderError> java) {
        return switch (java) {
            case Result.Ok<String, IngestionFile.RenderError>(String text) ->
                    go.equals(text) ? null : "\n  Go   " + Json.write(go) + "\n  Java " + Json.write(text);
            case Result.Err<String, IngestionFile.RenderError>(IngestionFile.RenderError why) ->
                    go.startsWith("error: ") ? null : "Java refuses (" + why.message() + "), Go writes " + Json.write(go);
        };
    }

    @Test
    void everyDefinitionIsWrittenAsGoWritesIt() {
        List<String> failures = new ArrayList<>();
        int[] excused = new int[KNOWN.size() * 2];
        for (JsonNode v : of("write")) {
            String def = v.get("definition").asString();
            Definition d = switch (Definition.parse(def)) {
                case Result.Ok<Definition, Definition.ParseError>(Definition ok) -> ok;
                case Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) -> {
                    failures.add("Go parses, Java refuses (" + why.message() + "): " + def);
                    yield null;
                }
            };
            if (d == null) continue;
            String identity = v.has("identity") ? v.get("identity").asString() : null;
            String active = v.path("active").asString("");
            IngestionFile f = identity != null
                    ? new IngestionFile(identity, identity, identity, null, d)
                    : new IngestionFile("ingest", "acme", "x", active.isEmpty() ? null : Boolean.valueOf(active), d);
            String goYaml = v.has("err") ? "error: " + v.get("err").asString() : v.get("yaml").asString();
            var written = f.yaml();
            String mismatch = yamlMismatch(goYaml, written);
            if (mismatch != null) {
                mismatch(failures, excused, def, mismatch + "\n  definition " + def, true);
                continue;
            }
            // What Go reads back as the same file, this port does too.
            if (v.path("roundTrip").asBoolean(false) && written instanceof Result.Ok<String, IngestionFile.RenderError>(String text)) {
                switch (IngestionFile.parseFiles(text)) {
                    case Result.Ok<List<IngestionFile>, String>(List<IngestionFile> back) -> {
                        if (back.size() != 1 || !back.getFirst().toJsonText().equals(f.toJsonText())) {
                            mismatch(failures, excused, def, "does not read back as the same file:\n  wrote " + f.toJsonText() + "\n  read  "
                                    + (back.isEmpty() ? "nothing" : back.getFirst().toJsonText()) + "\n  yaml " + Json.write(text), true);
                        }
                    }
                    case Result.Err<List<IngestionFile>, String>(String why) ->
                            mismatch(failures, excused, def, "does not read back (" + why + "): " + text, true);
                }
            }
        }
        assertThat(failures).as(failures.size() + " definitions").isEmpty();
        assertKnown(excused, true);
    }

    /// Go's `largeDocument`: a flat extension source with `n` settings.
    static String largeDocument(int n) {
        StringBuilder b = new StringBuilder("application: ingest\nclient: acme\ncode: big\nname: Big\nsource:\n  kind: mix\n");
        for (int i = 0; i < n; i++) b.append(String.format("  key-%06d: value %d with some text%n", i, i).replace(System.lineSeparator(), "\n"));
        b.append("split:\n  kind: none\ntarget:\n  code: a:b:c:d\n  targetUrl: https://x.example.com\n  pool: p\n  mode: IMMEDIATE\n  batchSize: 1\n");
        return b.toString();
    }

    @Test
    void aLargeFileReadsAndWritesAsInGo() throws Exception {
        for (JsonNode v : of("large")) {
            String doc = largeDocument(v.get("entries").asInt());
            assertThat(sha256(doc)).as("the same input as Go's").isEqualTo(v.get("inDigest").asString());
            var files = IngestionFile.parseFiles(doc);
            assertThat(files).isInstanceOf(Result.Ok.class);
            IngestionFile f = ((Result.Ok<List<IngestionFile>, String>) files).value().getFirst();
            assertThat(sha256(f.toJsonText())).isEqualTo(v.get("jsonDigest").asString());
            assertThat(sha256(((Result.Ok<String, IngestionFile.RenderError>) f.yaml()).value())).isEqualTo(v.get("yamlDigest").asString());
        }
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }
}
