package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle.NewJob;
import io.flowcatalyst.platform.event.Event;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.ingest.DispatchJobIngestMapper;
import io.flowcatalyst.platform.ingest.api.PayloadRefusals;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionRecords;
import io.flowcatalyst.platform.ingestion.IngestionRecords.EventData;
import io.flowcatalyst.platform.ingestion.IngestionRecords.JobRecord;
import io.flowcatalyst.platform.ingestion.IngestionResolver;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.JobKey;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.Target;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeApi.State;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeDtos.CreateJobsResponse;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeDtos.JobResult;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/// The runtime's jobs call (`docs/spec/ingestion.md` §13.1; Go
/// `runtimeapi/jobs.go`, `events.go`): `POST
/// /api/ingestion-runtime/v1/ingestions/{id}/jobs?runtimeId=`. A runtime sends
/// the records it read; each becomes a dispatch job (or, for an EVENT target,
/// an event) under the ingestion's own target, resolved as at save: the job's
/// code, URL, pool, connection, signer, mode and client are the ingestion's,
/// so a runtime can neither choose nor alter them. A record that cannot be made
/// answers why in its own result and the others are made.
final class RuntimeJobs {

    private RuntimeJobs() {
    }

    /// An ingestion's target resolved to what its jobs carry.
    ///
    /// @param target         the effective target: its delivery URL may be the config entry's
    /// @param source         `ingestion:<application>:<code>`
    /// @param serviceAccount the connection's account when there is a connection, else the target's own; `null` unsigned
    record JobTarget(Ingestion ingestion, Target target, String source, String poolId, String connectionId,
                     String serviceAccount) {
    }

    /// A jobs request read and its records checked and prepared: what the
    /// transaction that makes the jobs is given ([IngestionRuntimeApi]'s handler).
    ///
    /// @param results    one per record; the ones still `null` are decided in the transaction
    /// @param prepared   the jobs whose payloads are ready, in record order
    /// @param preparedAt the record each prepared job came from
    /// @param keys       the external ids of the prepared jobs that have one
    record Batch(Ingestion ingestion, String runtimeId, JobResult[] results, List<NewJob> prepared, List<Integer> preparedAt,
                 List<JobKey> keys) {
    }

    /// Reads and checks a jobs request up to the transaction (Go `createJobs`'
    /// first half): the ingestion, the target, each record's own problems, the
    /// payloads. An EVENT target's records are answered here as events, and
    /// `null` is returned.
    static Batch prepare(Exchange ctx, State s) {
        String id = ctx.pathParam("id");
        String runtimeId = ctx.queryParam("runtimeId");
        Ingestion i = IngestionRuntimeApi.requireRuntimeIngestion(s, id, runtimeId, false, _ -> {
        });
        JobTarget target = resolveTarget(s, i);
        List<JobRecord> records = records(ctx.bodyAsClass(JsonNode.class));
        if (target.target().isEvent()) {
            createEvents(ctx, s, i, runtimeId, target, records);
            return null;
        }

        JobResult[] results = new JobResult[records.size()];
        List<DispatchJob> jobs = new ArrayList<>();
        List<Integer> at = new ArrayList<>(); // the record each job came from
        for (int n = 0; n < records.size(); n++) {
            JobRecord rec = records.get(n);
            Optional<String> problem = IngestionRecords.problem(rec);
            if (problem.isEmpty()) {
                try {
                    jobs.add(job(target, rec, runtimeId));
                    at.add(n);
                } catch (UseCaseException e) {
                    problem = Optional.of(e.error().message());
                }
            }
            if (problem.isPresent()) results[n] = new JobResult(n, null, problem.get(), null);
        }

        // The payloads, when the payload table is written (FC_PAYLOAD_TABLE_WRITES): prepared
        // here, before the transaction that makes the jobs, because an oversized one is written
        // to the payload store. A record whose payload is refused answers why (PAYLOAD_TOO_LARGE,
        // PAYLOAD_NOT_TEXT or, send it again, PAYLOAD_STORE_UNAVAILABLE) and makes no job.
        List<NewJob> prepared = new ArrayList<>();
        List<Integer> preparedAt = new ArrayList<>();
        var ready = s.jobs().prepare(jobs);
        for (int k = 0; k < jobs.size(); k++) {
            int n = at.get(k);
            switch (ready.get(k)) {
                case Result.Ok<NewJob, io.flowcatalyst.platform.shared.payloadstore.Refusal>(NewJob j) -> {
                    prepared.add(j);
                    preparedAt.add(n);
                }
                case Result.Err<NewJob, io.flowcatalyst.platform.shared.payloadstore.Refusal>(var why) ->
                        results[n] = new JobResult(n, null, PayloadRefusals.itemError(why), null);
            }
        }
        List<JobKey> keys = new ArrayList<>();
        for (NewJob j : prepared) {
            if (j.job().externalId() != null) keys.add(new JobKey(j.job().externalId(), j.job().id()));
        }
        return new Batch(i, runtimeId, results, prepared, preparedAt, keys);
    }

    /// Makes the batch's jobs in the transaction `tx` (Go `createJobs`' create
    /// callback): a job whose key is already held answers the holder
    /// (`existing`) and is not made. Answers how many were made.
    static int create(State s, Batch b, DbTx tx, Map<String, String> existing) {
        List<NewJob> fresh = new ArrayList<>(b.prepared().size());
        for (int k = 0; k < b.prepared().size(); k++) {
            NewJob j = b.prepared().get(k);
            int n = b.preparedAt().get(k);
            if (existing.containsKey(j.job().id())) {
                b.results()[n] = new JobResult(n, existing.get(j.job().id()), null, true);
                continue;
            }
            b.results()[n] = new JobResult(n, j.job().id(), null, null);
            fresh.add(j);
        }
        s.jobs().insertPrepared(tx, fresh);
        return fresh.size();
    }

    /// The answer once the jobs are made.
    static CreateJobsResponse answer(Batch b, int created) {
        return new CreateJobsResponse(Target.Kind.DISPATCH_JOB.name(), created, List.of(b.results()));
    }

    /// The job a record becomes under the target (Go `jobTarget.item` and
    /// `sdk.NewJobFromItem`): everything but the record is the target's, the
    /// metadata names the ingestion and the runtime, and the platform mints the id.
    static DispatchJob job(JobTarget t, JobRecord rec, String runtimeId) {
        Target target = t.target();
        DispatchJob j = DispatchJobIngestMapper.toJob(new DispatchJobIngestMapper.RawItem(
                null, rec.externalId(), "", target.code(), t.source(), rec.subject(), target.targetUrl(), rec.payload(),
                rec.payloadContentType(), target.dataOnly(), null, rec.correlationId(), t.ingestion().clientId(), null,
                t.serviceAccount(), t.poolId(), rec.messageGroup(), target.mode(), 0, null, 0, 0, null,
                List.of(new DispatchJob.Metadata("ingestionId", t.ingestion().id()), new DispatchJob.Metadata("runtimeId", runtimeId)),
                null, null, null));
        return t.connectionId() == null ? j : j.withConnectionId(t.connectionId());
    }

    /// The ingestion's target resolved as the save did (Go `resolveTarget`). A
    /// target that no longer resolves (a pool suspended, a connection deleted
    /// since) is a 409 on the ingestion, not a fault in the runtime's request.
    static JobTarget resolveTarget(State s, Ingestion i) {
        IngestionResolver resolver = s.services().resolver();
        Application app = resolver.applicationById(i.applicationId()).orElseThrow(() ->
                UseCaseException.internal("REPO", "ingestion's application not found", null));
        Resolved effective = effective(s, app.code(), i);
        Target target = effective.definition().target();
        IngestionResolver.ResolvedTarget rt;
        try {
            rt = resolver.target(app.code(), i.clientId(), target);
        } catch (UseCaseException e) {
            if (e.error() instanceof UseCaseError.Validation v) throw UseCaseException.conflict(v.code(), v.message());
            throw e;
        }
        String signer = rt.serviceAccountId();
        if (rt.connectionId() != null) {
            Connection conn = s.connections().findById(rt.connectionId()).orElseThrow(() ->
                    UseCaseException.conflict("INGESTION_TARGET_INVALID", "target.connection: the connection no longer exists"));
            signer = conn.serviceAccountId();
        }
        return new JobTarget(i, target, "ingestion:" + app.code() + ":" + i.code(), rt.poolId(), rt.connectionId(), signer);
    }

    /// The ingestion's live definition with its config entry's settings, when its
    /// source names one (Go `effective`). An entry that is missing or invalid is a
    /// 409: the ingestion is not listed to a runtime meanwhile, and one that asks
    /// anyway (it polled before the entry went) is told so.
    static Resolved effective(State s, String applicationCode, Ingestion i) {
        Resolved res = s.services().configs().resolve(applicationCode, i.clientId(), i.code(), i.definition());
        if (!res.runnable()) {
            throw UseCaseException.conflict("INGESTION_CONFIG_NOT_READY", "the ingestion's config entry " + res.key() + " is "
                    + res.status().name().toLowerCase(Locale.ROOT) + "; it runs once the entry is valid");
        }
        return res;
    }

    /// The records of a request the lockfile has validated (`records` required,
    /// at most 1,000, each with only the record's own fields).
    private static List<JobRecord> records(JsonNode body) {
        List<JobRecord> out = new ArrayList<>();
        for (JsonNode r : IngestionRuntimeApi.items(body.get("records"))) {
            out.add(new JobRecord(IngestionRuntimeApi.text(r, "payload"), IngestionRuntimeApi.text(r, "payloadContentType"),
                    IngestionRuntimeApi.text(r, "messageGroup"), IngestionRuntimeApi.text(r, "externalId"),
                    IngestionRuntimeApi.text(r, "correlationId"), IngestionRuntimeApi.text(r, "subject")));
        }
        if (out.size() > IngestionRecords.MAX_RECORDS) {
            // The schema's maxItems says so too; this holds whatever the body check lets through.
            throw UseCaseException.validation("JOBS_TOO_MANY", "a jobs request carries at most " + IngestionRecords.MAX_RECORDS
                    + " records");
        }
        return out;
    }

    // ── an EVENT target ─────────────────────────────────────────────────────

    /// Makes an event of each record, for an ingestion whose target is an EVENT
    /// (Go `createEvents`). They are stored through the repository `POST
    /// /api/events/batch` inserts through, so the stream fans them out to
    /// subscriptions as it does any event. A record with an externalId has the
    /// deduplication id `ing:{ingestionId}:{externalId}`: sending it again stores
    /// nothing and answers the event it made first (`existing: true`).
    ///
    /// Unlike a DISPATCH_JOB target's jobs, events are not claimed under the
    /// ingestion's job keys; the deduplication id is the idempotency, checked by
    /// a lookup before the insert (Go's `dropDuplicates`). The lease (a polled
    /// source) and the client's status are checked before the insert, not in
    /// one transaction with it, as Go does.
    private static void createEvents(Exchange ctx, State s, Ingestion i, String runtimeId, JobTarget t, List<JobRecord> records) {
        IngestionRuntimeApi.requireRuntimeIngestion(s, i.id(), runtimeId, true, _ -> {
        });
        JobResult[] results = new JobResult[records.size()];
        List<Event> events = new ArrayList<>();
        List<byte[]> data = new ArrayList<>();
        List<Integer> at = new ArrayList<>();
        for (int n = 0; n < records.size(); n++) {
            JobRecord rec = records.get(n);
            String problem = IngestionRecords.problem(rec).orElse(null);
            if (problem == null) {
                switch (IngestionRecords.eventData(rec, t.target().wrapNonJson())) {
                    case EventData.Refused r -> problem = r.problem();
                    case EventData.Json j -> {
                        JsonNode node = parsed(j.json());
                        if (node == null) {
                            problem = "the record is JSON this platform cannot read (nested too deep or a number too long)";
                        } else {
                            events.add(event(t, i, rec, node));
                            data.add(j.json().getBytes(StandardCharsets.UTF_8));
                            at.add(n);
                        }
                    }
                    case EventData.Wrapped w -> {
                        var node = Json.MAPPER.createObjectNode().put("contentType", w.contentType()).put("body", w.body());
                        events.add(event(t, i, rec, node));
                        data.add(w.json().getBytes(StandardCharsets.UTF_8));
                        at.add(n);
                    }
                }
            }
            results[n] = new JobResult(n, null, problem, null);
        }

        int created = 0;
        if (!events.isEmpty()) {
            // The events to insert: all but those whose deduplication id is already stored or
            // repeats one earlier in the request (the first record of a key wins).
            Set<String> seen;
            try {
                seen = new HashSet<>(s.events().storedDeduplicationIds(events.stream().map(Event::deduplicationId).toList()));
            } catch (RuntimeException e) {
                throw UseCaseException.internal("REPO", "insert events failed", e);
            }
            List<Integer> kept = new ArrayList<>();
            for (int k = 0; k < events.size(); k++) {
                if (seen.add(events.get(k).deduplicationId())) kept.add(k);
            }
            List<Result<Event, io.flowcatalyst.platform.shared.payloadstore.Refusal>> stored;
            try {
                stored = s.events().ingest(kept.stream().map(k -> new EventRepository.Incoming(events.get(k), data.get(k))).toList());
            } catch (RuntimeException e) {
                throw UseCaseException.internal("REPO", "insert events failed", e);
            }
            // A record whose data the payload table refused (FC_PAYLOAD_TABLE_WRITES) answers why;
            // the other records are stored.
            Set<Integer> refused = new HashSet<>();
            for (int x = 0; x < kept.size(); x++) {
                if (stored.get(x) instanceof Result.Err<Event, io.flowcatalyst.platform.shared.payloadstore.Refusal>(var why)) {
                    int k = kept.get(x);
                    refused.add(k);
                    results[at.get(k)] = new JobResult(at.get(k), null, PayloadRefusals.itemError(why), null);
                }
            }
            // The row that exists under a key may be an earlier request's, or an earlier
            // record's of this one: read the ids back and answer the stored one.
            List<String> dedup = new ArrayList<>();
            for (int k = 0; k < events.size(); k++) {
                if (!refused.contains(k) && keyed(records, at.get(k))) dedup.add(events.get(k).deduplicationId());
            }
            Map<String, String> ids;
            try {
                ids = s.events().idsByDeduplicationId(dedup);
            } catch (RuntimeException e) {
                throw UseCaseException.internal("REPO", "find events by deduplication id failed", e);
            }
            for (int k = 0; k < events.size(); k++) {
                if (refused.contains(k)) continue;
                int n = at.get(k);
                Event ev = events.get(k);
                if (keyed(records, n)) {
                    String id = ids.get(ev.deduplicationId());
                    if (id != null && !id.equals(ev.id())) {
                        results[n] = new JobResult(n, id, null, true);
                        continue;
                    }
                }
                results[n] = new JobResult(n, ev.id(), null, null);
                created++;
            }
        }
        ctx.json(new CreateJobsResponse(Target.Kind.EVENT.name(), created, List.of(results)));
    }

    private static boolean keyed(List<JobRecord> records, int n) {
        return records.get(n).externalId() != null;
    }

    /// The event a record becomes (Go `event.New` with the record's fields): of
    /// the target's type, from the ingestion's source and client.
    private static Event event(JobTarget t, Ingestion i, JobRecord rec, JsonNode data) {
        Instant now = Instant.now();
        String type = t.target().code();
        String dedup = rec.externalId() != null ? IngestionRecords.eventDedupId(i.id(), rec.externalId()) : type + "-" + Tsid.generate();
        return new Event(Tsid.generate(), "1.0", type, t.source(), rec.subject() == null ? "" : rec.subject(), now, data, List.of(),
                dedup, i.clientId(), rec.messageGroup(), rec.correlationId(), null, now, null);
    }

    /// A record Go's `json.Valid` accepts, read; `null` beyond what the platform's reader takes.
    private static JsonNode parsed(String json) {
        try {
            return Json.MAPPER.readTree(json);
        } catch (JacksonException e) {
            return null;
        }
    }
}
