package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.GOOD_TARGET;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.HTTP_BEARER;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.SOURCE_CASES;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.SQS;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parseError;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.withTarget;
import static org.assertj.core.api.Assertions.assertThat;

/// The JSON form of a definition (`docs/spec/ingestion.md` §3): durations,
/// strict reading, what is written back (`wire_test.go`), and the order in
/// which Go's reading meets problems.
class DefinitionCodecTest {

    private static final long S = 1_000_000_000L;

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "PT10S, 10000000000", "PT5M, 300000000000", "PT1H, 3600000000000", "PT1H30M, 5400000000000",
            "P1D, 86400000000000", "P1DT2H, 93600000000000", "PT0.5S, 500000000", "pt30s, 30000000000",
            "PT0.001S, 1000000", "PT0.000000001S, 1",
            // Go's (?i) folds Unicode: the long s reads as an s.
            "PT5ſ, 5000000000",
    })
    void durationsReadAsIso8601(String in, long nanos) {
        assertThat(IsoDuration.parse(in)).isEqualTo(Result.ok(new IsoDuration(nanos)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "P", "PT", "P1DT", "10S", "PT-5S", "PT5", "1H", "PT1.S", "PT5M1H", " PT1S", "PT1H\n", "PT0.1234567891S"})
    void notDurations(String in) {
        assertThat(IsoDuration.parse(in)).isEqualTo(Result.err(new IsoDuration.Invalid.NotADuration(in)));
    }

    @Test
    void aDurationPartTooLargeIsTooLong() {
        assertThat(IsoDuration.parse("P106752D")).isEqualTo(Result.err(new IsoDuration.Invalid.TooLong("P106752D")));
        assertThat(IsoDuration.parse("PT99999999999999999999S")).isEqualTo(Result.err(new IsoDuration.Invalid.TooLong("PT99999999999999999999S")));
        assertThat(IsoDuration.parse("P53375D")).isInstanceOf(Result.Ok.class);
        assertThat(IsoDuration.parse("P53376D")).isInstanceOf(Result.Err.class);
        assertThat(new IsoDuration.Invalid.TooLong("P106752D").message()).isEqualTo("\"P106752D\" is too long");
        assertThat(new IsoDuration.Invalid.NotADuration("x").message()).isEqualTo("\"x\" is not a duration such as PT30S");
    }

    @ParameterizedTest(name = "{1}")
    @CsvSource({
            "0, PT0S", "10000000000, PT10S", "300000000000, PT5M", "3600000000000, PT1H", "93600000000000, PT26H",
            "5430000000000, PT1H30M30S", "1500000000, PT1.5S", "3600250000000, PT1H0.25S",
    })
    void durationsPrintAsJavaDoesAndReadBack(long nanos, String text) {
        assertThat(new IsoDuration(nanos).toString()).isEqualTo(text);
        assertThat(IsoDuration.parse(text)).isEqualTo(Result.ok(new IsoDuration(nanos)));
    }

    @Test
    void aDurationIsAStringOnTheWire() {
        String sftp = "{\"kind\":\"sftp\",\"host\":\"h\",\"port\":22,\"directory\":\"/in\",\"username\":\"u\",\"credential\":{\"name\":\"pw\"},\"every\":%s}";
        assertThat(((Source.Sftp) parse(definition(sftp.formatted("\"PT90S\""), NONE)).source()).every()).isEqualTo(new IsoDuration(90 * S));
        assertThat(parseError(definition(sftp.formatted("30"), NONE))).isEqualTo("source sftp: a duration is a string such as PT30S");
        assertThat(parseError(definition(sftp.formatted("null"), NONE))).isEqualTo("source sftp: \"\" is not a duration such as PT30S");
        assertThat(parse(definition(sftp.formatted("\"PT1M\""), NONE)).toJsonText()).contains("\"every\":\"PT1M\"");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "top level|{\"name\":\"x\",\"bogus\":1,\"source\":" + SQS + ",\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|json: unknown field \"bogus\"",
            "in a source|{\"name\":\"x\",\"source\":{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"o\",\"bogus\":1},\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|source sqs: json: unknown field \"bogus\"",
            "in a split|{\"name\":\"x\",\"source\":" + SQS + ",\"split\":{\"kind\":\"csv\",\"header\":true,\"bogus\":1},\"target\":" + GOOD_TARGET + "}|split csv: json: unknown field \"bogus\"",
            "in the target|{\"name\":\"x\",\"source\":" + SQS + ",\"split\":{\"kind\":\"none\"},\"target\":{\"code\":\"a:b:c:d\",\"bogus\":1}}|json: unknown field \"bogus\"",
            "in nested auth|{\"name\":\"x\",\"source\":{\"kind\":\"http\",\"auth\":{\"kind\":\"bearer\",\"token\":{\"name\":\"t\",\"bogus\":1}}},\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|source http: auth bearer: json: unknown field \"bogus\"",
            "in a union inside a source|{\"name\":\"x\",\"source\":{\"kind\":\"http\",\"auth\":{\"kind\":\"bearer\",\"token\":{\"name\":\"t\"},\"bogus\":1}},\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|source http: auth bearer: json: unknown field \"bogus\"",
            "unknown source kind|{\"name\":\"x\",\"source\":{\"kind\":\"ftp\"},\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|source kind \"ftp\" is not known",
            "source without kind|{\"name\":\"x\",\"source\":{\"region\":\"eu-west-1\"},\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|source needs a kind",
            "source not an object|{\"name\":\"x\",\"source\":5,\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|source must be an object with a kind",
            "unknown split kind|{\"name\":\"x\",\"source\":" + SQS + ",\"split\":{\"kind\":\"yaml\"},\"target\":" + GOOD_TARGET + "}|split kind \"yaml\" is not known",
            "http auth null|{\"name\":\"x\",\"source\":{\"kind\":\"http\",\"auth\":null},\"split\":{\"kind\":\"none\"},\"target\":" + GOOD_TARGET + "}|source http: auth must be an object with a kind",
    })
    void unknownFieldsAndKindsAreRefusedEverywhere(String name, String doc, String message) {
        assertThat(parseError(doc)).isEqualTo(message);
    }

    @Test
    void trailingDataIsRefused() {
        assertThat(Definition.parse("{\"name\":\"x\"} {\"name\":\"y\"}")).isInstanceOf(Result.Err.class);
        assertThat(Definition.parse("{\"name\":\"x\"}   ")).isInstanceOf(Result.Ok.class);
        assertThat(Definition.parse("")).isInstanceOf(Result.Err.class);
        assertThat(Definition.parse("[]")).isInstanceOf(Result.Err.class);
    }

    @Test
    void aWrongTypeIsRefusedButNullIsNotGiven() {
        assertThat(Definition.parse(definition(SQS, NONE).replace("\"batchSize\":100", "\"batchSize\":1.5"))).isInstanceOf(Result.Err.class);
        assertThat(Definition.parse(definition(SQS, NONE).replace("\"batchSize\":100", "\"batchSize\":1e2"))).isInstanceOf(Result.Err.class);
        assertThat(Definition.parse(definition(SQS, NONE).replace("\"batchSize\":100", "\"batchSize\":\"100\""))).isInstanceOf(Result.Err.class);
        assertThat(Definition.parse(definition(SQS, NONE).replace("\"pool\":\"orders\"", "\"pool\":7"))).isInstanceOf(Result.Err.class);
        Definition nulls = parse(definition(SQS, NONE).replace("\"pool\":\"orders\"", "\"pool\":null").replace("\"batchSize\":100", "\"batchSize\":null"));
        assertThat(nulls.target().pool()).isEmpty();
        assertThat(nulls.target().batchSize()).isZero();
        // A number Go reads as an int but no field range takes is read, and refused by validation.
        assertThat(parse(definition(SQS, NONE).replace("\"batchSize\":100", "\"batchSize\":3000000000")).target().batchSize()).isEqualTo(3_000_000_000L);
    }

    @Test
    void aFieldMatchesExactlyElseIgnoringCase() {
        Definition d = parse("{\"NAME\":\"x\",\"Source\":{\"kind\":\"sqs\",\"REGION\":\"eu-west-1\",\"Queue\":\"o\"},\"split\":{\"kind\":\"none\"},\"TARGET\":" + GOOD_TARGET + "}");
        assertThat(d.name()).isEqualTo("x");
        assertThat(d.source()).isEqualTo(new Source.Sqs("eu-west-1", "o", null));
        // A union's own "kind" is matched exactly: "Kind" is a field it does not have.
        assertThat(parseError(definition("{\"Kind\":\"sqs\",\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"o\"}", NONE)))
                .isEqualTo("source sqs: json: unknown field \"Kind\"");
    }

    @Test
    void aUnionReadsItsFieldsInKeyOrder() {
        // Go writes a union's other fields back as a map, which sorts them: "Region" (capital first)
        // is read before "region", so "region" wins whatever the order written.
        Definition d = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"o\",\"Region\":\"eu-west-2\"}", NONE));
        assertThat(((Source.Sqs) d.source()).region()).isEqualTo("eu-west-1");
        // ...and of two unknown fields, the first in key order is reported.
        assertThat(parseError(definition("{\"kind\":\"sqs\",\"zzz\":1,\"aaa\":1,\"region\":\"eu-west-1\",\"queue\":\"o\"}", NONE)))
                .isEqualTo("source sqs: json: unknown field \"aaa\"");
    }

    @Test
    void aDurationThatDoesNotReadEndsTheReadingFirst() {
        // An unknown field is remembered and the reading goes on; a duration's own error ends it.
        assertThat(parseError(definition("{\"kind\":\"sftp\",\"aaa\":1,\"every\":5}", NONE)))
                .isEqualTo("source sftp: a duration is a string such as PT30S");
        // A definition's own fields are read before its source: a target problem is the one reported.
        assertThat(parseError("{\"source\":{\"kind\":\"ftp\"},\"split\":{\"kind\":\"none\"},\"target\":{\"bogus\":1}}"))
                .isEqualTo("json: unknown field \"bogus\"");
    }

    @Test
    void nullIsTheEmptyDefinition() {
        Definition d = parse("null");
        assertThat(d).isEqualTo(new Definition("", false, null, null, Target.empty()));
        assertThat(d.toJsonText()).isEqualTo("{\"name\":\"\",\"keepFailedPayloads\":false,\"source\":null,\"split\":null,\"target\":{\"code\":\"\",\"batchSize\":0}}");
        Definition explicit = parse("{\"name\":\"x\",\"source\":null,\"split\":null,\"target\":null}");
        assertThat(explicit.source()).isNull();
        assertThat(explicit.split()).isNull();
    }

    @Test
    void everySourceCaseRoundTrips() {
        for (var c : SOURCE_CASES) {
            Definition d = c.definition();
            Definition back = parse(d.toJsonText());
            assertThat(back.sameAs(d)).as(c.name()).isTrue();
            assertThat(back).as(c.name()).isEqualTo(d);
        }
    }

    @Test
    void whatIsWrittenIsGosFormField() {
        // Field order is Go's struct order; optional settings absent are left out; numbers are Go's.
        Definition d = parse(definition("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"b\":1.0,\"a\":\"<x>&\",\"c\":1e21}}", NONE));
        assertThat(d.toJsonText()).isEqualTo("{\"name\":\"Orders\",\"keepFailedPayloads\":false,"
                + "\"source\":{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"a\":\"\\u003cx\\u003e\\u0026\",\"b\":1,\"c\":1e+21}},"
                + "\"split\":{\"kind\":\"none\"},"
                + "\"target\":{\"code\":\"acme:orders:order:received\",\"targetUrl\":\"https://hooks.example.com/orders\",\"pool\":\"orders\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}}");
        Definition sftp = parse(definition("{\"kind\":\"sftp\",\"every\":\"P1D\",\"include\":null,\"knownHosts\":\"\",\"acceptAnyHostKey\":false}", NONE));
        assertThat(GoJson.write(DefinitionCodec.encode(sftp.source()))).isEqualTo(
                "{\"kind\":\"sftp\",\"host\":\"\",\"port\":0,\"directory\":\"\",\"username\":\"\",\"credential\":{\"name\":\"\"},\"knownHosts\":\"\",\"every\":\"PT24H\"}");
    }

    @Test
    void sameAsComparesWhatTheDefinitionsSay() {
        Definition a = parse(definition(SQS, NONE));
        assertThat(a.sameAs(parse(definition(SQS, NONE)))).isTrue();
        assertThat(a.sameAs(parse(definition(SQS, "{\"kind\":\"csv\",\"header\":false}")))).isFalse();
        assertThat(a.sameAs(parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-2\",\"queue\":\"orders\"}", NONE)))).isFalse();
        // The written forms compare, not the order a definition was written in.
        assertThat(a.sameAs(parse(definition("{\"queue\":\"orders\",\"kind\":\"sqs\",\"region\":\"eu-west-1\"}", NONE)))).isTrue();
    }

    @Test
    void anHttpAcceptIsReadStrictly() {
        assertThat(Definition.parse(definition(HTTP_BEARER + ",\"accept\":{\"contentType\":[\"a/b\"]}}", NONE))).isInstanceOf(Result.Err.class);
        assertThat(Definition.parse(withTarget(HTTP_BEARER + "}", NONE, GOOD_TARGET.replace("{\"code\"", "{\"dataOnlyy\":true,\"code\"")))).isInstanceOf(Result.Err.class);
    }

    @Test
    void theClosedSetsReadTheirWireNames() {
        for (Target.Kind k : Target.Kind.values()) assertThat(Target.Kind.fromWire(k.name())).contains(k);
        for (Target.Mode m : Target.Mode.values()) assertThat(Target.Mode.fromWire(m.name())).contains(m);
        for (Source.Accept.Body b : Source.Accept.Body.values()) assertThat(Source.Accept.Body.fromWire(b.name())).contains(b);
        for (Track.Watermark.Type t : Track.Watermark.Type.values()) assertThat(Track.Watermark.Type.fromWire(t.name())).contains(t);
        for (Source.ApiPoll.Method m : Source.ApiPoll.Method.values()) assertThat(Source.ApiPoll.Method.fromWire(m.name())).contains(m);
        for (ApiAuth.Login.Format f : ApiAuth.Login.Format.values()) assertThat(ApiAuth.Login.Format.fromWire(f.name())).contains(f);
        for (var c : ApiAuth.ClientCredentials.CredentialsIn.values()) assertThat(ApiAuth.ClientCredentials.CredentialsIn.fromWire(c.name())).contains(c);
        for (BuiltInKind k : BuiltInKind.values()) assertThat(BuiltInKind.fromWire(k.wire())).contains(k);
        assertThat(Target.Kind.fromWire("event")).isEmpty();
        assertThat(BuiltInKind.fromWire("mix")).isEmpty();
        assertThat(BuiltInKind.names()).containsExactly("http", "sftp", "s3", "sqs", "rabbitmq", "database-poll", "api-poll", "custom");
        // Every member is written with its wire name and read back as itself, through a definition.
        for (Target.Mode m : Target.Mode.values()) {
            Definition d = parse(definition(SQS, NONE).replace("IMMEDIATE", m.name()));
            assertThat(parse(d.toJsonText()).target().mode()).isEqualTo(m.name());
            assertThat(d.validate().errors()).isEmpty();
        }
        Map<String, String> unionKinds = Map.of("none", NONE, "csv", "{\"kind\":\"csv\",\"header\":true}",
                "json", "{\"kind\":\"json\",\"arrayPath\":\"$\"}", "xml", "{\"kind\":\"xml\",\"element\":\"e\"}");
        unionKinds.forEach((kind, split) -> assertThat(parse(parse(definition(SQS, split)).toJsonText()).split().wireKind()).isEqualTo(kind));
        assertThat(List.of(new Split.None(), new Split.Csv(true), new Split.Json("$"), new Split.Xml("e")))
                .extracting(Split::wireKind).containsExactly("none", "csv", "json", "xml");
    }
}
