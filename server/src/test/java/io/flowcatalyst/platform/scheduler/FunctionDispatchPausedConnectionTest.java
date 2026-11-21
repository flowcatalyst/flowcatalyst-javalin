package io.flowcatalyst.platform.scheduler;

import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJobStatus;
import io.flowcatalyst.platform.dispatchjob.settled.HmacTokenVerifier;
import io.flowcatalyst.platform.function.api.FunctionDispatchFixture;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static io.flowcatalyst.db.generated.Tables.MSG_CONNECTIONS;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.DB;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.DS;
import static org.assertj.core.api.Assertions.assertThat;

/// A job a function creates through a PAUSED connection is held, end to end (Go
/// `scheduler/poller_paused_connection_pg_test.go` with the job made by the control route, F24):
/// the route creates it, the scheduler's real poller never publishes it while the connection is
/// paused (it stays `PENDING`, no attempt, nothing failed), and publishes it once the connection
/// is active again.
class FunctionDispatchPausedConnectionTest {

    private static final SchedulerConfig CONFIG = SchedulerConfig.DEFAULTS.withBufferCapacity(5000).withBatchSize(5000);
    private static TestHttp control;

    @BeforeAll
    static void start() {
        control = FunctionDispatchFixture.http(PayloadService.none(), true);
    }

    @AfterAll
    static void stop() {
        control.close();
    }

    /// One claim by a fresh poller (a fresh paused-connection cache, so a status change is seen),
    /// settled; returns what it published.
    private static List<String> pollOnce() {
        FakeDispatchPublisher publisher = FakeDispatchPublisher.succeeding();
        var poller = new PendingJobPoller(DS, new DispatchJobRepository(DS), new DispatchJobLifecycle(DS),
                new PausedConnectionCache(DS), new PoolCodeResolver(DS), publisher,
                HmacTokenVerifier.fromAppKey("function-dispatch-paused"), "http://localhost:18080/api/dispatch/process",
                () -> true, CONFIG);
        try {
            poller.pollOnce();
            assertThat(poller.awaitIdle(Duration.ofSeconds(15))).as("the lanes went idle").isTrue();
            return publisher.batches().stream().flatMap(List::stream).map(PublishedMessage::jobId).toList();
        } finally {
            poller.close();
        }
    }

    /// Mutants: the route refuses a paused connection; the job is created without its connection
    /// (so the claim cannot see it is paused).
    @Test
    void aPausedConnectionHoldsTheFunctionsJobUntilItIsActiveAgain() {
        var f = FunctionDispatchFixture.create();
        DB.update(MSG_CONNECTIONS).set(MSG_CONNECTIONS.STATUS, "PAUSED").where(MSG_CONNECTIONS.ID.eq(f.connection.id())).execute();
        var active = FunctionDispatchFixture.create();

        DispatchJob held = FunctionDispatchFixture.created(f.req().post(control));
        DispatchJob flowing = FunctionDispatchFixture.created(active.req().post(control));

        List<String> published = pollOnce();
        assertThat(published).as("the active connection's job flows").contains(flowing.id());
        assertThat(published).as("the paused connection's job is not published").doesNotContain(held.id());
        DispatchJob afterHold = FunctionDispatchFixture.job(held.id());
        assertThat(afterHold.status()).as("held, not failed").isEqualTo(DispatchJobStatus.PENDING);
        assertThat(afterHold.attemptCount()).isZero();
        assertThat(afterHold.lastError()).isNull();
        assertThat(FunctionDispatchFixture.job(flowing.id()).status()).isEqualTo(DispatchJobStatus.QUEUED);

        DB.update(MSG_CONNECTIONS).set(MSG_CONNECTIONS.STATUS, "ACTIVE").where(MSG_CONNECTIONS.ID.eq(f.connection.id())).execute();
        assertThat(pollOnce()).as("reactivated, the held job is released").contains(held.id());
        assertThat(FunctionDispatchFixture.job(held.id()).status()).isEqualTo(DispatchJobStatus.QUEUED);
    }
}
