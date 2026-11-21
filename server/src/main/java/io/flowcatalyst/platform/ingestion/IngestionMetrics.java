package io.flowcatalyst.platform.ingestion;

import io.prometheus.metrics.model.registry.MultiCollector;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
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
///
/// Labels are the outcome only: which ingestion, secret and runtime is in the
/// security log line each fetch writes (`security.ingestion_secret_fetch`),
/// never in a label. Every outcome is exposed from the start at 0 (Go
/// pre-creates them). Go's `fc_ingestion_unheld` gauge is slice 7's.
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

    static {
        for (SecretFetchOutcome o : SecretFetchOutcome.values()) FETCHES.put(o, new LongAdder());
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
            return MetricSnapshots.builder().metricSnapshot(fetches.build()).build();
        };
    }
}
