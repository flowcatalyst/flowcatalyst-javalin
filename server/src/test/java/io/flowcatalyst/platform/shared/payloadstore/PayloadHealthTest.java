package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.err;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.payloadOf;
import static org.assertj.core.api.Assertions.assertThat;

/// The payload store's health (Go hand-off section 13), read through the real route,
/// `GET /health/payload-store`: each state, from the outcomes of real store operations and
/// the start-up check, with the service's clock moved by the test. Go
/// `TestHealth_NotConfigured`, `TestHealth_FromTheOutcomesOfOperations`,
/// `TestHealth_JSONNamesNoLocation`, `TestHealth_StartupCheck`, `TestPayloadStoreHealth`.
class PayloadHealthTest {

    private static final Instant T0 = Instant.parse("2026-11-20T10:00:00Z");
    private static final Instant CREATED = Instant.parse("2026-11-20T09:00:00Z");

    private final List<TestHttp> servers = new ArrayList<>();

    @AfterEach
    void close() {
        servers.forEach(TestHttp::close);
    }

    // ── fixtures ─────────────────────────────────────────────────────────

    /// A clock the test moves.
    static final class MovableClock extends Clock {
        private volatile Instant now;

        MovableClock(Instant now) {
            this.now = now;
        }

        void set(Instant at) {
            now = at;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /// An in-memory store whose writes and reads the test makes fail.
    static final class SwitchStore implements ObjectStore {
        final MemoryObjectStore memory = new MemoryObjectStore();
        volatile boolean failPuts;
        volatile boolean failGets;

        @Override
        public void put(String key, byte[] data) throws IOException {
            if (failPuts) {
                throw new IOException("connection refused");
            }
            memory.put(key, data);
        }

        @Override
        public Range getRange(String key, long offset, long length) throws IOException {
            if (failGets) {
                throw new IOException("timeout");
            }
            return memory.getRange(key, offset, length);
        }

        @Override
        public StoreKind kind() {
            return StoreKind.MEMORY;
        }

        @Override
        public String location() {
            return "";
        }

        @Override
        public StartupCheck startupCheck() {
            return new StartupCheck.Unproven();
        }
    }

    private static PayloadConfig switchOn() {
        return Payloads.withCache(Payloads.withSwitch(PayloadConfig.defaults(), true), 0);
    }

    private TestHttp route(PayloadService service) {
        var h = TestHttp.routes(routes -> PayloadHealthRoute.register(routes, service));
        servers.add(h);
        return h;
    }

    private static HttpResponse<String> get(TestHttp h) {
        return h.get(PayloadHealthRoute.PATH);
    }

    private static JsonNode body(TestHttp h) {
        var r = get(h);
        assertThat(r.statusCode()).as("always 200: %s", r.body()).isEqualTo(200);
        return Json.MAPPER.readTree(r.body());
    }

    private static PayloadRow offload(PayloadService s, int seed) {
        return ok(s.prepare(List.of(new PayloadItem("clt_A", CREATED, payloadOf(9000, seed)))).getFirst());
    }

    // ── states ───────────────────────────────────────────────────────────

    @Test
    void noStoreIsNotConfiguredAHealthyState() {
        var r = get(route(PayloadService.none()));
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(r.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(r.body()).isEqualTo(
                "{\"status\":\"NOT_CONFIGURED\",\"configured\":false,\"offloading\":false,\"windowSeconds\":300}\n");
    }

    @Test
    void aStoreNothingHasTriedIsUpWithReachabilityUnknown() {
        var s = PayloadService.withStore(switchOn(), new SwitchStore(), new MovableClock(T0), Tsid::generate);
        assertThat(get(route(s)).body()).isEqualTo(
                "{\"status\":\"UP\",\"configured\":true,\"kind\":\"memory\",\"offloading\":true,\"windowSeconds\":300}\n");

        // offloading needs the switch too, and a threshold that is not 0.
        var switchOff = PayloadService.withStore(Payloads.withCache(PayloadConfig.defaults(), 0), new SwitchStore(),
                new MovableClock(T0), Tsid::generate);
        assertThat(body(route(switchOff)).get("offloading").asBoolean()).isFalse();
        var threshold0 = PayloadService.withStore(Payloads.withThreshold(switchOn(), 0), new SwitchStore(),
                new MovableClock(T0), Tsid::generate);
        assertThat(body(route(threshold0)).get("offloading").asBoolean()).isFalse();
    }

    @Test
    void healthFollowsTheOutcomesOfRealOperations() {
        var store = new SwitchStore();
        var clock = new MovableClock(T0);
        var s = PayloadService.withStore(switchOn(), store, clock, Tsid::generate);
        var h = route(s);

        // A segment written: UP, reachable, the time of the write.
        var row = offload(s, 1);
        assertThat(row.offloaded()).isTrue();
        var up = body(h);
        assertThat(up.get("status").asString()).isEqualTo("UP");
        assertThat(up.get("reachable").asBoolean()).isTrue();
        assertThat(up.get("lastSuccessAt").asString()).isEqualTo("2026-11-20T10:00:00.000000Z");
        assertThat(up.has("lastFailureAt")).isFalse();
        assertThat(up.has("lastFailure")).isFalse();

        // A write fails: the payload is kept in the database and the store is DEGRADED.
        Instant writeFailed = T0.plusSeconds(60);
        clock.set(writeFailed);
        store.failPuts = true;
        var kept = offload(s, 2);
        assertThat(kept.offloaded()).as("kept in the database").isFalse();
        var afterPut = body(h);
        assertThat(afterPut.get("status").asString()).isEqualTo("DEGRADED");
        assertThat(afterPut.get("reachable").asBoolean()).isFalse();
        assertThat(afterPut.get("lastFailure").asString()).isEqualTo("put");
        assertThat(afterPut.get("lastFailureAt").asString()).isEqualTo("2026-11-20T10:01:00.000000Z");
        assertThat(afterPut.get("lastSuccessAt").asString()).as("the last success stays").isEqualTo("2026-11-20T10:00:00.000000Z");

        // Inside the window it stays DEGRADED, though the store answers again.
        store.failPuts = false;
        clock.set(writeFailed.plus(PayloadHealth.WINDOW).minusMillis(1));
        assertThat(ok(s.resolve(Payloads.stored(row)))).hasSize(9000);
        var inWindow = body(h);
        assertThat(inWindow.get("status").asString()).as("a failure in the window").isEqualTo("DEGRADED");
        assertThat(inWindow.get("reachable").asBoolean()).as("the last operation found the store").isTrue();

        // At the end of the window: UP again.
        clock.set(writeFailed.plus(PayloadHealth.WINDOW));
        var recovered = body(h);
        assertThat(recovered.get("status").asString()).isEqualTo("UP");
        assertThat(recovered.get("lastFailure").asString()).as("the last failure is still shown").isEqualTo("put");

        // A read fails: DEGRADED again, naming the read.
        clock.set(clock.instant().plusSeconds(1));
        store.failGets = true;
        assertThat(err(s.resolve(Payloads.stored(row)))).isInstanceOf(ReadFailure.StoreUnavailable.class);
        var afterGet = body(h);
        assertThat(afterGet.get("status").asString()).isEqualTo("DEGRADED");
        assertThat(afterGet.get("lastFailure").asString()).isEqualTo("get");
        assertThat(afterGet.get("reachable").asBoolean()).isFalse();
    }

    @Test
    void aMissingOrDamagedObjectIsAnAnswerAndLeavesTheStoreUp() {
        var store = new SwitchStore();
        var clock = new MovableClock(T0);
        var s = PayloadService.withStore(switchOn(), store, clock, Tsid::generate);
        var h = route(s);
        var gone = offload(s, 1);
        var damaged = offload(s, 2);

        store.memory.delete(((PayloadRow.Content.Offloaded) gone.content()).ref().key());
        clock.set(T0.plusSeconds(10));
        assertThat(err(s.resolve(Payloads.stored(gone)))).isInstanceOf(ReadFailure.Missing.class);
        var afterMissing = body(h);
        assertThat(afterMissing.get("status").asString()).isEqualTo("UP");
        assertThat(afterMissing.get("reachable").asBoolean()).isTrue();
        assertThat(afterMissing.get("lastSuccessAt").asString()).as("the read was recorded").isEqualTo("2026-11-20T10:00:10.000000Z");

        var ref = ((PayloadRow.Content.Offloaded) damaged.content()).ref();
        byte[] obj = store.memory.object(ref.key());
        obj[(int) ref.offset()] ^= (byte) 0xff;
        store.memory.overwrite(ref.key(), obj);
        clock.set(T0.plusSeconds(20));
        assertThat(err(s.resolve(Payloads.stored(damaged)))).isInstanceOf(ReadFailure.Missing.class);
        var afterDamage = body(h);
        assertThat(afterDamage.get("status").asString()).isEqualTo("UP");
        assertThat(afterDamage.get("lastSuccessAt").asString()).isEqualTo("2026-11-20T10:00:20.000000Z");
        assertThat(afterDamage.has("lastFailure")).isFalse();
    }

    // ── the start-up check ───────────────────────────────────────────────

    @Test
    void aFileStoreThatCanBeWrittenIsUpFromTheStartAndNamesNoDirectory(@TempDir Path tmp) throws Exception {
        Path dir = tmp.resolve("payloads");
        var s = PayloadService.open(new PayloadConfig("file://" + dir, 5120, 1 << 20, 5_000_000, PayloadCodec.ZSTD,
                0, false, 16L << 20), new MovableClock(T0));
        var r = get(route(s));
        assertThat(r.body()).isEqualTo("{\"status\":\"UP\",\"configured\":true,\"kind\":\"file\",\"reachable\":true,"
                + "\"offloading\":false,\"lastSuccessAt\":\"2026-11-20T10:00:00.000000Z\",\"windowSeconds\":300}\n");
        assertThat(r.body()).doesNotContain(tmp.toString());
        assertThat(dir).as("the directory is made").isDirectory();
        try (var entries = Files.list(dir)) {
            assertThat(entries.toList()).as("the check leaves nothing behind").isEmpty();
        }
    }

    @Test
    void aFileStoreThatCannotBeWrittenIsDegradedFromTheStartAndTheStartGoesOn(@TempDir Path tmp) throws Exception {
        Path blocker = Files.writeString(tmp.resolve("a-file"), "not a directory");
        var clock = new MovableClock(T0);
        var s = PayloadService.open(new PayloadConfig("file://" + blocker.resolve("payloads"), 5120, 1 << 20,
                5_000_000, PayloadCodec.ZSTD, 0, true, 16L << 20), clock);
        var j = body(route(s));
        assertThat(j.get("status").asString()).isEqualTo("DEGRADED");
        assertThat(j.get("lastFailure").asString()).isEqualTo("startup");
        assertThat(j.get("reachable").asBoolean()).isFalse();
        assertThat(j.get("offloading").asBoolean()).isTrue();

        clock.set(T0.plus(PayloadHealth.WINDOW));
        assertThat(body(route(s)).get("status").asString()).as("only for the window").isEqualTo("UP");
    }

    @Test
    void theS3StoreRecordsOnlyACredentialChainThatDoesNotResolve() {
        var resolving = s3With(AnonymousCredentialsProvider.create());
        assertThat(resolving.startupCheck()).isInstanceOf(ObjectStore.StartupCheck.Unproven.class);
        var s = PayloadService.withStore(PayloadConfig.defaults(), resolving, new MovableClock(T0), Tsid::generate);
        s.checkAtStartup();
        assertThat(get(route(s)).body()).as("credentials prove nothing about the bucket: nothing recorded")
                .isEqualTo("{\"status\":\"UP\",\"configured\":true,\"kind\":\"s3\",\"offloading\":false,\"windowSeconds\":300}\n");

        AwsCredentialsProvider none = () -> {
            throw SdkClientException.create("Unable to load credentials from any of the providers in the chain");
        };
        var failing = s3With(none);
        assertThat(failing.startupCheck()).isInstanceOfSatisfying(ObjectStore.StartupCheck.Failed.class,
                f -> assertThat(f.reason()).contains("Unable to load credentials"));
        var degraded = PayloadService.withStore(PayloadConfig.defaults(), failing, new MovableClock(T0), Tsid::generate);
        degraded.checkAtStartup();
        var j = body(route(degraded));
        assertThat(j.get("status").asString()).isEqualTo("DEGRADED");
        assertThat(j.get("kind").asString()).isEqualTo("s3");
        assertThat(j.get("lastFailure").asString()).isEqualTo("startup");
        assertThat(j.toString()).doesNotContain("payload-bucket");
    }

    private static S3ObjectStore s3With(AwsCredentialsProvider credentials) {
        var client = S3Client.builder()
                .endpointOverride(URI.create("http://127.0.0.1:9"))
                .forcePathStyle(true)
                .region(Region.US_EAST_1)
                .credentialsProvider(credentials)
                .build();
        return new S3ObjectStore(client, "payload-bucket", "fc");
    }

    @Test
    void theWindowIsFiveMinutes() {
        assertThat(PayloadHealth.WINDOW).isEqualTo(Duration.ofMinutes(5));
    }
}
