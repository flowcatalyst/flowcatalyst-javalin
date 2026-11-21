package io.flowcatalyst.server;

import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.database.Pools;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.testpg.TestPg;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// `FC_INGESTION_ENABLED` through the REAL composed platform
/// (`docs/spec/ingestion.md` §8.13): off (the default) an ingestion route
/// answers 404 as an unknown route and `features.ingestion` is false; on, the
/// routes answer (behind the bearer check and their permission) and
/// `features.ingestion` is true.
class IngestionSwitchIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private record Answers(int ingestions, int ingestionsWithView, int sourceKinds, boolean feature) {
    }

    private static Answers answersWith(Map<String, String> extra) throws Exception {
        Map<String, String> vars = new HashMap<>(Map.of("FC_API_PORT", "0", "FC_METRICS_PORT", "0",
                "FC_PLATFORM_ENABLED", "true", "FC_AUTH_ALLOW_TEST_HEADERS", "true"));
        vars.putAll(extra);
        var server = new Server(Env.load(vars), new Server.Mode.Platform(Pools.ofSingle(TestPg.dataSource())), Server.Spa.none(),
                new PrometheusRegistry());
        var running = server.start();
        try {
            int port = running.apiPort();
            int none = get(port, "/api/ingestions", "").statusCode();
            int view = get(port, "/api/ingestions", "platform:ingestion:ingestion:view").statusCode();
            int kinds = get(port, "/api/ingestion-source-kinds", "platform:ingestion:ingestion:view").statusCode();
            boolean feature = Json.MAPPER.readTree(get(port, "/api/config/platform", null).body())
                    .path("features").path("ingestion").asBoolean();
            return new Answers(none, view, kinds, feature);
        } finally {
            running.stop();
        }
    }

    /// `perms` null: no authentication headers at all.
    private static HttpResponse<String> get(int port, String path, String perms) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (perms != null) {
            b.header(Authenticator.TEST_PRINCIPAL, "prn_switch0000001").header(Authenticator.TEST_SCOPE, "ANCHOR");
            if (!perms.isEmpty()) b.header(Authenticator.TEST_PERMISSIONS, perms);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void offTheRoutesAreUnknown() throws Exception {
        var off = answersWith(Map.of());
        assertThat(off.ingestions()).isEqualTo(404);
        assertThat(off.ingestionsWithView()).isEqualTo(404);
        assertThat(off.sourceKinds()).isEqualTo(404);
        assertThat(off.feature()).isFalse();
    }

    @Test
    void onTheRoutesAnswerBehindTheirPermission() throws Exception {
        var on = answersWith(Map.of("FC_INGESTION_ENABLED", "true"));
        assertThat(on.ingestions()).as("an anchor holding no permission").isEqualTo(403);
        assertThat(on.ingestionsWithView()).isEqualTo(200);
        assertThat(on.sourceKinds()).isEqualTo(200);
        assertThat(on.feature()).isTrue();
    }
}
