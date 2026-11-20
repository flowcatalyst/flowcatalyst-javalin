package io.flowcatalyst.server;

import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadItem;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// The metrics listener's `/ready` and the payload store (Go hand-off section 13,
/// `TestReadyReportsThePayloadStore`): absent in a process without the platform API, the
/// store's status once it is reported, and readiness never failed by the store.
class MetricsReadyTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private Metrics.Running metrics;

    @BeforeEach
    void start() {
        metrics = new Metrics(Env.load(Map.of("FC_METRICS_PORT", "0")), new PrometheusRegistry()).start();
    }

    @AfterEach
    void stop() {
        metrics.stop();
    }

    private HttpResponse<String> ready() throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + metrics.port() + "/ready")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aProcessWithoutThePlatformApiHasNoPayloadStore() throws Exception {
        var r = ready();
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).doesNotContain("payload_store").contains("\"status\":\"ready\"");
    }

    /// A store whose writes fail is DEGRADED, and the process is still ready.
    @Test
    void aFailingStoreIsReportedAndTheProcessStaysReady() throws Exception {
        var failing = PayloadFixtures.failing().service();
        byte[] large = new byte[9000];
        Arrays.fill(large, (byte) 'a');
        failing.prepare(List.of(new PayloadItem("clt_A", Instant.parse("2026-11-20T10:00:00Z"), large)));
        metrics.reportPayloadStore(() -> failing.health().status().name());

        var r = ready();
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"outbox\":false,\"payload_store\":\"DEGRADED\",\"platform\":",
                "\"status\":\"ready\"");
    }

    /// Even a report that throws never turns readiness into an error: the field is left out.
    @Test
    void aReportThatThrowsIsLeftOut() throws Exception {
        metrics.reportPayloadStore(() -> {
            throw new IllegalStateException("broken");
        });
        var r = ready();
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).doesNotContain("payload_store").contains("\"status\":\"ready\"");
    }
}
