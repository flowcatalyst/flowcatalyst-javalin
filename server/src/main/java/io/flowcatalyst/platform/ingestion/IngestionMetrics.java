package io.flowcatalyst.platform.ingestion;

import io.prometheus.metrics.model.registry.MultiCollector;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import io.prometheus.metrics.model.snapshots.Labels;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/// The ingestion feature's Prometheus series (Go `secretfetch.go`'s
/// `MetricsRegistry`), on the shared registry through [#collector()]:
///
/// | Series | What |
/// |---|---|
/// | `fc_ingestion_secret_fetch_total{outcome}` | runtime fetches of bound secrets: `success`, `refused`, `error` |
/// | `fc_ingestion_unheld` | live polled ingestions no runtime has held for a lease and two minutes ([IngestionUnheld#count], every minute) |
///
/// Labels are the outcome only: which ingestion, secret and runtime is in the
/// security log line each fetch writes (`security.ingestion_secret_fetch`),
/// never in a label. Every outcome is exposed from the start at 0 (Go
/// pre-creates them); the gauge is 0 until the first count.
public final class IngestionMetrics {

    /// The outcome of a runtime's secret fetch.
    public enum SecretFetchOutcome {
        /// The value was answered.
        SUCCESS("success"),
        /// The fetch was refused: the caller was answered a 4xx.
        REFUSED("refused"),
        /// The platform failed (or the secret store could not be reached): a 5xx.
        ERROR("error");

        private final String label;

        SecretFetchOutcome(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private static final Map<SecretFetchOutcome, LongAdder> FETCHES = new EnumMap<>(SecretFetchOutcome.class);

    private static final java.util.concurrent.atomic.AtomicLong UNHELD = new java.util.concurrent.atomic.AtomicLong();

    static {
        for (SecretFetchOutcome o : SecretFetchOutcome.values()) FETCHES.put(o, new LongAdder());
    }

    /// Sets `fc_ingestion_unheld` (Go `unheldGauge.Set`).
    static void setUnheld(long n) {
        UNHELD.set(n);
    }

    /// The value `fc_ingestion_unheld` holds now.
    public static long unheld() {
        return UNHELD.get();
    }

    private IngestionMetrics() {
    }

    /// Counts one runtime secret fetch with `outcome` (Go `CountSecretFetch`).
    public static void countSecretFetch(SecretFetchOutcome outcome) {
        FETCHES.get(outcome).increment();
    }

    /// The fetches counted with `outcome` so far.
    public static long secretFetches(SecretFetchOutcome outcome) {
        return FETCHES.get(outcome).sum();
    }

    public static MultiCollector collector() {
        return () -> {
            var fetches = CounterSnapshot.builder().name("fc_ingestion_secret_fetch_total")
                    .help("Ingestion runtime fetches of the secrets an ingestion's live definition binds, by outcome (success, refused, error).");
            for (SecretFetchOutcome o : SecretFetchOutcome.values()) {
                fetches.dataPoint(CounterSnapshot.CounterDataPointSnapshot.builder()
                        .labels(Labels.of("outcome", o.label())).value(FETCHES.get(o).sum()).build());
            }
            var unheld = GaugeSnapshot.builder().name("fc_ingestion_unheld")
                    .help("Live polled (single-owner) ingestions no runtime has held for longer than one lease and two minutes: not running anywhere.")
                    .dataPoint(GaugeSnapshot.GaugeDataPointSnapshot.builder().value(UNHELD.get()).build());
            return MetricSnapshots.builder().metricSnapshot(fetches.build()).metricSnapshot(unheld.build()).build();
        };
    }
}
