package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// An extension's settings checked against the fields a runtime reports
/// ([SettingsCheck]; Go `config_schema_test.go` `TestCheckSettings*`, test for
/// test), and the bound on a pattern's match.
class SettingsCheckTest {

    private static List<SettingField> fieldsOf(String doc) {
        return SettingField.parse(Json.MAPPER.readTree(doc)).orElseThrow();
    }

    private static Map<String, SettingValue> settings(String doc) {
        return DefinitionCodec.entryCustom("t", (ObjectNode) Json.MAPPER.readTree(doc)).settings();
    }

    @Test
    void eachFieldType() {
        var fields = fieldsOf("""
                [{"name":"text","type":"TEXT","pattern":"[a-z]{2,5}"},
                 {"name":"lines","type":"MULTILINE"},
                 {"name":"mode","type":"CHOICE","choices":["fast","slow"]},
                 {"name":"count","type":"INTEGER","min":"1","max":"10"},
                 {"name":"flag","type":"BOOLEAN"},
                 {"name":"every","type":"DURATION","min":"PT30S","max":"PT1H"},
                 {"name":"site","type":"URL"},
                 {"name":"key","type":"SECRET"},
                 {"name":"regs","type":"LIST","pattern":"[A-Z]+","min":"1","max":"3"}]""");
        String good = "{\"text\":\"abc\",\"lines\":\"a\\nb\",\"mode\":\"fast\",\"count\":5,\"flag\":true,\"every\":\"PT5M\","
                + "\"site\":\"https://x.example.com/a\",\"key\":\"erp-key\",\"regs\":[\"A\",\"BB\"]}";
        assertThat(SettingsCheck.check(fields, settings(good)).isEmpty()).isTrue();
        String[][] cases = {
                {"text not matching", "{\"text\":\"ABC\"}", "config.text", "must match [a-z]{2,5}"},
                {"text not text", "{\"text\":5}", "config.text", "must be text"},
                {"multiline not text", "{\"lines\":5}", "config.lines", "must be text"},
                {"choice not offered", "{\"mode\":\"medium\"}", "config.mode", "must be one of fast, slow"},
                {"choice not text", "{\"mode\":1}", "config.mode", "must be one of"},
                {"integer fraction", "{\"count\":1.5}", "config.count", "must be a whole number"},
                {"integer text", "{\"count\":\"five\"}", "config.count", "must be a whole number"},
                {"integer below", "{\"count\":0}", "config.count", "must be 1 to 10"},
                {"integer above", "{\"count\":11}", "config.count", "must be 1 to 10"},
                {"boolean text", "{\"flag\":\"true\"}", "config.flag", "must be true or false"},
                {"duration not iso", "{\"every\":\"5 minutes\"}", "config.every", "must be a duration such as PT30S"},
                {"duration not text", "{\"every\":300}", "config.every", "must be a duration such as PT30S"},
                {"duration below", "{\"every\":\"PT1S\"}", "config.every", "must be PT30S to PT1H"},
                {"duration above", "{\"every\":\"PT2H\"}", "config.every", "must be PT30S to PT1H"},
                {"url not http", "{\"site\":\"ftp://x.example.com\"}", "config.site", "must be an http or https address"},
                {"url no host", "{\"site\":\"https://\"}", "config.site", "must be an http or https address"},
                {"secret not text", "{\"key\":[\"a\"]}", "config.key", "must be a secret's name"},
                {"list not a list", "{\"regs\":\"A\"}", "config.regs", "must be a list of text"},
                {"list too short", "{\"regs\":[]}", "config.regs", "items"},
                {"list too long", "{\"regs\":[\"A\",\"B\",\"C\",\"D\"]}", "config.regs", "items"},
                {"list item not matching", "{\"regs\":[\"A\",\"b\"]}", "config.regs", "item 2 (b) must match [A-Z]+"},
                {"list item not text", "{\"regs\":[\"A\",2]}", "config.regs", "item 2 (2) must be text"},
                {"a setting the kind does not have", "{\"nope\":1}", "config.nope", "is not a setting"},
        };
        for (String[] c : cases) {
            Problems p = SettingsCheck.check(fields, settings(c[1]));
            assertThat(p.errors()).as(c[0] + ": " + p).hasSize(1);
            assertThat(p.errors().getFirst().field()).as(c[0]).isEqualTo(c[2]);
            assertThat(p.errors().getFirst().message()).as(c[0]).contains(c[3]);
        }
    }

    @Test
    void integerGivenAsDigits() {
        var f = fieldsOf("[{\"name\":\"count\",\"type\":\"INTEGER\",\"min\":\"1\"}]");
        assertThat(SettingsCheck.check(f, settings("{\"count\":\"7\"}")).isEmpty()).as("a form may send digits as text").isTrue();
        assertThat(SettingsCheck.check(f, settings("{\"count\":\"0\"}")).isEmpty()).isFalse();
    }

    @Test
    void requiredAndDefaults() {
        var f = fieldsOf("""
                [{"name":"a","type":"TEXT","required":true},
                 {"name":"b","type":"TEXT","required":true,"defaultValue":"x"},
                 {"name":"c","type":"MULTILINE","required":true},
                 {"name":"d","type":"TEXT"}]""");
        assertThat(SettingsCheck.check(f, settings("{}")).fields()).as("a required setting with a default is not missing")
                .containsExactly("config.a", "config.c");
        assertThat(SettingsCheck.check(f, settings("{\"a\":\"  \",\"c\":\"\",\"b\":null}")).fields())
                .as("a blank text is not given, but a blank multiline is a value").containsExactly("config.a");
        assertThat(SettingsCheck.check(f, settings("{\"a\":\"x\",\"c\":\"y\",\"d\":null}")).isEmpty()).isTrue();
    }

    /// A bound is read as Go's `ParseInt` reads it: ASCII digits and a sign,
    /// so a bound in other digits (`٣`) bounds nothing.
    @Test
    void aBoundIsReadAsGoReadsIt() {
        var f = fieldsOf("[{\"name\":\"count\",\"type\":\"INTEGER\",\"min\":\"\u0663\",\"max\":\"+10\"}]");
        assertThat(SettingsCheck.check(f, settings("{\"count\":0}")).isEmpty()).isTrue();
        assertThat(SettingsCheck.check(f, settings("{\"count\":11}")).errors().getFirst().message()).isEqualTo("must be \u0663 to +10");
        assertThat(SettingsCheck.parseBound("99999999999999999999")).isEmpty();
    }

    @Test
    void ruleReplacesThePlainMessage() {
        var f = fieldsOf("[{\"name\":\"every\",\"type\":\"DURATION\",\"min\":\"PT30S\",\"rule\":\"must be between 30 seconds and an hour\"}]");
        Problems p = SettingsCheck.check(f, settings("{\"every\":\"PT1S\"}"));
        assertThat(p.errors()).hasSize(1);
        assertThat(p.errors().getFirst().message()).isEqualTo("must be between 30 seconds and an hour");
    }

    @Test
    void listsEveryProblemAtOnce() {
        var f = fieldsOf("[{\"name\":\"a\",\"type\":\"INTEGER\",\"required\":true},{\"name\":\"b\",\"type\":\"BOOLEAN\"}]");
        assertThat(SettingsCheck.check(f, settings("{\"b\":\"x\",\"z\":1}")).fields())
                .as("the settings the kind lacks first, then the fields in order").containsExactly("config.z", "config.a", "config.b");
    }

    @Test
    void leavesAPatternItCannotCompileToTheRuntime() {
        var f = fieldsOf("[{\"name\":\"a\",\"type\":\"TEXT\",\"pattern\":\"(?<name>x)\\\\k<name>\"}]");
        assertThat(SettingsCheck.check(f, settings("{\"a\":\"anything\"}")).isEmpty()).isTrue();
    }

    // ── beyond Go's tests ──────────────────────────────────────────────────

    /// A match is bounded (Java backtracks where RE2 does not, and a pattern is
    /// a runtime's to choose): past its bound the value is left to the
    /// runtime, as one Go cannot compile is, never a request held for ever.
    @Test
    void aMatchThatDoesNotFinishIsLeftToTheRuntime() {
        var f = fieldsOf("[{\"name\":\"a\",\"type\":\"TEXT\",\"pattern\":\"[a-z]*1\"}]");
        assertThat(SettingsCheck.check(f, Map.of("a", new SettingValue.Text("a".repeat(Re2.MAX_STEPS + 10)))).isEmpty()).isTrue();
        assertThat(SettingsCheck.check(f, Map.of("a", new SettingValue.Text("a".repeat(10) + "2"))).fields()).containsExactly("config.a");
        assertThat(SettingsCheck.check(f, Map.of("a", new SettingValue.Text("a".repeat(10) + "1"))).isEmpty()).isTrue();
    }

    /// `%v` of a value Go decoded into `any`.
    @Test
    void goFormatsAListItemAsPercentV() {
        assertThat(SettingsCheck.goG(1e6)).isEqualTo("1e+06");
        assertThat(SettingsCheck.goG(123456)).isEqualTo("123456");
        assertThat(SettingsCheck.goG(1.5)).isEqualTo("1.5");
        assertThat(SettingsCheck.goG(1e-5)).isEqualTo("1e-05");
        assertThat(SettingsCheck.goG(0.0001)).isEqualTo("0.0001");
        assertThat(SettingsCheck.goV(settings("{\"x\":[{\"b\":1,\"a\":\"x\"},null,true]}").get("x"))).isEqualTo("[map[a:x b:1] <nil> true]");
    }
}
