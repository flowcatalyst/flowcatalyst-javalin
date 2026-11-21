package io.flowcatalyst.platform.shared.secretref;

import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/// Both AWS stores over maps: no test calls AWS. A missing secret or
/// parameter throws the service exception AWS throws for it (with its error
/// code), so the resolver's classification is exercised as in production.
public final class FakeSecretStores implements SecretStores {

    public final Map<String, String> secrets = new ConcurrentHashMap<>();
    public final Map<String, String> parameters = new ConcurrentHashMap<>();
    /// Every read, both stores.
    public final AtomicInteger calls = new AtomicInteger();
    /// The region each reader was asked for (`""` for the default chain's).
    public final List<String> regions = new CopyOnWriteArrayList<>();
    /// Thrown by every read while set.
    public final AtomicReference<RuntimeException> failure = new AtomicReference<>();
    /// Thrown by a read of the secret or parameter with that name.
    public final Map<String, RuntimeException> failures = new ConcurrentHashMap<>();
    /// Thrown when a reader is asked for while set (a client that cannot be built).
    public final AtomicReference<RuntimeException> clientFailure = new AtomicReference<>();
    /// While set, every read blocks until it is counted down.
    public volatile CountDownLatch gate;

    /// An AWS service error with `code`, as the SDK throws it.
    public static AwsServiceException awsError(String code) {
        return AwsServiceException.builder()
                .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage("fake " + code).build())
                .message("fake " + code)
                .build();
    }

    @Override
    public SecretsManagerReader secretsManager(String region) {
        regions.add(region == null ? "" : region);
        if (clientFailure.get() != null) throw clientFailure.get();
        return id -> {
            await();
            if (failures.containsKey(id)) throw failures.get(id);
            String v = secrets.get(id);
            if (v == null) throw awsError("ResourceNotFoundException");
            return v;
        };
    }

    @Override
    public ParameterStoreReader parameterStore(String region) {
        regions.add(region == null ? "" : region);
        if (clientFailure.get() != null) throw clientFailure.get();
        return name -> {
            await();
            if (failures.containsKey(name)) throw failures.get(name);
            String v = parameters.get(name);
            if (v == null) throw awsError("ParameterNotFound");
            return v;
        };
    }

    private void await() {
        calls.incrementAndGet();
        CountDownLatch g = gate;
        if (g != null) {
            try {
                if (!g.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("gate never opened");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", e);
            }
        }
        RuntimeException f = failure.get();
        if (f != null) throw f;
    }

    /// A clock the test moves.
    public static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        public MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        public void advance(Duration d) {
            now.updateAndGet(t -> t.plus(d));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
