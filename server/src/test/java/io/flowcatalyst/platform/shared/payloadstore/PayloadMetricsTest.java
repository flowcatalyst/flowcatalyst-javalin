package io.flowcatalyst.platform.shared.payloadstore;

import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// The payload series as a Prometheus scrape shows them: the Go platform's names and
/// labels (Go hand-off section 13), so one dashboard reads both.
class PayloadMetricsTest {

    private static String scrape(PayloadMetrics m) throws Exception {
        var registry = new PrometheusRegistry();
        registry.register(m.collector());
        var out = new ByteArrayOutputStream();
        PrometheusTextFormatWriter.create().write(out, registry.scrape());
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void theGoNamesAndLabelsAreExposed() throws Exception {
        String text = scrape(new PayloadMetrics());
        assertThat(text).contains(
                "fc_payload_offloaded_total 0",
                "fc_payload_offloaded_bytes{form=\"raw\"} 0",
                "fc_payload_offloaded_bytes{form=\"stored\"} 0",
                "fc_payload_store_put_seconds_bucket{le=\"0.005\"} 0",
                "fc_payload_store_put_seconds_count 0",
                "fc_payload_store_get_seconds_sum 0",
                "fc_payload_store_errors_total{operation=\"get\"} 0",
                "fc_payload_store_errors_total{operation=\"put\"} 0",
                "fc_payload_inline_fallback_total 0",
                "fc_payload_cache_hits_total 0",
                "fc_payload_missing_total 0");
        assertThat(text).as("Go's exact name, no _total appended").doesNotContain("fc_payload_offloaded_bytes_total");
    }

    @Test
    void anOffloadMovesTheSeries() throws Exception {
        var s = Payloads.service(PayloadConfig.defaults(), new MemoryObjectStore());
        s.prepare(List.of(new PayloadItem(null, Instant.parse("2026-10-03T08:00:00Z"), Payloads.payloadOf(9000, 1))));
        String text = scrape(s.metrics());
        assertThat(text).contains("fc_payload_offloaded_total 1", "fc_payload_offloaded_bytes{form=\"raw\"} 9000",
                "fc_payload_store_put_seconds_count 1");
    }
}
