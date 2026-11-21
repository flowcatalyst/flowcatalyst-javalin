package io.flowcatalyst.platform.ingestion;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// The two background loops (`docs/spec/ingestion.md` §15.3; Go `RunRetention`,
/// `RunUnheldGauge`): the sweep runs after its delay by the loop's clock, the
/// count runs at once, and closing stops both. The periods themselves are
/// [IngestionRetention]'s and are tested there with the injected clock; this
/// only waits for the loop to have run once.
class IngestionHousekeepingTest {

    @Test
    void theLoopsRunAndStop() throws Exception {
        String id = "ing_hk" + unique();
        // Past the trace retention by the loop's clock (a settable one, a week and a minute on), new by the wall clock.
        Instant now = Instant.now();
        var clock = new IngestionTestKit.SettableClock(now.plus(Duration.ofDays(7)).plusSeconds(60));
        IngestionTestKit.REPO.traces().insert(List.of(new IngestionTrace.LogRecord("itr_hk" + unique() + "abcdefghij", id, 1, "w", "c", "rt",
                "poll", "info", "m", null, now, now)));
        var retention = new IngestionRetention(IngestionTestKit.REPO, IngestionRetention.Settings.defaults());
        var unheld = new IngestionUnheld(IngestionTestKit.REPO, IngestionTestKit.CONFIGS);
        IngestionMetrics.setUnheld(-1);
        var hk = IngestionHousekeeping.start(retention, unheld, IngestionRuntime.DEFAULT_LEASE, clock, Duration.ofMillis(50),
                Duration.ofHours(1), Duration.ofHours(1));
        try {
            Instant deadline = Instant.now().plusSeconds(20);
            while ((count("SELECT count(*) FROM ing_trace_log WHERE ingestion_id = ?", id) > 0 || IngestionMetrics.unheld() < 0)
                    && Instant.now().isBefore(deadline)) {
                Thread.sleep(20);
            }
            assertThat(count("SELECT count(*) FROM ing_trace_log WHERE ingestion_id = ?", id)).as("swept by the loop's clock").isZero();
            assertThat(IngestionMetrics.unheld()).as("counted at once").isGreaterThanOrEqualTo(0);
        } finally {
            hk.close();
        }
        // Stopped: a row the next sweep would take stays.
        IngestionTestKit.REPO.traces().insert(List.of(new IngestionTrace.LogRecord("itr_hk" + unique() + "abcdefghij", id, 1, "w", "c", "rt",
                "poll", "info", "m", null, now, now)));
        Thread.sleep(200);
        assertThat(count("SELECT count(*) FROM ing_trace_log WHERE ingestion_id = ?", id)).isEqualTo(1);
        sql("DELETE FROM ing_trace_log WHERE ingestion_id = ?", id);
    }
}
