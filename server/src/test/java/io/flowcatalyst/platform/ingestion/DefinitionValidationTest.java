package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.GOOD_TARGET;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.HTTP_BEARER;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.SOURCE_CASES;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.SQS;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parseError;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.sourceCase;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.withTarget;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.withoutUrl;
import static org.assertj.core.api.Assertions.assertThat;

/// The shape checks of a definition (`docs/spec/ingestion.md` §4.1), the Go
/// tests' cases (`validate_test.go`, `event_target_test.go`, the reference
/// cases of `config_test.go`). [IngestionGoVectorsTest] holds every message to
/// Go's over thousands of definitions; these pin the rules one by one.
class DefinitionValidationTest {

    @Test
    void everyGoodSourceHasNoProblems() {
        for (var c : SOURCE_CASES) {
            assertThat(c.definition().validate().errors()).as("a good %s source", c.name()).isEmpty();
        }
    }

    @Test
    void eachBadEditIsReportedAtItsField() {
        int edits = 0;
        for (var c : SOURCE_CASES) {
            for (var b : c.bad()) {
                assertThat(c.source()).as("the edit applies to %s", c.name()).contains(b.from());
                String broken = c.source().replaceFirst(java.util.regex.Pattern.quote(b.from()), java.util.regex.Matcher.quoteReplacement(b.to()));
                assertThat(parse(definition(broken, c.split())).validate().fields()).as("%s: %s", c.name(), b.field()).contains(b.field());
                edits++;
            }
        }
        assertThat(edits).isGreaterThan(50);
    }

    @Test
    void everyBuiltInKindHasACase() {
        Set<String> seen = new HashSet<>();
        for (var c : SOURCE_CASES) {
            seen.add(c.definition().source().kind().wire());
        }
        assertThat(seen).containsAll(BuiltInKind.names());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "none|{\"kind\":\"none\"}|",
            "csv with header|{\"kind\":\"csv\",\"header\":true}|",
            "csv without header|{\"kind\":\"csv\",\"header\":false}|",
            "json top level|{\"kind\":\"json\",\"arrayPath\":\"$\"}|",
            "json nested|{\"kind\":\"json\",\"arrayPath\":\"$.data.items\"}|",
            "json bad path|{\"kind\":\"json\",\"arrayPath\":\"data.items\"}|split.arrayPath",
            "json index is not a field|{\"kind\":\"json\",\"arrayPath\":\"$.items[0]\"}|split.arrayPath",
            "json empty path|{\"kind\":\"json\",\"arrayPath\":\"\"}|split.arrayPath",
            "xml element|{\"kind\":\"xml\",\"element\":\"order\"}|",
            "xml namespaced element|{\"kind\":\"xml\",\"element\":\"ns:order\"}|",
            "xml bad element|{\"kind\":\"xml\",\"element\":\"1order\"}|split.element",
            "xml empty element|{\"kind\":\"xml\",\"element\":\"\"}|split.element",
    })
    void splitRules(String name, String split, String field) {
        List<String> fields = parse(definition(SQS, split)).validate().fields();
        if (field == null) {
            assertThat(fields).isEmpty();
        } else {
            assertThat(fields).containsExactly(field);
        }
    }

    @Test
    void aDatabasePollSplitsNothing() {
        var poll = sourceCase("database poll watermark");
        assertThat(parse(definition(poll.source(), "{\"kind\":\"csv\",\"header\":false}")).validate().fields()).containsExactly("split");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "job code needs four parts|acme:orders:order:received|acme:orders:received|target.code",
            "job code is lowercase|acme:orders:order:received|Acme:orders:order:received|target.code",
            "url needs a scheme|https://hooks.example.com/orders|hooks.example.com/orders|target.targetUrl",
            "url must be http|https://hooks.example.com/orders|ftp://hooks.example.com/orders|target.targetUrl",
            "pool is required|\"pool\":\"orders\"|\"pool\":\"\"|target.pool",
            "mode is one of three|IMMEDIATE|LATER|target.mode",
            "batch size at least 1|\"batchSize\":100|\"batchSize\":0|target.batchSize",
            "batch size at most 1000|\"batchSize\":100|\"batchSize\":1001|target.batchSize",
            "connection and service account are exclusive|\"mode\"|\"connection\":\"c\",\"serviceAccount\":\"s\",\"mode\"|target.serviceAccount",
    })
    void targetRules(String name, String from, String to, String field) {
        String doc = definition(SQS, NONE).replaceFirst(java.util.regex.Pattern.quote(from), java.util.regex.Matcher.quoteReplacement(to));
        assertThat(doc).isNotEqualTo(definition(SQS, NONE));
        assertThat(parse(doc).validate().fields()).containsExactly(field);
    }

    @Test
    void aConnectionOrAServiceAccountAloneIsFine() {
        for (String extra : List.of("\"connection\":\"orders-conn\",", "\"serviceAccount\":\"orders-signer\",")) {
            assertThat(parse(definition(SQS, NONE).replace("\"mode\"", extra + "\"mode\"")).validate().errors()).isEmpty();
        }
    }

    @Test
    void nameIsOneTo200Characters() {
        String doc = definition(SQS, NONE);
        assertThat(parse(doc.replace("\"Orders\"", "\"  \"")).validate().fields()).containsExactly("name");
        assertThat(parse(doc.replace("\"Orders\"", "\"" + "x".repeat(201) + "\"")).validate().fields()).containsExactly("name");
        assertThat(parse(doc.replace("\"Orders\"", "\"" + "x".repeat(200) + "\"")).validate().errors()).isEmpty();
        // Go counts bytes: 101 two-byte characters are 202 bytes.
        assertThat(parse(doc.replace("\"Orders\"", "\"" + "é".repeat(101) + "\"")).validate().fields()).containsExactly("name");
        // Go's white space includes the no-break space, which Java's strip does not.
        assertThat(parse(doc.replace("\"Orders\"", "\"\\u00a0\"")).validate().fields()).containsExactly("name");
    }

    @Test
    void codeRules() {
        for (String ok : List.of("orders", "a", "orders-2", "a1", "a".repeat(64))) {
            assertThat(Ingestion.validateCode(ok).errors()).as(ok).isEmpty();
        }
        for (String bad : List.of("", "-orders", "orders-", "Orders", "or_ders", "or ders", "a".repeat(65), "orders\n")) {
            assertThat(Ingestion.validateCode(bad).fields()).as(bad).containsExactly("code");
        }
    }

    @Test
    void missingPartsAreReportedNotThrown() {
        Definition d = parse("{\"name\":\"x\",\"target\":" + GOOD_TARGET + "}");
        assertThat(d.validate().errors()).extracting(Problems.FieldError::field, Problems.FieldError::code)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("split", Problems.Code.NOT_NULL),
                        org.assertj.core.groups.Tuple.tuple("source", Problems.Code.NOT_NULL));
        assertThat(parse("{\"name\":\"x\",\"source\":{\"kind\":\"http\"},\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}")
                .validate().fields()).containsExactly("source.auth");
    }

    @Test
    void problemsRefuseAsA400WithTheFieldsInTheDetails() {
        Problems p = Ingestion.validateCode("Bad");
        UseCaseException e = p.toException();
        assertThat(e.code()).isEqualTo("INGESTION_INVALID");
        assertThat(e.error()).isInstanceOf(UseCaseError.Validation.class);
        assertThat(e.error().message()).isEqualTo("code must be lowercase letters, digits and '-', not at either end, at most 64");
        assertThat(e.error().details()).isEqualTo(Map.of("fields", p.errors()));
    }

    @Test
    void singleOwnerSources() {
        Map<String, Boolean> want = Map.of("http", false, "sqs", false, "rabbitmq", false,
                "sftp", true, "s3", true, "database-poll", true, "api-poll", true, "custom", true);
        for (var c : SOURCE_CASES) {
            Source s = c.definition().source();
            assertThat(s.singleOwner()).as(s.kind().wire()).isEqualTo(want.get(s.kind().wire()));
        }
    }

    // ── targets (event_target_test.go) ─────────────────────────────────────

    private static String eventTarget(String extra) {
        return "{\"kind\":\"EVENT\",\"code\":\"acme:orders:order:received\",\"batchSize\":100" + extra + "}";
    }

    @Test
    void aTargetWithoutKindIsADispatchJob() {
        Definition d = parse(definition(HTTP_BEARER + "}", NONE));
        assertThat(d.target().effectiveKind()).isEqualTo("DISPATCH_JOB");
        assertThat(d.target().isEvent()).isFalse();
        assertThat(d.validate().errors()).isEmpty();
        assertThat(d.toJsonText()).doesNotContain("\"kind\":\"DISPATCH_JOB\"");
        Definition explicit = parse(withTarget(HTTP_BEARER + "}", NONE, GOOD_TARGET.replace("{\"code\"", "{\"kind\":\"DISPATCH_JOB\",\"code\"")));
        assertThat(d.sameAs(explicit)).isTrue();
        assertThat(explicit.validate().errors()).isEmpty();
    }

    @Test
    void dataOnlyIsPartOfTheDefinition() {
        Definition d = parse(withTarget(HTTP_BEARER + "}", NONE, GOOD_TARGET.replace("\"batchSize\":100", "\"batchSize\":100,\"dataOnly\":true")));
        assertThat(d.target().dataOnly()).isTrue();
        assertThat(d.validate().errors()).isEmpty();
        assertThat(d.sameAs(parse(definition(HTTP_BEARER + "}", NONE)))).isFalse();
    }

    @Test
    void aDispatchJobTargetRefusesWrapNonJsonAndAnUnknownKindIsRefused() {
        assertThat(parse(withTarget(HTTP_BEARER + "}", NONE, GOOD_TARGET.replace("\"batchSize\":100", "\"batchSize\":100,\"wrapNonJson\":true")))
                .validate().fields()).containsExactly("target.wrapNonJson");
        // An unknown kind is reported alone: the batch size is not judged for a kind that is not known.
        assertThat(parse(withTarget(HTTP_BEARER + "}", NONE, "{\"kind\":\"QUEUE\",\"code\":\"x\",\"batchSize\":0}"))
                .validate().fields()).containsExactly("target.kind");
    }

    @Test
    void anEventTargetAcceptsWhatItNeeds() {
        for (String doc : List.of(
                withTarget("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", NONE, eventTarget(",\"wrapNonJson\":true")),
                withTarget("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", "{\"kind\":\"json\",\"arrayPath\":\"$\"}", eventTarget("")),
                withTarget(HTTP_BEARER + ",\"accept\":{\"body\":\"JSON\"}}", NONE, eventTarget("")),
                withTarget(HTTP_BEARER + ",\"accept\":{\"contentTypes\":[\"application/json\"],\"body\":\"JSON_OBJECT\"}}", NONE, eventTarget("")),
                withTarget(HTTP_BEARER + ",\"accept\":{\"body\":\"XML\"}}", NONE, eventTarget(",\"wrapNonJson\":true")),
                withTarget(HTTP_BEARER + "}", NONE, eventTarget(",\"wrapNonJson\":true")))) {
            Definition d = parse(doc);
            assertThat(d.target().isEvent()).isTrue();
            assertThat(d.validate().errors()).as(doc).isEmpty();
        }
    }

    @Test
    void anEventTargetNeedsWrapNonJsonUnlessTheRecordsAreKnownJson() {
        for (String doc : List.of(
                withTarget("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", NONE, eventTarget("")),
                withTarget("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", "{\"kind\":\"csv\",\"header\":true}", eventTarget("")),
                withTarget("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", "{\"kind\":\"xml\",\"element\":\"row\"}", eventTarget("")),
                withTarget(HTTP_BEARER + "}", NONE, eventTarget("")),
                withTarget(HTTP_BEARER + ",\"accept\":{\"body\":\"NONE\"}}", NONE, eventTarget("")),
                withTarget(HTTP_BEARER + ",\"accept\":{\"body\":\"XML\"}}", NONE, eventTarget("")),
                withTarget(HTTP_BEARER + ",\"accept\":{\"body\":\"JSON\"}}", "{\"kind\":\"csv\",\"header\":false}", eventTarget("")),
                withTarget(HTTP_BEARER + ",\"accept\":{\"contentTypes\":[\"text/plain\"]}}", NONE, eventTarget(",\"wrapNonJson\":false")))) {
            assertThat(parse(doc).validate().toString()).as(doc).isEqualTo(
                    "target.wrapNonJson these records are not known to be JSON; set wrapNonJson to true to deliver each as {\"contentType\", \"body\"}");
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "target.targetUrl|,\"targetUrl\":\"https://hooks.example.com/orders\"",
            "target.pool|,\"pool\":\"orders\"",
            "target.connection|,\"connection\":\"orders-conn\"",
            "target.serviceAccount|,\"serviceAccount\":\"orders-sa\"",
            "target.mode|,\"mode\":\"IMMEDIATE\"",
            "target.dataOnly|,\"dataOnly\":true",
    })
    void anEventTargetRefusesADispatchJobsSettings(String field, String extra) {
        assertThat(parse(withTarget(HTTP_BEARER + ",\"accept\":{\"body\":\"JSON\"}}", NONE, eventTarget(extra))).validate().fields())
                .containsExactly(field);
    }

    @Test
    void anEventTargetsCodeAndBatchSize() {
        assertThat(parse(withTarget(HTTP_BEARER + ",\"accept\":{\"body\":\"JSON\"}}", NONE, "{\"kind\":\"EVENT\",\"code\":\"orders\",\"batchSize\":0}"))
                .validate().fields()).containsExactlyInAnyOrder("target.code", "target.batchSize");
    }

    @Test
    void anHttpAcceptIsValidated() {
        java.util.function.Function<String, List<String>> accept = a -> parse(definition(HTTP_BEARER + ",\"accept\":" + a + "}", NONE)).validate().fields();
        assertThat(accept.apply("{}")).isEmpty();
        assertThat(accept.apply("{\"contentTypes\":[],\"body\":\"NONE\"}")).isEmpty();
        assertThat(accept.apply("{\"contentTypes\":[\"application/xml\",\"text/xml\",\"application/vnd.api+json\",\"Application/JSON\"],\"body\":\"XML\"}")).isEmpty();
        for (String body : List.of("JSON", "JSON_OBJECT", "XML", "NONE")) {
            assertThat(accept.apply("{\"body\":\"" + body + "\"}")).as(body).isEmpty();
        }
        assertThat(accept.apply("{\"body\":\"YAML\"}")).containsExactly("source.accept.body");
        assertThat(accept.apply("{\"body\":\"json\"}")).containsExactly("source.accept.body");
        for (String ct : List.of("xml", "application/", "/json", "application/json; charset=utf-8", "text/*", "a b/c")) {
            assertThat(accept.apply("{\"contentTypes\":[\"" + ct + "\"]}")).as(ct).containsExactly("source.accept.contentTypes.0");
        }
        assertThat(accept.apply("{\"contentTypes\":[\"text/xml\",\"nope\"]}")).containsExactly("source.accept.contentTypes.1");
    }

    @Test
    void anAcceptThatChecksNothingIsNoAccept() {
        Definition plain = parse(definition(HTTP_BEARER + "}", NONE));
        assertThat(plain.sameAs(parse(definition(HTTP_BEARER + ",\"accept\":{\"body\":\"NONE\"}}", NONE)))).isTrue();
        assertThat(plain.sameAs(parse(definition(HTTP_BEARER + ",\"accept\":{}}", NONE)))).isTrue();
        assertThat(plain.sameAs(parse(definition(HTTP_BEARER + ",\"accept\":{\"body\":\"XML\"}}", NONE)))).isFalse();
        Definition typed = parse(definition(HTTP_BEARER + ",\"accept\":{\"contentTypes\":[\"text/xml\"],\"body\":\"NONE\"}}", NONE));
        assertThat(typed.sameAs(parse(definition(HTTP_BEARER + ",\"accept\":{\"contentTypes\":[\"text/xml\"]}}", NONE)))).isTrue();
        assertThat(typed.sameAs(plain)).isFalse();
    }

    // ── config references (config_test.go) ────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "built-in with a key|{\"kind\":\"sftp\",\"config\":\"mix-positions\"}|sftp|sftp|mix-positions|false",
            "built-in, own code|{\"kind\":\"api-poll\",\"config\":true}|api-poll|api-poll|orders|true",
            "extension with a key|{\"kind\":\"custom\",\"type\":\"acme-orders\",\"config\":\"shared\"}|custom|acme-orders|shared|false",
            "extension, own code|{\"kind\":\"custom\",\"type\":\"acme-orders\",\"config\":true}|custom|acme-orders|orders|true",
    })
    void aReferenceReadsForBuiltInAndExtensionKinds(String name, String source, String kind, String runKind, String key, boolean own) {
        Definition d = parse(withoutUrl(source));
        assertThat(d.source()).isInstanceOf(Source.Configured.class);
        Source.Configured c = (Source.Configured) d.source();
        assertThat(c.config() instanceof ConfigRef.Own).isEqualTo(own);
        assertThat(c.config().keyFor("orders")).isEqualTo(key);
        assertThat(d.source().kind().wire()).as("it reports the kind it stands for").isEqualTo(kind);
        assertThat(SourceKinds.runKind(d.source())).as("a runtime must carry the underlying kind").isEqualTo(runKind);
        assertThat(d.validate().errors()).as("valid until the entry gives the delivery URL").isEmpty();
        assertThat(IngestionFixtures.sameJson(GoJson.write(DefinitionCodec.encode(d.source())), source)).as("written back as read").isTrue();
    }

    @Test
    void aReferenceIsSingleOwnerAsItsKindIs() {
        Map<String, Boolean> want = Map.of("http", false, "sqs", false, "rabbitmq", false, "sftp", true, "s3", true,
                "database-poll", true, "api-poll", true);
        want.forEach((kind, single) -> assertThat(parse(withoutUrl("{\"kind\":\"" + kind + "\",\"config\":\"k\"}")).source().singleOwner())
                .as(kind).isEqualTo(single));
        assertThat(parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"acme\",\"config\":\"k\"}")).source().singleOwner()).isTrue();
    }

    @Test
    void aReferenceNeverHoldsSettingsBesideIt() {
        Definition d = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":\"k\",\"host\":\"sftp.example.com\",\"port\":22}"));
        Problems p = d.validate();
        assertThat(p.fields()).contains("source.config");
        assertThat(p.toString()).contains("remove host, port, or remove config");
        assertThat(parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"acme\",\"config\":\"k\",\"settings\":{\"a\":\"b\"}}")).validate().fields())
                .contains("source.config");
        // Written back, the extra settings are not kept: the definition is refused first.
        assertThat(GoJson.write(DefinitionCodec.encode(d.source()))).isEqualTo("{\"kind\":\"sftp\",\"config\":\"k\"}");
    }

    @Test
    void aReferenceKeyFollowsTheRulesOfACode() {
        Map<String, Boolean> keys = Map.of("mix-positions", true, "a", true, "9lives", true, "Mix", false, "-x", false, "x-", false,
                "a_b", false, "", false, "a".repeat(65), false);
        keys.forEach((key, valid) -> assertThat(parse(withoutUrl("{\"kind\":\"sqs\",\"config\":\"" + key + "\"}")).validate().errors().isEmpty())
                .as("key %s", key).isEqualTo(valid));
    }

    @Test
    void aReferenceIsTrueOrAKey() {
        for (String bad : List.of("false", "null", "5", "[\"k\"]", "{\"a\":1}")) {
            assertThat(parseError(withoutUrl("{\"kind\":\"sqs\",\"config\":" + bad + "}")))
                    .as(bad).isEqualTo("source sqs: config is true (the ingestion's own code) or the key of the entry");
        }
        assertThat(parseError(withoutUrl("{\"kind\":\"mix\",\"config\":\"k\"}")))
                .as("in JSON an extension kind is custom with a type").isEqualTo("source kind \"mix\" is not known");
    }

    @Test
    void aReferencesExtensionTypeIsChecked() {
        assertThat(parse(withoutUrl("{\"kind\":\"custom\",\"config\":\"k\"}")).validate().fields()).contains("source.type");
        assertThat(parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"Bad Type\",\"config\":\"k\"}")).validate().fields()).contains("source.type");
        assertThat(parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"sftp\",\"config\":\"k\"}")).validate().fields()).contains("source.type");
    }

    @Test
    void theDeliveryUrlMayBeLeftOutOnlyByAReference() {
        assertThat(parse(withoutUrl(SQS).replace("\"pool\"", "\"targetUrl\":\"\",\"pool\"")).validate().fields()).contains("target.targetUrl");
        assertThat(parse(withoutUrl(SQS)).validate().fields()).containsExactly("target.targetUrl");
        assertThat(parse(withoutUrl("{\"kind\":\"sqs\",\"config\":\"k\"}")).validate().errors()).isEmpty();
        assertThat(parse(withoutUrl("{\"kind\":\"sqs\",\"config\":\"k\"}").replace("\"pool\"", "\"targetUrl\":\"ftp://x\",\"pool\"")).validate().fields())
                .as("a URL that is given is checked").contains("target.targetUrl");
    }

    @Test
    void anExtensionsSettingsArePlainValues() {
        Definition ok = parse(definition("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"a\":\"x\",\"n\":1.5,\"on\":false,\"list\":[\"a\",\"b\"],\"empty\":[]}}", NONE));
        assertThat(ok.validate().errors()).isEmpty();
        assertThat(parse(definition("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"a\":null}}", NONE)).validate().fields())
                .containsExactly("source.settings.a");
        assertThat(parse(definition("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"a\":{\"b\":1}}}", NONE)).validate().fields())
                .containsExactly("source.settings.a");
        assertThat(parse(definition("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"a\":[\"x\",1]}}", NONE)).validate().fields())
                .containsExactly("source.settings.a");
        assertThat(parse(definition("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"1a\":\"x\"}}", NONE)).validate().fields())
                .containsExactly("source.settings.1a");
    }

    @Test
    void secretNamesAreNamesOrStoreAndName() {
        for (String ok : List.of("sftp-password", "files:sftp-password", "a", "a1-b2", "s-3:x", "a".repeat(100))) {
            assertThat(SecretSlots.validSecretName(ok)).as(ok).isTrue();
        }
        for (String bad : List.of("", "Sftp", "sftp_password", "-a", "a-", "a--b", "files:", ":a", "1store:a", "a:b:c", "a".repeat(101),
                "s".repeat(101) + ":a", "a\n")) {
            assertThat(SecretSlots.validSecretName(bad)).as(bad).isFalse();
        }
    }
}
