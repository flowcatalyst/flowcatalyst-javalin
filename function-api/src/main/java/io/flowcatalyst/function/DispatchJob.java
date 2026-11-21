package io.flowcatalyst.function;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/// A dispatch job a function asks the platform to create through [Dispatcher#dispatch]
/// (`docs/spec/function-context.md` §3a): a delivery to the webhook endpoint at `path` of
/// `target`, a function of the caller's own application.
///
/// `target` and `path` must equal one entry of the calling version's manifest `dispatches`.
/// There is deliberately no URL, connection or dispatch pool here: the platform builds the URL
/// and takes the connection and pool from that declaration. Every other component is optional
/// (`null` is the platform's default). `payload` is cloned in the constructor and again by
/// [#payload()]; `metadata` keeps its order.
///
/// ```java
/// DispatchJob job = DispatchJob.to("billing.invoices.logger", "/deliver")
///         .payload("{\"invoice\":42}".getBytes(StandardCharsets.UTF_8))
///         .subject("invoice/42")
///         .build();
/// ```
///
/// @param target         the target function's address, `app.service.name`
/// @param path           the declared literal path on the target
/// @param payload        the job's body: UTF-8 text, at most 256 KiB, JSON for a JSON content type
/// @param contentType    the payload's media type; `null` is `application/json`
/// @param code           the job's code; `null` is `<app>:function:<name>:dispatch`, and it must
///                       start with the function's application
/// @param subject        the job's subject
/// @param messageGroup   the ordering group the job belongs to
/// @param mode           the ordering mode within `messageGroup`; `null` is the platform default
/// @param correlationId  links the job to its flow; `null` is the invocation's correlation id
/// @param causationId    the id of what caused it, kept as the job's `causationId` metadata
/// @param descriptor     a short description of the job
/// @param maxRetries     the retry budget, `0` for none; `null` is the platform default
/// @param timeoutSeconds the per-attempt timeout; `null` is the platform default
/// @param dataOnly       whether the target receives the payload as the body (`null` is `true`) or
///                       the platform's envelope around it
/// @param metadata       at most 50 entries; a key may not start with `fn.`, which is the platform's
public record DispatchJob(
        String target,
        String path,
        byte[] payload,
        String contentType,
        String code,
        String subject,
        String messageGroup,
        Mode mode,
        String correlationId,
        String causationId,
        String descriptor,
        Integer maxRetries,
        Integer timeoutSeconds,
        Boolean dataOnly,
        Map<String, String> metadata) {

    /// The ordering modes of a message group.
    public enum Mode {
        IMMEDIATE, NEXT_ON_ERROR, BLOCK_ON_ERROR
    }

    public DispatchJob {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(path, "path");
        payload = Copies.bytes(payload);
        metadata = Copies.stringMap(metadata);
    }

    /// A job for `path` of `target` with nothing else set yet.
    public static Builder to(String target, String path) {
        return new Builder(target, path);
    }

    @Override
    public byte[] payload() {
        return Copies.bytes(payload);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DispatchJob other)) return false;
        return target.equals(other.target) && path.equals(other.path) && Arrays.equals(payload, other.payload)
                && Objects.equals(contentType, other.contentType) && Objects.equals(code, other.code)
                && Objects.equals(subject, other.subject) && Objects.equals(messageGroup, other.messageGroup)
                && mode == other.mode && Objects.equals(correlationId, other.correlationId)
                && Objects.equals(causationId, other.causationId) && Objects.equals(descriptor, other.descriptor)
                && Objects.equals(maxRetries, other.maxRetries) && Objects.equals(timeoutSeconds, other.timeoutSeconds)
                && Objects.equals(dataOnly, other.dataOnly) && metadata.equals(other.metadata);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(target, path, contentType, code, subject, messageGroup, mode, correlationId,
                causationId, descriptor, maxRetries, timeoutSeconds, dataOnly, metadata);
        return 31 * result + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
        return "DispatchJob[target=" + target + ", path=" + path + ", payload.length="
                + (payload == null ? 0 : payload.length) + ", contentType=" + contentType + ", code=" + code
                + ", subject=" + subject + ", messageGroup=" + messageGroup + ", mode=" + mode
                + ", correlationId=" + correlationId + ", causationId=" + causationId + ", descriptor=" + descriptor
                + ", maxRetries=" + maxRetries + ", timeoutSeconds=" + timeoutSeconds + ", dataOnly=" + dataOnly
                + ", metadata=" + metadata.keySet() + "]";
    }

    /// Builds a [DispatchJob]; every setter but [#metadata] replaces what was set before.
    public static final class Builder {
        private final String target;
        private final String path;
        private byte[] payload;
        private String contentType;
        private String code;
        private String subject;
        private String messageGroup;
        private Mode mode;
        private String correlationId;
        private String causationId;
        private String descriptor;
        private Integer maxRetries;
        private Integer timeoutSeconds;
        private Boolean dataOnly;
        private final Map<String, String> metadata = new LinkedHashMap<>();

        private Builder(String target, String path) {
            this.target = Objects.requireNonNull(target, "target");
            this.path = Objects.requireNonNull(path, "path");
        }

        public Builder payload(byte[] value) {
            this.payload = Copies.bytes(value);
            return this;
        }

        public Builder contentType(String value) {
            this.contentType = value;
            return this;
        }

        public Builder code(String value) {
            this.code = value;
            return this;
        }

        public Builder subject(String value) {
            this.subject = value;
            return this;
        }

        public Builder messageGroup(String value) {
            this.messageGroup = value;
            return this;
        }

        public Builder mode(Mode value) {
            this.mode = value;
            return this;
        }

        public Builder correlationId(String value) {
            this.correlationId = value;
            return this;
        }

        public Builder causationId(String value) {
            this.causationId = value;
            return this;
        }

        public Builder descriptor(String value) {
            this.descriptor = value;
            return this;
        }

        public Builder maxRetries(int value) {
            this.maxRetries = value;
            return this;
        }

        public Builder timeoutSeconds(int value) {
            this.timeoutSeconds = value;
            return this;
        }

        public Builder dataOnly(boolean value) {
            this.dataOnly = value;
            return this;
        }

        /// Adds one metadata entry (a repeated key replaces the earlier value, keeping its place).
        public Builder metadata(String key, String value) {
            this.metadata.put(Objects.requireNonNull(key, "key"), Objects.requireNonNull(value, "value"));
            return this;
        }

        public DispatchJob build() {
            return new DispatchJob(target, path, payload, contentType, code, subject, messageGroup, mode,
                    correlationId, causationId, descriptor, maxRetries, timeoutSeconds, dataOnly, metadata);
        }
    }
}
