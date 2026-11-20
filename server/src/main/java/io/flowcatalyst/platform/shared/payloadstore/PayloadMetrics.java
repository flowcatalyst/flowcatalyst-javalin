package io.flowcatalyst.platform.shared.payloadstore;

import io.prometheus.metrics.model.registry.MultiCollector;
import io.prometheus.metrics.model.snapshots.ClassicHistogramBuckets;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.HistogramSnapshot;
import io.prometheus.metrics.model.snapshots.Labels;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;
import io.prometheus.metrics.model.snapshots.UnknownSnapshot;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/// The payload store's Prometheus series, the names and labels of the Go platform (Go
/// hand-off section 13), registered on the shared registry through [#collector()]:
///
/// | Series | What |
/// |---|---|
/// | `fc_payload_offloaded_total` | payloads written to the store |
/// | `fc_payload_offloaded_bytes{form="raw"\|"stored"}` | their bytes, as sent and as stored (untyped: see [#untyped]) |
/// | `fc_payload_store_put_seconds` | segment writes (histogram) |
/// | `fc_payload_store_get_seconds` | range reads (histogram) |
/// | `fc_payload_store_errors_total{operation="put"\|"get"}` | store failures; a missing object is not one |
/// | `fc_payload_inline_fallback_total` | payloads kept in the database because the store could not be written |
/// | `fc_payload_cache_hits_total` | resolutions served by the cache |
/// | `fc_payload_missing_total` | payloads that could not be produced |
///
/// Labels never carry a key, an id or a payload. One instance per [PayloadService].
public final class PayloadMetrics {

    /// Prometheus's default buckets, as Go's `prometheus.DefBuckets`.
    static final double[] SECONDS_BUCKETS = {0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10};

    final LongAdder offloaded = new LongAdder();
    final LongAdder offloadedRawBytes = new LongAdder();
    final LongAdder offloadedStoredBytes = new LongAdder();
    final LongAdder putErrors = new LongAdder();
    final LongAdder getErrors = new LongAdder();
    final LongAdder inlineFallback = new LongAdder();
    final LongAdder cacheHits = new LongAdder();
    final LongAdder missing = new LongAdder();
    final Timing put = new Timing();
    final Timing get = new Timing();

    /// A histogram of durations over [#SECONDS_BUCKETS] (each bucket counted on its own;
    /// the snapshot makes them cumulative).
    static final class Timing {
        private final AtomicLongArray buckets = new AtomicLongArray(SECONDS_BUCKETS.length + 1);
        private final DoubleAdder sum = new DoubleAdder();

        void observe(double seconds) {
            int i = 0;
            while (i < SECONDS_BUCKETS.length && seconds > SECONDS_BUCKETS[i]) {
                i++;
            }
            buckets.incrementAndGet(i);
            sum.add(seconds);
        }

        long count() {
            long n = 0;
            for (int i = 0; i < buckets.length(); i++) {
                n += buckets.get(i);
            }
            return n;
        }

        HistogramSnapshot.HistogramDataPointSnapshot snapshot() {
            double[] bounds = new double[SECONDS_BUCKETS.length + 1];
            System.arraycopy(SECONDS_BUCKETS, 0, bounds, 0, SECONDS_BUCKETS.length);
            bounds[SECONDS_BUCKETS.length] = Double.POSITIVE_INFINITY;
            long[] counts = new long[bounds.length];
            for (int i = 0; i < counts.length; i++) {
                counts[i] = buckets.get(i);
            }
            return HistogramSnapshot.HistogramDataPointSnapshot.builder()
                    .classicHistogramBuckets(ClassicHistogramBuckets.of(bounds, counts))
                    .sum(sum.sum())
                    .build();
        }
    }

    public MultiCollector collector() {
        return () -> MetricSnapshots.builder()
                .metricSnapshot(counter("fc_payload_offloaded_total", "Payloads written to the payload store.", offloaded))
                .metricSnapshot(UnknownSnapshot.builder().name("fc_payload_offloaded_bytes")
                        .help("Bytes of the payloads written to the payload store: raw (as sent) and stored (compressed).")
                        .dataPoint(untyped(Labels.of("form", "raw"), offloadedRawBytes))
                        .dataPoint(untyped(Labels.of("form", "stored"), offloadedStoredBytes))
                        .build())
                .metricSnapshot(HistogramSnapshot.builder().name("fc_payload_store_put_seconds")
                        .help("Time to write one segment to the payload store.")
                        .dataPoint(put.snapshot()).build())
                .metricSnapshot(HistogramSnapshot.builder().name("fc_payload_store_get_seconds")
                        .help("Time to read one payload's range from the payload store.")
                        .dataPoint(get.snapshot()).build())
                .metricSnapshot(CounterSnapshot.builder().name("fc_payload_store_errors_total")
                        .help("Payload store operations that failed, by operation (put, get). A missing object is counted in fc_payload_missing_total instead.")
                        .dataPoint(point(Labels.of("operation", "put"), putErrors))
                        .dataPoint(point(Labels.of("operation", "get"), getErrors))
                        .build())
                .metricSnapshot(counter("fc_payload_inline_fallback_total",
                        "Payloads over the offload threshold kept in the database because the payload store could not be written.",
                        inlineFallback))
                .metricSnapshot(counter("fc_payload_cache_hits_total",
                        "Offloaded payloads resolved from the in-process cache.", cacheHits))
                .metricSnapshot(counter("fc_payload_missing_total",
                        "Stored payloads that could not be produced: row or object gone, or the bytes did not match the reference.",
                        missing))
                .build();
    }

    /// Go's `fc_payload_offloaded_bytes` is a counter whose name does not end in `_total`;
    /// this client appends `_total` to every counter it exposes, so the series is exposed
    /// untyped to keep Go's exact name (a `rate()` over it reads the same).
    private static UnknownSnapshot.UnknownDataPointSnapshot untyped(Labels labels, LongAdder value) {
        return UnknownSnapshot.UnknownDataPointSnapshot.builder().labels(labels).value(value.sum()).build();
    }

    private static CounterSnapshot counter(String name, String help, LongAdder value) {
        return CounterSnapshot.builder().name(name).help(help).dataPoint(point(Labels.EMPTY, value)).build();
    }

    private static CounterSnapshot.CounterDataPointSnapshot point(Labels labels, LongAdder value) {
        return CounterSnapshot.CounterDataPointSnapshot.builder().labels(labels).value(value.sum()).build();
    }
}
