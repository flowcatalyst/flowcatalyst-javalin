package io.flowcatalyst.platform.shared.secretref;

import io.prometheus.metrics.model.registry.MultiCollector;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.Labels;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.LongAdder;

/// The resolver's Prometheus series, Go's names and labels, registered on the
/// shared registry through [#collector()]:
///
/// | Series | What |
/// |---|---|
/// | `fc_secret_reference_resolve_total{outcome}` | resolutions that returned a value: `hit` (the cache), `miss` (asked AWS), `stale` (served past its TTL after a failed refresh) |
/// | `fc_secret_reference_errors_total{code}` | resolutions that failed, by `SECRET_REFERENCE_*` code |
///
/// A fetch shared by concurrent callers counts once. Labels never carry a
/// reference or a value. Every outcome and the five resolve codes are
/// exposed from the start at 0 (Go pre-creates them); another code appears
/// when it first happens.
public final class SecretReferenceMetrics {

    /// The outcomes of a resolution that returned a value.
    enum Outcome {
        HIT("hit"), MISS("miss"), STALE("stale");

        final String label;

        Outcome(String label) {
            this.label = label;
        }
    }

    private final Map<Outcome, LongAdder> resolves = new ConcurrentHashMap<>();
    // Sorted by code so a scrape is stable.
    private final Map<String, LongAdder> errors = new ConcurrentSkipListMap<>();

    SecretReferenceMetrics() {
        for (Outcome o : Outcome.values()) {
            resolves.put(o, new LongAdder());
        }
        for (String code : new String[]{SecretReferenceError.NOT_FOUND, SecretReferenceError.DENIED,
                SecretReferenceError.KEY_MISSING, SecretReferenceError.UNAVAILABLE, SecretReferenceError.NOT_ALLOWED}) {
            errors.put(code, new LongAdder());
        }
    }

    void resolved(Outcome outcome) {
        resolves.get(outcome).increment();
    }

    void failed(String code) {
        errors.computeIfAbsent(code, c -> new LongAdder()).increment();
    }

    /// The count of `outcome` so far (tests).
    long resolvedCount(Outcome outcome) {
        return resolves.get(outcome).sum();
    }

    /// The count of failures with `code` so far (tests).
    long failedCount(String code) {
        LongAdder a = errors.get(code);
        return a == null ? 0 : a.sum();
    }

    public MultiCollector collector() {
        return () -> {
            var resolveTotal = CounterSnapshot.builder().name("fc_secret_reference_resolve_total")
                    .help("Secret reference resolutions that returned a value, by outcome (hit, miss, stale).");
            for (Outcome o : Outcome.values()) {
                resolveTotal.dataPoint(CounterSnapshot.CounterDataPointSnapshot.builder()
                        .labels(Labels.of("outcome", o.label)).value(resolves.get(o).sum()).build());
            }
            var errorTotal = CounterSnapshot.builder().name("fc_secret_reference_errors_total")
                    .help("Secret reference resolutions that failed, by SECRET_REFERENCE_* code.");
            errors.forEach((code, n) -> errorTotal.dataPoint(CounterSnapshot.CounterDataPointSnapshot.builder()
                    .labels(Labels.of("code", code)).value(n.sum()).build()));
            return MetricSnapshots.builder().metricSnapshot(resolveTotal.build()).metricSnapshot(errorTotal.build()).build();
        };
    }
}
