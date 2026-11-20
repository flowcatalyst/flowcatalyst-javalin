package io.flowcatalyst.platform.shared.payloadstore;

import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;

import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Supplier;

/// The store `FC_PAYLOAD_STORE` names (Go hand-off section 5):
///
/// | Value | Store |
/// |---|---|
/// | empty | none: nothing is offloaded |
/// | `s3://bucket/prefix` | [S3ObjectStore] in `bucket`, keys under `prefix` (optional, trimmed of `/`) |
/// | `file:///abs/path` | [FileObjectStore] rooted at the absolute directory `/abs/path` |
///
/// Anything else stops the server: [#open] throws [IllegalStateException] naming the
/// variable. The value is taken as written, as Go takes it: no percent-decoding.
public final class ObjectStores {

    static final String S3_SCHEME = "s3://";
    static final String FILE_SCHEME = "file://";

    private ObjectStores() {
    }

    /// The store `url` names, building an S3 client from the default chains when it is an
    /// S3 store.
    public static Optional<ObjectStore> open(String url) {
        return open(url, ObjectStores::defaultS3Client);
    }

    /// [#open(String)] with the S3 client supplied: for tests against a fake endpoint.
    static Optional<ObjectStore> open(String url, Supplier<S3Client> s3Client) {
        String value = url == null ? "" : url.strip();
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.startsWith(S3_SCHEME)) {
            String rest = value.substring(S3_SCHEME.length());
            int slash = rest.indexOf('/');
            String bucket = slash < 0 ? rest : rest.substring(0, slash);
            String prefix = slash < 0 ? "" : rest.substring(slash + 1);
            if (bucket.isEmpty()) {
                throw new IllegalStateException("FC_PAYLOAD_STORE: s3:// URL missing bucket: \"" + value + "\"");
            }
            S3Client client;
            try {
                client = s3Client.get();
            } catch (SdkException e) {
                // Most often no region: AWS_REGION (or a profile's region) must be set.
                throw new IllegalStateException("FC_PAYLOAD_STORE: cannot build the S3 client for \"" + value
                        + "\" (is AWS_REGION set?)", e);
            }
            return Optional.of(new S3ObjectStore(client, bucket, prefix));
        }
        if (value.startsWith(FILE_SCHEME)) {
            String dir = value.substring(FILE_SCHEME.length());
            if (!dir.startsWith("/")) {
                throw new IllegalStateException(
                        "FC_PAYLOAD_STORE: file:// URL must name an absolute directory (file:///abs/path): \"" + value + "\"");
            }
            return Optional.of(new FileObjectStore(Path.of(dir)));
        }
        throw new IllegalStateException("FC_PAYLOAD_STORE: unsupported store URL \"" + value
                + "\": s3://bucket/prefix or file:///abs/path");
    }

    /// The default credential and region chains; the SDK's own trailing checksum is not
    /// asked for (each reference carries its CRC-32C), as for the artifact store.
    private static S3Client defaultS3Client() {
        return S3Client.builder()
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .build();
    }
}
