package io.flowcatalyst.platform.ingest.api;

import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.processing.DeliveryCredentials;
import io.flowcatalyst.platform.dispatchjob.processing.DeliverySigningGuard;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.serviceaccount.SigningAccounts;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.platform.subscription.SubscriptionRepository;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.APP_APPLICATIONS;
import static io.flowcatalyst.db.generated.Tables.MSG_CONNECTIONS;
import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOB_KEYS;
import static io.flowcatalyst.db.generated.Tables.MSG_SUBSCRIPTIONS;
import static io.flowcatalyst.db.generated.Tables.TNT_CLIENTS;
import static org.assertj.core.api.Assertions.assertThat;

/// `connectionId` and `idempotencyKey` on `POST /api/dispatch-jobs` and
/// `/batch` end to end through Javalin (`docs/wire-contract.md` "Dispatch-job
/// connection" / "Dispatch-job idempotency"; Go
/// `dispatch_job_connection_pg_test.go`, `dispatch_job_connection_signing_pg_test.go`).
/// Every assertion is on a stored row or a result in a named position.
class IngestDispatchJobConnectionTest {

    private static final javax.sql.DataSource DS = TestPg.dataSource();
    private static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    private static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(Locale.ROOT);

    private static final String CLIENT_A = "cli_" + RUN + "0000a";
    private static final String CLIENT_B = "cli_" + RUN + "0000b";
    private static final String APP = "djc" + RUN;
    private static final String OTHER_APP = "djo" + RUN;
    private static final String CODE = APP + ":billing:invoice:sync";

    private static final String[] ANCHOR = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:*:*:*"};
    /// A client-scoped credential reaching client A only.
    private static final String[] CLIENT = {
            Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
            Authenticator.TEST_SCOPE, "CLIENT",
            Authenticator.TEST_CLIENTS, CLIENT_A,
            Authenticator.TEST_PERMISSIONS, "platform:messaging:batch:dispatch-jobs-write"};

    private static final List<String> CONNECTION_IDS = new ArrayList<>();
    /// own = app + client A; shared = no app, no client; clientB = app + client B; otherApp = the other application, no client.
    private static String own;
    private static String shared;
    private static String clientB;
    private static String otherAppConn;
    /// A subscription of APP (client A) whose connection is `own`.
    private static String sub;
    private static String ownAccount;
    private static TestHttp http;

    @BeforeAll
    static void start() {
        DB.insertInto(TNT_CLIENTS).set(TNT_CLIENTS.ID, CLIENT_A).set(TNT_CLIENTS.NAME, "A").set(TNT_CLIENTS.IDENTIFIER, CLIENT_A).execute();
        DB.insertInto(TNT_CLIENTS).set(TNT_CLIENTS.ID, CLIENT_B).set(TNT_CLIENTS.NAME, "B").set(TNT_CLIENTS.IDENTIFIER, CLIENT_B).execute();
        // APP and OTHER_APP are only codes here: no application row, so the delivery-signing guard
        // (which makes a real application sign only its own jobs) does not enter the cases below.
        ownAccount = "sac_" + RUN + "own00";
        own = insertConnection("own", ownAccount, APP, CLIENT_A);
        shared = insertConnection("shared", "sac_" + RUN + "shr00", null, null);
        clientB = insertConnection("b", "sac_" + RUN + "b0000", APP, CLIENT_B);
        otherAppConn = insertConnection("other", "sac_" + RUN + "oth00", OTHER_APP, null);
        sub = Tsid.generateWithPrefix("sub");
        DB.insertInto(MSG_SUBSCRIPTIONS)
                .set(MSG_SUBSCRIPTIONS.ID, sub).set(MSG_SUBSCRIPTIONS.CODE, "djsub-" + RUN).set(MSG_SUBSCRIPTIONS.NAME, "djsub")
                .set(MSG_SUBSCRIPTIONS.TARGET, "https://hook.example/" + sub)
                .set(MSG_SUBSCRIPTIONS.APPLICATION_CODE, APP).set(MSG_SUBSCRIPTIONS.CLIENT_ID, CLIENT_A)
                .set(MSG_SUBSCRIPTIONS.CONNECTION_ID, own).execute();

        var subscriptions = new SubscriptionRepository(DS);
        var connections = new ConnectionRepository(DS);
        var state = new IngestApi.State(new EventRepository(DS), new DispatchJobLifecycle(DS), new AuditLogRepository(DS),
                new ClientRepository(DS)::findByIdentifier, new ApplicationRepository(DS)::findByCode, subscriptions::findById,
                connections::findById,
                new DeliverySigningGuard(subscriptions::findById, connections::findById, SigningAccounts.reach(DS)));
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            IngestApi.register(routes, state);
        });
    }

    @AfterAll
    static void stop() {
        http.close();
        DB.deleteFrom(MSG_CONNECTIONS).where(MSG_CONNECTIONS.ID.in(CONNECTION_IDS)).execute();
    }

    private static String insertConnection(String tag, String serviceAccountId, String applicationCode, String clientId) {
        String id = EntityType.CONNECTION.generate();
        DB.insertInto(MSG_CONNECTIONS)
                .set(MSG_CONNECTIONS.ID, id)
                .set(MSG_CONNECTIONS.CODE, tag + "-" + RUN)
                .set(MSG_CONNECTIONS.NAME, tag)
                .set(MSG_CONNECTIONS.STATUS, "ACTIVE")
                .set(MSG_CONNECTIONS.SERVICE_ACCOUNT_ID, serviceAccountId)
                .set(MSG_CONNECTIONS.APPLICATION_CODE, applicationCode)
                .set(MSG_CONNECTIONS.CLIENT_ID, clientId)
                .execute();
        CONNECTION_IDS.add(id);
        return id;
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private static JsonNode json(HttpResponse<String> r) {
        try {
            return Json.MAPPER.readTree(r.body());
        } catch (Exception e) {
            throw new IllegalStateException("not JSON: " + r.body(), e);
        }
    }

    /// A batch item of APP with `extra` members appended.
    private static String item(String extra) {
        return "{\"code\":\"" + CODE + "\",\"targetUrl\":\"https://target.test/hook\",\"payload\":\"{}\""
                + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private static String clientA() {
        return "\"clientId\":\"" + CLIENT_A + "\"";
    }

    /// Posts `items` as one batch and returns the per-item result ids, requiring a 201 with every item SUCCESS.
    private static List<String> batchIds(String[] caller, String... items) {
        var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + String.join(",", items) + "]}", caller);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        var results = json(r).get("results");
        assertThat(results.size()).isEqualTo(items.length);
        List<String> ids = new ArrayList<>();
        for (JsonNode result : results) {
            assertThat(result.get("status").asString()).isEqualTo("SUCCESS");
            ids.add(result.get("id").asString());
        }
        return ids;
    }

    private static String storedConnection(String jobId) {
        var row = DB.selectFrom(MSG_DISPATCH_JOBS).where(MSG_DISPATCH_JOBS.ID.eq(jobId)).fetchOne();
        assertThat(row).as(jobId).isNotNull();
        return row.getConnectionId();
    }

    private static int jobCount() {
        return DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.CODE.eq(CODE));
    }

    // ── connectionId ─────────────────────────────────────────────────────

    /// A batch item's `connectionId` is stored on the job (`connection_id`), checked as a
    /// subscription's `connectionId` is: it must exist, and be global or the job's client's, shared
    /// or the job's application's. A blank one is none. The singular route takes it the same way.
    /// Mutant: ignore `connectionId` on ingest — the stored column stays null.
    @Test
    void connectionIdIsStoredOnBothRoutes() {
        var ids = batchIds(CLIENT,
                item(clientA() + ",\"connectionId\":\"" + own + "\""),
                item(clientA() + ",\"connectionId\":\"" + shared + "\""),
                item(clientA() + ",\"connectionId\":\"  \""),
                item(clientA()));
        assertThat(storedConnection(ids.get(0))).as("the client's own connection of the job's application").isEqualTo(own);
        assertThat(storedConnection(ids.get(1))).as("a shared, global connection is usable by any job").isEqualTo(shared);
        assertThat(storedConnection(ids.get(2))).as("a blank connectionId is none").isNull();
        assertThat(storedConnection(ids.get(3))).isNull();

        var r = http.post("/api/dispatch-jobs", "{\"code\":\"" + CODE + "\",\"targetUrl\":\"https://target.test/hook\","
                + "\"payload\":\"{}\",\"serviceAccountId\":\"sac_x\"," + clientA() + ",\"connectionId\":\"" + own + "\"}", CLIENT);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(storedConnection(json(r).get("id").asString())).isEqualTo(own);
    }

    /// Each refusal is a 400 with Go's code, rejects the WHOLE batch (a good item ahead of it is not
    /// written) and the message is Go's. Mutant: skip the scope check, or the not-found check.
    @Test
    void connectionIdRefusalsRejectTheWholeBatch() {
        record Case(String name, String[] caller, String item, String code) {
        }
        var cases = List.of(
                new Case("unknown connection", ANCHOR, item("\"connectionId\":\"con_doesnotexist0\""), "CONNECTION_NOT_FOUND"),
                new Case("another client's connection", CLIENT, item(clientA() + ",\"connectionId\":\"" + clientB + "\""), "CONNECTION_SCOPE_MISMATCH"),
                new Case("a client's connection, no client", ANCHOR, item("\"connectionId\":\"" + own + "\""), "CONNECTION_SCOPE_MISMATCH"),
                new Case("another application's connection", ANCHOR, item("\"connectionId\":\"" + otherAppConn + "\""), "CONNECTION_SCOPE_MISMATCH"),
                new Case("not the subscription's connection", CLIENT,
                        item(clientA() + ",\"subscriptionId\":\"" + sub + "\",\"connectionId\":\"" + shared + "\""), "CONNECTION_MISMATCH"));
        int before = jobCount();
        for (var c : cases) {
            // The good item first: a refusal anywhere rejects the whole batch.
            var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + item(clientA()) + "," + c.item() + "]}", c.caller());
            assertThat(r.statusCode()).as(c.name() + ": " + r.body()).isEqualTo(400);
            assertThat(json(r).get("error").asString()).as(c.name()).isEqualTo(c.code());
        }
        assertThat(jobCount()).as("a refused batch writes nothing").isEqualTo(before);

        var unknown = json(http.post("/api/dispatch-jobs/batch", "{\"items\":[" + cases.get(0).item() + "]}", ANCHOR));
        assertThat(unknown.get("message").asString()).isEqualTo("Connection not found: con_doesnotexist0");
        var scope = json(http.post("/api/dispatch-jobs/batch", "{\"items\":[" + cases.get(1).item() + "]}", CLIENT));
        assertThat(scope.get("message").asString())
                .isEqualTo("connection " + clientB + " is scoped to a different client than dispatch job " + CODE);
        var app = json(http.post("/api/dispatch-jobs/batch", "{\"items\":[" + cases.get(3).item() + "]}", ANCHOR));
        assertThat(app.get("message").asString())
                .isEqualTo("connection " + otherAppConn + " belongs to a different application than dispatch job " + CODE);

        var singular = http.post("/api/dispatch-jobs", "{\"code\":\"" + CODE + "\",\"targetUrl\":\"https://t\",\"payload\":\"{}\","
                + "\"serviceAccountId\":\"sac_x\",\"connectionId\":\"con_doesnotexist0\"}", ANCHOR);
        assertThat(singular.statusCode()).isEqualTo(400);
        assertThat(json(singular).get("error").asString()).isEqualTo("CONNECTION_NOT_FOUND");
        assertThat(jobCount()).isEqualTo(before);
    }

    /// The subscription's own connection may be named alongside it.
    @Test
    void theSubscriptionsOwnConnectionMayBeNamedAlongsideIt() {
        var ids = batchIds(CLIENT, item(clientA() + ",\"subscriptionId\":\"" + sub + "\",\"connectionId\":\"" + own + "\""));
        assertThat(storedConnection(ids.get(0))).isEqualTo(own);
    }

    /// A PAUSED connection is not refused: its job is created and waits.
    @Test
    void aPausedConnectionStillTakesTheJob() {
        String paused = insertConnection("paused", "sac_" + RUN + "pau00", APP, CLIENT_A);
        DB.update(MSG_CONNECTIONS).set(MSG_CONNECTIONS.STATUS, "PAUSED").where(MSG_CONNECTIONS.ID.eq(paused)).execute();
        var ids = batchIds(CLIENT, item(clientA() + ",\"connectionId\":\"" + paused + "\""));
        assertThat(storedConnection(ids.get(0))).isEqualTo(paused);
    }

    /// The job's connection's service account signs the delivery (end to end through ingest and the
    /// signer decision the delivery-credentials resolver and the signing guard share); without a
    /// `connectionId` the job falls to the application's account. Mutant: ingest drops the connection.
    @Test
    void theJobsConnectionAccountSignsIt() {
        var ids = batchIds(ANCHOR,
                item(clientA() + ",\"connectionId\":\"" + own + "\""),
                item(clientA()));
        var subscriptions = new SubscriptionRepository(DS);
        var connections = new ConnectionRepository(DS);
        var withConnection = new DispatchJobRepository(DS).findById(ids.get(0)).orElseThrow();
        var without = new DispatchJobRepository(DS).findById(ids.get(1)).orElseThrow();

        assertThat(DeliveryCredentials.signerOf(withConnection, subscriptions::findById, connections::findById))
                .isEqualTo(new DeliveryCredentials.Signer.Named(ownAccount, "connection own-" + RUN));
        assertThat(DeliveryCredentials.signerOf(without, subscriptions::findById, connections::findById))
                .isEqualTo(new DeliveryCredentials.Signer.OfApplication(APP));
    }

    /// The connection's account is a signing identity like any other (security-fixes S3.2): a caller
    /// that is not the application that owns the account may not name a connection that signs with it.
    @Test
    void aConnectionSigningWithAnotherApplicationsAccountIsForbiddenToACallerThatIsNotThatApplication() {
        String otherAppId = Tsid.generateWithPrefix("app");
        DB.insertInto(APP_APPLICATIONS).set(APP_APPLICATIONS.ID, otherAppId)
                .set(APP_APPLICATIONS.CODE, "djg" + RUN).set(APP_APPLICATIONS.NAME, "djg").execute();
        String appAccount = SigningAccounts.seed(DS, List.of(CLIENT_A), otherAppId);
        String guarded = insertConnection("guarded", appAccount, null, null);
        int before = jobCount();

        var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + item(clientA() + ",\"connectionId\":\"" + guarded + "\"") + "]}", CLIENT);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(jobCount()).isEqualTo(before);
    }

    // ── idempotencyKey ───────────────────────────────────────────────────

    private static int keyedJobs(String key) {
        return DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.IDEMPOTENCY_KEY.eq(key));
    }

    /// An `idempotencyKey` makes the create idempotent within the job's application and client: a
    /// repeat, in a later request or later in the same batch, answers the first job's id and writes
    /// nothing; another client or another application with the same key gets its own job.
    /// Mutant: do not claim keys (every repeat creates a job), or scope them by key alone.
    @Test
    void anIdempotencyKeyAnswersTheFirstJobWithinItsApplicationAndClient() {
        String key = "order-" + RUN + "-" + Tsid.generate();
        java.util.function.Function<String, String> keyed = extra -> item("\"idempotencyKey\":\"" + key + "\"" + extra);

        var first = batchIds(ANCHOR, keyed.apply("," + clientA()));
        assertThat(keyedJobs(key)).isEqualTo(1);

        // A repeat in a later batch, next to a new keyless item: the repeat answers the first id, the new item is created.
        var again = batchIds(ANCHOR, item(""), keyed.apply("," + clientA()));
        assertThat(again.get(1)).as("the repeat answers the first job's id").isEqualTo(first.get(0));
        assertThat(again.get(0)).isNotEqualTo(first.get(0));
        assertThat(keyedJobs(key)).as("the repeat wrote no second job").isEqualTo(1);

        // The singular route honours the same key.
        var singular = http.post("/api/dispatch-jobs", "{\"code\":\"" + CODE + "\",\"targetUrl\":\"https://target.test/hook\","
                + "\"payload\":\"{}\",\"serviceAccountId\":\"sac_x\"," + clientA() + ",\"idempotencyKey\":\"" + key + "\"}", ANCHOR);
        assertThat(singular.statusCode()).as(singular.body()).isEqualTo(201);
        assertThat(json(singular).get("id").asString()).isEqualTo(first.get(0));
        assertThat(keyedJobs(key)).isEqualTo(1);

        // Another client, no client, and another application: their own jobs. Two items of one batch
        // with one key: the first wins, the second answers it.
        var other = batchIds(ANCHOR,
                keyed.apply(",\"clientId\":\"" + CLIENT_B + "\""),
                keyed.apply(""),
                keyed.apply(""),
                "{\"code\":\"" + OTHER_APP + ":x:y:z\",\"targetUrl\":\"https://target.test/hook\",\"payload\":\"{}\",\"idempotencyKey\":\"" + key + "\"}");
        assertThat(other.get(0)).as("another client's key is its own").isNotEqualTo(first.get(0));
        assertThat(other.get(1)).as("a client-less job's key is its own").isNotEqualTo(first.get(0));
        assertThat(other.get(2)).as("a repeat within one batch answers the earlier item").isEqualTo(other.get(1));
        assertThat(other.get(3)).as("another application's key is its own").isNotEqualTo(other.get(1));
        assertThat(keyedJobs(key)).as("A, B, no client, other application").isEqualTo(4);
    }

    /// The key is trimmed ("  k  " is "k"), a blank one is none, and one over 100 characters is refused whole, not truncated.
    @Test
    void anIdempotencyKeyIsTrimmedBlankIsNoneAndOverlongIsRefused() {
        String key = "trim-" + RUN + "-" + Tsid.generate();
        var first = batchIds(ANCHOR, item("\"idempotencyKey\":\"" + key + "\""));
        var padded = batchIds(ANCHOR, item("\"idempotencyKey\":\"  " + key + "  \""));
        assertThat(padded.get(0)).as("a padded key is the same key").isEqualTo(first.get(0));

        batchIds(ANCHOR, item("\"idempotencyKey\":\"   \""), item("\"idempotencyKey\":\"   \""));
        assertThat(DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.IDEMPOTENCY_KEY.eq("")))
                .as("a blank key is none: stored as null and never held").isZero();

        int before = jobCount();
        var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + item(clientA()) + ","
                + item("\"idempotencyKey\":\"" + "k".repeat(101) + "\"") + "]}", ANCHOR);
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(json(r).get("error").asString()).isEqualTo("INVALID_IDEMPOTENCY_KEY");
        assertThat(jobCount()).isEqualTo(before);
        assertThat(batchIds(ANCHOR, item("\"idempotencyKey\":\"" + "k".repeat(100) + "\"")).get(0)).isNotBlank();
    }

    /// Keys and jobs are one transaction: a batch refused after its keys were claimed (here a supplied
    /// id that already names a job) keeps no key, so a retry creates the job rather than being told
    /// about one that was never made. Mutant: claim the keys outside the batch's transaction.
    @Test
    void aRefusedBatchKeepsNoKey() {
        String taken = batchIds(ANCHOR, item("")).get(0);
        String key = "rollback-" + RUN + "-" + Tsid.generate();
        var refused = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + item("\"idempotencyKey\":\"" + key + "\"") + ","
                + item("\"id\":\"" + taken + "\"") + "]}", ANCHOR);
        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
        assertThat(json(refused).get("error").asString()).isEqualTo("DUPLICATE_ID");
        assertThat(DB.fetchCount(MSG_DISPATCH_JOB_KEYS, MSG_DISPATCH_JOB_KEYS.IDEMPOTENCY_KEY.eq(key))).as("no key kept").isZero();

        String id = batchIds(ANCHOR, item("\"idempotencyKey\":\"" + key + "\"")).get(0);
        assertThat(keyedJobs(key)).as("the retry created the job").isEqualTo(1);
        assertThat(DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id))).isEqualTo(1);
    }

    /// A retry that sends the same supplied `id` AND key answers the first job, not `DUPLICATE_ID`
    /// (the key is the idempotency mechanism; the id check is for jobs about to be created).
    @Test
    void aRetryWithTheSameSuppliedIdAndKeyAnswersTheFirstJob() {
        String key = "idandkey-" + RUN + "-" + Tsid.generate();
        String id = Tsid.generate();
        var first = batchIds(ANCHOR, item("\"id\":\"" + id + "\",\"idempotencyKey\":\"" + key + "\""));
        assertThat(first.get(0)).isEqualTo(id);
        var retry = batchIds(ANCHOR, item("\"id\":\"" + id + "\",\"idempotencyKey\":\"" + key + "\""));
        assertThat(retry.get(0)).isEqualTo(id);
        assertThat(DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id))).isEqualTo(1);

        var reused = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + item("\"id\":\"" + id + "\"") + "]}", ANCHOR);
        assertThat(reused.statusCode()).as("a supplied id without the key is still refused").isEqualTo(409);
    }

    // ── metadata shape ───────────────────────────────────────────────────

    /// Batch metadata is a list of `{key, value}`, stored as sent. An object (the shape the Laravel SDK
    /// sent before 2026-11-05) does not decode, and the batch is refused whole.
    @Test
    void batchMetadataIsAListAndAnObjectIsRefusedWhole() {
        var ids = batchIds(ANCHOR, item("\"metadata\":[{\"key\":\"orderId\",\"value\":\"o-1\"},{\"key\":\"tenant\",\"value\":\"acme\"}]"));
        var row = DB.selectFrom(MSG_DISPATCH_JOBS).where(MSG_DISPATCH_JOBS.ID.eq(ids.get(0))).fetchOne();
        var metadata = Json.MAPPER.readTree(row.getMetadata().data());
        assertThat(metadata.get(0).get("key").asString()).isEqualTo("orderId");
        assertThat(metadata.get(1).get("value").asString()).isEqualTo("acme");

        int before = jobCount();
        var r = http.post("/api/dispatch-jobs/batch", "{\"items\":[" + item("\"metadata\":{\"orderId\":\"o-1\"}") + "]}", ANCHOR);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(json(r).get("error").asString()).isEqualTo("INVALID_JSON");
        assertThat(jobCount()).isEqualTo(before);
    }
}
