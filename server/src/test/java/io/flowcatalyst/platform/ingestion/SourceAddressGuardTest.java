package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static org.assertj.core.api.Assertions.assertThat;

/// The outbound guard on source addresses (`docs/spec/ingestion.md` §4.3,
/// owner ruling R4b), a security control: the Go tests' cases
/// (`hardening_test.go`) with each refusal's reason. [IngestionGoVectorsTest]
/// holds 131 hosts and every URL form to Go's answers besides.
class SourceAddressGuardTest {

    private static String refusal(String host) {
        return switch (SourceAddressGuard.checkSourceHost(host)) {
            case Result.Ok<String, SourceAddressGuard.Refusal> ok -> null;
            case Result.Err<String, SourceAddressGuard.Refusal>(SourceAddressGuard.Refusal why) -> why.reason();
        };
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', value = {
            // loopback and the runtime's own name
            "127.0.0.1|127.0.0.1 is a loopback address",
            "127.1.2.3|127.1.2.3 is a loopback address",
            "::1|::1 is a loopback address",
            "[::1]|::1 is a loopback address",
            "::ffff:127.0.0.1|127.0.0.1 is a loopback address",
            "::1%eth0|::1%eth0 is a loopback address",
            "localhost|localhost is the runtime's own machine",
            "LOCALHOST|localhost is the runtime's own machine",
            "db.localhost|db.localhost is the runtime's own machine",
            "localhost.|localhost is the runtime's own machine",
            // link-local, where the cloud metadata services live
            "169.254.169.254|169.254.169.254 is a link-local address",
            "169.254.170.2|169.254.170.2 is a link-local address",
            "::ffff:169.254.169.254|169.254.169.254 is a link-local address",
            "fe80::1|fe80::1 is a link-local address",
            "fe80::1%eth0|fe80::1%eth0 is a link-local address",
            "[fe80::1]|fe80::1 is a link-local address",
            // unspecified and multicast
            "0.0.0.0|0.0.0.0 is the unspecified address",
            "::|:: is the unspecified address",
            "224.0.0.1|224.0.0.1 is a multicast address",
            "ff02::1|ff02::1 is a multicast address",
            // metadata addresses outside link-local, and metadata names
            "fd00:ec2::254|fd00:ec2::254 is a cloud metadata address",
            "100.100.100.200|100.100.100.200 is a cloud metadata address",
            "::ffff:100.100.100.200|::ffff:100.100.100.200 is a cloud metadata address",
            "metadata.google.internal|metadata.google.internal is a cloud metadata service",
            "metadata|metadata is a cloud metadata service",
            "Metadata.Google.Internal.|metadata.google.internal is a cloud metadata service",
            "instance-data|instance-data is a cloud metadata service",
            "metadata.goog|metadata.goog is a cloud metadata service",
            "metadata.azure.internal|metadata.azure.internal is a cloud metadata service",
            // a host written as numbers only, which some resolvers read as an address
            "2130706433|2130706433 is a number, not a host name or a plain IP address",
            "0x7f000001|0x7f000001 is a number, not a host name or a plain IP address",
            "0x7f.1|0x7f.1 is a number, not a host name or a plain IP address",
            "127.1|127.1 is a number, not a host name or a plain IP address",
            "017700000001|017700000001 is a number, not a host name or a plain IP address",
            "010.1.1.1|010.1.1.1 is a number, not a host name or a plain IP address",
            // nothing given
            "''|must name a host",
            "'  '|must name a host",
            "[]|must name a host",
    })
    void refused(String host, String reason) {
        assertThat(refusal(host)).isEqualTo(reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.1.2.3", "192.168.1.20", "172.16.0.9", "fd12:3456::1", "100.64.0.1", "sftp.example.com",
            "db-1.internal", "orders.corp", "1st-db.example.com", "8.8.8.8", "255.255.255.255", "fec0::1", "x.metadata.google.internal"})
    void privateNetworksAndOrdinaryNamesAreAllowed(String host) {
        assertThat(refusal(host)).isNull();
    }

    /// Kept as Go has them, and reported to the owner (`docs/go-mirror/2026-11-21-ingestion.md`):
    /// an unspecified address with a zone, and a bracketless address whose zone is empty, pass Go's guard.
    @ParameterizedTest
    @ValueSource(strings = {"::%eth0", "fe80::1%"})
    void goLetsTheseThroughAndSoDoesThisPort(String host) {
        assertThat(refusal(host)).isNull();
    }

    @Test
    void theLowerCasingIsGos() {
        // Go lower-cases U+0130 to a plain i; String.toLowerCase would make "i̇" and miss the name.
        assertThat(refusal("İnstance-data")).isEqualTo("instance-data is a cloud metadata service");
    }

    private static String apiPoll(String url, String auth) {
        return "{\"kind\":\"api-poll\",\"url\":\"" + url + "\",\"method\":\"GET\",\"auth\":" + auth
                + ",\"results\":{\"kind\":\"json-path\",\"path\":\"$\"},\"every\":\"PT1M\",\"idleDelay\":\"PT5M\"}";
    }

    private static String dbPoll(String jdbc) {
        return "{\"kind\":\"database-poll\",\"jdbcUrl\":\"" + jdbc.replace("\\", "\\\\")
                + "\",\"username\":\"u\",\"password\":{\"name\":\"pw\"},\"table\":\"orders\",\"track\":{\"kind\":\"watermark\",\"column\":\"id\",\"type\":\"NUMBER\"},\"maxRows\":100,\"every\":\"PT1M\"}";
    }

    private static String sftp(String host) {
        return "{\"kind\":\"sftp\",\"host\":\"" + host + "\",\"port\":22,\"directory\":\"/in\",\"username\":\"u\",\"credential\":{\"name\":\"pw\"},\"every\":\"PT5M\"}";
    }

    private static List<Problems.FieldError> problemsOf(String source, String split) {
        return parse(definition(source, split)).validate().errors();
    }

    @Test
    void everyOutboundAddressIsGuardedAtItsField() {
        record Case(String source, String split, String field, String message) {
        }
        String json = "{\"kind\":\"json\",\"arrayPath\":\"$\"}";
        String noHost = "must name the database server, as jdbc:<driver>://host:port/... (or Oracle's jdbc:oracle:thin:@host:port...)";
        for (Case c : List.of(
                new Case(sftp("127.0.0.1"), NONE, "source.host", "is not allowed: 127.0.0.1 is a loopback address"),
                new Case(sftp("metadata.google.internal"), NONE, "source.host", "is not allowed: metadata.google.internal is a cloud metadata service"),
                new Case("{\"kind\":\"rabbitmq\",\"uri\":\"amqp://localhost:5672\",\"queue\":\"q\",\"username\":\"u\",\"password\":{\"name\":\"pw\"}}", NONE,
                        "source.uri", "is not allowed: localhost is the runtime's own machine"),
                new Case(apiPoll("http://169.254.169.254/latest/meta-data", "{\"kind\":\"none\"}"), json, "source.url",
                        "is not allowed: 169.254.169.254 is a link-local address"),
                new Case(apiPoll("https://api.example.com/x", "{\"kind\":\"oauth-client-credentials\",\"tokenUrl\":\"http://[::1]/token\",\"clientId\":\"c\",\"clientSecret\":{\"name\":\"s\"},\"credentialsIn\":\"BODY\"}"),
                        json, "source.auth.tokenUrl", "is not allowed: ::1 is a loopback address"),
                new Case(apiPoll("https://api.example.com/x", "{\"kind\":\"login\",\"url\":\"http://metadata/login\",\"format\":\"JSON\",\"usernameField\":\"u\",\"passwordField\":\"p\",\"username\":\"u\",\"password\":{\"name\":\"s\"},\"tokenPath\":\"$.t\",\"lifetime\":\"PT1H\",\"header\":\"Authorization\",\"prefix\":\"\"}"),
                        json, "source.auth.url", "is not allowed: metadata is a cloud metadata service"),
                new Case(dbPoll("jdbc:postgresql://127.0.0.1:5432/orders"), NONE, "source.jdbcUrl", "is not allowed: 127.0.0.1 is a loopback address"),
                new Case(dbPoll("jdbc:postgresql://db1.example.com:5432,169.254.169.254:5432/orders"), NONE, "source.jdbcUrl",
                        "is not allowed: 169.254.169.254 is a link-local address"),
                new Case(dbPoll("jdbc:h2:mem:orders"), NONE, "source.jdbcUrl", noHost),
                new Case(dbPoll("jdbc:sqlite:/etc/passwd"), NONE, "source.jdbcUrl", noHost),
                new Case(dbPoll("jdbc:oracle:thin:@ORDERS"), NONE, "source.jdbcUrl", noHost),
                new Case(dbPoll("jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=localhost)(PORT=1521)))"), NONE, "source.jdbcUrl",
                        "is not allowed: localhost is the runtime's own machine"),
                new Case(dbPoll("jdbc:sqlserver://;serverName=127.0.0.1;databaseName=orders"), NONE, "source.jdbcUrl",
                        "is not allowed: 127.0.0.1 is a loopback address"),
                new Case(dbPoll("jdbc:mysql://address=(protocol=tcp)(host=localhost)(port=3306)/orders"), NONE, "source.jdbcUrl",
                        "is not allowed: localhost is the runtime's own machine"),
                new Case(dbPoll("jdbc:postgresql://db.example.com/orders?socketFactory=org.springframework.context.support.ClassPathXmlApplicationContext"),
                        NONE, "source.jdbcUrl", "may not set socketFactory: it makes the driver load code or read or write files on the runtime"),
                new Case(dbPoll("jdbc:mysql://db.example.com/orders?allowLoadLocalInfile=true"), NONE, "source.jdbcUrl",
                        "may not set allowLoadLocalInfile: it makes the driver load code or read or write files on the runtime"),
                new Case(dbPoll("jdbc:h2:tcp://db.example.com/x;INIT=RUNSCRIPT FROM 'x'"), NONE, "source.jdbcUrl",
                        "may not set INIT: it makes the driver load code or read or write files on the runtime"),
                new Case(dbPoll("jdbc:postgresql://db.example.com/x?ssl=true;HOST=127.0.0.1"), NONE, "source.jdbcUrl",
                        "is not allowed: 127.0.0.1 is a loopback address"),
                new Case("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"endpoint\":\"http://localhost:9000/feed\",\"account\":\"x\"}}", NONE,
                        "source.settings.endpoint", "is not allowed: localhost is the runtime's own machine"),
                new Case("{\"kind\":\"custom\",\"type\":\"mix\",\"settings\":{\"endpoints\":[\"https://ok.example.com\",\"http://0x7f.1/\"]}}", NONE,
                        "source.settings.endpoints", "is not allowed: 0x7f.1 is a number, not a host name or a plain IP address"))) {
            assertThat(problemsOf(c.source(), c.split())).as(c.source())
                    .contains(new Problems.FieldError(c.field(), Problems.Code.INVALID, c.message()));
        }
    }

    @Test
    void ordinaryAddressesPass() {
        for (String ok : List.of(
                dbPoll("jdbc:postgresql://10.0.0.5:5432/orders"),
                dbPoll("jdbc:postgresql://db1.example.com,db2.example.com:5433/orders?ssl=true"),
                dbPoll("jdbc:sqlserver://sql.corp\\INST01:1433;databaseName=orders"),
                dbPoll("jdbc:oracle:thin:@//ora.corp:1521/ORDERS"),
                dbPoll("jdbc:oracle:thin:@ora.corp:1521:ORDERS"),
                dbPoll("jdbc:mysql://[fd12::5]:3306/orders"),
                sftp("192.168.10.4"))) {
            assertThat(problemsOf(ok, NONE)).as(ok).isEmpty();
        }
    }

    @Test
    void aSavedDefinitionIsHeldToTheGuardWhenTested() {
        Definition saved = parse(definition(sftp("localhost"), NONE));
        assertThat(SourceAddressGuard.checkSourceAddresses(saved.source()).fields()).containsExactly("source.host");
        assertThat(SourceAddressGuard.checkSourceAddresses(parse(definition(sftp("sftp.example.com"), NONE)).source()).errors()).isEmpty();
    }

    @Test
    void onlyTheFirstRefusedHostOfAnAddressIsReported() {
        assertThat(problemsOf(dbPoll("jdbc:postgresql://127.0.0.1,localhost/x"), NONE))
                .containsExactly(new Problems.FieldError("source.jdbcUrl", Problems.Code.INVALID, "is not allowed: 127.0.0.1 is a loopback address"));
    }
}
