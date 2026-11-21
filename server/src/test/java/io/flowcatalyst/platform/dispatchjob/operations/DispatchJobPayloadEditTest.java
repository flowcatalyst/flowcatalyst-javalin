package io.flowcatalyst.platform.dispatchjob.operations;

import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository.ClaimRow;
import io.flowcatalyst.platform.dispatchjob.PayloadView;
import io.flowcatalyst.platform.dispatchjob.operations.DispatchJobEvents.DispatchJobPayloadEdited;
import io.flowcatalyst.platform.dispatchjob.processing.ClientCodeResolver;
import io.flowcatalyst.platform.dispatchjob.processing.DeliveryCredentials;
import io.flowcatalyst.platform.dispatchjob.processing.ProcessingApi;
import io.flowcatalyst.platform.dispatchjob.processing.SubscriberDelivery;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.ExecutionContext;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.jooq.Record;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.RUN;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The payload edit through the envelope against the embedded Postgres (spec §2.5; Go
/// `operations/edit_payload_pg_test.go`, `edit_payload_shape_pg_test.go` and
/// `edit_payload_write_pg_test.go`): the statuses, scope, validation that needs the job,
/// the previous payload read for the audit, both write shapes behind the switch, the cap,
/// the claim guard, delivery of the edited bytes, the status guard of the statement, and
/// that neither the event nor the audit row holds the payload.
class DispatchJobPayloadEditTest {

    private static final UnitOfWork UOW = new UnitOfWork(DS, new PlatformSink(Json.MAPPER));
    private static final DispatchJobRepository LEGACY = new DispatchJobRepository(DS);
    private static final AuthContext ANCHOR = new AuthContext(EntityType.PRINCIPAL.generate(), Scope.ANCHOR,
            "anchor@x.io", List.of("*"), List.of(), List.of(), true, List.of());
    private static final String ORIGINAL = "{\"original\": true,  \"n\":1}";
    private static final String SECRET = "payload-edit-secret-" + RUN;

    private static HmacTokenVerifier verifier;
    private static HttpServer subscriber;
    private static String subscriberUrl;
    private static final AtomicReference<byte[]> RECEIVED = new AtomicReference<>();

    @BeforeAll
    static void start() throws IOException {
        verifier = HmacTokenVerifier.fromAppKey("payload-edit-app-key-" + RUN);
        subscriber = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        subscriber.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        subscriber.createContext("/hook", exchange -> {
            RECEIVED.set(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        subscriber.start();
        subscriberUrl = "http://127.0.0.1:" + subscriber.getAddress().getPort() + "/hook";
    }

    @AfterAll
    static void stop() {
        subscriber.stop(0);
    }

    // ── fixtures ────────────────────────────────────────────────────────

    private static DispatchJobPayloadEdited edit(DispatchJobRepository repo, AuthContext ac, EditPayloadCommand cmd) {
        return edit(repo, UOW, ac, cmd);
    }

    private static DispatchJobPayloadEdited edit(DispatchJobRepository repo, UnitOfWork uow, AuthContext ac,
                                                 EditPayloadCommand cmd) {
        return Auth.runAs(ac, () -> EditDispatchJobPayload.of(repo).run(uow, cmd, ExecutionContext.of(ac.principalId())));
    }

    private static DispatchJobPayloadEdited edit(DispatchJobRepository repo, String id, String payload) {
        return edit(repo, ANCHOR, new EditPayloadCommand(id, payload, null));
    }

    private static UseCaseError refusal(DispatchJobRepository repo, AuthContext ac, EditPayloadCommand cmd) {
        try {
            edit(repo, ac, cmd);
        } catch (UseCaseException e) {
            return e.error();
        }
        throw new AssertionError("the edit was not refused");
    }

    private static Instant created() {
        return Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
    }

    private static Record row(String id) {
        return DB.fetchOne("SELECT status, payload, payload_id, payload_content_type, attempt_count, last_error, updated_at"
                + " FROM msg_dispatch_jobs WHERE id = ?", id);
    }

    private static Instant updatedAt(String id) {
        return row(id).get("updated_at", OffsetDateTime.class).toInstant();
    }

    /// The payload a read of the job resolves, through `repo`.
    private static String resolved(DispatchJobRepository repo, String id) {
        DispatchJob j = repo.findById(id).orElseThrow();
        return switch (repo.viewPayload(j)) {
            case PayloadView.Shown(String shown) -> shown;
            case PayloadView.Unavailable u -> throw new AssertionError("unavailable: " + u);
        };
    }

    private static List<JsonNode> editEvents(String id) {
        return DB.fetch("SELECT data::text AS d FROM msg_events WHERE subject = ? AND type = ?",
                        DispatchJobEvents.subjectFor(id), DispatchJobEvents.PAYLOAD_EDITED).stream()
                .map(r -> Json.MAPPER.readTree(r.get("d", String.class))).toList();
    }

    private static List<String> editAudits(String id) {
        return DB.fetch("SELECT operation_json::text AS j FROM aud_logs WHERE entity_id = ? AND operation = 'EditPayloadCommand'", id)
                .stream().map(r -> r.get("j", String.class)).toList();
    }

    private static int payloadRowsAt(Instant createdAt) {
        return DB.fetchOne("SELECT count(*) FROM msg_payloads WHERE created_at = ?::timestamptz", createdAt.atOffset(java.time.ZoneOffset.UTC))
                .get(0, Integer.class);
    }

    /// An event of the new shape and the two jobs it raised, all three pointing at one
    /// payload row holding [#ORIGINAL] (Go `raiseEvent`).
    private record Raised(String eventId, String payloadId, String job, String sibling, Instant createdAt) {
    }

    private static Raised raise(PayloadService service, String original) {
        Instant at = created();
        PayloadRow stored = PayloadFixtures.prepare(service, null, at, original);
        PayloadFixtures.insert(DB, stored);
        String eventId = Tsid.generate();
        DB.execute("INSERT INTO msg_events (id, type, source, time, created_at, payload_id, projected_at, fanned_out_at)"
                + " VALUES (?, 'opstest:edit:raised:x', 'test://edit', ?::timestamptz, ?::timestamptz, ?, now(), now())",
                eventId, at.atOffset(java.time.ZoneOffset.UTC), at.atOffset(java.time.ZoneOffset.UTC), stored.id());
        String[] jobs = new String[2];
        for (int i = 0; i < 2; i++) {
            jobs[i] = seedWriteRow(Seed.of(code("edraise")).withCreatedAt(at).withEventId(eventId));
            DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.PAYLOAD_ID, stored.id()).setNull(MSG_DISPATCH_JOBS.PAYLOAD)
                    .set(MSG_DISPATCH_JOBS.DATA_ONLY, true).set(MSG_DISPATCH_JOBS.MAX_RETRIES, 3)
                    .where(MSG_DISPATCH_JOBS.ID.eq(jobs[i])).execute();
        }
        return new Raised(eventId, stored.id(), jobs[0], jobs[1], at);
    }

    private static Raised raise(PayloadService service) {
        return raise(service, ORIGINAL);
    }

    /// A `FAILED` job of the legacy shape holding `payload` in its column.
    private static String legacyJob(String payload) {
        return seedWriteRow(Seed.of(code("edlegacy")).withPayload(payload).failed(1, "boom"));
    }

    /// Delivers job `id` through `POST /api/dispatch/process` to the stand-in subscriber and
    /// answers the body it received.
    private static String deliver(DispatchJobRepository repo, String id) {
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.TARGET_URL, subscriberUrl).where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        DeliveryCredentials credentials = job -> new DeliveryCredentials.Resolved(null, SECRET, "", "edit-sa");
        RECEIVED.set(null);
        try (var http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            ProcessingApi.register(routes, new ProcessingApi.State(repo, new DispatchJobLifecycle(DS), verifier,
                    new SubscriberDelivery(SubscriberDelivery.defaultClient(), ClientCodeResolver.none()),
                    credentials, Clock.systemUTC(), repo.payloads()));
        })) {
            var r = http.post("/api/dispatch/process", "{\"messageId\":\"" + id + "\"}",
                    "Authorization", "Bearer " + verifier.sign(id));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        }
        assertThat(RECEIVED.get()).as("the subscriber received the delivery").isNotNull();
        return new String(RECEIVED.get(), StandardCharsets.UTF_8);
    }

    // ── statuses (Go TestEditDispatchJobPayload_EditableStatuses) ──────

    /// Mutants: the edit writes the status or the attempts; the guard drops `ERROR`; the
    /// content type is not kept when none is given.
    @ParameterizedTest(name = "edits a {0} job")
    @ValueSource(strings = {"PENDING", "FAILED", "ERROR"})
    void editsAnEditableJobAndTouchesNothingElse(String status) {
        String id = seedWriteRow(Seed.of(code("edok")).withPayload("{\"old\":1}").failed(2, "boom").withStatus(status));
        DispatchJobPayloadEdited ev = edit(LEGACY, id, "{\"fixed\":true}");
        assertThat(ev.dispatchJobId()).isEqualTo(id);

        Record r = row(id);
        assertThat(r.get("payload", String.class)).isEqualTo("{\"fixed\":true}");
        assertThat(resolved(LEGACY, id)).isEqualTo("{\"fixed\":true}");
        assertThat(LEGACY.findById(id).orElseThrow().payloadContentType()).as("kept when not given").isEqualTo("application/json");
        assertThat(r.get("status", String.class)).as("the stored status is untouched").isEqualTo(status);
        assertThat(r.get("attempt_count", Integer.class)).isEqualTo(2);
        assertThat(r.get("last_error", String.class)).isEqualTo("boom");
        assertThat(editEvents(id)).hasSize(1);
        assertThat(editAudits(id)).hasSize(1);
    }

    /// Every status that is not editable is refused 409 `NOT_EDITABLE` with nothing written
    /// (`IN_PROGRESS` is the legacy alias of `PROCESSING`).
    @ParameterizedTest(name = "refuses a {0} job")
    @ValueSource(strings = {"QUEUED", "PROCESSING", "IN_PROGRESS", "COMPLETED", "CANCELLED", "EXPIRED"})
    void refusesAJobThatIsBeingDeliveredOrIsHistory(String status) {
        String id = seedWriteRow(Seed.of(code("edno")).withPayload("{\"old\":1}").withStatus(status));
        Instant before = updatedAt(id);
        UseCaseError e = refusal(LEGACY, ANCHOR, new EditPayloadCommand(id, "{\"x\":1}", null));
        assertThat(e).isInstanceOf(UseCaseError.Conflict.class);
        assertThat(e.code()).isEqualTo("NOT_EDITABLE");
        assertThat(row(id).get("payload", String.class)).isEqualTo("{\"old\":1}");
        assertThat(updatedAt(id)).isEqualTo(before);
        assertThat(editEvents(id)).isEmpty();
        assertThat(editAudits(id)).isEmpty();
    }

    @Test
    void anUnknownJobIsNotFound() {
        UseCaseError e = refusal(LEGACY, ANCHOR, new EditPayloadCommand(Tsid.generate(), "{}", null));
        assertThat(e).isInstanceOf(UseCaseError.NotFound.class);
        assertThat(e.code()).isEqualTo("DispatchJob_NOT_FOUND");
    }

    // ── validation that needs the job (Go TestEditDispatchJobPayload_Validation) ─

    @Test
    void theJsonRuleFollowsTheEffectiveContentType() {
        String id = seedWriteRow(Seed.of(code("edval")).withPayload("{}").failed(1, "x"));
        // the job's own content type is JSON
        assertThat(refusal(LEGACY, ANCHOR, new EditPayloadCommand(id, "{not json", null)).code()).isEqualTo("PAYLOAD_NOT_JSON");
        assertThat(refusal(LEGACY, ANCHOR, new EditPayloadCommand(id, "{} trailing", null)).code()).isEqualTo("PAYLOAD_NOT_JSON");
        assertThat(refusal(LEGACY, ANCHOR, new EditPayloadCommand(id, "a".repeat((int) LEGACY.payloads().maxPayloadBytes() + 1), null)).code())
                .isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(refusal(LEGACY, ANCHOR, new EditPayloadCommand(id, "a\ud800b", "text/plain")).code()).isEqualTo("PAYLOAD_NOT_UTF8");
        assertThat(row(id).get("payload", String.class)).as("nothing written by a refusal").isEqualTo("{}");

        // a switch to XML makes a non-JSON payload valid, and is persisted
        edit(LEGACY, ANCHOR, new EditPayloadCommand(id, "<order id=\"1\"/>", "application/xml"));
        assertThat(row(id).get("payload_content_type", String.class)).isEqualTo("application/xml");
        assertThat(row(id).get("payload", String.class)).isEqualTo("<order id=\"1\"/>");

        // an XML job takes XML as it is; a switch back to JSON validates against JSON
        edit(LEGACY, id, "<order id=\"2\"/>");
        assertThat(row(id).get("payload", String.class)).isEqualTo("<order id=\"2\"/>");
        assertThat(refusal(LEGACY, ANCHOR, new EditPayloadCommand(id, "<order/>", "application/json")).code())
                .isEqualTo("PAYLOAD_NOT_JSON");
        assertThat(row(id).get("payload_content_type", String.class)).isEqualTo("application/xml");
    }

    /// The status rule comes before the JSON rule (Go's order): a refused status is 409
    /// even with a payload that is not JSON.
    @Test
    void theStatusIsCheckedBeforeTheJson() {
        String id = seedWriteRow(Seed.of(code("edorder")).withPayload("{}").withStatus("COMPLETED"));
        assertThat(refusal(LEGACY, ANCHOR, new EditPayloadCommand(id, "{nope", null)).code()).isEqualTo("NOT_EDITABLE");
    }

    // ── scope (Go TestEditDispatchJobPayload_ResourceScope; 404 here, PR-3) ─

    /// Mutant: the operation skips `Access.loadOwn`'s scope check (another client's job and
    /// a platform job would be edited).
    @Test
    void aClientCallerEditsItsOwnClientsJobsOnly() {
        String own = "cli_eo" + RUN;
        String other = "cli_ex" + RUN;
        AuthContext client = new AuthContext(EntityType.PRINCIPAL.generate(), Scope.CLIENT, "ops@own.io",
                List.of(own), List.of(), List.of(), false, List.of("platform:messaging:dispatch-job:edit-payload"));
        String otherJob = seedWriteRow(Seed.of(code("edscope")).withClientId(other).withPayload("{}").failed(1, "x"));
        String platformJob = seedWriteRow(Seed.of(code("edscope")).withPayload("{}").failed(1, "x"));
        String ownJob = seedWriteRow(Seed.of(code("edscope")).withClientId(own).withPayload("{}").failed(1, "x"));

        for (String id : List.of(otherJob, platformJob)) {
            UseCaseError e = refusal(LEGACY, client, new EditPayloadCommand(id, "{\"x\":1}", null));
            assertThat(e).isInstanceOf(UseCaseError.NotFound.class);
            assertThat(e.code()).isEqualTo("DispatchJob_NOT_FOUND");
            assertThat(row(id).get("payload", String.class)).isEqualTo("{}");
        }
        edit(LEGACY, client, new EditPayloadCommand(ownJob, "{\"x\":1}", null));
        assertThat(row(ownJob).get("payload", String.class)).isEqualTo("{\"x\":1}");
    }

    // ── the audit (Go TestEditDispatchJobPayload_AuditHoldsNoPayload) ───

    /// Mutants: `EditPayloadCommand` stops declaring `payload` masked (the audit row holds
    /// the text); the event carries the payload.
    @Test
    void neitherTheEventNorTheAuditRowHoldsThePayload() {
        String old = "{\"email\":\"old@example.com\"}";
        String neu = "{\"email\":\"new@example.com\"}";
        String id = legacyJob(old);
        DispatchJobPayloadEdited ev = edit(LEGACY, id, neu);

        assertThat(ev.previousSize()).isEqualTo(old.length());
        assertThat(ev.size()).isEqualTo(neu.length());
        assertThat(ev.previousSha256()).isEqualTo(EditDispatchJobPayload.digest(old.getBytes(StandardCharsets.UTF_8)));
        assertThat(ev.sha256()).isEqualTo(EditDispatchJobPayload.digest(neu.getBytes(StandardCharsets.UTF_8)))
                .hasSize(64).isNotEqualTo(ev.previousSha256());

        List<JsonNode> events = editEvents(id);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().toString()).doesNotContain("example.com");
        String raw = DB.fetchOne("SELECT data::text FROM msg_events WHERE subject = ? AND type = ?",
                DispatchJobEvents.subjectFor(id), DispatchJobEvents.PAYLOAD_EDITED).get(0, String.class);
        assertThat(raw).doesNotContain("example.com");

        List<String> audits = editAudits(id);
        assertThat(audits).hasSize(1);
        assertThat(audits.getFirst()).as("the audit row must not hold the payload").doesNotContain("example.com")
                .contains(id);
        JsonNode recorded = Json.MAPPER.readTree(audits.getFirst());
        assertThat(recorded.get("payload").asString()).as("masked, not dropped").isEqualTo("***");
    }

    /// The event's fields in each combination of the job's previous shape and the switch,
    /// read back from `msg_events` (Go `TestEditPayload_AuditPayloadIDsOfALegacyJob`, and the
    /// new-shape halves of `TestEditPayload_NewShapeGivesTheJobItsOwnRow` and
    /// `TestEditPayload_SwitchOffClearsThePayloadID`). Mutants: either id always written or
    /// never; `previousPayloadId` taken from the edit's row; `status` or the content types
    /// swapped.
    @ParameterizedTest(name = "previous shape {0}, switch on {1}")
    @CsvSource({"legacy, false", "legacy, true", "row, false", "row, true"})
    void theEventNamesThePayloadRowsReplacedAndMade(String shape, boolean switchOn) {
        PayloadService service = PayloadFixtures.writes(switchOn, PayloadFixtures.Store.MEMORY).service();
        var repo = new DispatchJobRepository(DS, service);
        String id;
        String previousRow = null;
        if (shape.equals("legacy")) {
            id = legacyJob(ORIGINAL);
        } else {
            Raised r = raise(service);
            id = r.job();
            previousRow = r.payloadId();
        }
        edit(repo, ANCHOR, new EditPayloadCommand(id, "<fixed/>", "application/xml"));

        JsonNode data = editEvents(id).getFirst();
        String status = row(id).get("status", String.class);
        assertThat(data.get("dispatchJobId").asString()).isEqualTo(id);
        assertThat(data.get("status").asString()).isEqualTo(status);
        assertThat(data.get("previousSize").intValue()).isEqualTo(ORIGINAL.length());
        assertThat(data.get("previousSha256").asString()).isEqualTo(EditDispatchJobPayload.digest(ORIGINAL.getBytes(StandardCharsets.UTF_8)));
        assertThat(data.get("size").intValue()).isEqualTo("<fixed/>".length());
        assertThat(data.get("sha256").asString()).isEqualTo(EditDispatchJobPayload.digest("<fixed/>".getBytes(StandardCharsets.UTF_8)));
        assertThat(data.get("previousContentType").asString()).isEqualTo("application/json");
        assertThat(data.get("contentType").asString()).isEqualTo("application/xml");
        if (previousRow == null) {
            assertThat(data.has("previousPayloadId")).as("left out for a legacy job").isFalse();
        } else {
            assertThat(data.get("previousPayloadId").asString()).isEqualTo(previousRow);
        }
        String newRow = row(id).get("payload_id", String.class);
        if (switchOn) {
            assertThat(newRow).isNotNull().isNotEqualTo(previousRow);
            assertThat(data.get("payloadId").asString()).isEqualTo(newRow);
        } else {
            assertThat(newRow).as("the column is written and payload_id cleared").isNull();
            assertThat(data.has("payloadId")).as("left out with the switch off").isFalse();
        }
        assertThat(data.toString()).doesNotContain("fixed").doesNotContain("original");
        assertThat(editAudits(id).getFirst()).doesNotContain("fixed/");
        assertThat(resolved(repo, id)).isEqualTo("<fixed/>");
    }

    // ── the previous payload of the new shape (Go edit_payload_shape_pg_test.go) ─

    /// An offloaded previous payload is read from the store for the digest. Mutant: the
    /// digest taken over the job's (NULL) column.
    @Test
    void anOffloadedPreviousPayloadIsReadForTheAudit() {
        var memory = PayloadFixtures.memory();
        var repo = new DispatchJobRepository(DS, memory.service());
        String previous = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "edprev");
        Raised r = raise(memory.service(), previous);
        int reads = memory.reads();

        DispatchJobPayloadEdited ev = edit(repo, r.job(), "{\"fixed\":true}");

        assertThat(memory.reads()).as("the previous payload was read from the store").isGreaterThan(reads);
        assertThat(ev.previousSize()).isEqualTo(previous.length());
        assertThat(ev.previousSha256()).isEqualTo(EditDispatchJobPayload.digest(previous.getBytes(StandardCharsets.UTF_8)));
        assertThat(ev.previousPayloadId()).isEqualTo(r.payloadId());
    }

    /// A store that cannot be read refuses the edit for now, with nothing written. Mutant:
    /// a store failure treated as a missing payload (the edit goes on, the digest lost).
    @Test
    void aStoreThatCannotBeReadRefusesTheEdit() {
        var memory = PayloadFixtures.memory();
        Raised r = raise(memory.service(), PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "edfail"));
        var failing = new DispatchJobRepository(DS, PayloadFixtures.failing().service());

        UseCaseError e = refusal(failing, ANCHOR, new EditPayloadCommand(r.job(), "{\"fixed\":true}", null));

        assertThat(e).isInstanceOf(UseCaseError.Internal.class);
        assertThat(e.code()).isEqualTo("PAYLOAD_STORE_UNAVAILABLE");
        assertThat(row(r.job()).get("payload_id", String.class)).isEqualTo(r.payloadId());
        assertThat(editEvents(r.job())).isEmpty();
    }

    /// A payload that is gone, or a reference with no store configured, does not block the
    /// edit that repairs it: the size is the payload row's, the digest empty. Mutant: a
    /// missing payload refused like a store failure.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"the object deleted", "no store configured"})
    void aPayloadThatIsGoneDoesNotBlockTheEdit(String how) {
        var memory = PayloadFixtures.memory();
        String previous = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "edgone");
        Instant at = created();
        PayloadRow stored = PayloadFixtures.prepare(memory.service(), null, at, previous);
        assertThat(stored.offloaded()).isTrue();
        PayloadFixtures.insert(DB, stored);
        String id = seedWriteRow(Seed.of(code("edgone")).withCreatedAt(at).failed(1, "PAYLOAD_MISSING: gone"));
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.PAYLOAD_ID, stored.id()).setNull(MSG_DISPATCH_JOBS.PAYLOAD)
                .where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        DispatchJobRepository repo;
        if (how.equals("the object deleted")) {
            memory.deleteObjectOf(stored);
            repo = new DispatchJobRepository(DS, memory.service());
        } else {
            repo = new DispatchJobRepository(DS, PayloadService.none());
        }

        DispatchJobPayloadEdited ev = edit(repo, id, "{\"fixed\":true}");

        assertThat(ev.previousSize()).as("the payload row's size").isEqualTo(previous.length());
        assertThat(ev.previousSha256()).as("unknown: the payload is gone").isNull();
        assertThat(editEvents(id).getFirst().get("previousSha256").asString()).as("written empty").isEmpty();
        assertThat(resolved(repo, id)).isEqualTo("{\"fixed\":true}");
    }

    // ── the write, switch on (Go TestEditPayload_NewShapeGivesTheJobItsOwnRow) ─

    /// Mutants: the edit updates the shared payload row instead of inserting one; the row is
    /// inserted under another `created_at`; the job keeps its payload column; the edit does
    /// not move `updated_at` (the stale mark-`QUEUED` goes through).
    @Test
    void switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal() {
        PayloadService service = PayloadFixtures.writes(true, PayloadFixtures.Store.MEMORY).service();
        var repo = new DispatchJobRepository(DS, service);
        Raised r = raise(service);
        Instant claimRead = updatedAt(r.job());
        int rowsBefore = payloadRowsAt(r.createdAt());

        String fixed = "{\"fixed\":  true}";
        DispatchJobPayloadEdited ev = edit(repo, r.job(), fixed);

        Record job = row(r.job());
        assertThat(job.get("payload", String.class)).as("no payload column").isNull();
        String own = job.get("payload_id", String.class);
        assertThat(own).as("a payload row of its own").isNotNull().isNotEqualTo(r.payloadId());
        assertThat(resolved(repo, r.job())).isEqualTo(fixed);
        assertThat(ev.previousPayloadId()).isEqualTo(r.payloadId());
        assertThat(ev.payloadId()).isEqualTo(own);
        assertThat(ev.previousSize()).isEqualTo(ORIGINAL.length());
        assertThat(DB.fetchOne("SELECT size FROM msg_payloads WHERE id = ? AND created_at = ?::timestamptz",
                own, r.createdAt().atOffset(java.time.ZoneOffset.UTC))).as("under the job's created_at").isNotNull()
                .extracting(x -> x.get(0, Integer.class)).isEqualTo(fixed.length());
        assertThat(payloadRowsAt(r.createdAt())).isEqualTo(rowsBefore + 1);

        // the sibling and the event keep the original, which is still there
        assertThat(row(r.sibling()).get("payload_id", String.class)).isEqualTo(r.payloadId());
        assertThat(resolved(repo, r.sibling())).isEqualTo(ORIGINAL);
        assertThat(DB.fetchOne("SELECT payload_id FROM msg_events WHERE id = ?", r.eventId()).get(0, String.class))
                .isEqualTo(r.payloadId());
        assertThat(DB.fetchOne("SELECT data FROM msg_payloads WHERE id = ?", r.payloadId()).get(0, String.class))
                .isEqualTo(ORIGINAL);

        // the claim guard: a mark-QUEUED by a claim that read the job before the edit is
        // refused; one that read it after goes through
        var lifecycle = new DispatchJobLifecycle(DS);
        assertThat(updatedAt(r.job())).isAfter(claimRead);
        assertThat(lifecycle.markQueued(List.of(claim(r.job(), r.createdAt(), claimRead))))
                .as("a claim that read the old payload is refused").isZero();
        assertThat(row(r.job()).get("status", String.class)).isEqualTo("PENDING");
        assertThat(lifecycle.markQueued(List.of(claim(r.job(), r.createdAt(), updatedAt(r.job()))))).isEqualTo(1);

        assertThat(deliver(repo, r.job())).as("the edited job delivers the new bytes").isEqualTo(fixed);
        assertThat(deliver(repo, r.sibling())).as("its sibling the original").isEqualTo(ORIGINAL);
    }

    private static ClaimRow claim(String id, Instant createdAt, Instant version) {
        return new ClaimRow(id, null, null, null, null, null, createdAt, 99, null, version);
    }

    /// An offloaded edited payload is written to the store before the transaction and
    /// resolves from it; an edit over the old 256 KiB cap and under the service's largest is
    /// accepted (Go `TestEditPayload_CapIsTheLargestPayload`).
    @Test
    void switchOnOffloadsALargeEditAndItResolves() {
        var writes = PayloadFixtures.writes(true, PayloadFixtures.Store.MEMORY);
        var repo = new DispatchJobRepository(DS, writes.service());
        Raised r = raise(writes.service());
        int puts = writes.puts();
        String big = "{\"pad\":\"" + "k".repeat(300 << 10) + "\"}";

        DispatchJobPayloadEdited ev = edit(repo, r.job(), big);

        assertThat(writes.puts()).as("offloaded").isEqualTo(puts + 1);
        String ref = DB.fetchOne("SELECT ref FROM msg_payloads WHERE id = ?", ev.payloadId()).get(0, String.class);
        assertThat(ref).as("the row holds a reference").isNotNull();
        assertThat(resolved(repo, r.job())).isEqualTo(big);
        assertThat(deliver(repo, r.job())).isEqualTo(big);
    }

    /// Over the service's largest payload is refused with the job unchanged, on both sides
    /// of the switch. Mutant: the validate phase reads a constant cap instead of the
    /// service's.
    @Test
    void anEditOverTheLargestPayloadIsRefused() {
        PayloadService small = PayloadFixtures.writes(true, PayloadFixtures.Store.MEMORY, PayloadFixtures.OFFLOAD_MIN_BYTES,
                8192, 16384).service();
        var repo = new DispatchJobRepository(DS, small);
        Raised r = raise(small);
        UseCaseError e = refusal(repo, ANCHOR, new EditPayloadCommand(r.job(), "\"" + "o".repeat(16384) + "\"", null));
        assertThat(e.code()).isEqualTo("PAYLOAD_TOO_LARGE");
        assertThat(row(r.job()).get("payload_id", String.class)).as("unchanged").isEqualTo(r.payloadId());
        // 16 384 bytes exactly is accepted
        edit(repo, r.job(), "\"" + "o".repeat(16382) + "\"");

        // the switch off: the inline maximum, 1 MiB; 300 KiB goes through
        var off = new DispatchJobRepository(DS, PayloadFixtures.writes(false, PayloadFixtures.Store.NONE).service());
        Raised r2 = raise(off.payloads());
        edit(off, r2.job(), "\"" + "m".repeat(300 << 10) + "\"");
        assertThat(row(r2.job()).get("payload", String.class)).hasSize((300 << 10) + 2);
    }

    /// The store cannot take an edit too large for the database: refused, retryable, with
    /// nothing written. Mutant: the refusal mapped to a 400.
    @Test
    void anEditTheStoreCannotTakeIsRefusedForNow() {
        var failing = PayloadFixtures.writes(true, PayloadFixtures.Store.FAILING, PayloadFixtures.OFFLOAD_MIN_BYTES,
                8192, 5_000_000);
        var repo = new DispatchJobRepository(DS, failing.service());
        String id = legacyJob("{}");
        UseCaseError e = refusal(repo, ANCHOR, new EditPayloadCommand(id, "\"" + "s".repeat(10_000) + "\"", null));
        assertThat(e).isInstanceOf(UseCaseError.Internal.class);
        assertThat(e.code()).isEqualTo("PAYLOAD_STORE_UNAVAILABLE");
        assertThat(row(id).get("payload", String.class)).isEqualTo("{}");
        assertThat(row(id).get("payload_id", String.class)).isNull();
    }

    // ── the write, switch off (Go TestEditPayload_SwitchOffClearsThePayloadID) ─

    /// Mutant: the column written but `payload_id` left (a reader prefers it, so the edit
    /// would be lost: the resolved payload and the delivered bytes stay the original).
    @Test
    void switchOffWritesTheColumnAndClearsThePayloadId() {
        PayloadService off = PayloadFixtures.writes(false, PayloadFixtures.Store.NONE).service();
        var repo = new DispatchJobRepository(DS, off);
        Raised r = raise(off);
        String fixed = "{\"fixed\":\"legacy\"}";

        DispatchJobPayloadEdited ev = edit(repo, r.job(), fixed);

        assertThat(ev.previousPayloadId()).isEqualTo(r.payloadId());
        assertThat(ev.payloadId()).as("no new row: the column was written").isNull();
        Record job = row(r.job());
        assertThat(job.get("payload_id", String.class)).as("payload_id cleared").isNull();
        assertThat(job.get("payload", String.class)).isEqualTo(fixed);
        assertThat(resolved(repo, r.job())).isEqualTo(fixed);
        assertThat(deliver(repo, r.job())).isEqualTo(fixed);

        assertThat(row(r.sibling()).get("payload_id", String.class)).isEqualTo(r.payloadId());
        assertThat(resolved(repo, r.sibling())).isEqualTo(ORIGINAL);
    }

    // ── the statement's status guard (a race with the scheduler) ───────

    /// The job is marked `QUEUED` after the operation read it and before its transaction:
    /// the guarded statement matches no row, the write fails with
    /// [DispatchJobLifecycle.StatusChangedException] and the unit of work rolls back with no
    /// event, no audit row and no payload row. Mutants: the guard removed from either
    /// statement (the `QUEUED` job is edited); the matched count not checked (an event for an
    /// edit that did not happen); the payload row inserted unconditionally.
    @ParameterizedTest(name = "switch on {0}")
    @ValueSource(booleans = {false, true})
    void aJobThatLeavesTheEditableStatusesBeforeTheWriteIsNotEdited(boolean switchOn) {
        PayloadService service = PayloadFixtures.writes(switchOn, PayloadFixtures.Store.MEMORY).service();
        var repo = new DispatchJobRepository(DS, service);
        Raised r = raise(service);
        int rowsBefore = payloadRowsAt(r.createdAt());
        UnitOfWork racing = new UnitOfWork(beforeTheTransaction(DS,
                () -> DB.execute("UPDATE msg_dispatch_jobs SET status = 'QUEUED', updated_at = now() WHERE id = ?", r.job())),
                new PlatformSink(Json.MAPPER));

        assertThatThrownBy(() -> edit(repo, racing, ANCHOR, new EditPayloadCommand(r.job(), "{\"fixed\":1}", null)))
                .isInstanceOf(UseCaseException.class)
                .hasRootCauseInstanceOf(DispatchJobLifecycle.StatusChangedException.class);

        Record job = row(r.job());
        assertThat(job.get("status", String.class)).isEqualTo("QUEUED");
        assertThat(job.get("payload_id", String.class)).isEqualTo(r.payloadId());
        assertThat(job.get("payload", String.class)).isNull();
        assertThat(payloadRowsAt(r.createdAt())).as("no payload row for an edit that did not happen").isEqualTo(rowsBefore);
        assertThat(editEvents(r.job())).isEmpty();
        assertThat(editAudits(r.job())).isEmpty();
    }

    /// `ds` whose first `getConnection` runs `hook` first: the unit of work takes its
    /// transaction's connection there, after the operation's execute phase read the job.
    static DataSource beforeTheTransaction(DataSource ds, Runnable hook) {
        AtomicBoolean ran = new AtomicBoolean();
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getConnection") && ran.compareAndSet(false, true)) {
                        hook.run();
                    }
                    try {
                        return method.invoke(ds, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
