package io.flowcatalyst.platform.ingest.api;

import io.flowcatalyst.platform.dispatchjob.processing.DeliverySigningGuard;
import io.flowcatalyst.sdk.result.Result;
import java.util.LinkedHashSet;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;
import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.audit.AuditLog;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.event.Event;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.event.api.EventApi.ContextEntryDTO;
import io.flowcatalyst.platform.ingest.AuditLogIngestMapper;
import io.flowcatalyst.platform.ingest.EncodedJson;
import io.flowcatalyst.platform.ingest.DispatchJobIngestMapper;
import io.flowcatalyst.platform.ingest.EventIngestMapper;
import io.flowcatalyst.platform.ingest.RawJsonMembers;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.platform.subscription.Subscription;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.sdk.usecase.AuditRedaction;
import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Routes;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/// The SDK ingest routes (`docs/spec/sdk-ingest.md`): infrastructure batch
/// inserts a consumer app's outbox processor POSTs to. **No unit of work, no
/// domain event, no audit row** for these writes themselves (spec §1) — the
/// documented exception to `docs/usecase-envelope.md`. Every handler does
/// exactly: coarse permission (or, for audit, bare authentication) → decode
/// → per-item map/validate/resolve (whole-batch rejection on any failure,
/// spec §2) → one repository batch insert → one result per item, in order.
/// With `FC_PAYLOAD_TABLE_WRITES` on, the event and dispatch-job routes store
/// each payload as a `msg_payloads` row (payload-store spec, "Writers"): an
/// event's data as the bytes sent ([RawJsonMembers]), prepared before the
/// insert, and a payload the service refuses answers in its own slot or as the
/// single route's 400 / 503 ([PayloadRefusals], spec §2.1).
///
/// Request caps and the largest payload (payload-store spec, "Request caps"), whatever the
/// switch says: the batch routes that take payloads buffer a body of up to the payload
/// service's batch cap (`FC_INGEST_BATCH_MAX_BYTES`), the single event and job routes up to
/// twice the largest payload plus 64 KiB, and a larger body is 413 `BODY_TOO_LARGE`. Each
/// event's data and each job's payload is then held to the largest payload
/// ([PayloadService#checkSize]): a larger one is `PAYLOAD_TOO_LARGE` in its own slot, or the
/// single route's 400, before either shape is written. The audit route keeps the
/// listener's default cap.
///
/// | Method | Path | Lockfile | Gate | Status |
/// |---|---|---|---|---|
/// | POST | `/api/events` | yes | `messaging:batch:events-write` | 201 |
/// | POST | `/api/events/batch` | yes | `messaging:batch:events-write` | 201 |
/// | POST | `/api/dispatch-jobs` | no | `messaging:batch:dispatch-jobs-write` (spec §6 D1) | 201 |
/// | POST | `/api/dispatch-jobs/batch` | no | `messaging:batch:dispatch-jobs-write` | 201 (200 if empty) |
/// | POST | `/api/audit-logs/batch` | no | `admin:batch:audit-logs-write` (401 when unauthenticated, spec §7) | 200 |
public final class IngestApi {

    static final int EVENT_BATCH_LIMIT = 1000;
    static final int DISPATCH_JOB_BATCH_LIMIT = 1000;
    static final int AUDIT_BATCH_LIMIT = 100;

    private IngestApi() {
    }

    /// The handlers' dependencies. `subscriptionLookup` backs the application
    /// confinement of application-scoped callers ([IngestAppScope]) and the
    /// subscription check of a job's `connectionId`; `connectionLookup` resolves
    /// that `connectionId` ([IngestJobConnections]).
    /// `clientLookup` / `applicationLookup` are
    /// injectable so a test can wrap them with a call-counting spy to pin
    /// the per-request memoisation (spec §3.1, §4.3) — [#of] wires the real
    /// repositories. `signing` decides whether a caller may create a
    /// dispatch job some identity will sign (security-fixes S3.2).
    public record State(
            EventRepository eventRepo,
            DispatchJobLifecycle dispatchJobs,
            AuditLogRepository auditLogRepo,
            Function<String, Optional<Client>> clientLookup,
            Function<String, Optional<Application>> applicationLookup,
            Function<String, Optional<Subscription>> subscriptionLookup,
            Function<String, Optional<Connection>> connectionLookup,
            DeliverySigningGuard signing) {
        public State {
            Objects.requireNonNull(eventRepo, "eventRepo");
            Objects.requireNonNull(dispatchJobs, "dispatchJobs");
            Objects.requireNonNull(auditLogRepo, "auditLogRepo");
            Objects.requireNonNull(clientLookup, "clientLookup");
            Objects.requireNonNull(applicationLookup, "applicationLookup");
            Objects.requireNonNull(subscriptionLookup, "subscriptionLookup");
            Objects.requireNonNull(connectionLookup, "connectionLookup");
            Objects.requireNonNull(signing, "signing");
        }

        public static State of(EventRepository eventRepo, DispatchJobLifecycle dispatchJobs,
                                AuditLogRepository auditLogRepo, ClientRepository clientRepo,
                                ApplicationRepository applicationRepo, SubscriptionRepository subscriptionRepo,
                                ConnectionRepository connectionRepo, DeliverySigningGuard signing) {
            return new State(eventRepo, dispatchJobs, auditLogRepo,
                    clientRepo::findByIdentifier, applicationRepo::findByCode, subscriptionRepo::findById,
                    connectionRepo::findById, signing);
        }
    }

    /// Mounts the five POST routes. The matching `GET` routes are already
    /// registered by `EventApi` / `DispatchJobApi` / `AuditLogApi` — Javalin
    /// allows the split by method. Each route that takes payloads gets its
    /// request cap from the payload service of what it writes (class doc).
    public static void register(Routes routes, State s) {
        PayloadService events = s.eventRepo().payloads();
        PayloadService jobs = s.dispatchJobs().payloads();
        routes.withBodyLimit(events.payloadRequestMaxBytes())
                .post("/api/events", Auth.scoped(ctx -> createEvent(ctx, s)));
        routes.withBodyLimit(events.batchRequestMaxBytes())
                .post("/api/events/batch", Auth.scoped(ctx -> batchIngestEvents(ctx, s)));
        routes.withBodyLimit(jobs.payloadRequestMaxBytes())
                .post("/api/dispatch-jobs", Auth.scoped(ctx -> createDispatchJob(ctx, s)));
        routes.withBodyLimit(jobs.batchRequestMaxBytes())
                .post("/api/dispatch-jobs/batch", Auth.scoped(ctx -> batchIngestDispatchJobs(ctx, s)));
        routes.post("/api/audit-logs/batch", Auth.scoped(ctx -> batchIngestAuditLogs(ctx, s)));
    }

    /// Mounts the SPA's own fan-out ingest at `path` (bff spec §8: `POST
    /// /bff/events/batch`), the same handler, body cap and behaviour as
    /// `POST /api/events/batch` — no duplicated handler body.
    public static void registerEventsBatchAt(Routes routes, String path, State s) {
        routes.withBodyLimit(s.eventRepo().payloads().batchRequestMaxBytes())
                .post(path, Auth.scoped(ctx -> batchIngestEvents(ctx, s)));
    }

    // ── Events ───────────────────────────────────────────────────────────

    private static void createEvent(Exchange ctx, State s) {
        var ac = Auth.current();
        Checks.require(ac, Permission.BATCH_EVENTS_WRITE);
        var req = ctx.bodyAsClass(CreateEventRequest.class);

        // Application confinement: an application-scoped caller may only ingest events of its
        // own applications (first segment of the type). A blank type is left to the mapper's 400.
        if (req.eventType() != null && !req.eventType().isBlank()
                && !newScope(s).canAccessCode(ac, IngestAppScope.firstSegment(req.eventType()))) {
            throw HttpError.forbidden(IngestAppScope.EVENT_REFUSED);
        }

        // A blank clientId counts as absent (F14, spec §3.4).
        String clientId = IngestClients.nonBlank(req.clientId());
        if (clientId == null && !ac.isAnchor() && !ac.clients().isEmpty()) {
            clientId = ac.clients().get(0); // spec §3.2: singular-only default (§5 D3)
        }
        clientId = IngestClients.requireWritableClient(ac, clientId);
        requireEventSignable(s.signing(), ac, req.eventType());

        var event = EventIngestMapper.toEvent(new EventIngestMapper.RawItem(
                null, null, req.eventType(), req.source(), req.subject(), req.data(), req.deduplicationId(),
                req.correlationId(), req.causationId(), req.messageGroup(), clientId, contextEntries(req.contextData())));
        // The data as sent. It is held to the largest payload whatever the switch says (400
        // PAYLOAD_TOO_LARGE). With the payload table written (FC_PAYLOAD_TABLE_WRITES) it is
        // stored as these bytes; a refusal is 400 PAYLOAD_TOO_LARGE / PAYLOAD_NOT_TEXT or 503
        // PAYLOAD_STORE_UNAVAILABLE (PayloadRefusals).
        PayloadService payloads = s.eventRepo().payloads();
        byte[] sent = RawJsonMembers.member(ctx.bodyAsBytes(), "data");
        Optional<Refusal.TooLarge> tooLarge = sent == null ? Optional.empty() : payloads.checkSize(sent.length);
        if (tooLarge.isPresent()) {
            PayloadRefusals.write(ctx, tooLarge.get());
            return;
        }
        byte[] raw = payloads.tableWrites() ? sent : null;
        if (s.eventRepo().ingest(List.of(incoming(event, raw))).getFirst()
                instanceof Result.Err<Event, Refusal>(Refusal why)) {
            PayloadRefusals.write(ctx, why);
            return;
        }
        ctx.status(201).json(new CreateEventResponse(createdEvent(event), 0, false));
    }

    /// The event to ingest with its data as sent (`raw`, the member's bytes in the body), or,
    /// when the payload table is not written (`raw` `null`), as the mapper writes it.
    private static EventRepository.Incoming incoming(Event event, byte[] raw) {
        return raw == null ? EventRepository.Incoming.of(event) : new EventRepository.Incoming(event, raw);
    }

    private static void batchIngestEvents(Exchange ctx, State s) {
        var ac = Auth.current();
        Checks.require(ac, Permission.BATCH_EVENTS_WRITE);
        var body = ctx.bodyAsClass(BatchRequest.class);
        var items = body.items();
        if (items.size() > EVENT_BATCH_LIMIT) {
            throw HttpError.badRequest("BATCH_TOO_LARGE", "max 1000 items per batch");
        }

        // Owner ruling 2026-09-06 #10a (Go ece54fe): partial success with honest per-item
        // results — an item missing type/source/data reports BAD_REQUEST in its own slot,
        // the valid items are still written (one insert, all of them or none). A tenant
        // violation still refuses the whole batch before anything is written (spec §2).
        var clients = new IngestClients(s.clientLookup());
        var signing = s.signing().perRequest();
        var scope = newScope(s);
        // Each item's data as sent: held to the largest payload whatever the switch says, and
        // stored as these bytes when the payload table is written (FC_PAYLOAD_TABLE_WRITES).
        PayloadService payloads = s.eventRepo().payloads();
        List<byte[]> raws = RawJsonMembers.eachMember(ctx.bodyAsBytes(), "items", "data");
        if (raws.size() != items.size()) {
            throw new IllegalStateException("batch body has " + raws.size() + " items, the request " + items.size());
        }
        List<EventRepository.Incoming> events = new ArrayList<>(items.size());
        List<Integer> eventSlot = new ArrayList<>(items.size());
        BatchResultItem[] results = new BatchResultItem[items.size()];
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            String invalid = invalidBatchEventItem(item);
            if (invalid != null) {
                results[i] = new BatchResultItem(item.id() == null ? "" : item.id(), "BAD_REQUEST", invalid);
                continue;
            }
            // Application confinement (application-scoped callers only): refused per item, the
            // rest of the batch still lands.
            if (!scope.canAccessCode(ac, IngestAppScope.firstSegment(item.type()))) {
                results[i] = new BatchResultItem(item.id() == null ? "" : item.id(), "BAD_REQUEST",
                        IngestAppScope.EVENT_REFUSED);
                continue;
            }
            // The client (spec §3.4, IngestClients#resolveEventClient): an explicit clientId
            // wins, else the clientCode resolves; the caller must reach it. An anchor's unknown
            // code leaves the event unscoped (§5 D2); a non-anchor's code naming another client
            // or none is one refusal naming the code. Any refusal rejects the whole batch.
            String clientId = clients.resolveEventClient(ac, item.clientId(), item.clientCode());
            requireEventSignable(signing, ac, item.type());
            // The SDK outbox writers send data as a JSON string holding the encoded object; store
            // the object (owner ruling 2026-10-12, Go 8bf67d1; EncodedJson for the exact rule).
            // The singular POST /api/events is not changed.
            // With the payload table written the stored bytes are the item's data as sent, or the
            // encoded value's own text when it is unwrapped (EncodedJson#storedBytes).
            Event event = EventIngestMapper.toEvent(new EventIngestMapper.RawItem(
                    item.id(), item.specVersion(), item.type(), item.source(), item.subject(),
                    EncodedJson.unwrap(item.data()),
                    item.deduplicationId(), item.correlationId(), item.causationId(), item.messageGroup(),
                    clientId, contextEntries(item.contextData())));
            byte[] stored = raws.get(i) == null ? null : EncodedJson.storedBytes(item.data(), raws.get(i));
            // The largest payload holds whatever the switch says: the batch cap lets a request
            // carry many payloads, never one larger than the deployment accepts (BAD_REQUEST
            // PAYLOAD_TOO_LARGE in its own slot; the rest of the batch is stored).
            Optional<Refusal.TooLarge> tooLarge = stored == null ? Optional.empty() : payloads.checkSize(stored.length);
            if (tooLarge.isPresent()) {
                results[i] = PayloadRefusals.slot(event.id(), tooLarge.get());
                continue;
            }
            events.add(incoming(event, payloads.tableWrites() ? stored : null));
            eventSlot.add(i);
        }
        // An item whose data the payload table refuses answers in its own slot (PayloadRefusals:
        // BAD_REQUEST for good, INTERNAL_ERROR to be sent again); the others are stored.
        var stored = s.eventRepo().ingest(events);
        for (int j = 0; j < events.size(); j++) {
            String id = events.get(j).event().id();
            results[eventSlot.get(j)] = switch (stored.get(j)) {
                case Result.Ok<Event, Refusal> _ -> new BatchResultItem(id, "SUCCESS", null);
                case Result.Err<Event, Refusal>(Refusal why) -> PayloadRefusals.slot(id, why);
            };
        }
        ctx.status(201).json(new BatchResponse(List.of(results)));
    }

    /// The singular create's required fields, checked per batch item (Go's
    /// `validateBatchItem`): the message for the item's `BAD_REQUEST` slot, or
    /// `null` when the item is acceptable. A missing source is defaulted from
    /// the type ([EventIngestMapper#eventSource], spec §3.5); only a type with
    /// no application segment leaves none.
    private static String invalidBatchEventItem(BatchEventItem item) {
        if (item.type() == null || item.type().isBlank()) return "type is required";
        if (EventIngestMapper.eventSource(item.source(), item.type()) == null) return "source is required";
        if (item.data() == null || item.data().isNull()) return "data is required";
        return null;
    }

    // ── Dispatch jobs ────────────────────────────────────────────────────

    private static void createDispatchJob(Exchange ctx, State s) {
        var ac = Auth.current();
        Checks.require(ac, Permission.BATCH_DISPATCH_JOBS_WRITE);
        var req = ctx.bodyAsClass(CreateDispatchJobRequest.class);

        if (req.code() == null || req.code().isEmpty()) throw HttpError.badRequest("VALIDATION", "code is required");
        if (req.targetUrl() == null || req.targetUrl().isEmpty()) {
            throw HttpError.badRequest("VALIDATION", "targetUrl is required");
        }
        if (req.payload() == null) throw HttpError.badRequest("VALIDATION", "payload is required");
        if (req.serviceAccountId() == null) throw HttpError.badRequest("VALIDATION", "serviceAccountId is required");
        // The client (spec §4.1/§4.2, IngestClients#resolveJobClient), clientCode included.
        String clientId = new IngestClients(s.clientLookup()).resolveJobClient(ac, req.clientId(), req.clientCode());

        var job = DispatchJobIngestMapper.toJob(new DispatchJobIngestMapper.RawItem(
                null, req.externalId(), req.kind(), req.code(), req.source(), req.subject(), req.targetUrl(),
                req.payload(), req.payloadContentType(), req.dataOnly(), req.eventId(), req.correlationId(),
                clientId, req.subscriptionId(), req.serviceAccountId(), req.dispatchPoolId(), req.messageGroup(),
                req.mode(), 0, req.sequence(), req.timeoutSeconds(), req.maxRetries(), req.retryStrategy(),
                metadataFromMap(req.metadata()), req.idempotencyKey(), req.descriptor(), req.queue()));
        String refusal = newScope(s).jobRefusal(ac, job.code(), job.subscriptionId());
        if (refusal != null) throw HttpError.forbidden(refusal);
        // The job's own connection, checked against the client and code settled above.
        job = new IngestJobConnections(s.connectionLookup(), s.subscriptionLookup()).apply(job, req.connectionId());
        requireSignable(s.signing().perRequest(), ac, job);
        // The largest payload holds whatever the switch says (400 PAYLOAD_TOO_LARGE).
        Optional<Refusal.TooLarge> tooLarge = payloadTooLarge(s.dispatchJobs().payloads(), job);
        if (tooLarge.isPresent()) {
            PayloadRefusals.write(ctx, tooLarge.get());
            return;
        }
        // The payload, prepared before the insert (FC_PAYLOAD_TABLE_WRITES; the store is written
        // here, outside any transaction): a refusal is 400 PAYLOAD_TOO_LARGE / PAYLOAD_NOT_TEXT or
        // 503 PAYLOAD_STORE_UNAVAILABLE (PayloadRefusals).
        DispatchJobLifecycle.NewJob prepared;
        switch (s.dispatchJobs().prepare(List.of(job)).getFirst()) {
            case Result.Ok<DispatchJobLifecycle.NewJob, Refusal>(var ready) -> prepared = ready;
            case Result.Err<DispatchJobLifecycle.NewJob, Refusal>(Refusal why) -> {
                PayloadRefusals.write(ctx, why);
                return;
            }
        }
        // idempotencyKey: a repeat answers the first job's id (insertKeyed). No supplied id, so no refusal.
        String id = s.dispatchJobs().insertKeyed(List.of(prepared), List.of())
                .orElseThrow(r -> new IllegalStateException("insert refused without a supplied id: " + r)).getFirst();
        ctx.status(201).json(new CreatedResponse(id));
    }

    private static void batchIngestDispatchJobs(Exchange ctx, State s) {
        var ac = Auth.current();
        Checks.require(ac, Permission.BATCH_DISPATCH_JOBS_WRITE);
        var body = ctx.bodyAsClass(DispatchJobBatchRequest.class);
        var items = body.items();
        if (items.size() > DISPATCH_JOB_BATCH_LIMIT) {
            throw HttpError.badRequest("BATCH_TOO_LARGE", "max 1000 items per batch");
        }

        DeliverySigningGuard signing = s.signing().perRequest();
        var clients = new IngestClients(s.clientLookup());
        List<DispatchJob> jobs = new ArrayList<>(items.size());
        Set<String> suppliedIds = new LinkedHashSet<>();
        var scope = newScope(s);
        var connections = new IngestJobConnections(s.connectionLookup(), s.subscriptionLookup());
        for (int idx = 0; idx < items.size(); idx++) {
            var item = items.get(idx);
            // The client (spec §4.1, IngestClients#resolveJobClient): any refusal rejects the
            // whole batch before anything is written.
            String clientId = clients.resolveJobClient(ac, item.clientId(), item.clientCode());
            var job = DispatchJobIngestMapper.toJob(new DispatchJobIngestMapper.RawItem(
                    item.id(), item.externalId(), item.kind(), item.code(), item.source(), item.subject(),
                    item.targetUrl(), item.payload(), item.payloadContentType(), item.dataOnly(), item.eventId(),
                    item.correlationId(), clientId, item.subscriptionId(), item.serviceAccountId(),
                    item.dispatchPoolId(), item.messageGroup(), item.mode(), item.sequence(), null,
                    item.timeoutSeconds(), item.maxRetries(), null, item.metadata(), item.idempotencyKey(), item.descriptor(), item.queue()));
            // Application confinement (application-scoped callers only): any offending item
            // rejects the whole batch, like the client guard above.
            String refusal = scope.jobRefusal(ac, job.code(), job.subscriptionId());
            if (refusal != null) throw HttpError.forbidden("items[" + idx + "]: " + refusal);
            // The job's own connection, checked against the client and code settled above; any
            // refusal rejects the whole batch.
            job = connections.apply(job, item.connectionId());
            requireSignable(signing, ac, job);
            // S3.3: a supplied id names exactly one job — never twice in a batch, never one that exists.
            if (item.id() != null && !item.id().isBlank() && !suppliedIds.add(job.id())) {
                throw HttpError.conflict("DUPLICATE_ID", "dispatch job id '" + job.id() + "' appears more than once in this batch");
            }
            jobs.add(job);
        }
        // The largest payload holds whatever the switch says: a job whose payload is larger
        // answers BAD_REQUEST PAYLOAD_TOO_LARGE in its own slot and is not created. The rest are
        // prepared before the insert (FC_PAYLOAD_TABLE_WRITES; the store is written here,
        // outside any transaction). A job whose payload is refused answers in its own slot
        // (PayloadRefusals) and is not created; its supplied id takes no part in the check below.
        BatchResultItem[] results = new BatchResultItem[jobs.size()];
        List<DispatchJob> sized = new ArrayList<>(jobs.size());
        List<Integer> sizedSlot = new ArrayList<>(jobs.size());
        for (int i = 0; i < jobs.size(); i++) {
            Optional<Refusal.TooLarge> tooLarge = payloadTooLarge(s.dispatchJobs().payloads(), jobs.get(i));
            if (tooLarge.isPresent()) {
                results[i] = PayloadRefusals.slot(jobs.get(i).id(), tooLarge.get());
                continue;
            }
            sized.add(jobs.get(i));
            sizedSlot.add(i);
        }
        var prepared = s.dispatchJobs().prepare(sized);
        List<DispatchJobLifecycle.NewJob> create = new ArrayList<>(sized.size());
        List<Integer> createSlot = new ArrayList<>(sized.size());
        Set<String> createIds = new LinkedHashSet<>();
        for (int k = 0; k < sized.size(); k++) {
            int i = sizedSlot.get(k);
            switch (prepared.get(k)) {
                case Result.Ok<DispatchJobLifecycle.NewJob, Refusal>(var ready) -> {
                    create.add(ready);
                    createSlot.add(i);
                    createIds.add(ready.job().id());
                }
                case Result.Err<DispatchJobLifecycle.NewJob, Refusal>(Refusal why) ->
                        results[i] = PayloadRefusals.slot(jobs.get(i).id(), why);
            }
        }
        List<String> createSupplied = suppliedIds.stream().filter(createIds::contains).toList();
        // Every item created reports SUCCESS: with its new job's id, or, for an idempotencyKey
        // already held, the id of the job holding it (insertKeyed).
        List<String> ids = switch (s.dispatchJobs().insertKeyed(create, createSupplied)) {
            case Result.Ok<List<String>, DispatchJobLifecycle.InsertRefusal>(var resolved) -> resolved;
            case Result.Err<List<String>, DispatchJobLifecycle.InsertRefusal>(
                    DispatchJobLifecycle.InsertRefusal.IdsTaken(var taken)) ->
                    throw HttpError.conflict("DUPLICATE_ID", "dispatch job id already exists: " + String.join(", ", taken));
        };
        for (int k = 0; k < ids.size(); k++) results[createSlot.get(k)] = new BatchResultItem(ids.get(k), "SUCCESS", null);
        var response = new BatchResponse(List.of(results));
        if (jobs.isEmpty()) ctx.json(response); else ctx.status(201).json(response);
    }

    // ── Audit logs ───────────────────────────────────────────────────────

    private static void batchIngestAuditLogs(Exchange ctx, State s) {
        var ac = Auth.current();
        if (ac == null) {
            HttpError.unauthorized(ctx, "authentication required"); // spec §7: audit unauthenticated is 401, not the usual 403
            return;
        }
        Checks.require(ac, Permission.BATCH_AUDIT_LOGS_WRITE);
        var body = ctx.bodyAsClass(AuditBatchRequest.class);
        var items = body.items();
        if (items.size() > AUDIT_BATCH_LIMIT) {
            throw HttpError.badRequest("BATCH_TOO_LARGE", "Maximum 100 items per batch");
        }

        Map<String, Optional<String>> appCodeCache = new HashMap<>();
        var clients = new IngestClients(s.clientLookup());
        List<BatchResultItem> results = new ArrayList<>(items.size());
        List<AuditLog> logs = new ArrayList<>(items.size());
        var scope = newScope(s);
        for (var item : items) {
            // Application confinement: an application-scoped caller may only write audit rows
            // attributed to an application it can access, and may not omit the application (an
            // unattributed row would escape the confinement). Refused per item. The scope
            // is applied on top of the BATCH_AUDIT_LOGS_WRITE gate above.
            if (ac.isApplicationScoped()) {
                if (item.applicationCode() == null || item.applicationCode().isBlank()) {
                    results.add(new BatchResultItem("", "BAD_REQUEST", IngestAppScope.AUDIT_APP_REQUIRED));
                    continue;
                }
                if (!scope.canAccessCode(ac, item.applicationCode())) {
                    results.add(new BatchResultItem("", "BAD_REQUEST", IngestAppScope.AUDIT_REFUSED));
                    continue;
                }
            }
            String applicationId = null;
            if (item.applicationCode() != null && !item.applicationCode().isBlank()) {
                var resolved = appCodeCache.computeIfAbsent(item.applicationCode(),
                        code -> s.applicationLookup().apply(code).map(Application::id));
                if (resolved.isEmpty()) {
                    results.add(SKIPPED);
                    continue;
                }
                applicationId = resolved.get();
            }
            String clientId = null;
            if (item.clientCode() != null && !item.clientCode().isBlank()) {
                var resolved = clients.resolve(item.clientCode());
                if (resolved.isEmpty()) {
                    results.add(SKIPPED);
                    continue;
                }
                clientId = resolved.get();
            }
            if (clientId != null && !ac.canAccessClient(clientId)) {
                results.add(SKIPPED);
                continue;
            }
            // Owner ruling 2026-09-06 #10b (Go ece54fe): an audit entry without an actor is
            // refused in its own slot, never attributed to the caller; the rest still lands.
            if (item.principalId() == null || item.principalId().isBlank()) {
                results.add(new BatchResultItem("", "BAD_REQUEST", "principalId is required"));
                continue;
            }
            // docs/spec/audit-redaction.md backstop: redact the SDK-supplied operationData
            // before it ever reaches AuditLogRepository, so SDK versions predating the
            // source-side redaction (and apps writing their own outbox rows) never leak a
            // secret into an ingested aud_logs row. Only the name rule applies here — there
            // is no live command to ask for declared masked fields. The SDK outbox writers
            // send operationData as a JSON string holding the encoded object: it is unwrapped
            // first (owner ruling 2026-10-12, Go 8bf67d1; EncodedJson), so the object is stored
            // and the redaction sees inside it.
            var redactedOperationData = AuditRedaction.redact(EncodedJson.unwrap(item.operationData()), Set.of());
            var log = AuditLogIngestMapper.toLog(item.entityType(), item.entityId(), item.operation(),
                    redactedOperationData, item.principalId().strip(), item.performedAt(), applicationId, clientId);
            logs.add(log);
            results.add(new BatchResultItem(log.id(), "SUCCESS", null));
        }
        s.auditLogRepo().insertBatch(logs);
        ctx.json(new BatchResponse(results));
    }

    /// A job whose payload (its UTF-8 bytes, what the payload table would store) is larger
    /// than the largest payload `payloads` accepts; empty for one within it or with none.
    private static Optional<Refusal.TooLarge> payloadTooLarge(PayloadService payloads, DispatchJob job) {
        if (job.payload() == null) return Optional.empty();
        return payloads.checkSize(job.payload().getBytes(StandardCharsets.UTF_8).length);
    }

    /// A fresh per-request application-confinement resolver ([IngestAppScope]).
    private static IngestAppScope newScope(State s) {
        return new IngestAppScope(s.applicationLookup(), s.subscriptionLookup());
    }

    private static final BatchResultItem SKIPPED = new BatchResultItem("", "SKIPPED", null);

    // ── Shared helpers ───────────────────────────────────────────────────

    /// An event of an application's type only from a caller that may sign as that
    /// application ([DeliverySigningGuard#checkEvent]) — a whole-request 403 before
    /// anything is written.
    private static void requireEventSignable(DeliverySigningGuard signing, AuthContext ac, String eventType) {
        if (signing.checkEvent(ac, eventType) instanceof Result.Err<String, DeliverySigningGuard.Refusal>(var refusal)) {
            throw HttpError.forbidden(refusal.message());
        }
    }

    /// The identity that would sign `job` must be the caller's to use
    /// ([DeliverySigningGuard]) — a whole-request 403 before anything is written.
    private static void requireSignable(DeliverySigningGuard signing, AuthContext ac, DispatchJob job) {
        if (signing.check(ac, job) instanceof Result.Err<DispatchJob, DeliverySigningGuard.Refusal>(var refusal)) {
            throw HttpError.forbidden(refusal.message());
        }
    }

    private static List<Event.ContextEntry> contextEntries(List<ContextEntryDTO> dtos) {
        if (dtos == null) return List.of();
        return dtos.stream().map(c -> new Event.ContextEntry(c.key(), c.value())).toList();
    }

    private static CreatedEvent createdEvent(Event e) {
        // ContextEntryDTO.from(...) is package-private to event.api; construct directly instead.
        var context = e.context().stream().map(c -> new ContextEntryDTO(c.key(), c.value())).toList();
        return new CreatedEvent(e.id(), e.specVersion(), e.type(), e.source(), e.subject(), e.time(), e.data(),
                e.messageGroup(), e.correlationId(), e.causationId(), e.deduplicationId(), e.clientId(), context,
                e.createdAt());
    }

    /// The singular contract's metadata map → the entity's `[{key,value}]`
    /// list, key-sorted for a deterministic stored order (sdk-ingest spec
    /// §4.2, Go `metadataFromMap`) — the map itself leaves order unspecified.
    private static List<DispatchJob.Metadata> metadataFromMap(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) return List.of();
        return metadata.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(en -> new DispatchJob.Metadata(en.getKey(), en.getValue()))
                .toList();
    }

    // ── Wire DTOs ────────────────────────────────────────────────────────

    /// The common batch result shape (spec §2), shared by all three ingest
    /// routes: `{id, status, error?}`; `error` names why an item was not
    /// stored (`BAD_REQUEST`, or `INTERNAL_ERROR` for a payload the store could
    /// not take, [PayloadRefusals]) and is absent on `SUCCESS`.
    public record BatchResultItem(String id, String status, @JsonInclude(JsonInclude.Include.NON_EMPTY) String error) {
    }

    /// `{results: [...]}` — shared by all three ingest routes.
    public record BatchResponse(List<BatchResultItem> results) {
    }

    // -- Events (lockfile: createEvent / batchIngestEvents) --

    public record CreateEventRequest(
            String eventType,
            String source,
            String subject,
            JsonNode data,
            String messageGroup,
            String correlationId,
            String causationId,
            String deduplicationId,
            String clientId,
            List<ContextEntryDTO> contextData) {
    }

    public record BatchEventItem(
            String id,
            String type,
            String source,
            String subject,
            String specVersion,
            JsonNode data,
            String deduplicationId,
            String correlationId,
            String causationId,
            String messageGroup,
            String clientId,
            String clientCode,
            List<ContextEntryDTO> contextData) {
    }

    public record BatchRequest(List<BatchEventItem> items) {
        public BatchRequest {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record CreatedEvent(
            String id,
            String specVersion,
            String eventType,
            String source,
            String subject,
            Instant time,
            JsonNode data,
            String messageGroup,
            String correlationId,
            String causationId,
            String deduplicationId,
            String clientId,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ContextEntryDTO> contextData,
            Instant createdAt) {
        public CreatedEvent {
            contextData = contextData == null ? List.of() : List.copyOf(contextData);
        }
    }

    public record CreateEventResponse(CreatedEvent event, long dispatchJobCount, boolean isDuplicate) {
    }

    // -- Dispatch jobs (outside the lockfile — spec §4.1/§4.2) --

    public record DispatchJobBatchItem(
            String id,
            String externalId,
            String kind,
            String code,
            String source,
            String subject,
            String targetUrl,
            String payload,
            String payloadContentType,
            boolean dataOnly,
            String eventId,
            String correlationId,
            String clientId,
            String clientCode,
            String subscriptionId,
            String serviceAccountId,
            String dispatchPoolId,
            String messageGroup,
            String mode,
            int sequence,
            int timeoutSeconds,
            int maxRetries,
            List<DispatchJob.Metadata> metadata,
            String descriptor,
            String queue,
            String connectionId,
            String idempotencyKey) {
    }

    public record DispatchJobBatchRequest(List<DispatchJobBatchItem> items) {
        public DispatchJobBatchRequest {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    public record CreateDispatchJobRequest(
            String source,
            String kind,
            String code,
            String subject,
            String eventId,
            String correlationId,
            String targetUrl,
            String payload,
            String payloadContentType,
            boolean dataOnly,
            String serviceAccountId,
            String clientId,
            String clientCode,
            String subscriptionId,
            String mode,
            String dispatchPoolId,
            String messageGroup,
            Integer sequence,
            int timeoutSeconds,
            int maxRetries,
            String retryStrategy,
            String idempotencyKey,
            String externalId,
            Map<String, String> metadata,
            String descriptor,
            String queue,
            String connectionId) {
    }

    public record CreatedResponse(String id) {
    }

    // -- Audit logs (outside the lockfile — spec §4.3) --

    public record AuditBatchItem(
            String entityType,
            String entityId,
            String operation,
            JsonNode operationData,
            String principalId,
            String performedAt,
            String applicationCode,
            String clientCode) {
    }

    public record AuditBatchRequest(List<AuditBatchItem> items) {
        public AuditBatchRequest {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }
}
