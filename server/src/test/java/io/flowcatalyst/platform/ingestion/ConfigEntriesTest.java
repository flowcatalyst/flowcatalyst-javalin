package io.flowcatalyst.platform.ingestion;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.withTarget;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.withoutUrl;
import static org.assertj.core.api.Assertions.assertThat;

/// A definition read against its config entry ([ConfigEntries#apply]; Go
/// `config_test.go` from `TestInlineDefinitionIsItsOwnEffectiveDefinition` on,
/// and `event_target_test.go` `TestEventTargetIgnoresTheEntrysTargetURL`),
/// test for test, then the statuses as a table and the nesting bounds.
class ConfigEntriesTest {

    private static final Instant AT = Instant.parse("2026-10-26T09:00:00Z");

    private static ConfigEntry entry(String value) {
        return ConfigEntry.plain(value, AT);
    }

    private static List<String> fields(Problems p) {
        return p.fields();
    }

    @Test
    void inlineDefinitionIsItsOwnEffectiveDefinition() {
        Definition d = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", NONE));
        Resolved r = ConfigEntries.apply(d, "orders", null);
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.INLINE);
        assertThat(r.runnable()).isTrue();
        assertThat(r.definition()).isSameAs(d);
        assertThat(r.key()).isNull();
        assertThat(ConfigEntries.apply(d, "orders", entry("{\"region\":\"x\"}")).definition())
                .as("an entry is not read for inline settings").isSameAs(d);
    }

    @Test
    void missingEntry() {
        Definition d = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":true}"));
        Resolved r = ConfigEntries.apply(d, "orders", null);
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.MISSING);
        assertThat(r.key()).as("config: true is the ingestion's code").isEqualTo("orders");
        assertThat(r.runnable()).isFalse();
        assertThat(r.updatedAt()).isNull();
        assertThat(r.warnings()).hasSize(1);
        assertThat(r.warnings().getFirst()).startsWith("CONFIG_MISSING: ");
        assertThat(r.definition().source()).as("the definition stays the reference").isInstanceOf(Source.Configured.class);
    }

    @Test
    void effectiveSftp() {
        Definition d = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":\"vendor\"}"));
        Resolved r = ConfigEntries.apply(d, "orders", entry("{\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\","
                + "\"username\":\"feed\",\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\","
                + "\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\",\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(r.updatedAt()).isEqualTo(AT);
        assertThat(r.definition().source()).isInstanceOfSatisfying(Source.Sftp.class, s -> assertThat(s.host()).isEqualTo("sftp.example.com"));
        assertThat(SecretSlots.secretNames(r.definition().source())).containsExactly("sftp-password");
        assertThat(r.definition().target().targetUrl()).isEqualTo("https://hooks.example.com/orders");
        assertThat(r.definition().target().code()).isEqualTo("acme:orders:order:received");
        assertThat(r.warnings()).isEmpty();
        assertThat(r.definition().toJson().get("source").toString()).as("a runtime never sees a config key").doesNotContain("config");
    }

    @Test
    void effectiveApiPollAndSqs() {
        Definition poll = parse("{\"name\":\"P\",\"source\":{\"kind\":\"api-poll\",\"config\":\"k\"},\"split\":{\"kind\":\"json\",\"arrayPath\":\"$.items\"},"
                + "\"target\":{\"code\":\"acme:orders:order:received\",\"targetUrl\":\"https://hooks.example.com/o\",\"pool\":\"orders\",\"mode\":\"IMMEDIATE\",\"batchSize\":10}}");
        Resolved r = ConfigEntries.apply(poll, "orders", entry("{\"url\":\"https://api.example.com/orders\",\"method\":\"GET\",\"auth\":{\"kind\":\"login\","
                + "\"url\":\"https://api.example.com/login\",\"format\":\"JSON\",\"usernameField\":\"u\",\"passwordField\":\"p\",\"username\":\"bot\","
                + "\"password\":{\"name\":\"api-pass\"},\"tokenPath\":\"$.token\",\"lifetime\":\"PT1H\",\"header\":\"Authorization\",\"prefix\":\"Bearer \"},"
                + "\"results\":{\"kind\":\"records\"},\"every\":\"PT1M\",\"idleDelay\":\"PT5M\"}"));
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(SecretSlots.secretNames(r.definition().source())).containsExactly("api-pass");
        assertThat(r.definition().target().targetUrl()).as("the definition's own URL is kept").isEqualTo("https://hooks.example.com/o");

        Definition sqs = parse(withoutUrl("{\"kind\":\"sqs\",\"config\":\"k\"}"));
        r = ConfigEntries.apply(sqs, "orders", entry("{\"region\":\"eu-west-1\",\"queue\":\"orders-q\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\","
                + "\"secretAccessKey\":{\"name\":\"aws-secret\"}},\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(SecretSteering.usesRuntimeIdentity(r.definition().source())).isFalse();
        assertThat(SecretSlots.secretNames(r.definition().source())).containsExactly("aws-secret");

        // Without a credential the runtime fleet's own identity reads the queue, and the effective source says so.
        r = ConfigEntries.apply(sqs, "orders", entry("{\"region\":\"eu-west-1\",\"queue\":\"orders-q\",\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(SecretSteering.usesRuntimeIdentity(r.definition().source())).isTrue();
    }

    @Test
    void effectiveExtensionKind() {
        Definition d = parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"acme-orders\",\"config\":\"k\"}"));
        Resolved r = ConfigEntries.apply(d, "orders", entry("{\"baseUrl\":\"https://erp.example.com\",\"org\":\"42\",\"apiKey\":\"erp-key\","
                + "\"registrations\":[\"a\",\"b\"],\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
        Source.Custom c = (Source.Custom) r.definition().source();
        assertThat(c.type()).isEqualTo("acme-orders");
        assertThat(c.settings().get("baseUrl")).isEqualTo(new SettingValue.Text("https://erp.example.com"));
        assertThat(c.settings()).as("the delivery URL is the target's, not a setting").doesNotContainKey("targetUrl");
        assertThat(SecretSlots.secretNames(r.definition().source())).as("every text setting counts as a secret name")
                .containsExactlyInAnyOrder("https://erp.example.com", "42", "erp-key", "a", "b");
        assertThat(ConfigEntries.apply(d, "orders", entry("{\"targetUrl\":\"https://hooks.example.com/orders\"}")).status())
                .as("an extension kind's value may hold nothing but the delivery URL").isEqualTo(Resolved.ConfigStatus.SET);
    }

    @Test
    void invalidEntries() {
        Definition sftp = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":\"k\"}"));
        String good = "\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\",\"credential\":{\"name\":\"sftp-password\"},"
                + "\"every\":\"PT5M\",\"knownHosts\":\"k\"";
        String url = ",\"targetUrl\":\"https://h.example.com/x\"";
        record Case(Definition def, String value, String field) {
        }
        Map<String, Case> cases = new LinkedHashMap<>();
        cases.put("not an object", new Case(sftp, "[1]", "config"));
        cases.put("not json", new Case(sftp, "nope", "config"));
        cases.put("null", new Case(sftp, "null", "config"));
        cases.put("an unknown setting", new Case(sftp, "{" + good + ",\"hostt\":\"x\"" + url + "}", "config"));
        cases.put("a bad setting", new Case(sftp, "{" + good.replace("\"port\":22", "\"port\":0") + url + "}", "source.port"));
        cases.put("a loopback host", new Case(sftp, "{" + good.replace("sftp.example.com", "localhost") + url + "}", "source.host"));
        cases.put("a kind key", new Case(sftp, "{\"kind\":\"sftp\"," + good + url + "}", "config.kind"));
        cases.put("a config key", new Case(sftp, "{\"config\":\"x\"," + good + url + "}", "config.config"));
        cases.put("no delivery url anywhere", new Case(sftp, "{" + good + "}", "target.targetUrl"));
        cases.put("a delivery url not text", new Case(sftp, "{" + good + ",\"targetUrl\":5}", "config.targetUrl"));
        cases.put("a delivery url not a url", new Case(sftp, "{" + good + ",\"targetUrl\":\"nope\"}", "target.targetUrl"));
        cases.put("a delivery url in both", new Case(parse(definition("{\"kind\":\"sftp\",\"config\":\"k\"}", NONE)), "{" + good + url + "}",
                "target.targetUrl"));
        cases.put("an extension setting list", new Case(parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"acme\",\"config\":\"k\"}")),
                "{\"a\":[1]" + url + "}", "source.settings.a"));
        cases.forEach((name, c) -> {
            Resolved r = ConfigEntries.apply(c.def(), "orders", entry(c.value()));
            assertThat(r.status()).as(name).isEqualTo(Resolved.ConfigStatus.INVALID);
            assertThat(r.runnable()).as(name).isFalse();
            assertThat(fields(r.problems())).as(name + ": " + r.problems()).contains(c.field());
            assertThat(r.updatedAt()).as(name + ": an invalid entry still says when it was written").isEqualTo(AT);
            assertThat(r.definition().source()).as(name + ": an invalid entry does not replace the reference").isInstanceOf(Source.Configured.class);
            assertThat(r.warnings()).as(name).isEmpty();
        });
    }

    @Test
    void secretTypedEntryIsInvalid() {
        Definition d = parse(withoutUrl("{\"kind\":\"sqs\",\"config\":\"k\"}"));
        Resolved r = ConfigEntries.apply(d, "orders", ConfigEntry.secretRow(AT));
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.INVALID);
        assertThat(r.problems().toString()).contains("PLAIN");
    }

    @Test
    void effectiveDoesNotChangeTheReferenceDefinition() {
        Definition d = parse(withoutUrl("{\"kind\":\"sqs\",\"config\":\"k\"}"));
        String before = d.toJsonText();
        ConfigEntries.apply(d, "orders", entry("{\"region\":\"eu-west-1\",\"queue\":\"q\",\"targetUrl\":\"https://h.example.com/x\"}"));
        assertThat(d.toJsonText()).isEqualTo(before);
        assertThat(d.target().targetUrl()).isEmpty();
    }

    @Test
    void warningsOfAnEffectiveDefinition() {
        Definition d = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":\"k\"}"));
        Resolved r = ConfigEntries.apply(d, "orders", entry("{\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
                + "\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\",\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(r.warnings()).hasSize(1);
        assertThat(r.warnings().getFirst()).as("an sftp source that checks no host key is warned about, wherever its settings are")
                .contains("knownHosts");
    }

    /// A problem is shown to every viewer of the ingestion, who may not read
    /// the entry: it names the field and the type it wants, never the value.
    @Test
    void problemsOfAnEntryDoNotQuoteItsValue() {
        Definition sftp = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":\"k\"}"));
        record Case(String value, String secret, String says) {
        }
        for (Case c : List.of(
                new Case("{\"host\":\"h.example.com\",\"port\":1.5,\"targetUrl\":\"https://h.example.com/x\"}", "1.5", "settings.port must be of type int"),
                new Case("{\"host\":\"h.example.com\",\"port\":\"s3cr3t-port\",\"targetUrl\":\"https://h.example.com/x\"}", "s3cr3t-port",
                        "settings.port must be of type int"),
                new Case("{\"hostt\":\"h.example.com\",\"targetUrl\":\"https://h.example.com/x\"}", "h.example.com", "unknown field \"hostt\""))) {
            Resolved r = ConfigEntries.apply(sftp, "orders", entry(c.value()));
            assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.INVALID);
            assertThat(r.problems().toString()).doesNotContain(c.secret()).contains(c.says());
        }
    }

    @Test
    void redactedResolvedKeepsTheStatusAndNotTheEntry() {
        Definition d = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":\"k\"}"));
        Resolved r = ConfigEntries.apply(d, "orders", entry("{\"host\":\"sftp.vendor.example\",\"port\":22,\"directory\":\"/out\",\"username\":\"svc\","
                + "\"credential\":{\"name\":\"vendor-pass\"},\"every\":\"PT5M\",\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
        Resolved seen = r.redacted(d);
        assertThat(seen.status()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(seen.runnable()).isTrue();
        assertThat(seen.key()).isEqualTo(r.key());
        assertThat(seen.updatedAt()).isNotNull();
        assertThat(seen.definition().source()).as("the reference stands in for the effective definition").isInstanceOf(Source.Configured.class);
        assertThat(seen.definition().target().targetUrl()).isEmpty();
        assertThat(seen.warnings()).as("an effective definition's warnings describe the entry").isEmpty();
        Resolved inline = ConfigEntries.apply(parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", NONE)), "orders", null);
        assertThat(inline.redacted(inline.definition())).as("settings inline have no entry to withhold").isEqualTo(inline);
    }

    /// A config entry's targetUrl is a delivery address; an event target has
    /// none, so the entry's does not apply (Go `TestEventTargetIgnoresTheEntrysTargetURL`).
    @Test
    void eventTargetIgnoresTheEntrysTargetUrl() {
        Definition d = parse(withTarget("{\"kind\":\"sqs\",\"config\":\"orders\"}", NONE,
                "{\"kind\":\"EVENT\",\"code\":\"acme:orders:order:received\",\"batchSize\":100,\"wrapNonJson\":true}"));
        assertThat(d.validate().isEmpty()).isTrue();
        Resolved r = ConfigEntries.apply(d, "orders", entry("{\"region\":\"eu-west-1\",\"queue\":\"orders-q\",\"targetUrl\":\"https://hooks.example.com/orders\"}"));
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(r.definition().target().targetUrl()).isEmpty();
        r = ConfigEntries.apply(d, "orders", entry("{\"region\":\"eu-west-1\",\"queue\":\"orders-q\"}"));
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
    }

    // ── beyond Go's tests ──────────────────────────────────────────────────

    /// Every status from every kind of entry, as a table: inline settings,
    /// no entry, a valid value, an invalid one, a SECRET row; with the
    /// runnability and warnings each gives.
    @Test
    void everyStatus() {
        Definition inline = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", NONE));
        Definition ref = parse(withoutUrl("{\"kind\":\"sqs\",\"config\":\"k\"}"));
        String valid = "{\"region\":\"eu-west-1\",\"queue\":\"q\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\",\"secretAccessKey\":{\"name\":\"s\"}},"
                + "\"targetUrl\":\"https://h.example.com/x\"}";
        record Row(Definition def, ConfigEntry entry, Resolved.ConfigStatus status, boolean runnable, String key, boolean updated) {
        }
        for (Row row : List.of(
                new Row(inline, null, Resolved.ConfigStatus.INLINE, true, null, false),
                new Row(inline, entry(valid), Resolved.ConfigStatus.INLINE, true, null, false),
                new Row(ref, null, Resolved.ConfigStatus.MISSING, false, "k", false),
                new Row(ref, entry(valid), Resolved.ConfigStatus.SET, true, "k", true),
                new Row(ref, entry("{\"region\":\"eu-west-1\"}"), Resolved.ConfigStatus.INVALID, false, "k", true),
                new Row(ref, ConfigEntry.secretRow(AT), Resolved.ConfigStatus.INVALID, false, "k", true))) {
            Resolved r = ConfigEntries.apply(row.def(), "orders", row.entry());
            assertThat(r.status()).as(row.toString()).isEqualTo(row.status());
            assertThat(r.runnable()).as(row.toString()).isEqualTo(row.runnable());
            assertThat(r.key()).isEqualTo(row.key());
            assertThat(r.updatedAt() != null).isEqualTo(row.updated());
            assertThat(r.problems().isEmpty()).isEqualTo(row.status() != Resolved.ConfigStatus.INVALID);
            assertThat(r.warnings().stream().anyMatch(w -> w.startsWith("CONFIG_MISSING"))).isEqualTo(row.status() == Resolved.ConfigStatus.MISSING);
        }
    }

    /// An entry nested past Jackson's 500 reads as Go reads it (here to the
    /// problem of the setting that holds an object), on a deep stack; past
    /// `encoding/json`'s 10,000 it is not a JSON object to Go, nor here.
    @Test
    void deepEntriesReadAsGoReadsThem() {
        Definition custom = parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"acme\",\"config\":\"k\"}"));
        String deep600 = "{\"deep\":" + "{\"a\":".repeat(600) + "1" + "}".repeat(600) + ",\"targetUrl\":\"https://h.example.com/x\"}";
        Resolved r = ConfigEntries.apply(custom, "orders", entry(deep600));
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.INVALID);
        assertThat(r.problems().fields()).containsExactly("source.settings.deep");
        String deep10001 = "{\"deep\":" + "[".repeat(10_000) + "]".repeat(10_000) + "}";
        assertThat(ConfigEntries.depthOf(deep10001)).isEqualTo(10_001);
        r = ConfigEntries.apply(custom, "orders", entry(deep10001));
        assertThat(r.problems().errors().getFirst().message()).isEqualTo("must be a JSON object: the kind's settings, and optionally targetUrl");
        String deep10000 = "{\"deep\":" + "[".repeat(9_999) + "]".repeat(9_999) + ",\"targetUrl\":\"https://h.example.com/x\"}";
        r = ConfigEntries.apply(custom, "orders", entry(deep10000));
        assertThat(r.problems().fields()).as("10,000 deep is still JSON to Go").containsExactly("source.settings.deep");
    }

    /// The stored text of a value is Go's `json.Marshal` of a `map[string]any`.
    @Test
    void aValueIsStoredAsGoMarshalsIt() {
        var v = (tools.jackson.databind.node.ObjectNode) io.flowcatalyst.platform.shared.json.Json.MAPPER.readTree(
                "{\"z\":1.0,\"a\":{\"y\":[2,1e21],\"b\":\"<&>\"},\"port\":22,\"big\":12345678901234567890}");
        assertThat(ConfigEntries.marshalValue(v)).as("every number a float64, as Go's any holds it")
                .isEqualTo("{\"a\":{\"b\":\"\\u003c\\u0026\\u003e\",\"y\":[2,1e+21]},\"big\":12345678901234567000,\"port\":22,\"z\":1}");
    }
}
