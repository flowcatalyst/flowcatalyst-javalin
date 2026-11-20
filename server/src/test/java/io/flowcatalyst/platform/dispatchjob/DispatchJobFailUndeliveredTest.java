package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.db.generated.tables.records.MsgDispatchJobsRecord;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle.Transition;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// [DispatchJobLifecycle#failUndelivered] (payload-store spec, "Delivery": a payload that
/// is gone): the terminal failure with no attempt. [DispatchJobLifecycleTest] pins its
/// statuses in the lifecycle table; this pins the columns it writes and leaves, and its
/// answer.
class DispatchJobFailUndeliveredTest {

    private static final DispatchJobLifecycle LIFECYCLE = new DispatchJobLifecycle(DS);
    private static final String REASON = "PAYLOAD_MISSING: the payload could not be read from the payload store (x); not retried";

    private static String seed(String status) {
        Instant scheduled = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MICROS);
        String id = seedWriteRow(Seed.of(code("fundel")).withStatus(status).withScheduledFor(scheduled)
                .withUpdatedAt(Instant.now().minusSeconds(3600)));
        DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.ATTEMPT_COUNT, 2)
                .set(MSG_DISPATCH_JOBS.LAST_ATTEMPT_AT, scheduled.atOffset(ZoneOffset.UTC))
                .where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        return id;
    }

    private static MsgDispatchJobsRecord row(String id) {
        return DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "QUEUED", "PROCESSING", "IN_PROGRESS"})
    void fromALiveStatusItFailsTheJobWithoutCountingAnAttempt(String status) {
        String id = seed(status);
        MsgDispatchJobsRecord before = row(id);

        boolean moved = LIFECYCLE.failUndelivered(id, before.getCreatedAt().toInstant(), REASON);

        MsgDispatchJobsRecord after = row(id);
        assertThat(moved).isTrue();
        assertThat(after.getStatus()).isEqualTo("FAILED");
        assertThat(after.getLastError()).isEqualTo(REASON);
        assertThat(after.getCompletedAt()).as("settled now").isNotNull()
                .isAfter(before.getUpdatedAt());
        assertThat(after.getUpdatedAt()).isEqualTo(after.getCompletedAt());
        assertThat(after.getAttemptCount()).as("no attempt counted").isEqualTo(2);
        assertThat(after.getLastAttemptAt()).isEqualTo(before.getLastAttemptAt());
        assertThat(after.getScheduledFor()).as("no retry scheduled").isEqualTo(before.getScheduledFor());
        assertThat(after.getDurationMillis()).isEqualTo(before.getDurationMillis());
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "FAILED", "ERROR", "CANCELLED", "EXPIRED"})
    void fromASettledStatusItIsRefusedAndTouchesNothing(String status) {
        String id = seed(status);
        Map<String, Object> before = row(id).intoMap();
        long refusedBefore = DispatchJobLifecycle.refused(Transition.FAIL_UNDELIVERED);

        boolean moved = LIFECYCLE.failUndelivered(id, row(id).getCreatedAt().toInstant(), REASON);

        assertThat(moved).isFalse();
        assertThat(row(id).intoMap()).isEqualTo(before);
        assertThat(DispatchJobLifecycle.refused(Transition.FAIL_UNDELIVERED)).isEqualTo(refusedBefore + 1);
    }
}
