package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.audit.AuditLog;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionFailure;
import io.flowcatalyst.platform.ingestion.IngestionFailureRepository;
import io.flowcatalyst.platform.ingestion.IngestionVersion;
import io.flowcatalyst.platform.ingestion.Problems;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.operations.SaveResult;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/// The wire shapes of the ingestion routes (`docs/spec/ingestion.md` §8.12),
/// field for field and in Go's order (the lockfile's `IngestionResponse`,
/// `IngestionVersionResponse` and the rest). `null` and an empty list are left
/// out where Go's `omitempty` leaves them out.
public final class IngestionDtos {

    private IngestionDtos() {
    }

    // ── Requests ─────────────────────────────────────────────────────────

    /// The definition a request carries at its top level (`name`,
    /// `keepFailedPayloads`, `source`, `split`, `target`), read strictly
    /// (400 `INGESTION_INVALID` with the reader's words); the request's other
    /// fields are not part of it.
    static Definition definitionOf(JsonNode body) {
        ObjectNode d = JsonNodeFactory.instance.objectNode();
        for (String field : List.of("name", "keepFailedPayloads", "source", "split", "target")) {
            if (body.has(field)) d.set(field, body.get(field));
        }
        return switch (Definition.fromJson(d)) {
            case io.flowcatalyst.sdk.result.Result.Ok<Definition, Definition.ParseError>(Definition ok) -> ok;
            case io.flowcatalyst.sdk.result.Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) ->
                    throw UseCaseException.validation(Problems.CODE, why.message());
        };
    }

    /// A text field of a request: absent or `null` is `null`.
    static String text(JsonNode body, String field) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull()) return null;
        if (!v.isString()) throw UseCaseException.validation("INVALID_JSON", field + " must be a string");
        return v.asString();
    }

    /// A flag of a request: absent or `null` is `null`.
    static Boolean flag(JsonNode body, String field) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull()) return null;
        if (!v.isBoolean()) throw UseCaseException.validation("INVALID_JSON", field + " must be a boolean");
        return v.asBoolean();
    }

    /// A whole number of a request: absent or `null` is 0.
    static int number(JsonNode body, String field) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull()) return 0;
        if (!v.isIntegralNumber() || !v.canConvertToInt()) {
            throw UseCaseException.validation("INVALID_JSON", field + " must be an integer");
        }
        return v.asInt();
    }

    // ── Responses ────────────────────────────────────────────────────────

    /// What a create or update did (`IngestionSaveOutcome`).
    public record SaveOutcome(String outcome, int version, boolean awaitingPromote, String message) {
        static SaveOutcome of(SaveResult r) {
            return new SaveOutcome(r.outcome().name(), r.version(), r.awaitingPromote(), r.message());
        }
    }

    /// Where the settings stand (`IngestionConfigStatus`).
    public record ConfigStatus(String key, String status, List<Problems.FieldError> problems, Instant updatedAt) {
        static ConfigStatus of(Resolved r) {
            return new ConfigStatus(r.key(), r.status().name(), r.problems().isEmpty() ? null : r.problems().errors(), r.updatedAt());
        }
    }

    /// One ingestion with its application's code and its client's identifier (`IngestionResponse`).
    public record IngestionResponse(String id, String applicationId, String applicationCode, String clientId,
                                    String clientIdentifier, String code, String status, int version, int latestVersion,
                                    String name, Boolean keepFailedPayloads, JsonNode source, JsonNode split, JsonNode target,
                                    String managedBy, String runtimeNotice, SaveOutcome save, List<String> warnings,
                                    ConfigStatus config, int notices, String latestNotice, Instant latestNoticeAt,
                                    Instant createdAt, Instant updatedAt) {

        static IngestionResponse of(Ingestion i, String applicationCode, String clientIdentifier, Resolved shown,
                                    String runtimeNotice, IngestionFailureRepository.Notices notices) {
            ObjectNode d = i.definition().toJson();
            return new IngestionResponse(i.id(), i.applicationId(), applicationCode, i.clientId(), clientIdentifier, i.code(),
                    i.active() ? "ACTIVE" : "PAUSED", i.version(), i.latestVersion(), d.get("name").asString(),
                    i.definition().keepFailedPayloads() ? Boolean.TRUE : null, d.get("source"), d.get("split"), d.get("target"),
                    i.managedBy(), runtimeNotice, null, orNull(shown.warnings()), ConfigStatus.of(shown), notices.count(),
                    notices.count() > 0 ? notices.latestMessage() : null, notices.count() > 0 ? notices.latestAt() : null,
                    i.createdAt(), i.updatedAt());
        }

        /// The same answer with what the save that answered did, and the
        /// warnings of the definition just saved added to its own.
        IngestionResponse withSave(SaveOutcome s, List<String> savedWarnings) {
            List<String> merged = new ArrayList<>(warnings == null ? List.of() : warnings);
            for (String w : savedWarnings) {
                if (!merged.contains(w)) merged.add(w);
            }
            return new IngestionResponse(id, applicationId, applicationCode, clientId, clientIdentifier, code, status, version,
                    latestVersion, name, keepFailedPayloads, source, split, target, managedBy, runtimeNotice, s, orNull(merged),
                    config, notices, latestNotice, latestNoticeAt, createdAt, updatedAt);
        }
    }

    public record IngestionListResponse(List<IngestionResponse> ingestions, String nextCursor, boolean hasMore) {
    }

    /// One saved version (`IngestionVersionResponse`).
    public record IngestionVersionResponse(String id, int version, boolean live, boolean draft, String digest, String name,
                                           Boolean keepFailedPayloads, JsonNode source, JsonNode split, JsonNode target,
                                           SaveOutcome save, List<String> warnings, String note, String appliedFrom,
                                           String createdBy, Instant createdAt) {

        /// `v` of an ingestion whose live version is `liveVersion` (0 while none is).
        static IngestionVersionResponse of(IngestionVersion v, int liveVersion) {
            ObjectNode d = v.definition().toJson();
            return new IngestionVersionResponse(v.id(), v.number(), v.number() == liveVersion, v.number() > liveVersion,
                    v.digest() == null || v.digest().isEmpty() ? null : v.digest(), d.get("name").asString(),
                    v.definition().keepFailedPayloads() ? Boolean.TRUE : null, d.get("source"), d.get("split"), d.get("target"),
                    null, null, v.note(), v.appliedFrom(), v.createdBy(), v.createdAt());
        }

        IngestionVersionResponse withSave(SaveOutcome s, List<String> w) {
            return new IngestionVersionResponse(id, version, live, draft, digest, name, keepFailedPayloads, source, split, target,
                    s, orNull(w), note, appliedFrom, createdBy, createdAt);
        }
    }

    public record IngestionVersionListResponse(List<IngestionVersionResponse> versions) {
    }

    /// One audit-log row about an ingestion.
    public record IngestionHistoryEntry(String id, String operation, String principalId, String principalName, JsonNode details,
                                        Instant performedAt) {
        static IngestionHistoryEntry of(AuditLog l) {
            return new IngestionHistoryEntry(l.id(), l.operation(), l.principalId(), l.principalName(),
                    l.operationJson() == null || l.operationJson().isNull() ? null : l.operationJson(), l.performedAt());
        }
    }

    public record IngestionHistoryResponse(List<IngestionHistoryEntry> entries, boolean hasMore) {
    }

    /// One failure a runtime reported (`IngestionFailureResponse`).
    public record IngestionFailureResponse(String id, String runtimeId, Integer version, String kind, String category,
                                           String message, long afterRecords, String excerpt, Instant occurredAt,
                                           Instant createdAt, Instant dismissedAt, String dismissedBy) {
        static IngestionFailureResponse of(IngestionFailure f) {
            return new IngestionFailureResponse(f.id(), f.runtimeId(), f.version(), f.kind(), f.category().wire(), f.message(),
                    f.afterRecords(), f.excerpt(), f.occurredAt(), f.createdAt(), f.dismissedAt(), f.dismissedBy());
        }
    }

    public record IngestionFailureListResponse(List<IngestionFailureResponse> failures, String nextCursor, boolean hasMore) {
    }

    /// A source kind a definition can use (`IngestionSourceKindResponse`).
    public record IngestionSourceKindResponse(String kind, String description, boolean builtIn, boolean singleOwner,
                                              String requiredPermission, JsonNode settings) {
    }

    public record IngestionSourceKindListResponse(List<IngestionSourceKindResponse> kinds) {
    }

    private static List<String> orNull(List<String> l) {
        return l == null || l.isEmpty() ? null : List.copyOf(l);
    }

    /// A queued test and, once a runtime has answered, its result (Go
    /// `IngestionTestResponse`). A runtime tries the source once from its own
    /// network with its own secrets and dispatches nothing; no secret is in it.
    ///
    /// @param kind      the source kind a runtime must carry to take the test
    /// @param status    `PENDING`, `RUNNING`, `DONE` or `EXPIRED`, as it reads now
    /// @param runtimeId the runtime that took it
    /// @param steps     what the runtime did; left out when there are none (Go `omitempty`)
    /// @param notice    set while no live runtime carries the kind: the test waits, nothing has failed
    public record IngestionTestResponse(String id, String ingestionId, String kind, String status, String runtimeId,
                                        java.time.Instant createdAt, java.time.Instant expiresAt, java.time.Instant completedAt,
                                        String outcome, List<String> steps, Long records, String excerpt, String notice) {

        static IngestionTestResponse of(io.flowcatalyst.platform.ingestion.IngestionTestRequest t,
                                        io.flowcatalyst.platform.ingestion.IngestionTestRequest.Status status, String notice) {
            var r = t.result();
            return new IngestionTestResponse(t.id(), t.ingestionId(), t.kind(), status.name(), t.claimedBy(), t.createdAt(),
                    t.expiresAt(), t.completedAt(), r == null ? null : r.outcome().name(),
                    r == null || r.steps().isEmpty() ? null : r.steps(), r == null ? null : r.records(),
                    r == null ? null : r.excerpt(), notice);
        }
    }
}
