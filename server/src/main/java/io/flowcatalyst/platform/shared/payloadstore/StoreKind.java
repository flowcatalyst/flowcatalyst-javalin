package io.flowcatalyst.platform.shared.payloadstore;

/// The kind of a payload store, as health reports it (`kind`): never its bucket, prefix
/// or directory.
public enum StoreKind {
    /// `s3://bucket/prefix`.
    S3("s3"),
    /// `file:///abs/path`.
    FILE("file"),
    /// In memory, for tests.
    MEMORY("memory");

    private final String wireName;

    StoreKind(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
