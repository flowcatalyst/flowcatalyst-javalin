package io.flowcatalyst.platform.dispatchjob.operations;

import io.flowcatalyst.sdk.usecase.AuditMasked;

import java.util.Set;

/// The input DTO for [EditDispatchJobPayload] (audit `operation` = `EditPayloadCommand`):
/// rewrite one job's payload (spec §2.5).
///
/// @param id                 the dispatch job
/// @param payload            the new payload text
/// @param payloadContentType the new media type; `null` keeps the job's
public record EditPayloadCommand(String id, String payload, String payloadContentType) implements AuditMasked {

    private static final Set<String> MASKED = Set.of("payload");

    /// The payload is kept out of `aud_logs.operation_json`, where the command is recorded
    /// (`docs/spec/audit-redaction.md`): the audit row holds who and when, and the event the
    /// sizes and digests, not data that may be personal. The name rule alone would keep it.
    @Override
    public Set<String> auditMaskedFields() {
        return MASKED;
    }

    /// Never the payload.
    @Override
    public String toString() {
        return "EditPayloadCommand[id=" + id + ", payload=" + (payload == null ? "null" : payload.length() + " chars")
                + ", payloadContentType=" + payloadContentType + "]";
    }
}
