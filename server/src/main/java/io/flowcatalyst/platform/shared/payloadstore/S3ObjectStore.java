package io.flowcatalyst.platform.shared.payloadstore;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import io.flowcatalyst.platform.shared.Failures;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/// Objects in an S3 bucket under a prefix (`FC_PAYLOAD_STORE=s3://bucket/prefix`), through
/// the AWS SDK v2 sync [S3Client] the function artifact store also uses, built from the
/// default credential and region chains (environment, instance profile, ECS task role).
///
/// The platform never deletes from the bucket, so this store is not a [PayloadExpirer]: its
/// objects expire by a lifecycle rule the infrastructure sets on `<prefix>/v1/` (the
/// partition retention plus [PayloadExpirer#SLACK_DAYS], 125 days at the default 90), which
/// the platform neither writes nor checks. The role needs `s3:PutObject` and
/// `s3:GetObject` under the prefix, and `s3:ListBucket` on the bucket limited to the
/// prefix: without it S3 answers a missing key `403`, which this store reads as a store
/// failure (retryable), not as a missing object.
public final class S3ObjectStore implements ObjectStore {

    private final S3Client client;
    private final String bucket;
    /// `""` for the bucket's root, otherwise with neither a leading nor a trailing `/`.
    private final String prefix;

    public S3ObjectStore(S3Client client, String bucket, String prefix) {
        this.client = Objects.requireNonNull(client, "client");
        this.bucket = Objects.requireNonNull(bucket, "bucket");
        if (bucket.isEmpty()) {
            throw new IllegalArgumentException("s3 payload store bucket must not be empty");
        }
        this.prefix = trimSlashes(Objects.requireNonNull(prefix, "prefix"));
    }

    String objectKey(String key) {
        return prefix.isEmpty() ? key : prefix + "/" + key;
    }

    /// One `PutObject` of the whole segment.
    @Override
    public void put(String key, byte[] data) throws IOException {
        ObjectStore.requireKey(key);
        String full = objectKey(key);
        try {
            client.putObject(PutObjectRequest.builder()
                    .bucket(bucket)
                    .key(full)
                    .contentLength((long) data.length)
                    .contentType("application/octet-stream")
                    .build(), RequestBody.fromBytes(data));
        } catch (SdkException e) {
            throw failure("put_object", full, e);
        }
    }

    /// A ranged `GetObject` (`Range: bytes=<offset>-<offset+length-1>`), never reading
    /// more than `length` bytes of the body. `NoSuchKey`, `NotFound` or a bare `404` is
    /// [Range.NotFound]; a range past the end of the object (`416`, `InvalidRange`) is
    /// zero bytes; anything else is an [IOException].
    @Override
    public Range getRange(String key, long offset, long length) throws IOException {
        ObjectStore.requireKey(key);
        ObjectStore.requireRange(key, offset, length);
        String full = objectKey(key);
        var request = GetObjectRequest.builder()
                .bucket(bucket)
                .key(full)
                .range("bytes=" + offset + "-" + (offset + length - 1))
                .build();
        try (InputStream body = client.getObject(request)) {
            return new Range.Bytes(body.readNBytes((int) Math.min(length, Integer.MAX_VALUE - 8)));
        } catch (NoSuchKeyException e) {
            return new Range.NotFound(full);
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return new Range.NotFound(full);
            }
            if (e.statusCode() == 416 || "InvalidRange".equals(errorCode(e))) {
                return new Range.Bytes(new byte[0]); // the object is shorter than offset
            }
            throw failure("get_object", full, e);
        } catch (SdkException e) {
            throw failure("get_object", full, e);
        }
    }

    @Override
    public StoreKind kind() {
        return StoreKind.S3;
    }

    @Override
    public String location() {
        return prefix.isEmpty() ? bucket : bucket + "/" + prefix;
    }

    /// How long the start-up check waits for the credential chain (an instance profile
    /// answers over the network).
    static final Duration CREDENTIALS_TIMEOUT = Duration.ofSeconds(5);

    /// Resolves the client's credential chain, waiting at most [#CREDENTIALS_TIMEOUT].
    /// A chain that does not resolve is [StartupCheck.Failed]. One that resolves is only
    /// [StartupCheck.Unproven]: it says nothing of the bucket, and a request cannot either
    /// without writing an object (with only `s3:GetObject`, S3 answers a missing key `403`),
    /// so health learns whether the bucket is reachable from the first real write or read.
    /// Never a credential value in the reason.
    @Override
    public StartupCheck startupCheck() {
        var provider = client.serviceClientConfiguration().credentialsProvider();
        if (provider == null) {
            return new StartupCheck.Failed("no AWS credentials provider");
        }
        var resolving = CompletableFuture.supplyAsync(() -> provider.resolveIdentity().join(),
                task -> Thread.ofVirtual().name("payload-store-credentials").start(task));
        try {
            resolving.get(CREDENTIALS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return new StartupCheck.Unproven();
        } catch (TimeoutException _) {
            resolving.cancel(true);
            return new StartupCheck.Failed("AWS credentials did not resolve within " + CREDENTIALS_TIMEOUT.toSeconds() + " s");
        } catch (ExecutionException e) {
            return new StartupCheck.Failed("AWS credentials did not resolve: " + Failures.describe(e.getCause()));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return new StartupCheck.Failed("interrupted while resolving the AWS credentials");
        }
    }

    /// The SDK's failure with the operation and object, and a hint for the two classes
    /// that are configuration problems.
    private IOException failure(String op, String objectKey, SdkException e) {
        String where = "bucket=" + bucket + " key=" + objectKey;
        String hint = "";
        if (e instanceof S3Exception s3 && s3.statusCode() == 403) {
            hint = " (access denied: check the role's s3 permissions on the bucket and prefix)";
        } else if (String.valueOf(e.getMessage()).contains("Unable to load credentials")) {
            hint = " (credentials not resolvable by the AWS default chain)";
        }
        return new IOException("payload store: s3 " + op + " " + where + hint, e);
    }

    private static String errorCode(S3Exception e) {
        var details = e.awsErrorDetails();
        return details == null ? null : details.errorCode();
    }

    static String trimSlashes(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '/') {
            start++;
        }
        while (end > start && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(start, end);
    }
}
