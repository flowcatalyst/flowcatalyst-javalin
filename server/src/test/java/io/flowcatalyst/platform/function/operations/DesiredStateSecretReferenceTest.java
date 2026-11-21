package io.flowcatalyst.platform.function.operations;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.flowcatalyst.platform.function.ClientCeilings;
import io.flowcatalyst.platform.function.Digest;
import io.flowcatalyst.platform.function.DnsLabel;
import io.flowcatalyst.platform.function.Function;
import io.flowcatalyst.platform.function.FunctionAddress;
import io.flowcatalyst.platform.function.FunctionHostRepository;
import io.flowcatalyst.platform.function.FunctionLimits;
import io.flowcatalyst.platform.function.FunctionOwner;
import io.flowcatalyst.platform.function.FunctionRepository;
import io.flowcatalyst.platform.function.FunctionRouteRepository;
import io.flowcatalyst.platform.function.FunctionSettingsRepository;
import io.flowcatalyst.platform.function.FunctionVersion;
import io.flowcatalyst.platform.function.FunctionVersionRepository;
import io.flowcatalyst.platform.function.Manifest;
import io.flowcatalyst.platform.function.Runtime;
import io.flowcatalyst.platform.function.SecretValue;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountRepository;
import io.flowcatalyst.platform.shared.database.Migrator;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.secretref.FakeSecretStores;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.testpg.TestPg;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkClientException;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/// The desired document's function secrets when they are external secret
/// references (`docs/spec/secret-references.md` §3; Go
/// `control/desired_secretref_test.go`, `operations/settings_scope_pg_test.go`
/// TA3): the resolved value is carried, the bytes (and so the ETag) are steady
/// across polls and move when the secret rotates; a reference that does not
/// resolve is left out (in `missingSettings`), the function stays, and it is
/// logged at ERROR once per (function, key, code) per TTL with the reference,
/// never a value; a reference to another application's path stored on the
/// function's row is not resolved.
class DesiredStateSecretReferenceTest {

    /// Its own database, as `DesiredStateTest`'s: `build` reads every active function.
    private static final DataSource DS = newDatabase();
    private static final FunctionRepository functions = new FunctionRepository(DS);
    private static final FunctionVersionRepository versions = new FunctionVersionRepository(DS);
    private static final UnitOfWork uow = new UnitOfWork(DS, new PlatformSink(Json.MAPPER));
    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(Locale.ROOT);
    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime());
    private static final FunctionLimits DEFAULTS = FunctionLimits.defaults();
    /// The application label of every function here, so its code: `{app}` matches it.
    private static final String APP = "dsr" + RUN;

    private final FakeSecretStores aws = new FakeSecretStores();
    private final FakeSecretStores.MutableClock clock = new FakeSecretStores.MutableClock(Instant.parse("2026-11-21T10:00:00Z"));
    private final SecretReferences refs = new SecretReferences(
            SecretReferenceConfig.allowing("aws-sm://prod/{app}/", "aws-ps:///shared/"), aws, clock);
    private final FunctionSettingsRepository settings =
            new FunctionSettingsRepository(DS, Optional.of(Encryption.withKey(Encryption.generateKey())), refs);
    private final DesiredState desired = new DesiredState(functions, versions, new FunctionHostRepository(DS),
            new ServiceAccountRepository(DS, Optional.empty()), settings, new FunctionRouteRepository(DS));

    private static DataSource newDatabase() {
        DataSource ds = TestPg.newDatabase("desired_state_secretref_test");
        Migrator.migrate(ds);
        return ds;
    }

    private static String fresh() {
        return "t" + Long.toString(SEQ.incrementAndGet(), 36);
    }

    /// A live function of application [#APP] in `pool` whose manifest declares `secrets` and one `db` (`maindb`).
    private static Function liveFunction(DnsLabel pool, List<String> secrets) {
        FunctionAddress address = FunctionAddress.of(new DnsLabel(APP), new DnsLabel("svc"), new DnsLabel(fresh()));
        Function f = Function.create("app_" + RUN, address, FunctionOwner.ofClientId("clt_" + RUN), Runtime.JVM, null);
        String json = """
                {"runtime":"jvm","entrypoint":"com.acme.Fn","pool":"%s","secrets":%s,
                 "db":[{"name":"main","secretRef":"maindb"}]}
                """.formatted(pool.value(), Json.write(secrets));
        Manifest manifest = Manifest.parseStrict(Json.MAPPER.readTree(json), Runtime.JVM, DEFAULTS, ClientCeilings.of(DEFAULTS));
        String hex = Integer.toHexString(f.id().hashCode()) + "0".repeat(64);
        FunctionVersion v = FunctionVersion.publish(f.id(), 1, "oci://artifact", Digest.parse("sha256:" + hex.substring(0, 64)),
                null, null, null, manifest, "prn_publisher", Instant.now());
        Function live = f.promote(Function.LIVE, v, "prn_promoter", Instant.now()).function();
        uow.inTransaction(tx -> {
            functions.persist(f, tx.dbTx());
            versions.persist(v, tx.dbTx());
            functions.persist(live, tx.dbTx());
            return null;
        });
        return live;
    }

    /// Stores a secret through the repository, past the write checks (as a row written earlier would be).
    private void store(Function f, String key, String value) {
        uow.inTransaction(tx -> {
            settings.putSecret(f.id(), key, new SecretValue(value), "prn_test", tx.dbTx());
            return null;
        });
    }

    private static DesiredState.FunctionEntry entryOf(DesiredState.Document doc, Function f) {
        return doc.functions().stream().filter(e -> e.address().equals(f.address().render())).findFirst()
                .orElseThrow(() -> new AssertionError("the function left the document"));
    }

    @Test
    void theResolvedValueIsCarriedTheBytesAreSteadyAndARotationMovesThem() {
        DnsLabel pool = new DnsLabel("pool" + fresh());
        Function f = liveFunction(pool, List.of("STRIPE_KEY"));
        aws.secrets.put("prod/" + APP + "/stripe", "{\"key\":\"sk_from_aws\"}");
        store(f, "STRIPE_KEY", "aws-sm://prod/" + APP + "/stripe#key");
        aws.parameters.put("/shared/dsn", "postgres://u:p@h/db");
        store(f, "maindb", "aws-ps:///shared/dsn");

        var doc1 = desired.build(pool, clock.instant());
        assertThat(entryOf(doc1, f).secrets()).containsExactly(
                Map.entry("STRIPE_KEY", "sk_from_aws"), Map.entry("maindb", "postgres://u:p@h/db"));
        assertThat(entryOf(doc1, f).missingSettings()).isEmpty();
        String bytes1 = Json.write(doc1);
        assertThat(Json.write(desired.build(pool, clock.instant())))
                .as("re-rendering with a resolvable reference does not change the bytes (the ETag)").isEqualTo(bytes1);
        assertThat(aws.calls.get()).as("each render goes through the resolver, which caches").isEqualTo(2);

        // A failed refresh after the TTL serves the last value: the document does not flip.
        aws.failure.set(SdkClientException.create("down"));
        clock.advance(Duration.ofMinutes(6));
        assertThat(Json.write(desired.build(pool, clock.instant()))).isEqualTo(bytes1);

        // Rotated in AWS: past the negative window the new value is read and the bytes move.
        aws.failure.set(null);
        aws.secrets.put("prod/" + APP + "/stripe", "{\"key\":\"sk_rotated\"}");
        clock.advance(Duration.ofMinutes(1));
        var rotated = desired.build(pool, clock.instant());
        assertThat(entryOf(rotated, f).secrets()).containsEntry("STRIPE_KEY", "sk_rotated");
        assertThat(Json.write(rotated)).isNotEqualTo(bytes1);
    }

    @Test
    void anUnresolvedReferenceIsLeftOutAndLoggedOncePerFunctionKeyAndCodePerTtl() {
        String secretValue = "sk_resolved_must_not_be_logged_" + RUN;
        DnsLabel pool = new DnsLabel("pool" + fresh());
        Function f = liveFunction(pool, List.of("GOOD", "GONE", "STOLEN"));
        aws.secrets.put("prod/" + APP + "/ok", secretValue);
        aws.secrets.put("prod/other" + RUN + "/db", "another-applications-secret");
        store(f, "GOOD", "aws-sm://prod/" + APP + "/ok");
        store(f, "GONE", "aws-sm://prod/" + APP + "/gone");
        store(f, "maindb", "aws-ps:///shared/missing/dsn");
        store(f, "STOLEN", "aws-sm://prod/other" + RUN + "/db");

        var logger = (Logger) LoggerFactory.getLogger(DesiredState.class);
        var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        Level rootLevel = root.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.TRACE);
        try {
            for (int i = 0; i < 3; i++) {
                var entry = entryOf(desired.build(pool, clock.instant()), f);
                assertThat(entry.secrets()).as("the function stays, with what resolved")
                        .containsExactly(Map.entry("GOOD", secretValue));
                assertThat(entry.missingSettings()).as("the guest's secret(...) answers not-set")
                        .containsExactlyInAnyOrder("GONE", "STOLEN", "maindb");
                clock.advance(Duration.ofSeconds(15));
            }
            List<ILoggingEvent> errors = appender.list.stream()
                    .filter(e -> e.getLoggerName().equals(logger.getName()) && e.getLevel() == Level.ERROR).toList();
            assertThat(errors).as("ERROR once per (function, key, code) per TTL").hasSize(3);
            Map<String, String> codeByKey = new HashMap<>();
            for (var e : errors) {
                Map<String, String> kv = new HashMap<>();
                e.getKeyValuePairs().forEach(p -> kv.put(p.key, String.valueOf(p.value)));
                assertThat(kv).containsEntry("address", f.address().render()).containsKey("reference");
                codeByKey.put(kv.get("key"), kv.get("code"));
            }
            assertThat(codeByKey).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "GONE", "SECRET_REFERENCE_NOT_FOUND",
                    "maindb", "SECRET_REFERENCE_NOT_FOUND",
                    "STOLEN", "SECRET_REFERENCE_NOT_ALLOWED"));
            assertThat(errors).anySatisfy(e -> assertThat(e.getKeyValuePairs())
                    .anySatisfy(p -> assertThat(p.value).isEqualTo("aws-sm://prod/" + APP + "/gone")));

            clock.advance(Duration.ofMinutes(5));
            desired.build(pool, clock.instant());
            assertThat(appender.list.stream()
                    .filter(e -> e.getLoggerName().equals(logger.getName()) && e.getLevel() == Level.ERROR).count())
                    .as("past the TTL each is logged again").isEqualTo(6);
        } finally {
            root.detachAppender(appender);
            root.setLevel(rootLevel);
        }
        for (var e : appender.list) {
            assertThat(e.getFormattedMessage()).doesNotContain(secretValue).doesNotContain("another-applications-secret");
            if (e.getKeyValuePairs() != null) {
                e.getKeyValuePairs().forEach(p -> assertThat(String.valueOf(p.value))
                        .doesNotContain(secretValue).doesNotContain("another-applications-secret"));
            }
        }
    }
}
