package io.flowcatalyst.platform.ingestion;

import org.junit.jupiter.api.Test;

import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static org.assertj.core.api.Assertions.assertThat;

/// What a save does with the runtime's identity and with secrets
/// (`docs/spec/ingestion.md` §2.9; the facts Go's `CheckAuthor` asks for,
/// `hardening_test.go`).
class SecretSteeringTest {

    private static final IsoDuration M = IsoDuration.ofSeconds(60);

    private static Definition sftpAt(String host, String secret) {
        return parse(definition("{\"kind\":\"sftp\",\"host\":\"" + host + "\",\"port\":22,\"directory\":\"/in\",\"username\":\"u\",\"credential\":{\"name\":\""
                + secret + "\"},\"every\":\"PT5M\"}", NONE));
    }

    private static Definition custom(String type, String settings) {
        return parse(definition("{\"kind\":\"custom\",\"type\":\"" + type + "\",\"settings\":" + settings + "}", NONE));
    }

    @Test
    void anSqsOrS3SourceWithoutACredentialUsesTheRuntimesIdentity() {
        assertThat(SecretSteering.usesRuntimeIdentity(new Source.Sqs("eu-west-1", "q", null))).isTrue();
        assertThat(SecretSteering.usesRuntimeIdentity(new Source.S3("eu-west-1", "b", null, M, null))).isTrue();
        assertThat(SecretSteering.usesRuntimeIdentity(new Source.S3("eu-west-1", "b", null, M,
                new Source.AwsCredential("AKIA1234", new SecretRef("k"))))).isFalse();
        assertThat(SecretSteering.usesRuntimeIdentity(new Source.Sqs("eu-west-1", "q",
                new Source.AwsCredential("AKIA1234", new SecretRef("k"))))).isFalse();
        assertThat(SecretSteering.usesRuntimeIdentity(sftpAt("h", "pw").source())).isFalse();
    }

    @Test
    void anSftpSourceNamesItsHostKeyOrAcceptsAnyWithAWarningForNeither() {
        String base = "{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"u\",\"credential\":{\"name\":\"pw\"},\"every\":\"PT5M\"%s}";
        Definition neither = parse(definition(base.formatted(""), NONE));
        Definition keyed = parse(definition(base.formatted(",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\""), NONE));
        Definition anyKey = parse(definition(base.formatted(",\"acceptAnyHostKey\":true"), NONE));
        assertThat(neither.validate().errors()).isEmpty();
        assertThat(neither.warnings()).singleElement().asString().contains("source.knownHosts");
        assertThat(keyed.warnings()).isEmpty();
        assertThat(anyKey.warnings()).isEmpty();
        assertThat(parse(definition(base.formatted(",\"knownHosts\":\"h k\",\"acceptAnyHostKey\":true"), NONE)).validate().fields())
                .containsExactly("source.acceptAnyHostKey");
        assertThat(SecretSteering.acceptsAnyHostKey(anyKey.source())).isTrue();
        assertThat(SecretSteering.acceptsAnyHostKey(keyed.source())).isFalse();
        assertThat(SecretSteering.acceptsAnyHostKey(custom("mix", "{\"acceptAnyHostKey\":true}").source())).isFalse();
    }

    @Test
    void anAddressOrANameChangeSteersSecretsAndSupplyingThemDoesNot() {
        Definition live = sftpAt("sftp.example.com", "pw");
        assertThat(SecretSteering.steersSecrets(live, live)).isFalse();
        assertThat(SecretSteering.steersSecrets(live, sftpAt("other.example.net", "pw"))).as("another host").isTrue();
        assertThat(SecretSteering.steersSecrets(live, sftpAt("sftp.example.com", "feed-credential"))).as("another name").isTrue();
        assertThat(SecretSteering.steersSecretsExcept(live, sftpAt("sftp.example.com", "feed-credential"), List.of("feed-credential")))
                .as("a new name with its value is the author's own").isFalse();
        assertThat(SecretSteering.steersSecretsExcept(live, sftpAt("sftp.example.com", "feed-credential"), List.of("another"))).isTrue();
        assertThat(SecretSteering.steersSecretsExcept(live, sftpAt("other.example.net", "pw"), List.of("pw")))
                .as("an address change with every secret re-supplied").isFalse();
        Definition renamed = new Definition("Renamed", false, live.source(), live.split(), live.target());
        assertThat(SecretSteering.steersSecrets(live, renamed)).as("a name is not where a secret goes").isFalse();
        Definition noSecrets = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q\"}", NONE));
        assertThat(SecretSteering.steersSecrets(live, noSecrets)).as("naming no secret steers none").isFalse();
        Definition rabbit = parse(definition("{\"kind\":\"rabbitmq\",\"uri\":\"amqps://mq.example.com\",\"queue\":\"q\",\"username\":\"u\",\"password\":{\"name\":\"pw\"}}", NONE));
        assertThat(SecretSteering.steersSecrets(live, rabbit)).as("another kind").isTrue();
    }

    @Test
    void anExtensionsSettingsAllCount() {
        Definition a = custom("mix", "{\"account\":\"acme\",\"password\":\"mix-password\"}");
        Definition b = custom("mix", "{\"account\":\"other\",\"password\":\"mix-password\"}");
        assertThat(SecretSteering.steersSecrets(a, a)).isFalse();
        assertThat(SecretSteering.steersSecrets(a, b)).isTrue();
        assertThat(SecretSteering.steersSecrets(a, custom("webiq", "{\"account\":\"acme\",\"password\":\"mix-password\"}"))).as("another kind").isTrue();

        Definition old = custom("mix", "{\"account\":\"acme\",\"token\":\"old-token\"}");
        Definition fresh = custom("mix", "{\"account\":\"acme\",\"token\":\"new-token\"}");
        assertThat(SecretSteering.steersSecretsExcept(old, fresh, List.of())).isTrue();
        assertThat(SecretSteering.steersSecretsExcept(old, fresh, List.of("new-token"))).as("only the supplied secret's name changed").isFalse();
        assertThat(SecretSteering.steersSecretsExcept(old, custom("mix", "{\"account\":\"other\",\"token\":\"new-token\"}"), List.of("new-token")))
                .as("another account is another setting").isTrue();
        Definition listed = custom("mix", "{\"names\":[\"a\",\"b\"]}");
        assertThat(SecretSteering.steersSecretsExcept(listed, custom("mix", "{\"names\":[\"a\",\"b\",\"c\"]}"), List.of("c")))
                .as("a supplied item of a list is the author's own").isFalse();
    }
}
