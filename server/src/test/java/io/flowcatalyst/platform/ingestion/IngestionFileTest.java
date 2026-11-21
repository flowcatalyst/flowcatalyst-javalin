package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.function.artifact.FileArtifactBlobStore;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The definition file and the set model (`docs/spec/ingestion.md` §9, §10):
/// Go `file_test.go`, `set_test.go` and the file-form tests of
/// `event_target_test.go` and `config_test.go`, test for test, then the YAML
/// rules this port re-implements, each pinned on its own.
class IngestionFileTest {

    static final String SFTP_FILE = """
            application: ingest
            client: acme
            code: orders-sftp
            name: Orders over SFTP
            active: true
            source:
              kind: sftp
              host: sftp.example.com
              port: 22
              directory: /in/orders
              username: feed
              credential:
                name: sftp-password
              include: '*.csv'
              every: PT5M
            split:
              kind: csv
              header: true
            target:
              code: acme:orders:order:received
              targetUrl: https://hooks.example.com/orders
              pool: orders
              connection: orders-conn
              mode: NEXT_ON_ERROR
              batchSize: 100
            """;

    static List<IngestionFile> files(String yaml) {
        return switch (IngestionFile.parseFiles(yaml)) {
            case Result.Ok<List<IngestionFile>, String>(List<IngestionFile> ok) -> ok;
            case Result.Err<List<IngestionFile>, String>(String why) -> throw new AssertionError(why + "\n" + yaml);
        };
    }

    static String refusal(String yaml) {
        return switch (IngestionFile.parseFiles(yaml)) {
            case Result.Ok<List<IngestionFile>, String> ok -> throw new AssertionError("read: " + yaml);
            case Result.Err<List<IngestionFile>, String>(String why) -> why;
        };
    }

    static String yaml(IngestionFile f) {
        return switch (f.yaml()) {
            case Result.Ok<String, IngestionFile.RenderError>(String text) -> text;
            case Result.Err<String, IngestionFile.RenderError>(IngestionFile.RenderError why) -> throw new AssertionError(why.message());
        };
    }

    // ── Go file_test.go ────────────────────────────────────────────────────

    @Test
    void aFileReadsAndIsWrittenBackTheSame() {
        List<IngestionFile> files = files(SFTP_FILE);
        assertThat(files).hasSize(1);
        IngestionFile f = files.getFirst();
        assertThat(f.application()).isEqualTo("ingest");
        assertThat(f.client()).isEqualTo("acme");
        assertThat(f.code()).isEqualTo("orders-sftp");
        assertThat(f.active()).isTrue();
        assertThat(f.validate().isEmpty()).isTrue();
        String out = yaml(f);
        assertThat(out).as("export writes the same file back").isEqualTo(SFTP_FILE);
        assertThat(files(out)).isEqualTo(files);
    }

    @Test
    void everySourceKindRoundTrips() {
        for (var c : IngestionFixtures.SOURCE_CASES) {
            Definition d = parse(definition(c.source(), c.split()));
            var f = new IngestionFile("ingest", "acme", "x", true, d);
            String out = yaml(f);
            List<IngestionFile> back = files(out);
            assertThat(back).as(c.name() + "\n" + out).hasSize(1);
            assertThat(back.getFirst().definition().toJsonText()).as(c.name() + "\n" + out).isEqualTo(d.toJsonText());
            assertThat(back.getFirst()).as(c.name()).isEqualTo(f);
        }
    }

    @Test
    void anExtensionSourceIsWrittenFlat() {
        Definition d = parse(definition("{\"kind\":\"custom\",\"type\":\"camel-route\",\"settings\":{\"yaml\":\"from:\\n  uri: timer:tick\\n\"}}",
                "{\"kind\":\"none\"}"));
        String text = yaml(new IngestionFile("ingest", "acme", "tick", true, d));
        assertThat(text).contains("  kind: camel-route\n").doesNotContain("custom");
        assertThat(text).as("a multi-line setting is a literal block").contains("  yaml: |\n    from:\n      uri: timer:tick\n");
    }

    @Test
    void kindCustomIsReadAsItIs() {
        String doc = """
                application: ingest
                client: acme
                code: mix
                name: Mix
                source:
                  kind: custom
                  type: mix
                  settings:
                    apiUrl: https://api.mix.example
                split:
                  kind: none
                target:
                  code: a:b:c:d
                  targetUrl: https://x.example.com
                  pool: p
                  mode: IMMEDIATE
                  batchSize: 1
                """;
        assertThat(files(doc).getFirst().definition().source())
                .isEqualTo(new Source.Custom("mix", Map.of("apiUrl", new SettingValue.Text("https://api.mix.example"))));
    }

    @Test
    void defaultsAndSeveralDocuments() {
        String doc = "---\n" + SFTP_FILE.replace("active: true\n", "") + "---\n"
                + SFTP_FILE.replaceFirst("orders-sftp", "orders-two").replace("active: true", "active: false");
        List<IngestionFile> files = files(doc);
        assertThat(files).hasSize(2);
        assertThat(files.get(0).active()).as("active is unsaid when the file does not say").isNull();
        assertThat(files.get(1).active()).isFalse();
        assertThat(files.get(1).code()).isEqualTo("orders-two");
    }

    @Test
    void anUnsaidActiveIsLeftOut() {
        String unsaid = SFTP_FILE.replace("active: true\n", "");
        assertThat(yaml(files(unsaid).getFirst())).isEqualTo(unsaid);
    }

    @Test
    void keepFailedPayloadsIsWrittenOnlyWhenOn() {
        IngestionFile f = files(SFTP_FILE).getFirst();
        assertThat(yaml(f)).doesNotContain("keepFailedPayloads");
        Definition d = f.definition();
        var on = new IngestionFile(f.application(), f.client(), f.code(), f.active(),
                new Definition(d.name(), true, d.source(), d.split(), d.target()));
        assertThat(yaml(on)).contains("keepFailedPayloads: true\n");
        assertThat(files(yaml(on)).getFirst().definition().keepFailedPayloads()).isTrue();
    }

    @Test
    void whatAFileDoesNotKnowIsRefused() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("unknown top-level field", SFTP_FILE + "bogus: 1\n");
        cases.put("unknown source field", SFTP_FILE.replace("  port: 22\n", "  port: 22\n  portt: 23\n"));
        cases.put("duration as a number", SFTP_FILE.replace("every: PT5M", "every: 300"));
        cases.put("unknown split kind", SFTP_FILE.replace("kind: csv", "kind: tsv"));
        cases.put("not an object", "- a\n- b\n");
        cases.put("broken yaml", "application: [ingest\n");
        cases.forEach((name, doc) -> assertThat(refusal(doc)).as(name).startsWith("document 1: "));
        assertThat(refusal("- a\n- b\n")).isEqualTo("document 1: a definition is an object");
        assertThat(refusal(SFTP_FILE.replace("kind: csv", "kind: tsv"))).isEqualTo("document 1: split kind \"tsv\" is not known");
    }

    @Test
    void secretsStayNamesInTheFile() {
        assertThat(yaml(files(SFTP_FILE).getFirst())).contains("name: sftp-password");
    }

    @Test
    void aClientsListGivesOneDefinitionPerClientInTheOrderListed() {
        String doc = SFTP_FILE.replace("client: acme\n", "clients:\n  - acme\n  - clt_0ABCDEFGHJKMN\n  - Globex\n");
        List<IngestionFile> files = files(doc);
        assertThat(files).hasSize(3);
        IngestionFile single = files(SFTP_FILE).getFirst();
        List<String> clients = List.of("acme", "clt_0ABCDEFGHJKMN", "Globex");
        for (int n = 0; n < 3; n++) {
            assertThat(files.get(n)).as("everything but the client is the file's").isEqualTo(single.withClient(clients.get(n)));
        }
    }

    @Test
    void aClientsListWithAnExtensionSource() {
        String doc = """
                application: ingest
                clients: [acme, globex]
                code: heartbeat
                source:
                  kind: camel-route
                  yaml: "from: {uri: 'timer:x'}"
                split:
                  kind: json
                target:
                  code: acme:feed:beat:received
                  targetUrl: https://hooks.example.com/beat
                  pool: orders
                """;
        List<IngestionFile> files = files(doc);
        assertThat(files).extracting(IngestionFile::client).containsExactly("acme", "globex");
        for (IngestionFile f : files) {
            assertThat(f.definition().source()).isEqualTo(new Source.Custom("camel-route",
                    Map.of("yaml", new SettingValue.Text("from: {uri: 'timer:x'}"))));
        }
    }

    @Test
    void aClientsListBesideOtherDocuments() {
        String listed = SFTP_FILE.replace("client: acme\n", "clients: [acme, globex]\n");
        List<IngestionFile> files = files(SFTP_FILE + "---\n" + listed.replaceFirst("orders-sftp", "orders-two"));
        assertThat(files).extracting(f -> f.client() + "/" + f.code())
                .containsExactly("acme/orders-sftp", "acme/orders-two", "globex/orders-two");
    }

    @Test
    void clientsListRefusals() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("client: acme\nclients: [globex]\n", "client and clients: give one or the other");
        cases.put("clients: []\n", "clients: a list of client ids or identifiers, at least one, or \"*\" for every client");
        cases.put("clients: acme\n", "clients: a list of client ids or identifiers, at least one, or \"*\" for every client");
        cases.put("clients: [acme, '']\n", "clients[1]: a client id or identifier");
        cases.put("clients: [acme, {a: 1}]\n", "clients[1]: a client id or identifier");
        cases.put("clients: [acme, ACME]\n", "clients[1]: ACME is listed twice");
        cases.put("clients: [acme, '*']\n", "clients[1]: \"*\" is every client, written alone (clients: \"*\"), not in a list");
        cases.put("client: acme\nclients: '*'\n", "client and clients: give one or the other");
        cases.put("clients: all\n", "clients: a list of client ids or identifiers, at least one, or \"*\" for every client");
        cases.forEach((replacement, why) ->
                assertThat(refusal(SFTP_FILE.replace("client: acme\n", replacement))).as(replacement).isEqualTo("document 1: " + why));
    }

    @Test
    void clientsStarIsEveryClient() {
        List<IngestionFile> files = files(SFTP_FILE.replace("client: acme\n", "clients: \"*\"\n"));
        assertThat(files).as("the apply expands it, against the clients there are then").hasSize(1);
        assertThat(files.getFirst().client()).isEqualTo(IngestionFile.ALL_CLIENTS);
        assertThat(files.getFirst().validate().isEmpty()).isTrue();
    }

    // ── Go set_test.go ─────────────────────────────────────────────────────

    /// The JSON form reads back as the file: the archive depends on it.
    @Test
    void theJsonFormRoundTrips() {
        IngestionFile f = files(SFTP_FILE).getFirst();
        f = new IngestionFile(f.application(), f.client(), f.code(), false, f.definition());
        String raw = f.toJsonText();
        IngestionFile back = ((Result.Ok<IngestionFile, String>) IngestionFile.fromJson(Json.MAPPER.readTree(raw))).value();
        assertThat(back).isEqualTo(f);
        assertThat(raw).as("Go's form: a map's keys, sorted").startsWith("{\"active\":false,\"application\":\"ingest\",\"client\":\"acme\",\"code\":");
    }

    @Test
    void theJsonFormKeepsAnUnsaidActiveUnsaid() {
        IngestionFile f = files(SFTP_FILE.replace("active: true\n", "")).getFirst();
        assertThat(f.toJsonText()).doesNotContain("active");
        assertThat(((Result.Ok<IngestionFile, String>) IngestionFile.fromJson(Json.MAPPER.readTree(f.toJsonText()))).value().active()).isNull();
        assertThat(IngestionFile.fromJson(Json.MAPPER.readTree("{\"code\":5}")))
                .isEqualTo(Result.err("code: json: cannot unmarshal number into Go value of type string"));
        assertThat(IngestionFile.fromJson(Json.MAPPER.readTree("{\"active\":\"yes\"}")))
                .isEqualTo(Result.err("active: json: cannot unmarshal string into Go value of type bool"));
        assertThat(IngestionFile.fromJson(Json.MAPPER.readTree("[]"))).isEqualTo(Result.err("a definition is an object"));
    }

    @Test
    void theArchiveIsContentAddressed() {
        var a = new IngestionSet.Archive("acme", "isa_1", Instant.parse("2026-11-21T10:00:00.123456789Z"), "", null, List.of(), List.of());
        var d1 = a.encode();
        assertThat(d1.digest()).hasSize(64).isEqualTo(IngestionSet.sha256(d1.data()));
        assertThat(new String(d1.data(), StandardCharsets.UTF_8))
                .isEqualTo("{\"set\":\"acme\",\"applyId\":\"isa_1\",\"appliedAt\":\"2026-11-21T10:00:00.123456789Z\",\"appliedBy\":\"\",\"items\":[],\"files\":[]}");
        var b = new IngestionSet.Archive("acme", "isa_2", a.appliedAt(), "", null, List.of(), List.of());
        assertThat(b.encode().digest()).isNotEqualTo(d1.digest());
        assertThat(IngestionSet.rfc3339Nano(Instant.parse("2026-11-21T10:00:00Z"))).isEqualTo("2026-11-21T10:00:00Z");
        assertThat(IngestionSet.rfc3339Nano(Instant.parse("2026-11-21T10:00:00.120Z"))).isEqualTo("2026-11-21T10:00:00.12Z");

        IngestionFile f = files(SFTP_FILE).getFirst();
        var withItem = new IngestionSet.Archive("acme", "isa_3", a.appliedAt(), "prn_x", "isa_1", List.of(f),
                List.of(new IngestionSet.SetFile("a.yaml", SFTP_FILE)));
        var read = ((Result.Ok<IngestionSet.Archive, String>) IngestionSet.Archive.decode(withItem.encode().data())).value();
        assertThat(read).isEqualTo(withItem);
    }

    @Test
    void changedFieldsAreNamedInTheFilesOrder() {
        Definition def = files(SFTP_FILE).getFirst().definition();
        assertThat(def.changedFields(def)).isEmpty();
        Definition other = new Definition("Renamed", true, def.source(), new Split.None(), def.target());
        assertThat(def.changedFields(other)).containsExactly("name", "keepFailedPayloads", "split");
        Definition target = new Definition(def.name(), false, IngestionFixtures.parse(definition(IngestionFixtures.SQS, "{\"kind\":\"none\"}")).source(),
                def.split(), Target.empty());
        assertThat(def.changedFields(target)).containsExactly("source", "target");
    }

    @Test
    void aSetName() {
        for (String ok : List.of("acme", "a", "acme-orders-2", "a".repeat(64))) assertThat(IngestionSet.validName(ok)).as(ok).isTrue();
        for (String bad : List.of("", "Acme", "-a", "a-", "a_b", "a b", "a".repeat(65))) assertThat(IngestionSet.validName(bad)).as(bad).isFalse();
    }

    // ── Go event_target_test.go and config_test.go (the file form) ─────────

    static final String EVENT_FILE = """
            application: ingest
            client: acme
            code: orders-push
            name: Orders pushed
            source:
              kind: http
              auth:
                kind: bearer
                token:
                  name: orders-token
              accept:
                contentTypes:
                  - application/json
                body: JSON_OBJECT
            split:
              kind: none
            target:
              kind: EVENT
              code: acme:orders:order:received
              batchSize: 100
            """;

    @Test
    void theNewFieldsRoundTrip() {
        IngestionFile f = files(EVENT_FILE).getFirst();
        assertThat(f.validate().isEmpty()).isTrue();
        assertThat(yaml(f)).isEqualTo(EVENT_FILE);
        assertThat(((Result.Ok<IngestionFile, String>) IngestionFile.fromJson(Json.MAPPER.readTree(f.toJsonText()))).value()).isEqualTo(f);
        assertThat(f.definition().target().isEvent()).isTrue();
        assertThat(refusal(EVENT_FILE.replace("batchSize: 100", "batchSize: 100\n  wrapJson: true"))).contains("wrapJson");
    }

    @Test
    void aReferenceInTheFlatForm() {
        String file = """
                application: ingest
                client: acme
                code: mix-feed
                name: Mix feed
                active: true
                source:
                  kind: mix
                  config: mix-positions
                split:
                  kind: none
                target:
                  code: acme:orders:order:received
                  pool: orders
                  mode: IMMEDIATE
                  batchSize: 100
                """;
        IngestionFile f = files(file).getFirst();
        assertThat(f.definition().source()).isEqualTo(new Source.Configured(BuiltInKind.CUSTOM, "mix", new ConfigRef.Key("mix-positions"), List.of()));
        assertThat(f.validate().isEmpty()).isTrue();
        assertThat(yaml(f)).as("the reference is written back flat").isEqualTo(file);

        String own = file.replace("kind: mix\n  config: mix-positions", "kind: api-poll\n  config: true");
        IngestionFile o = files(own).getFirst();
        assertThat(((Source.Configured) o.definition().source()).config()).isEqualTo(new ConfigRef.Own());
        assertThat(yaml(o)).isEqualTo(own);

        IngestionFile beside = files("""
                application: ingest
                client: acme
                code: x
                name: X
                source:
                  kind: mix
                  config: k
                  interval: PT5M
                split: {kind: none}
                target: {code: "acme:a:b:c", pool: p, mode: IMMEDIATE, batchSize: 1}
                """).getFirst();
        assertThat(beside.validate().fields()).contains("source.config");
        assertThat(beside.validate().toString()).contains("interval");
    }

    // ── the YAML rules this port re-implements (go-yaml v3) ────────────────

    static String nameOf(String scalar) {
        return files(SFTP_FILE.replace("name: Orders over SFTP", "name: " + scalar)).getFirst().definition().name();
    }

    static Object settingOf(String scalar) {
        String doc = "application: ingest\nclient: acme\ncode: x\nname: X\nsource:\n  kind: mix\n  v: " + scalar
                + "\nsplit:\n  kind: none\ntarget:\n  code: a:b:c:d\n";
        return ((Source.Custom) files(doc).getFirst().definition().source()).settings().get("v");
    }

    /// YAML 1.1's flags are text to go-yaml v3; its numbers are what Go's
    /// strconv reads; a timestamp becomes RFC 3339 text; `1e400` is text.
    @Test
    void scalarsResolveAsGoYamlResolvesThem() {
        assertThat(settingOf("yes")).isEqualTo(new SettingValue.Text("yes"));
        assertThat(settingOf("on")).isEqualTo(new SettingValue.Text("on"));
        assertThat(settingOf("True")).isEqualTo(new SettingValue.Bool(true));
        assertThat(settingOf("0777")).isEqualTo(new SettingValue.Number(511));
        assertThat(settingOf("0o17")).isEqualTo(new SettingValue.Number(15));
        assertThat(settingOf("0x1F")).isEqualTo(new SettingValue.Number(31));
        assertThat(settingOf("0b101")).isEqualTo(new SettingValue.Number(5));
        assertThat(settingOf("1_000")).isEqualTo(new SettingValue.Number(1000));
        assertThat(settingOf("08")).as("not octal: read as a float").isEqualTo(new SettingValue.Number(8));
        assertThat(settingOf("1:30")).as("no sexagesimal").isEqualTo(new SettingValue.Text("1:30"));
        assertThat(settingOf("1e400")).as("out of range: text").isEqualTo(new SettingValue.Text("1e400"));
        assertThat(settingOf("2001-12-14")).isEqualTo(new SettingValue.Text("2001-12-14T00:00:00Z"));
        assertThat(settingOf("2001-12-14t21:59:43.10-05:00")).isEqualTo(new SettingValue.Text("2001-12-14T21:59:43.1-05:00"));
        assertThat(settingOf("2001-02-29")).as("no such day: text").isEqualTo(new SettingValue.Text("2001-02-29"));
        assertThat(settingOf("~")).isEqualTo(new SettingValue.Null());
        assertThat(settingOf("!!str 12")).isEqualTo(new SettingValue.Text("12"));
        assertThat(settingOf("! 12")).as("the non-specific tag resolves").isEqualTo(new SettingValue.Number(12));
        assertThat(settingOf("!!binary aGVsbG8=")).isEqualTo(new SettingValue.Text("hello"));
        assertThat(refusal(SFTP_FILE.replace("  port: 22", "  port: !!int abc"))).isEqualTo("document 1: yaml: cannot decode !!str `abc` as a !!int");
        assertThat(refusal(SFTP_FILE.replace("  port: 22", "  port: .nan"))).isEqualTo("document 1: json: unsupported value: NaN");
        assertThat(refusal(SFTP_FILE.replace("  port: 22", "  port: -.inf"))).isEqualTo("document 1: json: unsupported value: -Inf");
        assertThat(files(SFTP_FILE.replace("  port: 22", "  port: 2.0")).getFirst().definition().source())
                .as("a float with no fraction is a whole number to the reader, as in Go").isInstanceOf(Source.Sftp.class);
        assertThat(nameOf("\"123\"")).isEqualTo("123");
    }

    @Test
    void aKeyTwiceIsRefusedByItsText() {
        assertThat(refusal(SFTP_FILE + "name: Again\n")).isEqualTo(
                "document 1: yaml: unmarshal errors:\n  line 26: mapping key \"name\" already defined at line 4");
        assertThat(refusal(SFTP_FILE.replace("  port: 22\n", "  port: 22\n  port: 23\n"))).contains("mapping key \"port\" already defined");
        String doc = "application: ingest\nclient: acme\ncode: x\nname: X\nsource:\n  kind: mix\n  v: {\"1\": a, 1: b}\nsplit:\n  kind: none\ntarget:\n  code: a:b:c:d\n";
        assertThat(refusal(doc)).as("the same text, though one is a number").contains("mapping key \"1\" already defined");
    }

    @Test
    void mergeKeysAnchorsAndAliases() {
        String base = SFTP_FILE.replace("active: true\n", "");
        IngestionFile merged = files(base.replace("target:\n", "target:\n  <<: {pool: other}\n").replace("  pool: orders\n", "")).getFirst();
        assertThat(merged.definition().target().pool()).isEqualTo("other");
        assertThat(refusal(base.replace("target:\n", "target:\n  <<: 5\n")))
                .isEqualTo("document 1: yaml: map merge requires map or sequence of maps as the value");
        assertThat(files(base.replace("target:\n", "target:\n  <<: {pool: other}\n")).getFirst().definition().target().pool())
                .as("the mapping's own key wins over a merged one").isEqualTo("orders");
        // A merge key leaves a mapping text-keyed: a flat extension source written with a merge
        // is still unflattened, and a clients list beside a merge still expanded.
        String flat = "application: ingest\nclient: acme\ncode: x\nname: X\nsource:\n  <<: {kind: mix}\n  v: x\n"
                + "split:\n  kind: none\ntarget:\n  code: a:b:c:d\n";
        assertThat(files(flat).getFirst().definition().source())
                .isEqualTo(new Source.Custom("mix", Map.of("v", new SettingValue.Text("x"))));
        assertThat(files(flat.replace("client: acme\n", "<<: {clients: [a, b]}\n"))).extracting(IngestionFile::client).containsExactly("a", "b");
    }

    @Test
    void anAliasMayNameAnAnchorOfAnEarlierDocument() {
        String base = SFTP_FILE.replace("active: true\n", "");
        List<IngestionFile> two = files(base.replace("name: Orders over SFTP", "name: &n Orders over SFTP") + "---\n"
                + base.replace("name: Orders over SFTP", "name: *n"));
        assertThat(two).extracting(f -> f.definition().name()).containsExactly("Orders over SFTP", "Orders over SFTP");
        assertThat(refusal(base.replace("split:\n  kind: csv\n  header: true\n", "split: &s\n  kind: csv\n  header: *s\n")))
                .isEqualTo("document 1: yaml: anchor 's' value contains itself");
        assertThat(refusal(base.replace("name: Orders over SFTP", "name: *nope"))).isEqualTo("document 1: yaml: unknown anchor 'nope' referenced");
        // libyaml's anchor names: letters, digits, '_' and '-'. snakeyaml-engine takes ':' into a name,
        // where libyaml ends the name: refused here (deviation 4 of slice 3).
        assertThat(refusal(base.replace("name: Orders over SFTP", "name: &a:b Orders")))
                .isEqualTo("document 1: yaml: line 4: did not find expected alphabetic or numeric character");
    }

    @Test
    void onlyYaml11IsTaken() {
        assertThat(files("%YAML 1.1\n---\n" + SFTP_FILE)).hasSize(1);
        assertThat(refusal("%YAML 1.2\n---\n" + SFTP_FILE)).isEqualTo("document 1: yaml: found incompatible YAML document");
    }

    /// Nesting to 10,000 is read on a stack of its own; deeper is refused by
    /// the reader, and a value nested past 10,000 by the JSON writer.
    @Test
    void deepNestingIsBoundedWhereGoBoundsIt() {
        String head = "application: ingest\nclient: acme\ncode: x\nname: X\nsource:\n  kind: mix\n  v: ";
        String tail = "\nsplit:\n  kind: none\ntarget:\n  code: a:b:c:d\n";
        assertThat(refusal(head + "[".repeat(9999) + "]".repeat(9999) + tail)).isEqualTo("document 1: exceeded max depth");
        assertThat(refusal(head + "[".repeat(10_001) + "]".repeat(10_001) + tail))
                .isEqualTo("document 1: yaml: line 7: exceeded max depth of 10000");
        assertThat(files(head + "[".repeat(2000) + "]".repeat(2000) + tail)).hasSize(1);
    }

    /// What the deep stack's work throws reaches the caller, an `Error` too:
    /// swallowed, it would read as an empty document.
    @Test
    void theDeepStackPassesOnWhatItsWorkThrows() {
        StackOverflowError overflow = new StackOverflowError("still too deep");
        assertThatThrownBy(() -> GoYaml.onDeepStack(() -> { throw overflow; })).isSameAs(overflow);
        GoYaml.Failure refused = new GoYaml.Failure("yaml: refused");
        assertThatThrownBy(() -> GoYaml.onDeepStack(() -> { throw refused; })).isSameAs(refused);
        assertThat(GoYaml.onDeepStack(() -> "read")).isEqualTo("read");
    }

    @Test
    void emptyDocumentsAreSkipped() {
        assertThat(files("")).isEmpty();
        assertThat(files("---\n...\n---\n" + SFTP_FILE + "---\n")).hasSize(1);
        assertThat(files("~\n")).isEmpty();
    }

    @Test
    void invalidUtf8IsRefused() {
        byte[] bad = "a: ÿ\n".getBytes(StandardCharsets.ISO_8859_1);
        assertThat(IngestionFile.parseFiles(bad)).isEqualTo(Result.err("document 1: yaml: invalid leading UTF-8 octet"));
    }

    // ── the set archive over the artifact store ────────────────────────────

    @Test
    void theArchiveStoreKeepsArchivesApartFromFunctionArtifacts(@TempDir Path dir) {
        var blobs = new FileArtifactBlobStore(dir);
        SetArchiveStore store = SetArchiveStore.over(blobs);
        byte[] data = "{\"set\":\"a\"}".getBytes(StandardCharsets.UTF_8);
        String digest = IngestionSet.sha256(data);
        assertThat(store.open(digest)).as("not there yet").isEmpty();
        store.put(digest, data);
        assertThat(store.exists(digest)).isTrue();
        assertThat(store.open(digest)).hasValueSatisfying(b -> assertThat(b).isEqualTo(data));
        assertThat(dir.resolve(SetArchiveStore.NAMESPACE).resolve(digest)).as("under its own name").exists();
        store.delete(digest);
        assertThat(store.exists(digest)).isFalse();
        store.delete(digest);

        SetArchiveStore none = SetArchiveStore.none();
        assertThatThrownBy(() -> none.put(digest, data)).isInstanceOf(SetArchiveStore.Unavailable.class)
                .hasMessageContaining("FC_FN_ARTIFACT_STORE");
        assertThatThrownBy(() -> none.open(digest)).isInstanceOf(SetArchiveStore.Unavailable.class);
    }
}
