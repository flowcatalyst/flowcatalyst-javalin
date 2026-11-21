package io.flowcatalyst.platform.dispatchjob.api;

import tools.jackson.databind.JsonNode;
import io.flowcatalyst.db.generated.Tables;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.processing.ClientCodeResolver;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.RUN;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seed;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedAttempt;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// The ten `/api/dispatch-jobs` routes end to end through Javalin (spec §3–7):
/// the two gates, the bare-array list envelopes, SQL-side scoping, the
/// detail / raw / attempts reads with 404 + scope, the facets, the aliases
/// and the requeue, cancel and complete writes, each gated on its own permission
/// (the matrix is `DispatchJobWritePermissionsTest`, the payload edit
/// `DispatchJobPayloadEditApiTest`).
@SuppressWarnings("deprecation")
class DispatchJobApiTest {

    private static final String CLIENT_A = "cli_apa" + RUN;
    private static final String CLIENT_B = "cli_apb" + RUN;

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};
    private static final String[] VIEWER_A = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT_A,
            Authenticator.TEST_PERMISSIONS, "platform:messaging:dispatch-job:view"};
    /// Tenant A's operator: reads and the four ordinary writes, each its own permission
    /// since V38 (Go 085); `view` alone writes nothing.
    private static final String[] OPERATOR_A = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT_A,
            Authenticator.TEST_PERMISSIONS, "platform:messaging:dispatch-job:view,platform:messaging:dispatch-job:requeue,"
                    + "platform:messaging:dispatch-job:cancel,platform:messaging:dispatch-job:complete"};
    private static final String[] RAW_VIEWER_A = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT_A,
            Authenticator.TEST_PERMISSIONS, "platform:messaging:dispatch-job:view-raw"};
    private static final String[] NO_PERMISSION = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT_A,
            Authenticator.TEST_PERMISSIONS, "platform:messaging:event-type:view"};

    private static final String CODE = code("api");
    private static final Instant BASE = Instant.now().minusSeconds(120);
    private static TestHttp http;
    private static Authenticator auth;
    private static String jobA;      // tenant A, PENDING
    private static String jobB;      // tenant B, FAILED
    private static String jobP;      // platform-scoped, COMPLETED
    private static String eventId;

    @BeforeAll
    static void start() {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var state = new DispatchJobApi.State(new DispatchJobRepository(DispatchJobFixture.DS),
                new UnitOfWork(DispatchJobFixture.DS, new PlatformSink(Json.MAPPER)));
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            DispatchJobApi.register(routes, state);
        });

        eventId = Tsid.generate();
        jobA = seed(Seed.of(CODE).withClientId(CLIENT_A).withEventId(eventId).withCreatedAt(BASE.plusSeconds(3))
                .withMetadataJson("[{\"key\":\"tenant\",\"value\":\"a\"}]").withPayload("{\"n\":1}"));
        jobB = seed(Seed.of(CODE).withClientId(CLIENT_B).withEventId(eventId).withCreatedAt(BASE.plusSeconds(2)).failed(3, "boom"));
        jobP = seed(Seed.of(CODE).withEventId(eventId).withCreatedAt(BASE.plusSeconds(1)).withStatus("COMPLETED"));
        seedAttempt(jobA, 1, false, 502, "bad gateway", "HTTP_ERROR", BASE.plusSeconds(4));
        seedAttempt(jobA, 2, true, 200, null, null, BASE.plusSeconds(5));
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    private static JsonNode json(HttpResponse<String> r) {
        try {
            return Json.MAPPER.readTree(r.body());
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + r.body(), e);
        }
    }

    private static List<String> ids(JsonNode array) {
        var out = new ArrayList<String>();
        array.forEach(n -> out.add(n.get("id").asText()));
        return out;
    }

    // ── Gates (spec §3) ────────────────────────────────────────────────────

    @Test
    void listRequiresTheViewPermissionAndRawListsTheRawOne() {
        assertThat(http.get("/api/dispatch-jobs").statusCode()).isEqualTo(403);
        var r = http.get("/api/dispatch-jobs", NO_PERMISSION);
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(json(r).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
        assertThat(http.get("/api/dispatch-jobs/list-raw", VIEWER_A).statusCode()).isEqualTo(403);
        assertThat(http.get("/api/dispatch-jobs/raw", VIEWER_A).statusCode()).isEqualTo(403);
        assertThat(http.get("/api/dispatch-jobs/" + jobA + "/raw", VIEWER_A).statusCode()).isEqualTo(403);
        assertThat(http.get("/api/dispatch-jobs/list-raw?codes=" + CODE, RAW_VIEWER_A).statusCode()).isEqualTo(200);
        assertThat(http.get("/api/dispatch-jobs/raw?codes=" + CODE, RAW_VIEWER_A).statusCode()).isEqualTo(200);
        assertThat(http.get("/api/dispatch-jobs/" + jobA + "/raw", RAW_VIEWER_A).statusCode()).isEqualTo(200);
        assertThat(http.get("/api/dispatch-jobs/" + jobA, RAW_VIEWER_A).statusCode()).as("raw alone is not view").isEqualTo(403);
    }

    // ── Lists (spec §3–4) ──────────────────────────────────────────────────

    @Test
    void listIsABareArrayOfTheReadShapeNewestFirst() {
        var r = http.get("/api/dispatch-jobs?codes=" + CODE, ANCHOR);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = json(r);
        assertThat(body.isArray()).as("bare array, no envelope").isTrue();
        assertThat(ids(body)).containsExactly(jobA, jobB, jobP);
        JsonNode first = body.get(0);
        assertThat(first.get("code").asText()).isEqualTo(CODE);
        assertThat(first.get("application").asText()).isEqualTo("api" + RUN);
        assertThat(first.get("subdomain").asText()).isEqualTo("orders");
        assertThat(first.get("aggregate").asText()).isEqualTo("order");
        assertThat(first.get("status").asText()).isEqualTo("PENDING");
        assertThat(first.get("kind").asText()).isEqualTo("EVENT");
        assertThat(first.get("mode").asText()).isEqualTo("IMMEDIATE");
        assertThat(first.get("dispatchMode").asText()).isEqualTo("IMMEDIATE");
        assertThat(first.get("eventId").asText()).isEqualTo(eventId);
        assertThat(first.get("clientId").asText()).isEqualTo(CLIENT_A);
        assertThat(first.get("attemptCount").asInt()).isZero();
        assertThat(first.get("createdAt").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{6}Z");
        assertThat(first.has("clientIdentifier")).isFalse();
        assertThat(first.has("priority")).isFalse();
        assertThat(first.has("payload")).isFalse();
    }

    /// T11 (catch-up-2026-09-22.md C1): a list row carries `descriptor`,
    /// `messageGroup` and `metadata` (the job's own) and `clientIdentifier`
    /// resolved through the wired [ClientCodeResolver] — UNLIKE
    /// [#listIsABareArrayOfTheReadShapeNewestFirst], whose `state` wires no
    /// resolver at all (the 2-arg convenience constructor,
    /// `ClientCodeResolver.none()`) and so correctly sees no `clientIdentifier`.
    /// Mutant: drop any of the four fields from `DispatchJobRead#from`.
    @Test
    void listRowsCarryDescriptorMessageGroupMetadataAndTheResolvedClientIdentifier() {
        String identifier = "acme-t11-" + RUN;
        String clientId = EntityType.CLIENT.generate();
        DispatchJobFixture.DB.insertInto(Tables.TNT_CLIENTS)
                .set(Tables.TNT_CLIENTS.ID, clientId)
                .set(Tables.TNT_CLIENTS.NAME, "T11 client")
                .set(Tables.TNT_CLIENTS.IDENTIFIER, identifier)
                .set(Tables.TNT_CLIENTS.STATUS, "ACTIVE")
                .execute();
        var resolverState = new DispatchJobApi.State(new DispatchJobRepository(DispatchJobFixture.DS),
                new UnitOfWork(DispatchJobFixture.DS, new PlatformSink(Json.MAPPER)),
                new ClientCodeResolver(new ClientRepository(DispatchJobFixture.DS)::findById));
        try (var resolverHttp = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            DispatchJobApi.register(routes, resolverState);
        })) {
            String t11Code = code("t11-descmeta");
            String t11Job = seed(Seed.of(t11Code).withClientId(clientId).withMessageGroup("t11-group-" + RUN)
                    .withDescriptor("Notify T11 of things").withMetadataJson("[{\"key\":\"k\",\"value\":\"v\"}]"));

            var r = resolverHttp.get("/api/dispatch-jobs?codes=" + t11Code, ANCHOR);
            assertThat(r.statusCode()).isEqualTo(200);
            JsonNode row = json(r).get(0);
            assertThat(row.get("id").asText()).isEqualTo(t11Job);
            assertThat(row.get("descriptor").asText()).isEqualTo("Notify T11 of things");
            assertThat(row.get("messageGroup").asText()).isEqualTo("t11-group-" + RUN);
            assertThat(row.get("metadata").get(0).get("key").asText()).isEqualTo("k");
            assertThat(row.get("metadata").get(0).get("value").asText()).isEqualTo("v");
            assertThat(row.get("clientIdentifier").asText())
                    .as("resolved through the wired ClientCodeResolver, unlike the no-resolver test above")
                    .isEqualTo(identifier);
        } finally {
            DispatchJobFixture.DB.deleteFrom(Tables.TNT_CLIENTS).where(Tables.TNT_CLIENTS.ID.eq(clientId)).execute();
        }
    }

    @Test
    void listIsScopedToTheCallersTenantsInSql() {
        assertThat(ids(json(http.get("/api/dispatch-jobs?codes=" + CODE, VIEWER_A)))).containsExactly(jobA, jobP);
        assertThat(ids(json(http.get("/api/dispatch-jobs?codes=" + CODE + "&clientIds=" + CLIENT_B, VIEWER_A))))
                .as("cannot reach across tenants by filter").isEmpty();
    }

    @Test
    void listHonoursSortSizeOffsetAndStatusFilters() {
        assertThat(ids(json(http.get("/api/dispatch-jobs?codes=" + CODE + "&sort=createdAt.asc", ANCHOR))))
                .containsExactly(jobP, jobB, jobA);
        assertThat(ids(json(http.get("/api/dispatch-jobs?codes=" + CODE + "&size=1&offset=1", ANCHOR))))
                .containsExactly(jobB);
        assertThat(ids(json(http.get("/api/dispatch-jobs?codes=" + CODE + "&statuses=FAILED,COMPLETED", ANCHOR))))
                .containsExactly(jobB, jobP);
        assertThat(ids(json(http.get("/api/dispatch-jobs?codes=" + CODE + "&since=garbage", ANCHOR))))
                .as("unparseable since is ignored").hasSize(3);
        var bad = http.get("/api/dispatch-jobs?codes=" + CODE + "&limit=ten&size=1&offset=x", ANCHOR);
        assertThat(bad.statusCode()).isEqualTo(400);
        JsonNode err = json(bad);
        assertThat(err.get("error").asText()).isEqualTo("VALIDATION");
        JsonNode errors = err.get("details").get("errors");
        assertThat(errors).as("every bad parameter, in limit, offset, size order").hasSize(2);
        assertThat(errors.get(0).get("location").asText()).isEqualTo("query.limit");
        assertThat(errors.get(0).get("value").asText()).isEqualTo("ten");
        assertThat(errors.get(1).get("location").asText()).isEqualTo("query.offset");
    }

    @Test
    void byEventListsTheEventsJobsVisibleToTheCallerAndTheAliasMatches() {
        assertThat(ids(json(http.get("/api/dispatch-jobs/event/" + eventId, ANCHOR)))).containsExactly(jobA, jobB, jobP);
        assertThat(ids(json(http.get("/api/dispatch-jobs/by-event/" + eventId, ANCHOR)))).containsExactly(jobA, jobB, jobP);
        assertThat(ids(json(http.get("/api/dispatch-jobs/event/" + eventId, VIEWER_A))))
                .as("platform-scoped job is anchor/super-admin only here").containsExactly(jobA);
        assertThat(json(http.get("/api/dispatch-jobs/event/" + Tsid.generate(), ANCHOR))).isEmpty();
    }

    @Test
    void filterOptionsReturnsTheSixFacets() {
        var r = http.get("/api/dispatch-jobs/filter-options", VIEWER_A);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = json(r);
        for (String facet : List.of("statuses", "codes", "clientIds", "dispatchPoolIds", "subscriptionIds", "kinds")) {
            assertThat(body.get(facet).isArray()).as(facet).isTrue();
        }
        var codes = new ArrayList<String>();
        body.get("codes").forEach(n -> codes.add(n.asText()));
        assertThat(codes).contains(CODE);
    }

    // ── Detail, raw, attempts (spec §3, §7) ────────────────────────────────

    @Test
    void getByIdReturnsTheFullShapeWithEmptyListsOmitted() {
        var r = http.get("/api/dispatch-jobs/" + jobA, VIEWER_A);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = json(r);
        assertThat(body.get("id").asText()).isEqualTo(jobA);
        assertThat(body.get("code").asText()).isEqualTo(CODE);
        assertThat(body.get("payload").asText()).isEqualTo("{\"n\":1}");
        assertThat(body.get("payloadContentType").asText()).isEqualTo("application/json");
        assertThat(body.get("dataOnly").asBoolean()).isTrue();
        assertThat(body.get("protocol").asText()).isEqualTo("HTTP_WEBHOOK");
        assertThat(body.get("retryStrategy").asText()).isEqualTo("exponential");
        assertThat(body.get("sequence").asInt()).isEqualTo(99);
        assertThat(body.get("timeoutSeconds").asInt()).isEqualTo(30);
        assertThat(body.get("maxRetries").asInt()).isEqualTo(3);
        assertThat(body.get("metadata").get(0).get("key").asText()).isEqualTo("tenant");
        assertThat(body.has("attempts")).as("never hydrated").isFalse();
        assertThat(body.has("lastError")).isFalse();

        JsonNode b = json(http.get("/api/dispatch-jobs/" + jobB, ANCHOR));
        assertThat(b.has("metadata")).as("empty list omitted").isFalse();
        assertThat(b.get("lastError").asText()).isEqualTo("boom");
        assertThat(b.get("status").asText()).isEqualTo("FAILED");
        assertThat(b.get("durationMillis").asLong()).isEqualTo(777L);

        assertThat(json(http.get("/api/dispatch-jobs/" + jobA + "/raw", ANCHOR))).as("raw is the same body").isEqualTo(json(http.get("/api/dispatch-jobs/" + jobA, ANCHOR)));
    }

    /// PR-3 (ledger, ruled 2026-09-01): after the coarse permission gate, an
    /// out-of-scope target answers 404 byte-identical to not-found — real-
    /// but-forbidden and nonexistent must be indistinguishable, closing the
    /// existence oracle a 403 `SCOPE_FORBIDDEN` would otherwise leak. Before
    /// this ruling these three GET routes answered 403 here while
    /// cancel/complete already answered 404 (`cancelAnswersTheSameNotFoundForMissingAndOutOfScope`
    /// below) — this test pins that the read side now matches the write side.
    @Test
    void getByIdIsNotFoundByteIdenticallyForMissingAndOutOfScope() {
        var missing = http.get("/api/dispatch-jobs/" + Tsid.generate(), ANCHOR);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing).get("error").asText()).isEqualTo("DispatchJob_NOT_FOUND");

        // jobB belongs to CLIENT_B; VIEWER_A only has CLIENT_A. Same status, same error code,
        // same message shape (`DispatchJob not found: <id>`) as the genuinely-missing case above —
        // the only difference is the id embedded in the message, which any id-addressed 404 carries.
        var outOfScope = http.get("/api/dispatch-jobs/" + jobB, VIEWER_A);
        assertThat(outOfScope.statusCode()).isEqualTo(404);
        assertThat(json(outOfScope).get("error").asText()).isEqualTo("DispatchJob_NOT_FOUND");
        assertThat(json(outOfScope).get("message").asText()).isEqualTo("DispatchJob not found: " + jobB);

        var rawOutOfScope = http.get("/api/dispatch-jobs/" + jobB + "/raw", RAW_VIEWER_A);
        assertThat(rawOutOfScope.statusCode()).isEqualTo(404);
        assertThat(json(rawOutOfScope).get("error").asText()).isEqualTo("DispatchJob_NOT_FOUND");

        assertThat(http.get("/api/dispatch-jobs/" + jobP, VIEWER_A).statusCode()).as("platform-scoped is anchor-only").isEqualTo(404);
        var attemptsOutOfScope = http.get("/api/dispatch-jobs/" + jobB + "/attempts", VIEWER_A);
        assertThat(attemptsOutOfScope.statusCode()).isEqualTo(404);
        assertThat(json(attemptsOutOfScope).get("error").asText()).isEqualTo("DispatchJob_NOT_FOUND");
        assertThat(http.get("/api/dispatch-jobs/" + Tsid.generate() + "/attempts", ANCHOR).statusCode()).isEqualTo(404);
    }

    @Test
    void attemptsIsABareArrayOldestFirst() {
        var r = http.get("/api/dispatch-jobs/" + jobA + "/attempts", VIEWER_A);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode body = json(r);
        assertThat(body.isArray()).isTrue();
        assertThat(body).hasSize(2);
        assertThat(body.get(0).get("attemptNumber").asInt()).isEqualTo(1);
        assertThat(body.get(0).get("success").asBoolean()).isFalse();
        assertThat(body.get(0).get("responseCode").asInt()).isEqualTo(502);
        assertThat(body.get(0).get("errorType").asText()).isEqualTo("HTTP_ERROR");
        assertThat(body.get(0).get("errorMessage").asText()).isEqualTo("bad gateway");
        assertThat(body.get(1).get("success").asBoolean()).isTrue();
        assertThat(body.get(1).has("errorType")).isFalse();
        assertThat(body.get(1).get("responseBody").asText()).isEqualTo("ok");
        assertThat(json(http.get("/api/dispatch-jobs/" + jobB + "/attempts", ANCHOR))).isEmpty();
    }

    // ── Requeue (spec §6) ──────────────────────────────────────────────────

    @Test
    void requeueResetsTheCallersJobsAndReportsTheCount() {
        String own = seedWriteRow(Seed.of(code("apirq")).withClientId(CLIENT_A).failed(3, "x"));
        String other = seedWriteRow(Seed.of(code("apirq")).withClientId(CLIENT_B).failed(3, "x"));

        var r = http.post("/api/dispatch-jobs/requeue",
                "{\"ids\":[\"" + own + "\",\"" + other + "\",\"" + Tsid.generate() + "\"]}", OPERATOR_A);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("requeued").asInt()).isEqualTo(1);
        assertThat(json(http.get("/api/dispatch-jobs/" + own, VIEWER_A)).get("status").asText()).isEqualTo("PENDING");
        assertThat(json(http.get("/api/dispatch-jobs/" + other, ANCHOR)).get("status").asText()).isEqualTo("FAILED");

        var anchor = http.post("/api/dispatch-jobs/requeue", "{\"ids\":[\"" + other + "\"]}", ANCHOR);
        assertThat(json(anchor).get("requeued").asInt()).isEqualTo(1);
    }

    /// Since V38 the requeue has its own permission; `view` alone is refused (Go `ad37de21`).
    @Test
    void requeueRequiresTheRequeuePermissionAndTheIdsField() {
        assertThat(http.post("/api/dispatch-jobs/requeue", "{\"ids\":[]}", NO_PERMISSION).statusCode()).isEqualTo(403);
        var viewOnly = http.post("/api/dispatch-jobs/requeue", "{\"ids\":[]}", VIEWER_A);
        assertThat(viewOnly.statusCode()).isEqualTo(403);
        assertThat(json(viewOnly).get("error").asText()).isEqualTo("PERMISSION_REQUIRED");
        assertThat(json(http.post("/api/dispatch-jobs/requeue", "{\"ids\":[]}", OPERATOR_A)).get("requeued").asInt()).isZero();
        // ids is schema-required on RequeueRequest (request-schema-validation.md), so an absent
        // ids now 400s VALIDATION before ever reaching RequeueDispatchJobs' own null check —
        // that check (IDS_REQUIRED for a literal Java null, unreachable via HTTP now that the
        // schema always supplies a non-null list or rejects the request) is still pinned directly
        // against the operation in DispatchJobOperationsTest.
        var missing = http.post("/api/dispatch-jobs/requeue", "{}", ANCHOR);
        assertThat(missing.statusCode()).isEqualTo(400);
        assertThat(json(missing).get("error").asText()).isEqualTo("VALIDATION");
    }

    // ── Cancel / Complete (spec §8) ──────────────────────────────────────────

    @Test
    void cancelFlipsFailedToCancelledAndReturnsTheUpdatedJob() {
        String id = seedWriteRow(Seed.of(code("cancelapi")).withClientId(CLIENT_A).failed(3, "boom"));
        var r = http.post("/api/dispatch-jobs/" + id + "/cancel", "", OPERATOR_A);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        JsonNode body = json(r);
        assertThat(body.get("id").asText()).isEqualTo(id);
        assertThat(body.get("status").asText()).isEqualTo("CANCELLED");
        assertThat(json(http.get("/api/dispatch-jobs/" + id, VIEWER_A)).get("status").asText())
                .as("a second GET agrees with the returned body").isEqualTo("CANCELLED");
    }

    @Test
    void completeFlipsFailedToCompletedAndReturnsTheUpdatedJob() {
        String id = seedWriteRow(Seed.of(code("completeapi")).withClientId(CLIENT_A).failed(3, "boom"));
        var r = http.post("/api/dispatch-jobs/" + id + "/complete", "", OPERATOR_A);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("status").asText()).isEqualTo("COMPLETED");
    }

    /// Since V38 cancel and complete have their own permissions; `view` alone is refused.
    @Test
    void cancelAndCompleteRequireTheirOwnPermissions() {
        String id = seedWriteRow(Seed.of(code("cancelapiperm")).withClientId(CLIENT_A).failed(3, "boom"));
        assertThat(http.post("/api/dispatch-jobs/" + id + "/cancel", "", NO_PERMISSION).statusCode()).isEqualTo(403);
        assertThat(http.post("/api/dispatch-jobs/" + id + "/complete", "", NO_PERMISSION).statusCode()).isEqualTo(403);
        assertThat(http.post("/api/dispatch-jobs/" + id + "/cancel", "", VIEWER_A).statusCode()).isEqualTo(403);
        assertThat(http.post("/api/dispatch-jobs/" + id + "/complete", "", VIEWER_A).statusCode()).isEqualTo(403);
        assertThat(reload(id).get("status").asText()).as("untouched").isEqualTo("FAILED");
    }

    @Test
    void cancelIsConflictWhenTheJobIsNotFailed() {
        var r = http.post("/api/dispatch-jobs/" + jobA + "/cancel", "", ANCHOR); // jobA is PENDING
        assertThat(r.statusCode()).isEqualTo(409);
        assertThat(json(r).get("error").asText()).isEqualTo("NOT_FAILED");
        assertThat(reload(jobA).get("status").asText()).isEqualTo("PENDING");
    }

    @Test
    void cancelAnswersTheSameNotFoundForMissingAndOutOfScope() {
        var missing = http.post("/api/dispatch-jobs/" + Tsid.generate() + "/cancel", "", OPERATOR_A);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing).get("error").asText()).isEqualTo("DispatchJob_NOT_FOUND");

        // jobB belongs to CLIENT_B and OPERATOR_A only has CLIENT_A: the write route answers the
        // SAME 404 shape a missing id gets, unlike the GET route's 403 SCOPE_FORBIDDEN.
        var outOfScope = http.post("/api/dispatch-jobs/" + jobB + "/cancel", "", OPERATOR_A);
        assertThat(outOfScope.statusCode()).isEqualTo(404);
        assertThat(json(outOfScope).get("error").asText()).isEqualTo("DispatchJob_NOT_FOUND");
        assertThat(reload(jobB).get("status").asText()).as("untouched").isEqualTo("FAILED");
    }

    private static JsonNode reload(String id) {
        return json(http.get("/api/dispatch-jobs/" + id, ANCHOR));
    }

    /// Bug 18: the facets are scoped as the list is — a client user sees the
    /// values of platform jobs and its own tenants' only, never another
    /// tenant's code or client id. (Go `dispatchjob/api/filter_options_pg_test.go`.)
    @Test
    void filterOptionsAreScopedToTheCallersTenants() {
        String onlyB = code("only-b");
        seed(Seed.of(onlyB).withClientId(CLIENT_B).withCreatedAt(BASE.plusSeconds(9)));
        JsonNode body = json(http.get("/api/dispatch-jobs/filter-options", VIEWER_A));
        var codes = new ArrayList<String>();
        body.get("codes").forEach(n -> codes.add(n.asString()));
        var clients = new ArrayList<String>();
        body.get("clientIds").forEach(n -> clients.add(n.asString()));
        assertThat(codes).contains(CODE).doesNotContain(onlyB);
        assertThat(clients).contains(CLIENT_A).doesNotContain(CLIENT_B);
    }
}
