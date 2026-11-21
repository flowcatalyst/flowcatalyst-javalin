package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static org.assertj.core.api.Assertions.assertThat;

/// The secrets a source names and where (`docs/spec/ingestion.md` §2.8; Go
/// `secrets_test.go`, `secretslots_test.go`).
class SecretSlotsTest {

    private static SecretRef ref(String name) {
        return new SecretRef(name);
    }

    private static final IsoDuration M = IsoDuration.ofSeconds(60);

    @Test
    void everySecretASourceCanNameIsFoundByWalkingTheModel() {
        record Case(String name, Source src, List<String> want) {
        }
        for (Case c : List.of(
                new Case("sftp", new Source.Sftp("h", 22, "/in", "feed", ref("sftp-password"), null, false, null, M), List.of("sftp-password")),
                new Case("s3 key", new Source.S3("eu-west-1", "b", null, M, new Source.AwsCredential("AKIA", ref("s3-secret"))), List.of("s3-secret")),
                new Case("s3 own identity", new Source.S3("eu-west-1", "b", null, M, null), List.of()),
                new Case("sqs key", new Source.Sqs("eu-west-1", "q", new Source.AwsCredential("", ref("sqs-secret"))), List.of("sqs-secret")),
                new Case("sqs own identity", new Source.Sqs("eu-west-1", "q", null), List.of()),
                new Case("rabbitmq", new Source.RabbitMq("amqp://h", "q", "u", ref("mq-password")), List.of("mq-password")),
                new Case("database", new Source.DatabasePoll("jdbc:x", "u", ref("db-password"), "t", null, 1, M), List.of("db-password")),
                new Case("http basic", new Source.Http(new HttpAuth.Basic("u", ref("in-password")), null, null), List.of("in-password")),
                new Case("http bearer", new Source.Http(new HttpAuth.Bearer(ref("in-token")), null, null), List.of("in-token")),
                new Case("http platform token", new Source.Http(new HttpAuth.FlowCatalystToken("acme", null), null, null), List.of()),
                new Case("api none", apiPoll(new ApiAuth.None()), List.of()),
                new Case("api basic", apiPoll(new ApiAuth.Basic("u", ref("api-password"))), List.of("api-password")),
                new Case("api bearer", apiPoll(new ApiAuth.Bearer(ref("api-token"))), List.of("api-token")),
                new Case("api key", apiPoll(new ApiAuth.ApiKey("X-Key", ref("api-key"))), List.of("api-key")),
                new Case("api oauth", apiPoll(new ApiAuth.ClientCredentials("u", "id", ref("oauth-secret"), null, null, "BODY")), List.of("oauth-secret")),
                new Case("api login", apiPoll(new ApiAuth.Login("u", "JSON", "a", "b", "u", ref("login-password"), Map.of(), "$.t", null, M, "H", "")),
                        List.of("login-password")),
                new Case("custom text settings", new Source.Custom("mix", java.util.Map.of(
                        "password", new SettingValue.Text("mix-password"), "retries", new SettingValue.Number(3), "on", new SettingValue.Bool(true),
                        "names", new SettingValue.ListOf(List.of(new SettingValue.Text("a-secret"), new SettingValue.Text("b-secret"))),
                        "empty", new SettingValue.Text(""))), List.of("a-secret", "b-secret", "mix-password")),
                new Case("a reference names none of its own", new Source.Configured(BuiltInKind.SFTP, "", new ConfigRef.Key("k"), List.of()), List.of()))) {
            assertThat(SecretSlots.secretNames(c.src())).as(c.name()).containsExactlyInAnyOrderElementsOf(c.want());
        }
    }

    private static Source.ApiPoll apiPoll(ApiAuth auth) {
        return new Source.ApiPoll("https://x", "GET", List.of(), null, auth, new Results.Records(), null, M, M);
    }

    @Test
    void namesAreReadFromADefinitionAsStored() {
        Definition d = parse(definition("{\"kind\":\"api-poll\",\"url\":\"https://api.example.com/orders\",\"method\":\"GET\","
                + "\"auth\":{\"kind\":\"oauth-client-credentials\",\"tokenUrl\":\"https://idp.example.com/token\",\"clientId\":\"id\",\"clientSecret\":{\"name\":\"oauth-secret\"},\"credentialsIn\":\"BODY\"},"
                + "\"results\":{\"kind\":\"records\"},\"every\":\"PT5M\",\"idleDelay\":\"PT10M\"}", NONE));
        assertThat(SecretSlots.secretNames(d.source())).containsExactly("oauth-secret");
        assertThat(SecretSlots.of(d.source())).containsExactly(new SecretSlots.Slot("auth.clientSecret", "oauth-secret"));
    }

    @Test
    void anExtensionsSecretSlotsAreItsSchemasSecretFields() {
        List<SettingField> fields = SettingField.parse(Json.MAPPER.readTree(
                "[{\"name\":\"clientSecret\",\"type\":\"SECRET\"},{\"name\":\"url\",\"type\":\"URL\"},{\"name\":\"password\",\"type\":\"SECRET\",\"required\":true}]")).orElseThrow();
        assertThat(SecretSlots.customSlots(fields, Map.of("clientSecret", new SettingValue.Text("mix-client-secret"), "url", new SettingValue.Text("https://x"))))
                .containsExactly(new SecretSlots.Slot("clientSecret", "mix-client-secret"), new SecretSlots.Slot("password", ""));
        assertThat(SettingField.parse(Json.MAPPER.readTree("[]"))).isEmpty();
        assertThat(SettingField.parse(Json.MAPPER.readTree("{\"name\":\"x\"}"))).isEmpty();
        assertThat(SettingField.parse(Json.MAPPER.readTree("[{\"name\":5}]"))).as("a wrong type spoils the list").isEmpty();
        assertThat(SettingField.parse(Json.MAPPER.readTree("[{\"NAME\":\"x\",\"Type\":\"TEXT\",\"extra\":1}]")).orElseThrow())
                .extracting(SettingField::name, SettingField::type).containsExactly(org.assertj.core.groups.Tuple.tuple("x", "TEXT"));
    }

    @Test
    void theDerivedNameIsTheKeyAndThePathInKebabCase() {
        for (String[] c : new String[][]{
                {"mix-positions", "clientSecret", "mix-positions-client-secret"},
                {"vendor-feed", "credential", "vendor-feed-credential"},
                {"feed", "credential.secretAccessKey", "feed-credential-secret-access-key"},
                {"feed", "auth.clientSecret", "feed-auth-client-secret"}}) {
            assertThat(SecretSlots.deriveSecretName(c[0], c[1])).isEqualTo(Result.ok(c[2]));
            assertThat(SecretSlots.validSecretName(c[2])).isTrue();
        }
        assertThat(SecretSlots.deriveSecretName("feed", "bad path")).isEqualTo(Result.err(new SecretSlots.NoName.BadPath("feed", "bad path")));
        assertThat(SecretSlots.deriveSecretName("", "password")).isInstanceOf(Result.Err.class);
        String longKey = "a".repeat(100);
        assertThat(SecretSlots.deriveSecretName(longKey, "password"))
                .as("a name past the limit is refused, not cut").isEqualTo(Result.err(new SecretSlots.NoName.InvalidName(longKey + "-password")));
        assertThat(new SecretSlots.NoName.BadPath("feed", "bad path").message()).isEqualTo("no secret name can be made for \"bad path\" of entry \"feed\"");
    }

    @Test
    void theNameThereIsIsKept() {
        JsonNode current = Json.MAPPER.readTree("{\"auth\":{\"clientSecret\":{\"name\":\"mix-client-secret\"}},\"token\":\"old-token\"}");
        assertThat(SecretSlots.secretNameFor(null, current, "mix-positions", "auth.clientSecret")).as("an existing entry keeps its names")
                .isEqualTo(Result.ok("mix-client-secret"));
        assertThat(SecretSlots.secretNameFor(null, current, "mix-positions", "token")).as("an extension's name is plain text").isEqualTo(Result.ok("old-token"));
        assertThat(SecretSlots.secretNameFor(Json.MAPPER.readTree("{\"token\":\"named-by-caller\"}"), current, "mix-positions", "token"))
                .as("the value being written wins").isEqualTo(Result.ok("named-by-caller"));
        assertThat(SecretSlots.secretNameFor(null, null, "mix-positions", "password")).isEqualTo(Result.ok("mix-positions-password"));
    }

    @Test
    void bindingANameWritesAReferenceOrPlainText() {
        JsonNode entry = Json.MAPPER.readTree("{\"url\":\"u\"}");
        JsonNode bound = SecretSlots.bindSecretName(SecretSlots.bindSecretName(entry, "auth.password", "feed-auth-password", false), "token", "feed-token", true);
        assertThat(bound).isEqualTo(Json.MAPPER.readTree("{\"url\":\"u\",\"auth\":{\"password\":{\"name\":\"feed-auth-password\"}},\"token\":\"feed-token\"}"));
        assertThat(entry).as("the entry given is not changed").isEqualTo(Json.MAPPER.readTree("{\"url\":\"u\"}"));
    }

    @Test
    void aPathIsDottedNames() {
        assertThat(SecretSlots.validSecretPath("auth.clientSecret")).isTrue();
        assertThat(SecretSlots.validSecretPath("a1")).isTrue();
        for (String bad : List.of("", "a.", ".a", "a..b", "1a", "a-b", "a b")) {
            assertThat(SecretSlots.validSecretPath(bad)).as(bad).isFalse();
        }
    }
}
