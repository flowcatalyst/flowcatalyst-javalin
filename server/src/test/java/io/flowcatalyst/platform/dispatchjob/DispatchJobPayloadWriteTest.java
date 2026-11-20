package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle.NewJob;
import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures.Store;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;
import static org.assertj.core.api.Assertions.assertThat;

/// The creation of jobs in both shapes by the lifecycle (payload-store spec, "Writers"; Go
/// `dispatchjob/payload_write_pg_test.go`): [DispatchJobLifecycle#prepare] decides the shape
/// by the switch, and [DispatchJobLifecycle#insertKeyed] writes a job of the new shape and
/// its payload row in one statement, the row inserted only when the job's was.
class DispatchJobPayloadWriteTest {

    private static final DataSource DS = TestPg.dataSource();
    private static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    private static final AtomicLong MICROS = new AtomicLong();

    private static Instant unique() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).plusSeconds(7200)
                .plus(MICROS.incrementAndGet() * 11 + System.nanoTime() % 1000, ChronoUnit.MICROS);
    }

    private static DispatchJob job(String id, Instant createdAt, String payload) {
        return new DispatchJob(id, null, DispatchJobKind.EVENT, "pjw:billing:invoice:sync", null, null,
                "https://target.test/hook", Protocol.HTTP_WEBHOOK, payload, "application/json", false, null, null, null,
                null, null, null, null, DispatchMode.NEXT_ON_ERROR, 99, 30, null, 3, RetryStrategy.EXPONENTIAL,
                DispatchJobStatus.PENDING, 0, null, List.of(), null, null, null, createdAt, createdAt, null, null, null,
                null, null);
    }

    private static int payloadRowsAt(Instant at) {
        return DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.CREATED_AT.eq(at.atOffset(ZoneOffset.UTC)));
    }

    private static NewJob ok(Result<NewJob, Refusal> r) {
        return switch (r) {
            case Result.Ok<NewJob, Refusal>(NewJob j) -> j;
            case Result.Err<NewJob, Refusal>(Refusal why) -> throw new AssertionError("refused: " + why);
        };
    }

    @Test
    void aJobRowTheConflictDropsLeavesNoPayloadRow() {
        var lifecycle = new DispatchJobLifecycle(DS, PayloadFixtures.writes(true, Store.NONE).service());
        Instant at = unique();
        String id = Tsid.generate();
        NewJob first = ok(lifecycle.prepare(List.of(job(id, at, "{\"n\":1}"))).getFirst());
        NewJob again = ok(lifecycle.prepare(List.of(job(id, at, "{\"n\":2}"))).getFirst());
        assertThat(again.payload()).as("a payload row of its own, with another id").isNotEqualTo(first.payload());

        assertThat(lifecycle.insertKeyed(List.of(first), List.of())).isInstanceOf(Result.Ok.class);
        assertThat(lifecycle.insertKeyed(List.of(again), List.of())).isInstanceOf(Result.Ok.class);

        assertThat(DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id))).isEqualTo(1);
        String droppedRowId = ((NewJob.Payload.Row) again.payload()).row().id();
        assertThat(DB.fetchCount(MSG_PAYLOADS, MSG_PAYLOADS.ID.eq(droppedRowId)))
                .as("the dropped job's payload row was never inserted").isZero();
        assertThat(payloadRowsAt(at)).as("only the inserted job's payload row").isEqualTo(1);
        var row = DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id));
        assertThat(DB.fetchOne(MSG_PAYLOADS, MSG_PAYLOADS.ID.eq(row.getPayloadId())).getData()).isEqualTo("{\"n\":1}");
    }

    @Test
    void theSwitchDecidesTheShapeAndAJobWithNoPayloadKeepsTheLegacyOne() {
        var on = new DispatchJobLifecycle(DS, PayloadFixtures.writes(true, Store.NONE).service());
        var off = new DispatchJobLifecycle(DS, PayloadFixtures.writes(false, Store.NONE).service());
        Instant at = unique();
        var prepared = on.prepare(List.of(job(Tsid.generate(), at, "{}"), job(Tsid.generate(), at, null)));
        assertThat(ok(prepared.get(0)).payload()).isInstanceOf(NewJob.Payload.Row.class);
        assertThat(ok(prepared.get(1)).payload()).isEqualTo(NewJob.Payload.Column.INSTANCE);
        assertThat(ok(off.prepare(List.of(job(Tsid.generate(), at, "{}"))).getFirst()).payload())
                .isEqualTo(NewJob.Payload.Column.INSTANCE);
    }
}
