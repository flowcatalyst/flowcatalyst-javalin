package io.flowcatalyst.platform.function.api;

import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.connection.ConnectionCode;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobStatus;
import io.flowcatalyst.platform.dispatchpool.DispatchPool;
import io.flowcatalyst.platform.function.FunctionOwner;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static io.flowcatalyst.db.generated.Tables.MSG_CONNECTIONS;
import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_POOLS;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.DB;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.RUN;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.created;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.refused;
import static org.assertj.core.api.Assertions.assertThat;

/// The declaration's dispatch pool and connection (Go `function/control/dispatch_pool_test.go`,
/// its 20 tests, F23 and F24): resolved per call by code, under rules the call cannot influence,
/// and set on the job. Version 2 of each fixture's creator carries the declaration under test.
class FunctionDispatchPoolTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final List<String> POOL_IDS = new ArrayList<>();
    private static final List<String> CONNECTION_IDS = new ArrayList<>();
    private static final String A = "cl" + RUN + "a";
    private static final String B = "cl" + RUN + "b";
    private static TestHttp http;
    private static TestHttp unwired;

    @BeforeAll
    static void start() {
        http = FunctionDispatchFixture.http(PayloadService.none(), true);
        unwired = FunctionDispatchFixture.http(PayloadService.none(), false);
    }

    @AfterAll
    static void stop() {
        http.close();
        unwired.close();
        DB.deleteFrom(MSG_DISPATCH_POOLS).where(MSG_DISPATCH_POOLS.ID.in(POOL_IDS)).execute();
        DB.deleteFrom(MSG_CONNECTIONS).where(MSG_CONNECTIONS.ID.in(CONNECTION_IDS)).execute();
    }

    // ── fixtures ─────────────────────────────────────────────────────────

    private static String poolCode(String name) {
        return "dp-" + name + "-" + RUN + SEQ.incrementAndGet();
    }

    private static String connCode(String name) {
        return "cn-" + name + "-" + RUN + SEQ.incrementAndGet();
    }

    /// Version 2 of the creator declares `<app>.svc.logger/deliver` with `pool` (`null` none) and
    /// `connection` (`null` the fixture's ACTIVE one).
    private static FunctionDispatchFixture declaring(String pool, String connection, FunctionOwner creator,
                                                     FunctionOwner target) {
        var f = FunctionDispatchFixture.create(creator, target);
        f.creatorVersion(2, "[{\"target\":\"" + f.app + ".svc.logger\",\"path\":\"/deliver\",\"connection\":\""
                + (connection == null ? FunctionDispatchFixture.CONNECTION : connection) + "\""
                + (pool == null ? "" : ",\"pool\":\"" + pool + "\"") + "}]");
        return f;
    }

    private static FunctionDispatchFixture declaring(String pool, String connection) {
        return declaring(pool, connection, new FunctionOwner.Platform(), new FunctionOwner.Platform());
    }

    private static FunctionDispatchFixture declaringIn(String clientId, String pool, String connection) {
        return declaring(pool, connection, new FunctionOwner.Client(clientId), new FunctionOwner.Client(clientId));
    }

    private static DispatchPool pool(String code, UnaryOperator<DispatchPool> change) {
        DispatchPool p = FunctionDispatchFixture.persistPool(change.apply(DispatchPool.create(code, code)));
        POOL_IDS.add(p.id());
        return p;
    }

    private static DispatchPool pool(String code) {
        return pool(code, UnaryOperator.identity());
    }

    private static Connection connection(String code, UnaryOperator<Connection> change) {
        Connection c = FunctionDispatchFixture.persistConnection(change.apply(
                Connection.create(ConnectionCode.parse(code), code, "sac_" + RUN + SEQ.incrementAndGet())));
        CONNECTION_IDS.add(c.id());
        return c;
    }

    private static Connection connection(String code) {
        return connection(code, UnaryOperator.identity());
    }

    private static DispatchJob dispatchV2(FunctionDispatchFixture f) {
        return created(f.req().version(2).post(http));
    }

    // ── pools ────────────────────────────────────────────────────────────

    /// Mutant: never set the resolved pool on the job.
    @Test
    void theDeclaredPoolIsSetOnTheJob() {
        String code = poolCode("ok");
        var f = declaring(code, null);
        DispatchPool p = pool(code);
        assertThat(dispatchV2(f).dispatchPoolId()).as("the job must carry the declared pool").isEqualTo(p.id());
    }

    @Test
    void noDeclaredPoolLeavesTheJobOnTheClientDefault() {
        var f = declaring(null, null);
        pool(poolCode("unused"));
        assertThat(dispatchV2(f).dispatchPoolId()).isNull();
    }

    @Test
    void anUnknownPoolIsNotFound() {
        String code = poolCode("ghost");
        var f = declaring(code, null);
        var r = f.req().version(2).post(http);
        refused(r, 404, "DISPATCH_POOL_NOT_FOUND");
        assertThat(FunctionDispatchFixture.body(r).path("message").asString())
                .isEqualTo("no dispatch pool " + code + " is available to " + f.creator.address());
        assertThat(f.jobsFrom()).isZero();
    }

    /// Mutant: drop the status check.
    @Test
    void aSuspendedOrArchivedPoolIsRefused() {
        for (UnaryOperator<DispatchPool> change : List.<UnaryOperator<DispatchPool>>of(DispatchPool::suspend, DispatchPool::archive)) {
            String code = poolCode("inactive");
            var f = declaring(code, null);
            DispatchPool p = pool(code, change);
            var r = f.req().version(2).post(http);
            refused(r, 403, "DISPATCH_POOL_NOT_ALLOWED");
            assertThat(FunctionDispatchFixture.body(r).path("message").asString())
                    .isEqualTo("dispatch pool " + code + " is " + p.status().name() + " and takes no new jobs");
            assertThat(f.jobsFrom()).isZero();
        }
    }

    /// The client rules, each of Go's five cases. Mutants: skip the own-client lookup, let
    /// another client's pool be seen, skip past a suspended own-client pool.
    @Test
    void aPoolIsVisibleToItsOwnClientThenClientless() {
        String shared = poolCode("shared");
        var clientUsesShared = declaringIn(A, shared, null);
        DispatchPool sharedPool = pool(shared);
        assertThat(dispatchV2(clientUsesShared).dispatchPoolId()).as("a client function may use a client-less pool")
                .isEqualTo(sharedPool.id());

        String own = poolCode("own");
        var ownWins = declaringIn(A, own, null);
        pool(own);
        DispatchPool ownPool = pool(own, p -> p.withClientId(A));
        assertThat(dispatchV2(ownWins).dispatchPoolId()).as("its own client's pool wins over a client-less one")
                .isEqualTo(ownPool.id());

        String others = poolCode("other");
        var otherClient = declaringIn(A, others, null);
        pool(others, p -> p.withClientId(B));
        refused(otherClient.req().version(2).post(http), 404, "DISPATCH_POOL_NOT_FOUND");
        assertThat(otherClient.jobsFrom()).isZero();

        String clientOnly = poolCode("clientonly");
        var platform = declaring(clientOnly, null);
        pool(clientOnly, p -> p.withClientId(B));
        refused(platform.req().version(2).post(http), 404, "DISPATCH_POOL_NOT_FOUND");
        assertThat(platform.jobsFrom()).isZero();

        String suspended = poolCode("ownsusp");
        var firstDecides = declaringIn(A, suspended, null);
        pool(suspended);
        pool(suspended, p -> p.withClientId(A).suspend());
        refused(firstDecides.req().version(2).post(http), 403, "DISPATCH_POOL_NOT_ALLOWED");
        assertThat(firstDecides.jobsFrom()).isZero();
    }

    /// F19 ownership. Mutant: drop the application check.
    @Test
    void aPoolOwnedByAnotherApplicationIsRefused() {
        String mine = poolCode("mine");
        var owned = declaring(mine, null);
        DispatchPool minePool = pool(mine, p -> p.withApplicationId(owned.appId));
        assertThat(dispatchV2(owned).dispatchPoolId()).isEqualTo(minePool.id());

        String unowned = poolCode("unowned");
        var free = declaring(unowned, null);
        pool(unowned);
        created(free.req().version(2).post(http));

        String theirs = poolCode("theirs");
        var refusedOne = declaring(theirs, null);
        String otherApp = FunctionDispatchFixture.persistApplication("fdo" + RUN + SEQ.incrementAndGet());
        pool(theirs, p -> p.withApplicationId(otherApp));
        var r = refusedOne.req().version(2).post(http);
        refused(r, 403, "DISPATCH_POOL_NOT_ALLOWED");
        assertThat(FunctionDispatchFixture.body(r).path("message").asString())
                .isEqualTo("dispatch pool " + theirs + " is owned by another application than " + refusedOne.app);
        assertThat(refusedOne.jobsFrom()).isZero();
    }

    /// The pool is the invoked version's declaration's: v1 (none) is unchanged although v2 declares
    /// one. Mutant: read the declaration of another version.
    @Test
    void onlyTheInvokedVersionsDeclarationDecides() {
        String code = poolCode("declv2");
        var f = declaring(code, null);
        pool(code);
        assertThat(created(f.req().version(1).post(http)).dispatchPoolId()).isNull();
        assertThat(dispatchV2(f).dispatchPoolId()).isNotNull();
    }

    /// With several declarations the pool and connection are the MATCHING entry's. Mutant: take
    /// the first declaration.
    @Test
    void theMatchingDeclarationDecides() {
        String right = poolCode("right");
        String wrong = poolCode("wrong");
        String rc = connCode("right");
        String wc = connCode("wrong");
        var f = FunctionDispatchFixture.create();
        f.creatorVersion(3, "[{\"target\":\"" + f.app + ".svc.logger\",\"path\":\"/zzz\",\"pool\":\"" + wrong
                + "\",\"connection\":\"" + wc + "\"},{\"target\":\"" + f.app + ".svc.logger\",\"path\":\"/deliver\",\"pool\":\""
                + right + "\",\"connection\":\"" + rc + "\"}]");
        DispatchPool p = pool(right);
        pool(wrong);
        Connection rightConn = connection(rc);
        connection(wc);
        DispatchJob job = created(f.req().version(3).post(http));
        assertThat(job.dispatchPoolId()).isEqualTo(p.id());
        assertThat(job.connectionId()).isEqualTo(rightConn.id());
    }

    /// A `pool` in the call's body can neither pick a pool nor change the declared one (the body
    /// ignores what it does not know, so the job is created, on the declared pool).
    @Test
    void theCallCannotOverrideTheDeclaredPool() {
        String declared = poolCode("declared");
        String other = poolCode("wanted");
        var f = declaring(declared, null);
        DispatchPool want = pool(declared);
        pool(other);
        var r = f.req().version(2).set("pool", other).set("dispatchPoolId", "dp_whatever").post(http);
        if (r.statusCode() / 100 == 2) {
            assertThat(created(r).dispatchPoolId()).as("the declared pool, never the one the call named").isEqualTo(want.id());
        } else {
            assertThat(f.jobsFrom()).as("a refused call created no job").isZero();
        }
    }

    /// The refusal reaches the function with its status, and the message names the pool (Go
    /// `TestDispatchPool_RefusalsReachTheGuest`; the host's mapping of these into the function's
    /// result is `function-host`'s `ControlPlaneDispatcherTest`).
    @Test
    void aPoolRefusalNamesThePool() {
        String suspended = poolCode("wire");
        var f = declaring(suspended, null);
        pool(suspended, DispatchPool::suspend);
        var r = f.req().version(2).post(http);
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(FunctionDispatchFixture.body(r).path("message").asString()).contains(suspended);
        String missing = poolCode("wire");
        var g = declaring(missing, null);
        var m = g.req().version(2).post(http);
        assertThat(m.statusCode()).isEqualTo(404);
        assertThat(FunctionDispatchFixture.body(m).path("message").asString()).contains(missing);
    }

    @Test
    void anUnwiredRouteIsAnInternalError() {
        String code = poolCode("unwired");
        var f = declaring(code, null);
        pool(code);
        refused(f.req().version(2).post(unwired), 500, "DISPATCH_UNWIRED");
        assertThat(f.jobsFrom()).isZero();
    }

    // ── connections ──────────────────────────────────────────────────────

    /// The job carries the connection (its id); no account and no `fn.connection` metadata travel
    /// on it. Mutant: never set the connection.
    @Test
    void theDeclaredConnectionIsSetOnTheJob() {
        String code = connCode("ok");
        var f = declaring(null, code);
        Connection c = connection(code);
        DispatchJob job = dispatchV2(f);
        assertThat(job.connectionId()).isEqualTo(c.id());
        assertThat(job.serviceAccountId()).as("the connection signs; the job names no account").isNull();
        assertThat(job.metadata()).extracting(DispatchJob.Metadata::key).doesNotContain("fn.connection");
        assertThat(job.dispatchPoolId()).as("no pool declared: independent of the connection").isNull();
    }

    /// Go refuses a version whose stored declaration names no connection (`CORRUPT_DESCRIBE`);
    /// this port's stored reader drops the unreadable entry, so the call is not declared and
    /// creates nothing (deviation, ledger).
    @Test
    void aStoredDeclarationWithoutAConnectionDeclaresNothing() {
        var f = FunctionDispatchFixture.create();
        var v2 = f.creatorVersion(2, FunctionDispatchFixture.dispatches(f.app + ".svc.logger/deliver"));
        DB.execute("UPDATE fn_versions SET manifest = jsonb_set(manifest, '{dispatches,0}', "
                + "(manifest #> '{dispatches,0}') - 'connection') WHERE id = ?", v2.id());
        refused(f.req().version(2).post(http), 403, "DISPATCH_NOT_DECLARED");
        assertThat(f.jobsFrom()).isZero();
    }

    @Test
    void aPoolAndAConnectionAreIndependent() {
        String pc = poolCode("both");
        String cc = connCode("both");
        var f = declaring(pc, cc);
        DispatchPool p = pool(pc);
        Connection c = connection(cc);
        DispatchJob job = dispatchV2(f);
        assertThat(job.dispatchPoolId()).isEqualTo(p.id());
        assertThat(job.connectionId()).isEqualTo(c.id());
    }

    @Test
    void anUnknownConnectionIsNotFound() {
        String code = connCode("ghost");
        var f = declaring(null, code);
        var r = f.req().version(2).post(http);
        refused(r, 404, "CONNECTION_NOT_FOUND");
        assertThat(FunctionDispatchFixture.body(r).path("message").asString())
                .isEqualTo("no connection " + code + " is available to " + f.creator.address());
        assertThat(f.jobsFrom()).isZero();
    }

    /// The owner's intent (F24): pausing a connection holds work, so the job is created, carries
    /// it and waits `PENDING`. Mutant: refuse a paused connection.
    @Test
    void aPausedConnectionStillCreatesThePendingJob() {
        String code = connCode("paused");
        var f = declaring(null, code);
        Connection c = connection(code, Connection::pause);
        DispatchJob job = dispatchV2(f);
        assertThat(job.connectionId()).isEqualTo(c.id());
        assertThat(job.status()).isEqualTo(DispatchJobStatus.PENDING);
        assertThat(f.jobsFrom()).isEqualTo(1);
    }

    /// Go's five client cases. Mutants: skip the own-client lookup, let another client's
    /// connection be seen, skip a paused own-client connection for the shared one.
    @Test
    void aConnectionIsVisibleToItsOwnClientThenClientless() {
        String shared = connCode("shared");
        var clientUsesShared = declaringIn(A, null, shared);
        Connection sharedConn = connection(shared);
        assertThat(dispatchV2(clientUsesShared).connectionId()).isEqualTo(sharedConn.id());

        String own = connCode("own");
        var ownWins = declaringIn(A, null, own);
        connection(own);
        Connection ownConn = connection(own, c -> c.withClientId(A));
        assertThat(dispatchV2(ownWins).connectionId()).isEqualTo(ownConn.id());

        String others = connCode("other");
        var otherClient = declaringIn(A, null, others);
        connection(others, c -> c.withClientId(B));
        refused(otherClient.req().version(2).post(http), 404, "CONNECTION_NOT_FOUND");
        assertThat(otherClient.jobsFrom()).isZero();

        String clientOnly = connCode("clientonly");
        var platform = declaring(null, clientOnly);
        connection(clientOnly, c -> c.withClientId(B));
        refused(platform.req().version(2).post(http), 404, "CONNECTION_NOT_FOUND");

        String paused = connCode("ownpaused");
        var firstDecides = declaringIn(A, null, paused);
        connection(paused);
        Connection ownPaused = connection(paused, c -> c.withClientId(A).pause());
        assertThat(dispatchV2(firstDecides).connectionId())
                .as("a paused own-client connection decides: the job holds on it, it is not swapped for the shared one")
                .isEqualTo(ownPaused.id());
    }

    /// The application namespace: its own application's connection wins over a shared one; another
    /// application's is never matched. Mutant: drop the application namespace.
    @Test
    void aConnectionOfTheFunctionsApplicationWinsAndAnotherApplicationsIsNotFound() {
        String mine = connCode("mine");
        var f = declaring(null, mine);
        connection(mine);
        Connection mineConn = connection(mine, c -> c.withApplicationCode(f.app));
        assertThat(dispatchV2(f).connectionId()).isEqualTo(mineConn.id());

        String theirs = connCode("theirs");
        var g = declaring(null, theirs);
        connection(theirs, c -> c.withApplicationCode("some-other-app"));
        refused(g.req().version(2).post(http), 404, "CONNECTION_NOT_FOUND");
        assertThat(g.jobsFrom()).isZero();
    }

    /// A `connection` or `connectionId` in the call's body changes nothing.
    @Test
    void theCallCannotOverrideTheDeclaredConnection() {
        String declared = connCode("declared");
        String other = connCode("wanted");
        var f = declaring(null, declared);
        Connection decl = connection(declared);
        Connection wanted = connection(other);
        var r = f.req().version(2).set("connection", other).set("connectionId", wanted.id()).post(http);
        if (r.statusCode() / 100 == 2) {
            assertThat(created(r).connectionId()).isEqualTo(decl.id());
        } else {
            assertThat(f.jobsFrom()).isZero();
        }
    }

    /// Go has one unwired check per repository; this port wires the route's dependencies as one,
    /// so a declaration with a connection and no pool is refused the same way.
    @Test
    void anUnwiredRouteRefusesAConnectionOnlyDeclarationToo() {
        String code = connCode("unwired");
        var f = declaring(null, code);
        connection(code);
        refused(f.req().version(2).post(unwired), 500, "DISPATCH_UNWIRED");
    }
}
