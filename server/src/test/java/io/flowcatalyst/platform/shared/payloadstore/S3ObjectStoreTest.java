package io.flowcatalyst.platform.shared.payloadstore;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.err;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.payloadOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [S3ObjectStore] driven through the real AWS SDK client against [PayloadFakeS3]: the
/// prefix, the inclusive range header, never more than the range, the not-found answers,
/// `416`, and a failure that is neither.
class S3ObjectStoreTest {

    private PayloadFakeS3 fake;

    @BeforeEach
    void start() throws Exception {
        fake = PayloadFakeS3.start();
    }

    @AfterEach
    void stop() {
        fake.close();
    }

    private static byte[] bytes(ObjectStore.Range r) {
        return ((ObjectStore.Range.Bytes) r).bytes();
    }

    @Test
    void putPrefixesTheKey() throws Exception {
        var s = new S3ObjectStore(fake.client(), "payloads-bucket", "/fc/payloads/");
        s.put("v1/clt_A/2026-11-20/K", "segment".getBytes(StandardCharsets.UTF_8));
        var put = fake.requests.getLast();
        assertThat(put.path()).isEqualTo("/payloads-bucket/fc/payloads/v1/clt_A/2026-11-20/K");
        assertThat(put.bodyLength()).isEqualTo(7);
        assertThat(put.contentType()).isEqualTo("application/octet-stream");
        assertThat(s.location()).isEqualTo("payloads-bucket/fc/payloads");

        var noPrefix = new S3ObjectStore(fake.client(), "b", "");
        noPrefix.put("v1/_/2026-11-20/K", new byte[] {1});
        assertThat(fake.requests.getLast().path()).as("the key at the bucket's root").isEqualTo("/b/v1/_/2026-11-20/K");

        int before = fake.requests.size();
        assertThatThrownBy(() -> s.put("../x", new byte[] {1})).isInstanceOf(IllegalArgumentException.class);
        assertThat(fake.requests).as("a bad key is refused before any request").hasSize(before);
    }

    @Test
    void anAccessDeniedPutSaysSo() {
        var s = new S3ObjectStore(fake.client(), "b", "fc/payloads");
        fake.putFailure = new PayloadFakeS3.Failure(403, "AccessDenied");
        assertThatThrownBy(() -> s.put("v1/_/2026-11-20/K", new byte[] {1}))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("access denied")
                .hasMessageContaining("fc/payloads/v1/_/2026-11-20/K");
    }

    @Test
    void getRange() throws Exception {
        var s = new S3ObjectStore(fake.client(), "b", "pfx");
        fake.objects.put("/b/pfx/v1/_/2026-11-20/K", "0123456789".getBytes(StandardCharsets.UTF_8));

        assertThat(new String(bytes(s.getRange("v1/_/2026-11-20/K", 2, 4)), StandardCharsets.UTF_8)).isEqualTo("2345");
        assertThat(fake.requests.getLast().range()).as("inclusive end").isEqualTo("bytes=2-5");
        assertThat(fake.requests.getLast().path()).isEqualTo("/b/pfx/v1/_/2026-11-20/K");

        // Never more than the range, whatever the body holds.
        fake.ignoreRange = true;
        assertThat(new String(bytes(s.getRange("v1/_/2026-11-20/K", 0, 4)), StandardCharsets.UTF_8)).isEqualTo("0123");
        fake.ignoreRange = false;

        assertThatThrownBy(() -> s.getRange("v1/_/2026-11-20/K", 0, 0)).as("an empty range is refused")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{0} {1} -> not found")
    @CsvSource({"404, NoSuchKey", "404, NotFound", "404, ''"})
    void notFound(int status, String code) throws Exception {
        var s = new S3ObjectStore(fake.client(), "b", "pfx");
        fake.getFailure = new PayloadFakeS3.Failure(status, code.isEmpty() ? null : code);
        assertThat(s.getRange("v1/_/2026-11-20/K", 0, 4)).isInstanceOf(ObjectStore.Range.NotFound.class);
    }

    @ParameterizedTest(name = "{0} {1} -> zero bytes")
    @CsvSource({"416, InvalidRange", "416, ''"})
    void aRangePastTheEndIsZeroBytes(int status, String code) throws Exception {
        var s = new S3ObjectStore(fake.client(), "b", "pfx");
        fake.getFailure = new PayloadFakeS3.Failure(status, code.isEmpty() ? null : code);
        assertThat(bytes(s.getRange("v1/_/2026-11-20/K", 100, 4))).isEmpty();
    }

    @ParameterizedTest(name = "{0} {1} -> a store failure")
    @CsvSource({"503, SlowDown", "500, InternalError", "403, AccessDenied"})
    void anyOtherAnswerIsAFailure(int status, String code) {
        var s = new S3ObjectStore(fake.client(), "b", "pfx");
        fake.getFailure = new PayloadFakeS3.Failure(status, code);
        assertThatThrownBy(() -> s.getRange("v1/_/2026-11-20/K", 0, 4)).isInstanceOf(IOException.class);
    }

    @Test
    void aRefusedConnectionIsAFailure() throws Exception {
        var s = new S3ObjectStore(fake.client(), "b", "pfx");
        fake.close();
        assertThatThrownBy(() -> s.getRange("v1/_/2026-11-20/K", 0, 4)).isInstanceOf(IOException.class);
    }

    /// Through the service: what was written resolves; S3's not-found is a missing payload,
    /// its failure an unavailable store.
    @Test
    void throughTheService() {
        var s = Payloads.service(PayloadConfig.defaults(), new S3ObjectStore(fake.client(), "b", "pfx"));
        byte[] payload = payloadOf(9000, 7);
        var row = ok(s.prepare(List.of(new PayloadItem("clt_A", Instant.parse("2026-10-03T08:00:00Z"), payload))).getFirst());
        assertThat(row.offloaded()).isTrue();
        assertThat(fake.objects.keySet()).singleElement().asString().startsWith("/b/pfx/v1/clt_A/2026-11-20/");
        assertThat(ok(s.resolve(Payloads.stored(row)))).isEqualTo(payload);

        String other = new PayloadRef("v1/_/2026-11-20/K2", 0, 10, PayloadCodec.ZSTD, 0).stored();
        assertThat(err(s.resolve(new StoredPayload.Offloaded("p2", other, 10)))).isInstanceOf(ReadFailure.Missing.class);
        fake.getFailure = new PayloadFakeS3.Failure(500, "InternalError");
        assertThat(err(s.resolve(new StoredPayload.Offloaded("p3", other, 10)))).isInstanceOf(ReadFailure.StoreUnavailable.class);
    }

    @Test
    void openReadsTheBucketAndPrefix() {
        var store = ObjectStores.open("s3://payloads-bucket/fc/payloads/", fake::client).orElseThrow();
        assertThat(store.kind()).isEqualTo(StoreKind.S3);
        assertThat(store.location()).isEqualTo("payloads-bucket/fc/payloads");
        assertThat(ObjectStores.open("s3://bucket", fake::client).orElseThrow().location()).isEqualTo("bucket");
    }
}
