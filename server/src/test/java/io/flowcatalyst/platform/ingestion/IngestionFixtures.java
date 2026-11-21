package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;

import java.util.List;

import static org.assertj.core.api.Assertions.fail;

/// The definitions the ingestion tests share: the Go tests' source cases
/// (`validate_test.go`'s `sourceCases`, case for case), each a valid source and
/// the edits that break it at one field.
final class IngestionFixtures {

    private IngestionFixtures() {
    }

    static final String GOOD_TARGET =
            "{\"code\":\"acme:orders:order:received\",\"targetUrl\":\"https://hooks.example.com/orders\",\"pool\":\"orders\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}";

    static final String SQS = "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders\"}";
    static final String NONE = "{\"kind\":\"none\"}";
    static final String HTTP_BEARER = "{\"kind\":\"http\",\"auth\":{\"kind\":\"bearer\",\"token\":{\"name\":\"orders-token\"}}";

    /// The JSON of a definition around a source and a split.
    static String definition(String source, String split) {
        return "{\"name\":\"Orders\",\"source\":" + source + ",\"split\":" + split + ",\"target\":" + GOOD_TARGET + "}";
    }

    static String withTarget(String source, String split, String target) {
        return "{\"name\":\"Orders\",\"source\":" + source + ",\"split\":" + split + ",\"target\":" + target + "}";
    }

    /// A definition around a source whose target gives no delivery URL (a config entry would).
    static String withoutUrl(String source) {
        return "{\"name\":\"Orders\",\"source\":" + source
                + ",\"split\":{\"kind\":\"none\"},\"target\":{\"code\":\"acme:orders:order:received\",\"pool\":\"orders\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}}";
    }

    static Definition parse(String doc) {
        return switch (Definition.parse(doc)) {
            case Result.Ok<Definition, Definition.ParseError>(Definition d) -> d;
            case Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) -> fail("%s: %s", why.message(), doc);
        };
    }

    static String parseError(String doc) {
        return switch (Definition.parse(doc)) {
            case Result.Ok<Definition, Definition.ParseError> ok -> fail("parsed: %s", doc);
            case Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) -> why.message();
        };
    }

    /// Whether two JSON texts hold the same value, whatever their key order.
    static boolean sameJson(String a, String b) {
        return io.flowcatalyst.platform.shared.json.Json.MAPPER.readTree(a).equals(io.flowcatalyst.platform.shared.json.Json.MAPPER.readTree(b));
    }

    static Definition sqsDef(String name, String queue) {
        Definition d = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"" + queue + "\"}", NONE));
        return new Definition(name, d.keepFailedPayloads(), d.source(), d.split(), d.target());
    }

    record Bad(String from, String to, String field) {
    }

    record SourceCase(String name, String source, String split, List<Bad> bad) {
        Definition definition() {
            return parse(IngestionFixtures.definition(source, split));
        }
    }

    static Bad bad(String from, String to, String field) {
        return new Bad(from, to, field);
    }

    static SourceCase sourceCase(String name) {
        return SOURCE_CASES.stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }

    static final List<SourceCase> SOURCE_CASES = List.of(
            new SourceCase("http bearer",
                    "{\"kind\":\"http\",\"auth\":{\"kind\":\"bearer\",\"token\":{\"name\":\"orders-token\"}},\"rateLimit\":{\"requests\":100,\"per\":\"PT1S\"}}",
                    "{\"kind\":\"json\",\"arrayPath\":\"$\"}",
                    List.of(
                            bad("\"orders-token\"", "\"Orders Token\"", "source.auth.token.name"),
                            bad("\"requests\":100", "\"requests\":0", "source.rateLimit.requests"),
                            bad("\"PT1S\"", "\"PT0.0001S\"", "source.rateLimit.per"),
                            bad("\"requests\":100,\"per\":\"PT1S\"", "\"requests\":1000000,\"per\":\"PT0.1S\"", "source.rateLimit"))),
            new SourceCase("http basic",
                    "{\"kind\":\"http\",\"auth\":{\"kind\":\"basic\",\"username\":\"feed\",\"password\":{\"name\":\"feed-password\"}}}",
                    "{\"kind\":\"none\"}",
                    List.of(
                            bad("\"feed\"", "\"fe:ed\"", "source.auth.username"),
                            bad("\"name\":\"feed-password\"", "\"name\":\"\"", "source.auth.password"))),
            new SourceCase("http flowcatalyst token",
                    "{\"kind\":\"http\",\"auth\":{\"kind\":\"flowcatalyst-token\",\"application\":\"orders\",\"principalId\":\"prn_0ABC123\"}}",
                    "{\"kind\":\"none\"}",
                    List.of(
                            bad("\"orders\"", "\"or:ders\"", "source.auth.application"),
                            bad("prn_0ABC123", "sac_0ABC123", "source.auth.principalId"))),
            new SourceCase("sftp",
                    "{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in/orders\",\"username\":\"feed\",\"credential\":{\"name\":\"sftp-password\"},\"include\":\"*.csv\",\"every\":\"PT5M\"}",
                    "{\"kind\":\"csv\",\"header\":true}",
                    List.of(
                            bad("sftp.example.com", "sftp example", "source.host"),
                            bad("\"port\":22", "\"port\":70000", "source.port"),
                            bad("/in/orders", "/in/../orders?", "source.directory"),
                            bad("\"username\":\"feed\"", "\"username\":\"\"", "source.username"),
                            bad("sftp-password", "SFTP_PASSWORD", "source.credential.name"),
                            bad("\"PT5M\"", "\"PT0S\"", "source.every"),
                            bad("\"PT5M\"", "\"P2D\"", "source.every"))),
            new SourceCase("s3",
                    "{\"kind\":\"s3\",\"region\":\"eu-west-1\",\"bucket\":\"acme-orders\",\"prefix\":\"incoming/orders/\",\"every\":\"PT1M\",\"credential\":{\"accessKeyId\":\"AKIA1234\",\"secretAccessKey\":{\"name\":\"aws-secret\"}}}",
                    "{\"kind\":\"xml\",\"element\":\"order\"}",
                    List.of(
                            bad("eu-west-1", "europe", "source.region"),
                            bad("acme-orders", "Acme_Orders", "source.bucket"),
                            bad("incoming/orders/", "incoming/orders", "source.prefix"),
                            bad("AKIA1234", "no", "source.credential.accessKeyId"),
                            bad("\"name\":\"aws-secret\"", "\"name\":\"\"", "source.credential.secretAccessKey"))),
            new SourceCase("sqs by runtime identity",
                    "{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders.fifo\"}",
                    "{\"kind\":\"none\"}",
                    List.of(
                            bad("orders.fifo", "https://sqs.eu-west-1.amazonaws.com/1/orders", "source.queue"),
                            bad("eu-west-1", "eu", "source.region"))),
            new SourceCase("rabbitmq",
                    "{\"kind\":\"rabbitmq\",\"uri\":\"amqps://mq.example.com\",\"queue\":\"orders\",\"username\":\"feed\",\"password\":{\"name\":\"mq-password\"}}",
                    "{\"kind\":\"none\"}",
                    List.of(
                            bad("amqps://mq.example.com", "amqps://feed:pw@mq.example.com", "source.uri"),
                            bad("amqps://mq.example.com", "http://mq.example.com", "source.uri"),
                            bad("\"queue\":\"orders\"", "\"queue\":\"\"", "source.queue"),
                            bad("mq-password", "files:", "source.password.name"))),
            new SourceCase("database poll watermark",
                    "{\"kind\":\"database-poll\",\"jdbcUrl\":\"jdbc:postgresql://db/orders\",\"username\":\"reader\",\"password\":{\"name\":\"db-password\"},\"table\":\"public.orders\",\"track\":{\"kind\":\"watermark\",\"column\":\"updated_at\",\"type\":\"TIMESTAMP\"},\"maxRows\":500,\"every\":\"PT30S\"}",
                    "{\"kind\":\"none\"}",
                    List.of(
                            bad("jdbc:postgresql", "postgresql", "source.jdbcUrl"),
                            bad("public.orders", "public.orders; drop", "source.table"),
                            bad("updated_at", "updated at", "source.track.column"),
                            bad("TIMESTAMP", "DATE", "source.track.type"),
                            bad("\"maxRows\":500", "\"maxRows\":10001", "source.maxRows"))),
            new SourceCase("database poll status",
                    "{\"kind\":\"database-poll\",\"jdbcUrl\":\"jdbc:postgresql://db/orders\",\"username\":\"reader\",\"password\":{\"name\":\"db-password\"},\"table\":\"orders\",\"track\":{\"kind\":\"status\",\"column\":\"sent\",\"keyColumn\":\"id\",\"pending\":\"0\",\"processed\":\"1\"},\"maxRows\":500,\"every\":\"PT30S\"}",
                    "{\"kind\":\"none\"}",
                    List.of(
                            bad("\"processed\":\"1\"", "\"processed\":\"0\"", "source.track.processed"),
                            bad("\"keyColumn\":\"id\"", "\"keyColumn\":\"i d\"", "source.track.keyColumn"),
                            bad("\"pending\":\"0\"", "\"pending\":\"\"", "source.track.pending"))),
            new SourceCase("api poll with login and cursor",
                    "{\"kind\":\"api-poll\",\"url\":\"https://api.example.com/v1/orders?limit=100\",\"method\":\"GET\",\"headers\":[{\"name\":\"X-Tenant\",\"value\":\"acme\"}],\"auth\":{\"kind\":\"login\",\"url\":\"https://api.example.com/login\",\"format\":\"JSON\",\"usernameField\":\"user\",\"passwordField\":\"pass\",\"username\":\"feed\",\"password\":{\"name\":\"api-password\"},\"tokenPath\":\"$.token\",\"lifetime\":\"PT1H\",\"header\":\"Authorization\",\"prefix\":\"Bearer \"},\"results\":{\"kind\":\"json-path\",\"path\":\"$.items\"},\"cursor\":{\"from\":\"$.items[-1].updatedAt\",\"param\":\"since\"},\"every\":\"PT10S\",\"idleDelay\":\"PT1M\"}",
                    "{\"kind\":\"json\",\"arrayPath\":\"$.items\"}",
                    List.of(
                            bad("https://api.example.com/v1/orders?limit=100", "ftp://api.example.com/v1", "source.url"),
                            bad("https://api.example.com/v1/orders?limit=100", "https://u:p@api.example.com/v1", "source.url"),
                            bad("https://api.example.com/v1/orders?limit=100", "https://api.example.com/a/../b", "source.url"),
                            bad("\"method\":\"GET\"", "\"method\":\"PUT\"", "source.method"),
                            bad("\"name\":\"X-Tenant\"", "\"name\":\"Authorization\"", "source.headers.0.name"),
                            bad("\"value\":\"acme\"", "\"value\":\"a\\nb\"", "source.headers.0.value"),
                            bad("\"format\":\"JSON\"", "\"format\":\"XML\"", "source.auth.format"),
                            bad("\"tokenPath\":\"$.token\"", "\"tokenPath\":\"token\"", "source.auth.tokenPath"),
                            bad("\"lifetime\":\"PT1H\"", "\"lifetime\":\"PT1S\"", "source.auth.lifetime"),
                            bad("\"path\":\"$.items\"", "\"path\":\"items\"", "source.results.path"),
                            bad("\"param\":\"since\"", "\"param\":\"a b\"", "source.cursor.param"),
                            bad("\"idleDelay\":\"PT1M\"", "\"idleDelay\":\"P3D\"", "source.idleDelay"))),
            new SourceCase("api poll with oauth and header results",
                    "{\"kind\":\"api-poll\",\"url\":\"https://api.example.com/orders\",\"method\":\"POST\",\"body\":\"{\\\"all\\\":true}\",\"auth\":{\"kind\":\"oauth-client-credentials\",\"tokenUrl\":\"https://auth.example.com/token\",\"clientId\":\"fc\",\"clientSecret\":{\"name\":\"oauth-secret\"},\"credentialsIn\":\"BASIC_HEADER\"},\"results\":{\"kind\":\"header\",\"name\":\"X-More\",\"equals\":\"yes\"},\"every\":\"PT10S\",\"idleDelay\":\"PT1M\"}",
                    "{\"kind\":\"none\"}",
                    List.of(
                            bad("\"method\":\"POST\"", "\"method\":\"GET\"", "source.body"),
                            bad("\"credentialsIn\":\"BASIC_HEADER\"", "\"credentialsIn\":\"QUERY\"", "source.auth.credentialsIn"),
                            bad("\"tokenUrl\":\"https://auth.example.com/token\"", "\"tokenUrl\":\"auth\"", "source.auth.tokenUrl"),
                            bad("\"name\":\"X-More\"", "\"name\":\"X More\"", "source.results.name"))),
            new SourceCase("api poll with api key and records",
                    "{\"kind\":\"api-poll\",\"url\":\"https://api.example.com/orders\",\"method\":\"GET\",\"auth\":{\"kind\":\"api-key\",\"header\":\"X-Api-Key\",\"value\":{\"name\":\"api-key\"}},\"results\":{\"kind\":\"records\"},\"every\":\"PT10S\",\"idleDelay\":\"PT1M\"}",
                    "{\"kind\":\"json\",\"arrayPath\":\"$\"}",
                    List.of(
                            bad("\"header\":\"X-Api-Key\"", "\"header\":\"X Api Key\"", "source.auth.header"),
                            bad("\"name\":\"api-key\"", "\"name\":\"Api Key\"", "source.auth.value.name"))),
            new SourceCase("custom kind",
                    "{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"apiUrl\":\"https://api.mix.example\",\"every\":\"PT1M\",\"registrations\":[\"ab 12\",\"cd-34\"],\"enabled\":true,\"password\":\"mix-password\"}}",
                    "{\"kind\":\"json\",\"arrayPath\":\"$\"}",
                    List.of(
                            bad("\"type\":\"mix\"", "\"type\":\"Mix\"", "source.type"),
                            bad("\"type\":\"mix\"", "\"type\":\"http\"", "source.type"),
                            bad("\"enabled\":true", "\"enabled\":{\"a\":1}", "source.settings.enabled"),
                            bad("\"enabled\":true", "\"kind\":\"x\"", "source.settings.kind"),
                            bad("\"registrations\":[\"ab 12\",\"cd-34\"]", "\"registrations\":[1]", "source.settings.registrations"))),
            new SourceCase("custom camel-route",
                    "{\"kind\":\"custom\",\"type\":\"camel-route\",\"settings\":{\"yaml\":\"from:\\n  uri: timer:tick\\n  steps:\\n    - log: hi\\n\"}}",
                    "{\"kind\":\"none\"}",
                    List.of()));
}
