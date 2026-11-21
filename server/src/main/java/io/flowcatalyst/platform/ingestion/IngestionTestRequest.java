package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.db.generated.tables.records.IngTestRequestsRecord;
import io.flowcatalyst.platform.shared.database.VisibilitySql;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.result.Result;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.Record4;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.APP_APPLICATIONS;
import static io.flowcatalyst.db.generated.Tables.ING_INGESTIONS;
import static io.flowcatalyst.db.generated.Tables.ING_TEST_REQUESTS;
import static io.flowcatalyst.db.generated.Tables.TNT_CLIENTS;

/// A "test connection" request (`docs/spec/ingestion.md` §13.4; Go
/// `testrequest.go`): queued by an operator, pulled by a runtime that carries
/// the kind at its next poll, answered through the runtime's report. A runtime
/// tries the source once from its own network with its own secrets and
/// dispatches nothing; no secret is in the result.
///
/// @param ingestionId      the saved ingestion tested; `null` for a definition not saved yet
/// @param kind             the kind a runtime must carry ([SourceKinds#runKind])
/// @param definition       the effective definition to try (never one that names a config entry)
/// @param status           as stored: [Status#PENDING], [Status#RUNNING] or [Status#DONE]; read it through [#effectiveStatus]
/// @param claimedBy        the runtime that took it; `null` until one did
/// @param result           the runtime's answer; `null` until it answered
/// @param completedAt      when it was answered; `null` until then
/// @param applicationCode  filled in by a claiming poll, so the runtime can address the secrets; `""` when read by id
/// @param clientIdentifier filled in by a claiming poll; `""` when read by id
/// @param ingestionCode    filled in by a claiming poll for a saved ingestion; `""` otherwise
public record IngestionTestRequest(String id, String ingestionId, String applicationId, String clientId, String kind,
                                   Definition definition, Status status, String claimedBy, TestResult result,
                                   Instant createdAt, Instant expiresAt, Instant completedAt,
                                   String applicationCode, String clientIdentifier, String ingestionCode) {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionTestRequest.class);

    /// How long a request stays open for a runtime to take and answer; after it
    /// the request reads as [Status#EXPIRED] (Go `TestRequestTTL`).
    public static final Duration TTL = Duration.ofMinutes(2);

    /// The most requests one poll takes (Go `maxTestsPerPoll`).
    public static final int MAX_PER_POLL = 10;

    public IngestionTestRequest {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(applicationId, "applicationId");
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        applicationCode = applicationCode == null ? "" : applicationCode;
        clientIdentifier = clientIdentifier == null ? "" : clientIdentifier;
        ingestionCode = ingestionCode == null ? "" : ingestionCode;
    }

    /// Where a request is. [#EXPIRED] is never stored: an open request past its
    /// expiry reads as it ([#effectiveStatus]), so no sweep has to move it.
    public enum Status {
        /// Queued; no runtime has taken it.
        PENDING,
        /// A runtime took it and is trying the source.
        RUNNING,
        /// The runtime that took it answered in time.
        DONE,
        /// Nobody answered before it expired (read only, never stored).
        EXPIRED;

        /// A stored status; empty for anything else, [#EXPIRED] included.
        static Optional<Status> fromStored(String s) {
            return switch (s) {
                case "PENDING" -> Optional.of(PENDING);
                case "RUNNING" -> Optional.of(RUNNING);
                case "DONE" -> Optional.of(DONE);
                default -> Optional.empty();
            };
        }
    }

    /// What a runtime found when it tried the source once, as the contract names it.
    public enum Outcome {
        RESULTS, NO_RESULTS, REFUSED, FAILED, NOT_SUPPORTED;

        public static Optional<Outcome> fromWire(String s) {
            for (Outcome o : values()) {
                if (o.name().equals(s)) return Optional.of(o);
            }
            return Optional.empty();
        }
    }

    /// A runtime's answer: it logged in and asked as the route would and
    /// dispatched nothing. No secret or token is in it.
    ///
    /// @param steps   what happened, step by step, for a person
    /// @param records how many records the split made of the answer; `null` when it did not say
    /// @param excerpt the start of the answer; kept only for a definition that keeps failed payloads
    public record TestResult(Outcome outcome, List<String> steps, Long records, String excerpt) {
        public TestResult {
            Objects.requireNonNull(outcome, "outcome");
            steps = List.copyOf(steps);
        }

        /// Go's `json.Marshal(TestResult)`: `records` and `excerpt` left out when not set.
        JSONB toJsonb() {
            ObjectNode o = Json.MAPPER.createObjectNode().put("outcome", outcome.name());
            var a = o.putArray("steps");
            steps.forEach(a::add);
            if (records != null) o.put("records", records);
            if (excerpt != null) o.put("excerpt", excerpt);
            return JSONB.jsonb(Json.write(o));
        }
    }

    /// A runtime's answer to a request it took.
    public record TestAnswer(String testId, TestResult result) {
        public TestAnswer {
            Objects.requireNonNull(testId, "testId");
            Objects.requireNonNull(result, "result");
        }
    }

    /// The status a reader sees at `now`: an open request ([Status#PENDING] or
    /// [Status#RUNNING]) at or past its expiry is [Status#EXPIRED]; an answer
    /// does not expire (Go `EffectiveStatus`).
    public Status effectiveStatus(Instant now) {
        return switch (status) {
            case PENDING, RUNNING -> now.isBefore(expiresAt) ? status : Status.EXPIRED;
            case DONE -> Status.DONE;
            case EXPIRED -> Status.EXPIRED; // never stored; kept as read
        };
    }

    // ── the table ──────────────────────────────────────────────────────────

    /// Queues a request to try `def`'s source, for a runtime that carries its
    /// kind to take at its next poll (Go `QueueTest`). `ingestionId` names the
    /// saved ingestion tested, `null` for a definition not saved yet.
    static IngestionTestRequest queue(DSLContext dsl, String ingestionId, String applicationId, String clientId,
                                      Definition def, String requestedBy, Instant now) {
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        var t = new IngestionTestRequest(EntityType.INGESTION_TEST.generate(), ingestionId, applicationId, clientId,
                SourceKinds.runKind(def.source()), def, Status.PENDING, null, null, at, at.plus(TTL), null, "", "", "");
        var T = ING_TEST_REQUESTS;
        dsl.insertInto(T)
                .set(T.ID, t.id()).set(T.INGESTION_ID, ingestionId).set(T.APPLICATION_ID, applicationId)
                .set(T.CLIENT_ID, clientId).set(T.KIND, t.kind()).set(T.DEFINITION, JSONB.jsonb(GoJson.write(def.toJson())))
                .set(T.STATUS, Status.PENDING.name()).set(T.REQUESTED_BY, requestedBy)
                .set(T.CREATED_AT, utc(t.createdAt())).set(T.EXPIRES_AT, utc(t.expiresAt()))
                .execute();
        return t;
    }

    /// A request by id (Go `FindTest`); empty when there is none.
    ///
    /// @throws CorruptRowException a row that does not read
    static Optional<IngestionTestRequest> find(DSLContext dsl, String id) {
        return dsl.selectFrom(ING_TEST_REQUESTS).where(ING_TEST_REQUESTS.ID.eq(id)).fetchOptional()
                .map(r -> read(r).orElseThrow(why -> new IngestionRepository.CorruptIngestionException("ingestion test request",
                        r.getId(), why)));
    }

    /// Takes the pending requests of the kinds `carried` that `reach` reaches,
    /// at most [#MAX_PER_POLL], oldest first, for `runtimeId` (Go `claimTests`),
    /// in the poll's transaction `t`. `SKIP LOCKED` lets runtimes polling
    /// together take different requests, never the same one. A request that does
    /// not read, or that still names a config entry, is not answered and
    /// expires unanswered (logged).
    static List<IngestionTestRequest> claim(DSLContext t, String runtimeId, Instant now, List<String> carried,
                                            IngestionReach.ListReach reach) {
        var T = ING_TEST_REQUESTS;
        List<Condition> where = new ArrayList<>(List.of(T.STATUS.eq(Status.PENDING.name()), T.EXPIRES_AT.gt(utc(now)),
                T.KIND.in(carried), VisibilitySql.toCondition(reach.clients(), T.CLIENT_ID)));
        switch (reach.applications()) {
            case IngestionRepository.Applications.All _ -> {
            }
            case IngestionRepository.Applications.Only only -> where.add(T.APPLICATION_ID.in(only.applicationIds()));
        }
        var pick = DSL.select(T.ID).from(T).where(where).orderBy(T.CREATED_AT).limit(MAX_PER_POLL).forUpdate().skipLocked();
        List<IngTestRequestsRecord> rows = new ArrayList<>(t.update(T).set(T.STATUS, Status.RUNNING.name())
                .set(T.CLAIMED_BY, runtimeId).where(T.ID.in(pick)).returning().fetch());
        if (rows.isEmpty()) return List.of();
        rows.sort(Comparator.comparing(IngTestRequestsRecord::getCreatedAt).thenComparing(IngTestRequestsRecord::getId));
        Map<String, Record4<String, String, String, String>> refs = new HashMap<>();
        var I = ING_INGESTIONS;
        for (var r : t.select(T.ID, APP_APPLICATIONS.CODE, TNT_CLIENTS.IDENTIFIER, I.CODE).from(T)
                .join(APP_APPLICATIONS).on(APP_APPLICATIONS.ID.eq(T.APPLICATION_ID))
                .join(TNT_CLIENTS).on(TNT_CLIENTS.ID.eq(T.CLIENT_ID))
                .leftJoin(I).on(I.ID.eq(T.INGESTION_ID))
                .where(T.ID.in(rows.stream().map(IngTestRequestsRecord::getId).toList()))
                .fetch()) {
            refs.put(r.value1(), r);
        }
        List<IngestionTestRequest> out = new ArrayList<>(rows.size());
        for (var row : rows) {
            Optional<IngestionTestRequest> read = readable(row);
            if (read.isEmpty()) continue; // logged by read; the request expires unanswered
            IngestionTestRequest r = read.get();
            if (r.definition().source() instanceof Source.Configured) {
                // A request is queued with the effective definition; one that names an entry
                // has no settings to try, and a runtime never sees a reference.
                LOG.atError().setMessage("ingestion test request names a config entry").addKeyValue("id", row.getId()).log();
                continue;
            }
            var ref = refs.get(row.getId());
            out.add(ref == null ? r : r.named(ref.value2(), ref.value3(), ref.value4()));
        }
        return out;
    }

    /// Stores `runtimeId`'s answer `a` to a request it took (Go `answerTest`), in
    /// the report's transaction `t`. An answer to a request that does not
    /// exist, that it did not take, that expired or that is answered already is
    /// dropped. The excerpt is kept only if the tested definition keeps failed
    /// payloads; NUL characters are dropped from it and from every step.
    static void answer(DSLContext t, String runtimeId, Instant now, TestAnswer a) {
        Optional<IngestionTestRequest> found;
        Optional<IngTestRequestsRecord> row = t.selectFrom(ING_TEST_REQUESTS).where(ING_TEST_REQUESTS.ID.eq(a.testId())).fetchOptional();
        if (row.isEmpty()) return;
        found = readable(row.get());
        if (found.isEmpty()) return; // logged by read; nothing to answer
        TestResult res = a.result();
        String excerpt = found.get().definition().keepFailedPayloads() ? IngestionRuntime.stripNul(res.excerpt()) : null;
        List<String> steps = res.steps().stream().map(IngestionRuntime::stripNul).toList();
        complete(t, a.testId(), runtimeId, new TestResult(res.outcome(), steps, res.records(), excerpt), now);
    }

    /// Records the answer; false when the request is not open for `runtimeId`
    /// (not taken by it, answered already, or expired) (Go `completeTest`).
    static boolean complete(DSLContext t, String id, String runtimeId, TestResult result, Instant now) {
        var T = ING_TEST_REQUESTS;
        return t.update(T).set(T.STATUS, Status.DONE.name()).set(T.RESULT, result.toJsonb()).set(T.COMPLETED_AT, utc(now))
                .where(T.ID.eq(id).and(T.STATUS.eq(Status.RUNNING.name())).and(T.CLAIMED_BY.eq(runtimeId))
                        .and(T.EXPIRES_AT.gt(utc(now))))
                .execute() == 1;
    }

    private IngestionTestRequest named(String applicationCode, String clientIdentifier, String ingestionCode) {
        return new IngestionTestRequest(id, ingestionId, applicationId, clientId, kind, definition, status, claimedBy, result,
                createdAt, expiresAt, completedAt, applicationCode, clientIdentifier, ingestionCode == null ? "" : ingestionCode);
    }

    /// A row as a request, or why it does not read (logged).
    private static Result<IngestionTestRequest, String> read(IngTestRequestsRecord row) {
        Definition def;
        try {
            var parsed = Definition.fromJson(Json.MAPPER.readTree(row.getDefinition().data()));
            switch (parsed) {
                case Result.Ok<Definition, Definition.ParseError>(Definition d) -> def = d;
                case Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) -> {
                    return unreadable(row, "definition: " + why.message());
                }
            }
        } catch (JacksonException e) {
            return unreadable(row, "definition: " + e.getMessage());
        }
        Optional<Status> status = Status.fromStored(row.getStatus());
        if (status.isEmpty()) return unreadable(row, "status " + row.getStatus());
        TestResult result = null;
        if (row.getResult() != null) {
            try {
                JsonNode r = Json.MAPPER.readTree(row.getResult().data());
                Optional<Outcome> outcome = Outcome.fromWire(r.path("outcome").asString(""));
                if (outcome.isEmpty()) return unreadable(row, "result: outcome " + r.path("outcome"));
                List<String> steps = new ArrayList<>();
                r.path("steps").forEach(s -> steps.add(s.asString()));
                result = new TestResult(outcome.get(), steps, r.hasNonNull("records") ? r.get("records").asLong() : null,
                        r.hasNonNull("excerpt") ? r.get("excerpt").asString() : null);
            } catch (JacksonException e) {
                return unreadable(row, "result: " + e.getMessage());
            }
        }
        return Result.ok(new IngestionTestRequest(row.getId(), row.getIngestionId(), row.getApplicationId(), row.getClientId(),
                row.getKind(), def, status.get(), row.getClaimedBy(), result, row.getCreatedAt().toInstant(),
                row.getExpiresAt().toInstant(), row.getCompletedAt() == null ? null : row.getCompletedAt().toInstant(), "", "", ""));
    }

    private static Optional<IngestionTestRequest> readable(IngTestRequestsRecord row) {
        return switch (read(row)) {
            case Result.Ok<IngestionTestRequest, String>(IngestionTestRequest r) -> Optional.of(r);
            case Result.Err<IngestionTestRequest, String> _ -> Optional.empty();
        };
    }

    private static Result<IngestionTestRequest, String> unreadable(IngTestRequestsRecord row, String why) {
        LOG.atError().setMessage("ingestion test request does not parse").addKeyValue("id", row.getId())
                .addKeyValue("err", why).log();
        return Result.err(why);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
