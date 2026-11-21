package io.flowcatalyst.platform.shared.secretref;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.flowcatalyst.platform.shared.secretref.FakeSecretStores.MutableClock;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.server.EnvReader;
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkClientException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The resolver (`docs/spec/secret-references.md` §1, §2, §4, §5, §8): the two
/// stores, `#key`, ARN regions, the cache (hit, TTL, shared fetch, stale on
/// error, max-stale, negative cache), the codes, the allow-list at the
/// resolve, the write checks and the metrics. Go `internal/secretref/resolver_test.go`.
/// Time is an injected clock, never a sleep; no test calls AWS.
class SecretReferencesTest {

    private static final String ALLOW_ALL = "aws-sm://prod/,aws-ps:///inhance/,aws-sm://arn:aws:secretsmanager:";
    private static final SecretOwner NONE = SecretOwner.none();

    private final FakeSecretStores aws = new FakeSecretStores();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-04T12:00:00Z"));

    private SecretReferences resolver(String allow) {
        return new SecretReferences(new SecretReferenceConfig(SecretReferenceConfig.splitAllow(allow),
                Duration.ofMinutes(5), Duration.ofHours(1), Duration.ofSeconds(30)), aws, clock);
    }

    private static String value(Result<ResolvedSecret, SecretReferenceError> r) {
        return switch (r) {
            case Result.Ok<ResolvedSecret, SecretReferenceError>(var v) -> v.value();
            case Result.Err<ResolvedSecret, SecretReferenceError>(var e) ->
                    throw new AssertionError("did not resolve: " + e.message());
        };
    }

    private static String code(Result<ResolvedSecret, SecretReferenceError> r) {
        return switch (r) {
            case Result.Ok<ResolvedSecret, SecretReferenceError> ok -> "resolved";
            case Result.Err<ResolvedSecret, SecretReferenceError>(var e) -> e.code();
        };
    }

    // ── The forms ──────────────────────────────────────────────────────────

    @Test
    void aSecretsManagerReferenceResolvesToTheWholeSecretString() {
        aws.secrets.put("prod/db", "hunter2");
        assertThat(value(resolver(ALLOW_ALL).resolve("aws-sm://prod/db", NONE))).isEqualTo("hunter2");
    }

    @Test
    void aKeyPicksAFieldOfTheJsonObjectAndTheSecretIsFetchedOnce() {
        aws.secrets.put("prod/db", "{\"user\":\"u\",\"port\":5432,\"tls\":true,\"off\":false,\"rate\":1.50,\"big\":1e3,"
                + "\"neg\":-2,\"nothing\":null,\"obj\":{\"a\":1},\"arr\":[1],\"dup\":\"first\",\"dup\":\"last\"}");
        var refs = resolver(ALLOW_ALL);
        Map<String, String> want = Map.of("user", "u", "port", "5432", "tls", "true", "off", "false",
                "rate", "1.50", "big", "1e3", "neg", "-2", "dup", "last");
        want.forEach((key, v) -> assertThat(value(refs.resolve("aws-sm://prod/db#" + key, NONE)))
                .as("#%s: a number or bool as its JSON text exactly as written", key).isEqualTo(v));
        for (String key : List.of("missing", "nothing", "obj", "arr", "")) {
            assertThat(code(refs.resolve("aws-sm://prod/db#" + key, NONE))).as("#" + key)
                    .isEqualTo(SecretReferenceError.KEY_MISSING);
        }
        assertThat(aws.calls.get()).as("one AWS call served every key: the secret is cached once per name").isEqualTo(1);

        aws.secrets.put("prod/plain", "not json");
        assertThat(code(refs.resolve("aws-sm://prod/plain#user", NONE))).isEqualTo(SecretReferenceError.KEY_MISSING);
        aws.secrets.put("prod/array", "[1,2]");
        assertThat(code(refs.resolve("aws-sm://prod/array#0", NONE))).isEqualTo(SecretReferenceError.KEY_MISSING);
        aws.secrets.put("prod/trailing", "{\"user\":\"u\"} junk");
        assertThat(code(refs.resolve("aws-sm://prod/trailing#user", NONE)))
                .as("a secret that is not one JSON object").isEqualTo(SecretReferenceError.KEY_MISSING);
    }

    @Test
    void aParameterStoreReferenceResolvesAndAPathNameKeepsItsLeadingSlash() {
        aws.parameters.put("/inhance/np/x", "param-value");
        var refs = resolver(ALLOW_ALL);
        assertThat(value(refs.resolve("aws-ps:///inhance/np/x", NONE))).isEqualTo("param-value");
        assertThat(code(refs.resolve("aws-ps:///inhance/np/missing", NONE))).isEqualTo(SecretReferenceError.NOT_FOUND);
    }

    @Test
    void anArnReadsFromItsOwnRegionAndABareNameFromTheDefaultChain() {
        String arn = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:prod/db-AbCdEf";
        aws.secrets.put(arn, "v");
        aws.secrets.put("prod/db", "v");
        var refs = resolver(ALLOW_ALL);
        value(refs.resolve("aws-sm://" + arn, NONE));
        value(refs.resolve("aws-sm://prod/db", NONE));
        assertThat(aws.regions).containsExactly("eu-west-1", "");
    }

    @Test
    void aReferenceThatNamesNothingIsNotFoundAndNeverReachesAws() {
        var refs = resolver("aws-sm://,aws-ps://");
        assertThat(code(refs.resolve("aws-sm://", NONE))).isEqualTo(SecretReferenceError.NOT_FOUND);
        assertThat(code(refs.resolve("aws-ps://", NONE))).isEqualTo(SecretReferenceError.NOT_FOUND);
        assertThat(aws.calls.get()).isZero();
    }

    @Test
    void envAndTheOtherSchemesNeverResolve() {
        var refs = resolver("env://,gcp-sm://,vault://");
        for (String ref : List.of("env://HOME", "gcp-sm://p/s", "vault://x#y", "plain text")) {
            assertThat(code(refs.resolve(ref, NONE))).as(ref).isEqualTo(SecretReferenceError.UNSUPPORTED);
        }
        assertThat(aws.calls.get()).isZero();
        assertThat(aws.regions).as("no client was even asked for").isEmpty();
    }

    // ── The cache ──────────────────────────────────────────────────────────

    @Test
    void aSecondReadIsAHitAndARotatedSecretIsReadPastTheTtl() {
        aws.secrets.put("prod/db", "one");
        var refs = resolver(ALLOW_ALL);
        value(refs.resolve("aws-sm://prod/db", NONE));
        value(refs.resolve("aws-sm://prod/db", NONE));
        assertThat(aws.calls.get()).as("second read is a cache hit").isEqualTo(1);

        aws.secrets.put("prod/db", "two");
        clock.advance(Duration.ofMinutes(4));
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).as("still fresh").isEqualTo("one");
        clock.advance(Duration.ofMinutes(1));
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).as("at the TTL: a rotated secret is read")
                .isEqualTo("two");
        assertThat(aws.calls.get()).isEqualTo(2);
    }

    @Test
    void concurrentMissesShareOneFetch() throws Exception {
        aws.secrets.put("prod/db", "v");
        var gate = new CountDownLatch(1);
        aws.gate = gate;
        var refs = resolver(ALLOW_ALL);
        int n = 20;
        List<Future<String>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> value(refs.resolve("aws-sm://prod/db", NONE))));
            }
            // Every caller has reached the shared fetch before it returns.
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (aws.calls.get() < 1 && System.nanoTime() < until) Thread.onSpinWait();
            // Let the other callers reach the flight while it is still running: a caller arriving after
            // it returned would be a cache hit, so without this pause the count would not prove sharing.
            Thread.sleep(50);
            gate.countDown();
            for (Future<String> f : results) {
                assertThat(f.get(10, TimeUnit.SECONDS)).isEqualTo("v");
            }
        }
        assertThat(aws.calls.get()).as("N concurrent misses make one AWS call").isEqualTo(1);
        assertThat(refs.metrics().resolvedCount(SecretReferenceMetrics.Outcome.MISS))
                .as("a shared fetch counts once").isEqualTo(1);
    }

    @Test
    void aFailedRefreshServesTheLastValueAndIsNotRetriedForThirtySeconds() {
        aws.secrets.put("prod/db", "good");
        var refs = resolver(ALLOW_ALL);
        value(refs.resolve("aws-sm://prod/db", NONE));

        aws.failure.set(SdkClientException.create("connection reset"));
        clock.advance(Duration.ofMinutes(10));
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).as("a failed refresh serves the last value")
                .isEqualTo("good");
        int calls = aws.calls.get();

        clock.advance(Duration.ofSeconds(15));
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).isEqualTo("good");
        assertThat(aws.calls.get()).as("the failure is remembered: no hammering from a 15 s loop").isEqualTo(calls);

        aws.failure.set(null);
        aws.secrets.put("prod/db", "rotated");
        clock.advance(Duration.ofSeconds(16));
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).as("past the 30 s window AWS is asked again")
                .isEqualTo("rotated");
        assertThat(refs.metrics().resolvedCount(SecretReferenceMetrics.Outcome.STALE)).isEqualTo(2);
    }

    /// Max-stale is measured from when the value was fetched (Go's code; its
    /// comment says "past its TTL"): 59 minutes after the fetch a failing
    /// refresh still serves, 61 minutes after it is the error.
    @Test
    void staleIsServedUpToMaxStaleAfterTheFetchThenTheError() {
        aws.secrets.put("prod/db", "good");
        var refs = resolver(ALLOW_ALL);
        value(refs.resolve("aws-sm://prod/db", NONE));
        aws.failure.set(SdkClientException.create("connection reset"));

        clock.advance(Duration.ofMinutes(59));
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).isEqualTo("good");
        clock.advance(Duration.ofSeconds(31)); // out of the negative window, 59m31s after the fetch
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).isEqualTo("good");
        clock.advance(Duration.ofMinutes(1)); // 60m31s after the fetch
        assertThat(code(refs.resolve("aws-sm://prod/db", NONE))).isEqualTo(SecretReferenceError.UNAVAILABLE);
        assertThat(code(refs.resolve("aws-sm://prod/db", NONE)))
                .as("the value is dropped: inside the negative window the error, not the old value")
                .isEqualTo(SecretReferenceError.UNAVAILABLE);
    }

    @Test
    void aFailureWithNothingCachedIsRememberedForThirtySeconds() {
        var refs = resolver(ALLOW_ALL);
        assertThat(code(refs.resolve("aws-sm://prod/missing", NONE))).isEqualTo(SecretReferenceError.NOT_FOUND);
        assertThat(code(refs.resolve("aws-sm://prod/missing", NONE))).isEqualTo(SecretReferenceError.NOT_FOUND);
        assertThat(aws.calls.get()).as("a failure with nothing cached is cached for 30 s").isEqualTo(1);

        clock.advance(Duration.ofSeconds(31));
        aws.secrets.put("prod/missing", "now here");
        assertThat(value(refs.resolve("aws-sm://prod/missing", NONE))).isEqualTo("now here");
    }

    @Test
    void aRememberedFailureNamesEachCallersOwnReference() {
        var refs = resolver(ALLOW_ALL);
        refs.resolve("aws-sm://prod/gone#a", NONE);
        var second = refs.resolve("aws-sm://prod/gone#b", NONE);
        assertThat(second).isInstanceOf(Result.Err.class);
        assertThat(((Result.Err<ResolvedSecret, SecretReferenceError>) second).error().reference())
                .isEqualTo("aws-sm://prod/gone#b");
    }

    @Test
    void anInterruptedWaiterIsUnavailableAndKeepsItsInterrupt() throws Exception {
        aws.secrets.put("prod/db", "v");
        var gate = new CountDownLatch(1);
        aws.gate = gate;
        var refs = resolver(ALLOW_ALL);
        var result = new AtomicReference<Result<ResolvedSecret, SecretReferenceError>>();
        var stillInterrupted = new AtomicReference<Boolean>();
        Thread waiter = Thread.ofVirtual().start(() -> {
            result.set(refs.resolve("aws-sm://prod/db", NONE));
            stillInterrupted.set(Thread.currentThread().isInterrupted());
        });
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (aws.calls.get() < 1 && System.nanoTime() < until) Thread.onSpinWait();
        waiter.interrupt();
        waiter.join(5000);
        assertThat(code(result.get())).isEqualTo(SecretReferenceError.UNAVAILABLE);
        assertThat(stillInterrupted.get()).as("the interrupt is restored").isTrue();
        gate.countDown();
        // The fetch was not ended by the waiter's interruption: its value is cached.
        long until2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (refs.metrics().resolvedCount(SecretReferenceMetrics.Outcome.MISS) < 1 && System.nanoTime() < until2) {
            Thread.onSpinWait();
        }
        assertThat(value(refs.resolve("aws-sm://prod/db", NONE))).isEqualTo("v");
        assertThat(aws.calls.get()).isEqualTo(1);
    }

    // ── The codes ──────────────────────────────────────────────────────────

    @Test
    void awsFailuresAreClassified() {
        var refs = resolver(ALLOW_ALL);
        Map<RuntimeException, String> cases = new LinkedHashMap<>();
        cases.put(FakeSecretStores.awsError("AccessDeniedException"), SecretReferenceError.DENIED);
        cases.put(FakeSecretStores.awsError("DecryptionFailure"), SecretReferenceError.DENIED);
        cases.put(FakeSecretStores.awsError("KMSAccessDeniedException"), SecretReferenceError.DENIED);
        cases.put(FakeSecretStores.awsError("ParameterVersionNotFound"), SecretReferenceError.NOT_FOUND);
        cases.put(FakeSecretStores.awsError("ThrottlingException"), SecretReferenceError.UNAVAILABLE);
        cases.put(FakeSecretStores.awsError("InternalServiceError"), SecretReferenceError.UNAVAILABLE);
        cases.put(SdkClientException.create("dial tcp: i/o timeout"), SecretReferenceError.UNAVAILABLE);
        cases.put(new IllegalStateException("anything else"), SecretReferenceError.UNAVAILABLE);
        cases.forEach((failure, want) -> {
            aws.failure.set(failure);
            clock.advance(Duration.ofMinutes(1));
            assertThat(code(refs.resolve("aws-sm://prod/x", NONE))).as(failure.getMessage()).isEqualTo(want);
            assertThat(code(refs.resolve("aws-ps:///inhance/x", NONE))).as(failure.getMessage()).isEqualTo(want);
        });
    }

    @Test
    void aClientThatCannotBeBuiltIsUnavailable() {
        aws.clientFailure.set(SdkClientException.create("Unable to load region"));
        var refs = resolver(ALLOW_ALL);
        assertThat(code(refs.resolve("aws-sm://prod/x", NONE))).isEqualTo(SecretReferenceError.UNAVAILABLE);
        assertThat(code(refs.resolve("aws-ps:///inhance/x", NONE))).isEqualTo(SecretReferenceError.UNAVAILABLE);
    }

    @Test
    void theStatusMappingIs409WithTheCodeAndUnavailableIsThe503() {
        for (SecretReferenceError e : List.<SecretReferenceError>of(
                new SecretReferenceError.NotFound("aws-sm://a", "m", null),
                new SecretReferenceError.Denied("aws-sm://a", "m", null),
                new SecretReferenceError.KeyMissing("aws-sm://a", "m"),
                new SecretReferenceError.NotAllowed("aws-sm://a", "m"),
                new SecretReferenceError.Unsupported("env://a", "m"))) {
            UseCaseException u = e.toUseCase();
            assertThat(u.error()).as(e.code()).isInstanceOf(UseCaseError.Conflict.class);
            assertThat(u.error().httpStatus()).isEqualTo(409);
            assertThat(u.error().code()).isEqualTo(e.code());
            assertThat(u.error().message()).contains(e.reference());
            assertThat(SecretReferenceError.isUnavailable(u)).isFalse();
        }
        UseCaseException down = new SecretReferenceError.Unavailable("aws-sm://a", "m", null).toUseCase();
        assertThat(down.error().code()).isEqualTo(SecretReferenceError.UNAVAILABLE);
        assertThat(SecretReferenceError.isUnavailable(down)).isTrue();
    }

    // ── The allow-list at the resolve ──────────────────────────────────────

    @Test
    void theAllowList() {
        var refs = resolver("aws-sm://prod/data/,aws-ps:///inhance/np/shared/");
        assertThat(refs.refusal("aws-sm://prod/data/db#user", NONE)).isEmpty();
        assertThat(refs.refusal("aws-ps:///inhance/np/shared/x", NONE)).isEmpty();
        assertThat(refs.refusal("aws-sm://prod/other", NONE)).isPresent();
        assertThat(refs.refusal("aws-ps:///inhance/np/private", NONE)).isPresent();
        assertThat(refs.refusal("aws-sm://arn:aws:secretsmanager:eu-west-1:1:secret:prod/data/db-x", NONE))
                .as("an ARN matches on its text: allowing by name does not allow by ARN").isPresent();

        var off = resolver("");
        assertThat(off.refusal("aws-sm://prod/data/db", NONE)).get()
                .extracting(SecretReferenceError::detail).asString().contains("allows no secret references");
    }

    @Test
    void aRefusedReferenceNeverReachesAws() {
        aws.secrets.put("other/db", "v");
        assertThat(code(resolver("aws-sm://prod/").resolve("aws-sm://other/db", NONE)))
                .isEqualTo(SecretReferenceError.NOT_ALLOWED);
        assertThat(code(SecretReferences.disabled().resolve("aws-sm://other/db", NONE)))
                .as("the feature off").isEqualTo(SecretReferenceError.NOT_ALLOWED);
        assertThat(aws.calls.get()).isZero();
    }

    @Test
    void theOwnerIsCheckedBeforeTheCache() {
        aws.secrets.put("prod/billing/db", "{\"password\":\"p\"}");
        aws.secrets.put("prod/orders/db", "{\"password\":\"o\"}");
        var refs = resolver("aws-sm://prod/{app}/");
        var billing = new SecretOwner("billing", null);
        var orders = new SecretOwner("orders", null);

        assertThat(value(refs.resolve("aws-sm://prod/billing/db#password", billing))).isEqualTo("p");
        assertThat(code(refs.resolve("aws-sm://prod/orders/db#password", billing))).isEqualTo(SecretReferenceError.NOT_ALLOWED);
        assertThat(value(refs.resolve("aws-sm://prod/orders/db#password", orders))).isEqualTo("o");
        assertThat(code(refs.resolve("aws-sm://prod/orders/db#password", billing)))
                .as("cached for orders, still refused for billing").isEqualTo(SecretReferenceError.NOT_ALLOWED);
        var none = refs.resolve("aws-sm://prod/billing/db#password", NONE);
        assertThat(code(none)).as("no owner supplied").isEqualTo(SecretReferenceError.NOT_ALLOWED);
        assertThat(((Result.Err<ResolvedSecret, SecretReferenceError>) none).error().detail())
                .contains("outside what this application/client may use");
    }

    // ── The write checks ───────────────────────────────────────────────────

    private static String writeCode(Runnable check) {
        try {
            check.run();
            return "accepted";
        } catch (UseCaseException e) {
            assertThat(e.error()).as("a refusal is a 400").isInstanceOf(UseCaseError.Validation.class);
            return e.error().code();
        }
    }

    @Test
    void theWriteCheck() {
        var refs = resolver("aws-sm://prod/");
        for (String ok : List.of("plain secret", "encrypted:abc", "literal:dev", "aws-sm://prod/db", "aws-sm://prod/db#k",
                "postgres://u:p@h/db")) {
            assertThat(writeCode(() -> refs.checkWrite(ok, NONE))).as(ok).isEqualTo("accepted");
        }
        for (String v : List.of("gcp-sm://p/s", "vault://x#y", "env://HOME", "  env://HOME")) {
            assertThatThrownBy(() -> refs.checkWrite(v, NONE)).as(v)
                    .isInstanceOfSatisfying(UseCaseException.class, e -> {
                        assertThat(e.error().code()).isEqualTo(SecretReferenceError.UNSUPPORTED);
                        assertThat(e.error().message()).contains("aws-sm://", "aws-ps://");
                    });
        }
        assertThatThrownBy(() -> refs.checkWrite("aws-ps:///x", NONE))
                .isInstanceOfSatisfying(UseCaseException.class, e -> {
                    assertThat(e.error().code()).isEqualTo(SecretReferenceError.NOT_ALLOWED);
                    assertThat(e.error().message()).contains("aws-sm://prod/");
                });
        assertThat(writeCode(() -> SecretReferences.disabled().checkWrite("aws-sm://prod/db", NONE)))
                .isEqualTo(SecretReferenceError.NOT_ALLOWED);
    }

    @Test
    void thePrecheckRefusesOnlyWhatNoOwnerCouldBeAdmittedFor() {
        var refs = resolver("aws-sm://prod/{app}/,aws-sm://shared/");
        assertThat(writeCode(() -> refs.precheckWrite("aws-sm://prod/anyone/db"))).isEqualTo("accepted");
        assertThat(writeCode(() -> refs.precheckWrite("aws-sm://shared/x"))).isEqualTo("accepted");
        assertThat(writeCode(() -> refs.precheckWrite("aws-sm://other/x"))).isEqualTo(SecretReferenceError.NOT_ALLOWED);
        assertThat(writeCode(() -> refs.precheckWrite("aws-sm://prod//db"))).as("an empty segment is no application")
                .isEqualTo(SecretReferenceError.NOT_ALLOWED);
        assertThat(writeCode(() -> refs.precheckWrite("vault://x"))).isEqualTo(SecretReferenceError.UNSUPPORTED);
        assertThat(writeCode(() -> refs.precheckWrite("a plain secret"))).isEqualTo("accepted");
        assertThat(writeCode(() -> refs.checkWrite("aws-sm://prod/anyone/db", new SecretOwner("billing", null))))
                .as("the owner-exact check still refuses it").isEqualTo(SecretReferenceError.NOT_ALLOWED);
    }

    // ── Never a value ──────────────────────────────────────────────────────

    /// Captured log output across a resolve, a stale serve and failed resolves
    /// holds the reference and never the value (every logger, every level,
    /// message, key-value pairs, MDC and exceptions); the errors never carry it.
    @Test
    void aResolvedValueIsNeverLoggedNorInAnError() {
        String secret = "s3cr3t-VALUE-do-not-log";
        var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        var fc = (Logger) LoggerFactory.getLogger("io.flowcatalyst");
        Level rootLevel = root.getLevel();
        Level fcLevel = fc.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.TRACE);
        fc.setLevel(Level.TRACE);
        List<String> errors = new ArrayList<>();
        try {
            aws.secrets.put("prod/db", "{\"password\":\"" + secret + "\"}");
            var refs = resolver(ALLOW_ALL);
            assertThat(value(refs.resolve("aws-sm://prod/db#password", NONE))).isEqualTo(secret);

            aws.failure.set(SdkClientException.create("boom"));
            clock.advance(Duration.ofMinutes(10));
            assertThat(value(refs.resolve("aws-sm://prod/db#password", NONE))).as("the stale serve").isEqualTo(secret);
            for (var r : List.of(refs.resolve("aws-sm://prod/db#nokey", NONE),
                    refs.resolve("aws-sm://prod/gone", NONE))) {
                assertThat(r).as("a failed resolve").isInstanceOf(Result.Err.class);
                var e = ((Result.Err<ResolvedSecret, SecretReferenceError>) r).error();
                errors.add(e.message());
                errors.add(e.toString());
                errors.add(e.toUseCase().getMessage());
            }
            errors.add(refs.resolve("aws-sm://prod/db#password", NONE).toString());
        } finally {
            root.detachAppender(appender);
            root.setLevel(rootLevel);
            fc.setLevel(fcLevel);
        }
        assertThat(errors).allSatisfy(t -> assertThat(t).doesNotContain(secret));
        assertThat(appender.list).extracting(ILoggingEvent::getFormattedMessage)
                .as("the stale serve is logged").contains("secret reference refresh failed; serving the last value");
        boolean namesTheReference = false;
        for (var e : appender.list) {
            assertThat(e.getFormattedMessage()).doesNotContain(secret);
            if (e.getKeyValuePairs() != null) {
                for (var kv : e.getKeyValuePairs()) {
                    assertThat(String.valueOf(kv.value)).doesNotContain(secret);
                    namesTheReference |= "aws-sm://prod/db#password".equals(String.valueOf(kv.value));
                }
            }
            e.getMDCPropertyMap().values().forEach(v -> assertThat(v).doesNotContain(secret));
            for (IThrowableProxy t = e.getThrowableProxy(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain(secret);
            }
        }
        assertThat(namesTheReference).as("the log names the reference").isTrue();
    }

    // ── Configuration and metrics ──────────────────────────────────────────

    @Test
    void theConfigurationFromTheEnvironment() {
        var c = SecretReferenceConfig.fromEnv(new EnvReader(Map.of(
                "FC_SECRET_REFERENCE_ALLOW", " aws-sm://a/ , ,aws-ps:///b/ ",
                "FC_SECRET_REFERENCE_TTL", "90s",
                "FC_SECRET_REFERENCE_MAX_STALE", "nonsense")));
        assertThat(c.allow()).containsExactly("aws-sm://a/", "aws-ps:///b/");
        assertThat(c.ttl()).isEqualTo(Duration.ofSeconds(90));
        assertThat(c.maxStale()).isEqualTo(SecretReferenceConfig.DEFAULT_MAX_STALE);
        assertThat(c.negativeTtl()).isEqualTo(Duration.ofSeconds(30));

        var off = SecretReferenceConfig.fromEnv(new EnvReader(Map.of()));
        assertThat(off.allow()).as("unset: the feature is off").isEmpty();
        assertThat(off.ttl()).isEqualTo(Duration.ofMinutes(5));
        assertThat(off.maxStale()).isEqualTo(Duration.ofHours(1));
        assertThat(SecretReferenceConfig.fromEnv(new EnvReader(Map.of("FC_SECRET_REFERENCE_TTL", "-5m"))).ttl())
                .as("not positive: the default").isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void goDurations() {
        Map<String, Duration> good = Map.of("90s", Duration.ofSeconds(90), "5m", Duration.ofMinutes(5),
                "1h30m", Duration.ofMinutes(90), "1.5h", Duration.ofMinutes(90), "300ms", Duration.ofMillis(300),
                "0", Duration.ZERO, "2h45m30.5s", Duration.parse("PT2H45M30.5S"), "1µs", Duration.ofNanos(1000));
        good.forEach((s, d) -> assertThat(SecretReferenceConfig.parseGoDuration(s)).as(s).contains(d));
        for (String bad : List.of("", "5", "m", "5 m", "5min", "1h-30m", ".s", "nonsense")) {
            assertThat(SecretReferenceConfig.parseGoDuration(bad)).as(bad).isEmpty();
        }
    }

    private static String scrape(SecretReferenceMetrics m) throws Exception {
        var registry = new PrometheusRegistry();
        registry.register(m.collector());
        var out = new ByteArrayOutputStream();
        PrometheusTextFormatWriter.create().write(out, registry.scrape());
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void theMetricsCountHitsMissesStaleServesAndErrorsByCode() throws Exception {
        var refs = resolver(ALLOW_ALL);
        assertThat(scrape(refs.metrics())).contains(
                "fc_secret_reference_resolve_total{outcome=\"hit\"} 0",
                "fc_secret_reference_resolve_total{outcome=\"miss\"} 0",
                "fc_secret_reference_resolve_total{outcome=\"stale\"} 0",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_NOT_FOUND\"} 0",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_DENIED\"} 0",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_KEY_MISSING\"} 0",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_UNAVAILABLE\"} 0",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_NOT_ALLOWED\"} 0");

        aws.secrets.put("prod/db", "{\"a\":\"1\"}");
        value(refs.resolve("aws-sm://prod/db#a", NONE));       // miss
        value(refs.resolve("aws-sm://prod/db#a", NONE));       // hit
        refs.resolve("aws-sm://prod/db#b", NONE);              // hit, then KEY_MISSING
        refs.resolve("aws-sm://other/x", NONE);                // NOT_ALLOWED
        refs.resolve("aws-sm://prod/gone", NONE);              // NOT_FOUND
        aws.failure.set(SdkClientException.create("down"));
        clock.advance(Duration.ofMinutes(6));
        value(refs.resolve("aws-sm://prod/db#a", NONE));       // stale

        assertThat(scrape(refs.metrics())).contains(
                "fc_secret_reference_resolve_total{outcome=\"hit\"} 2",
                "fc_secret_reference_resolve_total{outcome=\"miss\"} 1",
                "fc_secret_reference_resolve_total{outcome=\"stale\"} 1",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_KEY_MISSING\"} 1",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_NOT_ALLOWED\"} 1",
                "fc_secret_reference_errors_total{code=\"SECRET_REFERENCE_NOT_FOUND\"} 1");
        assertThat(scrape(refs.metrics())).as("labels never carry a reference").doesNotContain("prod/");
    }
}
