package io.flowcatalyst.platform.dispatchjob.api;

import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.operations.DispatchJobEvents;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.RUN;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// `PUT /api/dispatch-jobs/{id}/payload` and its `/bff` mount end to end (spec §2.5; Go
/// `api/edit_payload_pg_test.go` `TestEditPayload_HTTP`): the answer is the job reloaded
/// with its payload resolved; the refusals and their codes; the gate; scope as 404 (PR-3);
/// the body cap; the statement's status guard as 409 `STATUS_CHANGED`.
class DispatchJobPayloadEditApiTest {

    private static final String CLIENT_A = "cli_pea" + RUN;

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};
    private static final String[] NO_PERMISSION = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:messaging:dispatch-job:view,platform:messaging:dispatch-job:view-raw"};
    private static final String[] CLIENT_VIEWER = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT_A,
            Authenticator.TEST_PERMISSIONS, "platform:messaging:dispatch-job:view"};
    private static final String[] CLIENT_EDITOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT_A,
            Authenticator.TEST_PERMISSIONS, "platform:messaging:dispatch-job:edit-payload"};

    private static Authenticator auth;
    private static TestHttp http;

    private static TestHttp over(PayloadService payloads, UnitOfWork uow) {
        var repo = new DispatchJobRepository(DS, payloads);
        var state = new DispatchJobApi.State(repo, uow);
        return TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before("/bff/*", auth);
            DispatchJobApi.register(routes, state);
            DispatchJobApi.registerAt(routes, "/bff/dispatch-jobs", state);
        });
    }

    private static UnitOfWork uow() {
        return new UnitOfWork(DS, new PlatformSink(Json.MAPPER));
    }

    @BeforeAll
    static void start() {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        http = over(PayloadService.none(), uow());
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    private static JsonNode json(HttpResponse<String> r) {
        return Json.MAPPER.readTree(r.body());
    }

    private static String body(String payload) {
        return Json.write(Map.of("payload", payload));
    }

    private static String body(String payload, String contentType) {
        return Json.write(Map.of("payload", payload, "payloadContentType", contentType));
    }

    private static String failedJob(String clientId) {
        return seedWriteRow(Seed.of(code("peapi")).withClientId(clientId).withPayload("{\"a\":1}").failed(3, "boom"));
    }

    private static String storedPayload(String id) {
        return DB.fetchOne("SELECT payload FROM msg_dispatch_jobs WHERE id = ?", id).get(0, String.class);
    }

    private static int editEvents(String id) {
        return DB.fetchOne("SELECT count(*) FROM msg_events WHERE subject = ? AND type = ?",
                DispatchJobEvents.subjectFor(id), DispatchJobEvents.PAYLOAD_EDITED).get(0, Integer.class);
    }

    private static void assertError(HttpResponse<String> r, int status, String code) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(status);
        assertThat(json(r).get("error").asString()).as(r.body()).isEqualTo(code);
    }

    // ── success on both mounts ─────────────────────────────────────────

    /// The answer is the job reloaded: the new payload, the status and attempts untouched.
    /// Mutants: the `/bff` mount not registered; the handler answers before reloading.
    @Test
    void bothMountsEditAndAnswerTheJobReloaded() {
        for (String base : new String[] {"/api/dispatch-jobs/", "/bff/dispatch-jobs/"}) {
            String id = failedJob(null);
            var r = http.put(base + id + "/payload", body("{\"fixed\":true}"), ANCHOR);
            assertThat(r.statusCode()).as(base + ": " + r.body()).isEqualTo(200);
            JsonNode job = json(r);
            assertThat(job.get("id").asString()).isEqualTo(id);
            assertThat(job.get("payload").asString()).isEqualTo("{\"fixed\":true}");
            assertThat(job.get("status").asString()).isEqualTo("FAILED");
            assertThat(job.get("attemptCount").intValue()).isEqualTo(3);
            assertThat(job.get("lastError").asString()).isEqualTo("boom");
            assertThat(storedPayload(id)).isEqualTo("{\"fixed\":true}");
        }
    }

    @Test
    void theContentTypeChangesWhenGiven() {
        String id = failedJob(null);
        var r = http.put("/api/dispatch-jobs/" + id + "/payload", body("<a/>", "application/xml"), ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("payloadContentType").asString()).isEqualTo("application/xml");
        assertThat(json(r).get("payload").asString()).isEqualTo("<a/>");
    }

    /// An offloaded edit is answered with its payload read back from the store.
    @Test
    void anOffloadedEditIsAnsweredWithItsPayloadResolved() {
        var writes = PayloadFixtures.writes(true, PayloadFixtures.Store.MEMORY);
        try (var on = over(writes.service(), uow())) {
            String id = failedJob(null);
            String big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "peapi");
            var r = on.put("/api/dispatch-jobs/" + id + "/payload", body(big), ANCHOR);
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            assertThat(json(r).get("payload").asString()).isEqualTo(big);
            assertThat(writes.puts()).isEqualTo(1);
        }
    }

    // ── refusals ───────────────────────────────────────────────────────

    @Test
    void aCompletedJobIsNotEditable() {
        String id = seedWriteRow(Seed.of(code("peapi")).withPayload("{}").withStatus("COMPLETED"));
        assertError(http.put("/api/dispatch-jobs/" + id + "/payload", body("{}"), ANCHOR), 409, "NOT_EDITABLE");
        assertThat(storedPayload(id)).isEqualTo("{}");
    }

    /// The lockfile's `minLength` refuses an empty payload before the operation on `/api`;
    /// `/bff` is not schema-validated, and the operation's own check answers.
    @Test
    void anEmptyPayloadIsRefusedOnBothMounts() {
        String id = failedJob(null);
        assertError(http.put("/api/dispatch-jobs/" + id + "/payload", body("", "application/json"), ANCHOR), 400, "VALIDATION");
        assertError(http.put("/bff/dispatch-jobs/" + id + "/payload", body("", "application/json"), ANCHOR), 400, "PAYLOAD_REQUIRED");
        assertError(http.put("/bff/dispatch-jobs/" + id + "/payload", "{}", ANCHOR), 400, "PAYLOAD_REQUIRED");
        assertThat(storedPayload(id)).isEqualTo("{\"a\":1}");
    }

    @Test
    void notJsonUnderAJsonContentTypeIsRefused() {
        String id = failedJob(null);
        var r = http.put("/api/dispatch-jobs/" + id + "/payload", body("{nope", "application/json"), ANCHOR);
        assertError(r, 400, "PAYLOAD_NOT_JSON");
        assertThat(json(r).get("message").asString()).isEqualTo("the payload is not valid JSON for content type application/json");
    }

    @Test
    void anUnknownJobIsNotFound() {
        assertError(http.put("/api/dispatch-jobs/" + Tsid.generate() + "/payload", body("{}"), ANCHOR), 404, "DispatchJob_NOT_FOUND");
    }

    /// A previous payload the store cannot read now refuses the edit, 500.
    @Test
    void aStoreThatCannotBeReadAnswers500() {
        var memory = PayloadFixtures.memory();
        Instant at = Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS);
        PayloadRow stored = PayloadFixtures.prepare(memory.service(), null, at,
                PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "pefail"));
        PayloadFixtures.insert(DB, stored);
        String id = seedWriteRow(Seed.of(code("peapi")).withCreatedAt(at).failed(1, "x"));
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.PAYLOAD_ID, stored.id()).setNull(MSG_DISPATCH_JOBS.PAYLOAD)
                .where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        try (var failing = over(PayloadFixtures.failing().service(), uow())) {
            assertError(failing.put("/api/dispatch-jobs/" + id + "/payload", body("{}"), ANCHOR), 500, "PAYLOAD_STORE_UNAVAILABLE");
        }
    }

    // ── the gate and scope ─────────────────────────────────────────────

    /// `view` (and `view-raw`) is not `edit-payload`. Mutant: the handler gated on `view`.
    @Test
    void theEditNeedsItsOwnPermission() {
        String id = failedJob(null);
        assertError(http.put("/api/dispatch-jobs/" + id + "/payload", body("{\"x\":1}"), NO_PERMISSION), 403, "PERMISSION_REQUIRED");
        assertError(http.put("/bff/dispatch-jobs/" + id + "/payload", body("{\"x\":1}"), NO_PERMISSION), 403, "PERMISSION_REQUIRED");
        String own = failedJob(CLIENT_A);
        assertError(http.put("/api/dispatch-jobs/" + own + "/payload", body("{\"x\":1}"), CLIENT_VIEWER), 403, "PERMISSION_REQUIRED");
        assertThat(storedPayload(id)).isEqualTo("{\"a\":1}");
        assertThat(storedPayload(own)).isEqualTo("{\"a\":1}");
    }

    /// A client caller holding the permission edits its own client's job only; a platform
    /// job and another client's answer 404 byte-identical to a missing id (PR-3; Go answers
    /// 403 `SCOPE_FORBIDDEN`).
    @Test
    void outOfScopeIsTheSame404AsMissing() {
        String platformJob = failedJob(null);
        String otherJob = failedJob("cli_peo" + RUN);
        String missing = Tsid.generate();
        var missingBody = http.put("/api/dispatch-jobs/" + missing + "/payload", body("{\"x\":1}"), CLIENT_EDITOR);
        assertError(missingBody, 404, "DispatchJob_NOT_FOUND");
        for (String id : new String[] {platformJob, otherJob}) {
            var r = http.put("/api/dispatch-jobs/" + id + "/payload", body("{\"x\":1}"), CLIENT_EDITOR);
            assertError(r, 404, "DispatchJob_NOT_FOUND");
            assertThat(r.body()).isEqualTo(missingBody.body().replace(missing, id));
            assertThat(storedPayload(id)).isEqualTo("{\"a\":1}");
        }
        String own = failedJob(CLIENT_A);
        assertThat(http.put("/api/dispatch-jobs/" + own + "/payload", body("{\"x\":1}"), CLIENT_EDITOR).statusCode()).isEqualTo(200);
    }

    // ── the body cap ───────────────────────────────────────────────────

    /// The route's body cap is the payload service's request cap for one payload (twice the
    /// largest payload plus 64 KiB), not the listener's default 1 000 000 bytes. Mutant: the
    /// route registered without `withBodyLimit` (the small cap answers 400, the large edit
    /// 413).
    @Test
    void theBodyCapIsTheSinglePayloadRequestCap() {
        PayloadService small = PayloadFixtures.writes(false, PayloadFixtures.Store.NONE, PayloadFixtures.OFFLOAD_MIN_BYTES,
                8192, 16384).service();
        assertThat(small.payloadRequestMaxBytes()).isEqualTo(2 * 8192 + 65536);
        try (var capped = over(small, uow())) {
            String id = failedJob(null);
            String over = body("\"" + "c".repeat((int) small.payloadRequestMaxBytes()) + "\"");
            assertError(capped.put("/api/dispatch-jobs/" + id + "/payload", over, ANCHOR), 413, "BODY_TOO_LARGE");
            assertError(capped.put("/bff/dispatch-jobs/" + id + "/payload", over, ANCHOR), 413, "BODY_TOO_LARGE");
            String underTheCapOverThePayload = body("\"" + "c".repeat(8192) + "\"");
            assertError(capped.put("/api/dispatch-jobs/" + id + "/payload", underTheCapOverThePayload, ANCHOR), 400,
                    "PAYLOAD_TOO_LARGE");
        }
        // the default service: an edit at the 1 MiB cap, a body over the listener's default
        String id = failedJob(null);
        String atCap = "\"" + "d".repeat((int) PayloadService.none().maxPayloadBytes() - 2) + "\"";
        var r = http.put("/api/dispatch-jobs/" + id + "/payload", body(atCap), ANCHOR);
        assertThat(r.statusCode()).as(r.body().length() > 300 ? r.body().substring(0, 300) : r.body()).isEqualTo(200);
        assertThat(storedPayload(id)).isEqualTo(atCap);
    }

    // ── the statement's status guard ───────────────────────────────────

    /// The scheduler marks the job `QUEUED` after the operation read it: 409 `STATUS_CHANGED`
    /// (Go `transitionConflict`), nothing written. Mutant: the handler does not map the
    /// refusal (500 `PERSIST`).
    @Test
    void aStatusChangeUnderTheEditAnswers409StatusChanged() {
        String id = failedJob(null);
        AtomicBoolean ran = new AtomicBoolean();
        DataSource racing = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getConnection") && ran.compareAndSet(false, true)) {
                        DB.execute("UPDATE msg_dispatch_jobs SET status = 'QUEUED', updated_at = now() WHERE id = ?", id);
                    }
                    try {
                        return method.invoke(DS, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        try (var race = over(PayloadService.none(), new UnitOfWork(racing, new PlatformSink(Json.MAPPER)))) {
            var r = race.put("/api/dispatch-jobs/" + id + "/payload", body("{\"x\":1}"), ANCHOR);
            assertError(r, 409, "STATUS_CHANGED");
            assertThat(json(r).get("message").asString())
                    .isEqualTo("the job changed status while the action ran; reload it and try again");
        }
        assertThat(storedPayload(id)).isEqualTo("{\"a\":1}");
        assertThat(editEvents(id)).isZero();
    }
}
