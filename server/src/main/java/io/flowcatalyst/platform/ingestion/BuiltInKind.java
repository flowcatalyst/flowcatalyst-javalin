package io.flowcatalyst.platform.ingestion;

import java.util.List;
import java.util.Optional;

/// The eight source kinds the platform itself knows (`docs/spec/ingestion.md`
/// §2.2), as a source's `kind` writes them. A vendor's kind (MiX, WebIQ,
/// `camel-route`) is none of these: it is a runtime extension's, stored as
/// [#CUSTOM] with its name as the source's `type` (owner ruling: extensions,
/// not built-in kinds).
public enum BuiltInKind {
    HTTP("http"),
    SFTP("sftp"),
    S3("s3"),
    SQS("sqs"),
    RABBITMQ("rabbitmq"),
    DATABASE_POLL("database-poll"),
    API_POLL("api-poll"),
    CUSTOM("custom");

    private final String wire;

    BuiltInKind(String wire) {
        this.wire = wire;
    }

    /// The name a definition writes (`"database-poll"`).
    public String wire() {
        return wire;
    }

    /// The kind written `name`; empty for any other name, an extension's included.
    public static Optional<BuiltInKind> fromWire(String name) {
        for (BuiltInKind k : values()) {
            if (k.wire.equals(name)) return Optional.of(k);
        }
        return Optional.empty();
    }

    /// Whether `name` is one of the eight.
    public static boolean isBuiltIn(String name) {
        return fromWire(name).isPresent();
    }

    /// The eight names, in the platform's order (custom included).
    public static List<String> names() {
        return List.of(HTTP.wire, SFTP.wire, S3.wire, SQS.wire, RABBITMQ.wire, DATABASE_POLL.wire, API_POLL.wire, CUSTOM.wire);
    }

    /// Whether exactly one runtime may run a source of this kind at a time:
    /// a polled source would be read twice by two runtimes; a queue or an HTTP
    /// endpoint is shared safely; nothing says an extension's source can run
    /// twice at once, so it is single-owner.
    public boolean singleOwner() {
        return switch (this) {
            case HTTP, SQS, RABBITMQ -> false;
            case SFTP, S3, DATABASE_POLL, API_POLL, CUSTOM -> true;
        };
    }
}
