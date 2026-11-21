package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.db.generated.tables.records.MsgDispatchJobsRecord;
import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle.Transition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// [DispatchJobLifecycle#reclaimStaleDelivery] (dispatchjob spec §2.4, "The stale-claim
/// takeover"): `PROCESSING` → `PROCESSING` only when the claim is older than the cutoff, a fresh
/// claim time, and exactly one winner of a race. [DispatchJobLifecycleTest] pins its statuses in
/// the lifecycle table (refused from every status but `PROCESSING`); this pins the guard, the
/// columns it writes and the compare-and-set.
class DispatchJobReclaimStaleDeliveryTest {

    private static final DispatchJobLifecycle LIFECYCLE = new DispatchJobLifecycle(DS);

    /// A `PROCESSING` job whose claim columns are `lastAttemptAgo` / `updatedAgo` seconds old
    /// (`null` = the column is NULL).
    private static String processing(Integer lastAttemptAgo, int updatedAgo) {
        Instant now = Instant.now();
        String id = seedWriteRow(Seed.of(code("reclaim")).withStatus("PROCESSING")
                .withUpdatedAt(now.minusSeconds(updatedAgo)));
        DB.update(MSG_DISPATCH_JOBS)
                .set(MSG_DISPATCH_JOBS.LAST_ATTEMPT_AT,
                        lastAttemptAgo == null ? null : now.minusSeconds(lastAttemptAgo).atOffset(ZoneOffset.UTC))
                .set(MSG_DISPATCH_JOBS.ATTEMPT_COUNT, 2)
                .set(MSG_DISPATCH_JOBS.LAST_ERROR, "http 500")
                .where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        return id;
    }

    private static MsgDispatchJobsRecord row(String id) {
        return DB.fetchOne(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.ID.eq(id));
    }

    private static Instant createdAt(String id) {
        return row(id).getCreatedAt().toInstant();
    }

    /// The guard, rule by rule: the claim time is `last_attempt_at`, or `updated_at` when there is
    /// none, and it must be strictly before the cutoff (60 s ago here). Mutants: compare
    /// `updated_at` only (rows 5 and 6 flip), `last_attempt_at` only (row 3 flips: NULL is never
    /// before anything), `<=` (row 7 flips), no claim-time guard at all (rows 2, 4, 6, 7 flip).
    @ParameterizedTest(name = "{0}")
    @CsvSource(nullValues = "null", value = {
            "1 both stale,                          600,  600, true",
            "2 both inside the cutoff,              10,   10,  false",
            "3 no attempt time; updated_at stale,   null, 600, true",
            "4 no attempt time; updated_at fresh,   null, 10,  false",
            "5 the attempt time decides (stale),    600,  10,  true",
            "6 the attempt time decides (fresh),    10,   600, false",
            "7 exactly at the cutoff is not before, 60,   600, false"})
    void takesTheClaimOverOnlyWhenItIsStrictlyOlderThanTheCutoff(String rule, Integer lastAttemptAgo, int updatedAgo,
                                                                 boolean wins) {
        String id = processing(lastAttemptAgo, updatedAgo);
        MsgDispatchJobsRecord before = row(id);
        // Row 7: the cutoff is the stored claim time itself, to the microsecond.
        Instant cutoff = rule.startsWith("7") ? before.getLastAttemptAt().toInstant()
                : Instant.now().minusSeconds(60);
        long refusedBefore = DispatchJobLifecycle.refused(Transition.RECLAIM_STALE_DELIVERY);

        boolean took = LIFECYCLE.reclaimStaleDelivery(id, createdAt(id), cutoff);

        assertThat(took).as(rule).isEqualTo(wins);
        if (wins) {
            assertThat(row(id).getStatus()).isEqualTo("PROCESSING");
        } else {
            assertThat(row(id).intoMap()).as("%s: refused, the row untouched", rule).isEqualTo(before.intoMap());
            assertThat(DispatchJobLifecycle.refused(Transition.RECLAIM_STALE_DELIVERY))
                    .as("%s: the refusal counted", rule).isEqualTo(refusedBefore + 1);
        }
    }

    /// The winner restamps the claim: `last_attempt_at` and `updated_at` both now, and nothing
    /// else written (no attempt counted, the last error and schedule left). Mutants: stamp no
    /// `last_attempt_at` (the claim time stays old, so a second takeover would win at once).
    @Test
    void theWinnerStampsAFreshClaimTimeAndNothingElse() {
        String id = processing(600, 600);
        Map<String, Object> before = new HashMap<>(row(id).intoMap());
        Instant callStarted = Instant.now().truncatedTo(ChronoUnit.MICROS);

        assertThat(LIFECYCLE.reclaimStaleDelivery(id, createdAt(id), Instant.now().minusSeconds(60))).isTrue();

        MsgDispatchJobsRecord after = row(id);
        Instant callEnded = Instant.now();
        assertThat(after.getLastAttemptAt().toInstant()).as("the claim time is now")
                .isBetween(callStarted, callEnded);
        assertThat(after.getUpdatedAt()).isEqualTo(after.getLastAttemptAt());
        Map<String, Object> rest = new HashMap<>(after.intoMap());
        for (Map<String, Object> m : List.of(before, rest)) {
            m.remove("last_attempt_at");
            m.remove("updated_at");
        }
        assertThat(rest).as("every other column as it was").isEqualTo(before);

        assertThat(LIFECYCLE.reclaimStaleDelivery(id, createdAt(id), Instant.now().minusSeconds(60)))
                .as("the fresh claim is inside the next caller's cutoff").isFalse();
    }

    /// Two copies past the lease, at once, on each of many jobs: exactly one takes each claim
    /// over. The loser's UPDATE waits on the winner's row lock, then re-reads the claim time the
    /// winner wrote. Mutant: drop the claim-time guard and both win every race.
    @Test
    void ofTwoConcurrentCallersExactlyOneWins() throws Exception {
        int jobs = 20;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < jobs; i++) ids.add(processing(600, 600));
        Instant cutoff = Instant.now().minusSeconds(60);

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String id : ids) {
                Instant at = createdAt(id);
                var start = new CyclicBarrier(2);
                List<Future<Boolean>> both = List.of(
                        threads.submit(() -> {
                            start.await();
                            return LIFECYCLE.reclaimStaleDelivery(id, at, cutoff);
                        }),
                        threads.submit(() -> {
                            start.await();
                            return LIFECYCLE.reclaimStaleDelivery(id, at, cutoff);
                        }));
                int winners = 0;
                for (Future<Boolean> f : both) {
                    if (f.get(30, TimeUnit.SECONDS)) winners++;
                }
                assertThat(winners).as("job %s: exactly one caller took the claim over", id).isOne();
                OffsetDateTime claimed = row(id).getLastAttemptAt();
                assertThat(claimed.toInstant()).as("job %s: claimed afresh", id).isAfter(cutoff);
            }
        }
    }
}
