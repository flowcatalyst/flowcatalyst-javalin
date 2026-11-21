package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.server.EnvReader;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The runtime API's pure rules and settings (`docs/spec/ingestion.md` §12):
/// Go `runtime_test.go` `TestSupportedContract`, `fairshare_test.go`
/// `TestFairShare`, `hardening_test.go` `TestStripNUL`, and
/// `internal/server/envcfg_test.go` `TestCheckIngestionLease`; the vectors
/// (`IngestionRuntimeGoVectorsTest`) hold the same rules to Go's answers
/// over a wider corpus.
class IngestionRuntimeTest {

    @Test
    void supportedContract() {
        assertThat(IngestionRuntime.supportedContract(IngestionRuntime.CONTRACT_VERSION)).as("the current version").isTrue();
        assertThat(IngestionRuntime.supportedContract(IngestionRuntime.CONTRACT_VERSION - 1)).as("the one before it (N-1)").isTrue();
        assertThat(IngestionRuntime.supportedContract(IngestionRuntime.CONTRACT_VERSION - 2)).as("two back").isFalse();
        assertThat(IngestionRuntime.supportedContract(IngestionRuntime.CONTRACT_VERSION + 1)).as("a newer runtime").isFalse();
        assertThat(IngestionRuntime.supportedContract(0)).isFalse();
        assertThat(IngestionRuntime.MIN_CONTRACT_VERSION).isEqualTo(IngestionRuntime.CONTRACT_VERSION - 1);
    }

    @Test
    void fairShare() {
        int[][] cases = {{0, 1, 0}, {1, 1, 1}, {7, 1, 7}, {7, 2, 4}, {8, 2, 4}, {1, 3, 1}, {3, 3, 1}, {4, 3, 2}, {10, 4, 3},
                {5, 0, 5}}; // no live runtime counted (cannot happen: the asker is one) is treated as one
        for (int[] c : cases) {
            assertThat(IngestionRuntime.fairShare(c[0], c[1])).as("FairShare(%d, %d)", c[0], c[1]).isEqualTo(c[2]);
        }
    }

    @Test
    void stripNul() {
        assertThat(IngestionRuntime.stripNul("a\0b")).isEqualTo("ab");
        assertThat(IngestionRuntime.stripNul("plain")).isEqualTo("plain");
        assertThat(IngestionRuntime.stripNul("x\0y")).isEqualTo("xy");
        assertThat(IngestionRuntime.stripNul(null)).isNull();
    }

    @Test
    void liveness() {
        var now = java.time.Instant.parse("2030-01-01T12:00:00Z");
        Duration lease = Duration.ofMinutes(3);
        assertThat(IngestionRuntime.liveAt(now.minusSeconds(179), null, now, lease)).as("within a lease").isTrue();
        assertThat(IngestionRuntime.liveAt(now.minusSeconds(180), null, now, lease)).as("a lease ago exactly is gone").isFalse();
        assertThat(IngestionRuntime.liveAt(now.minusSeconds(10), now.minusSeconds(5), now, lease)).as("left after its poll").isFalse();
        assertThat(IngestionRuntime.liveAt(now.minusSeconds(10), now.minusSeconds(10), now, lease)).as("left at its poll").isFalse();
        assertThat(IngestionRuntime.liveAt(now.minusSeconds(10), now.minusSeconds(20), now, lease)).as("polled again since").isTrue();
    }

    @Test
    void aTimeFromTheFutureIsRecordedAsNow() {
        var now = java.time.Instant.parse("2030-01-01T12:00:00Z");
        assertThat(IngestionRuntime.clampFuture(now.plusSeconds(300), now)).as("at the skew").isEqualTo(now.plusSeconds(300));
        assertThat(IngestionRuntime.clampFuture(now.plusSeconds(301), now)).as("beyond it").isEqualTo(now);
        assertThat(IngestionRuntime.clampFuture(now.minusSeconds(3600), now)).as("the past stays").isEqualTo(now.minusSeconds(3600));
    }

    /// A lease below two minutes is a startup error naming the variable; unset,
    /// unparseable and not positive are the default, and two minutes is allowed.
    @Test
    void theLeaseSetting() {
        Object[][] cases = {{"", false, 180L}, {"abc", false, 180L}, {"0", false, 180L}, {"-5", false, 180L},
                {"120", false, 120L}, {"180", false, 180L}, {"300", false, 300L}, {"119", true, 0L}, {"60", true, 0L}};
        for (Object[] c : cases) {
            var env = new EnvReader(Map.of("FC_INGESTION_LEASE_SECONDS", (String) c[0]));
            if ((boolean) c[1]) {
                assertThatThrownBy(() -> IngestionRuntimeSettings.fromEnv(env)).as("%s", c[0])
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("FC_INGESTION_LEASE_SECONDS=" + c[0] + " is too short: a lease is at least 120 seconds "
                                + "(the runtime polls every minute and must stop a single-owner route before its lease ends)");
            } else {
                assertThat(IngestionRuntimeSettings.fromEnv(env).lease()).as("%s", c[0]).isEqualTo(Duration.ofSeconds((long) c[2]));
            }
        }
        assertThat(IngestionRuntimeSettings.fromEnv(new EnvReader(Map.of())).lease()).isEqualTo(Duration.ofMinutes(3));
    }

    /// The placement windows are Go durations, the default when unset,
    /// unparseable or not positive; the report's body limit a positive count of
    /// bytes, else 4 MiB.
    @Test
    void theOtherSettings() {
        var d = IngestionRuntimeSettings.fromEnv(new EnvReader(Map.of()));
        assertThat(d).isEqualTo(IngestionRuntimeSettings.defaults());
        assertThat(d.unhealthyCooldown()).isEqualTo(Duration.ofMinutes(10));
        assertThat(d.recentWindow()).isEqualTo(Duration.ofMinutes(10));
        assertThat(d.reportMaxBytes()).isEqualTo(4L << 20);
        assertThat(d.jobsMaxBytes()).isEqualTo(10L << 20);

        Map<String, String> env = new HashMap<>();
        env.put("FC_INGESTION_UNHEALTHY_COOLDOWN", "2m30s");
        env.put("FC_INGESTION_RECENT_WINDOW", "1h");
        env.put("FC_INGESTION_REPORT_MAX_BYTES", "99999999");
        env.put("FC_INGESTION_JOBS_MAX_BYTES", "1048576");
        var set = IngestionRuntimeSettings.fromEnv(new EnvReader(env));
        assertThat(set.unhealthyCooldown()).isEqualTo(Duration.ofSeconds(150));
        assertThat(set.recentWindow()).isEqualTo(Duration.ofHours(1));
        assertThat(set.reportMaxBytes()).isEqualTo(99_999_999L);
        assertThat(set.jobsMaxBytes()).isEqualTo(1_048_576L);

        for (String bad : new String[]{"10", "-1m", "0s", "ten minutes"}) {
            var s = IngestionRuntimeSettings.fromEnv(new EnvReader(Map.of("FC_INGESTION_UNHEALTHY_COOLDOWN", bad,
                    "FC_INGESTION_RECENT_WINDOW", bad, "FC_INGESTION_REPORT_MAX_BYTES", "-3", "FC_INGESTION_JOBS_MAX_BYTES", "0")));
            assertThat(s.unhealthyCooldown()).as(bad).isEqualTo(Duration.ofMinutes(10));
            assertThat(s.recentWindow()).as(bad).isEqualTo(Duration.ofMinutes(10));
            assertThat(s.reportMaxBytes()).isEqualTo(4L << 20);
            assertThat(s.jobsMaxBytes()).isEqualTo(10L << 20);
        }
    }
}
