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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// `FC_INGESTION_ENABLED` through the REAL composed platform
/// (`docs/spec/ingestion.md` §8.13): off (the default) an ingestion route
/// answers 404 as an unknown route and `features.ingestion` is false; on, the
/// routes answer (behind the bearer check and their permission) and
/// `features.ingestion` is true.
class IngestionSwitchIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    private record Answers(int ingestions, int ingestionsWithView, int sourceKinds, boolean feature, boolean housekeeping) {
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
            return new Answers(none, view, kinds, feature, running.ingestionHousekeepingStarted());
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
        assertThat(off.housekeeping()).as("no retention sweep or unheld count while the switch is off").isFalse();
    }

    /// The runtime API is behind the same switch, and the composed server
    /// hands it and the live-runtime reads `FC_INGESTION_LEASE_SECONDS`: a
    /// poll's `leaseFor` is the configured lease, and a runtime seen three and a
    /// half minutes ago is live under a four-minute lease and not under the
    /// default three (`docs/spec/ingestion.md` §12.8).
    @Test
    void theRuntimeApiAndTheLeaseSetting() throws Exception {
        String kind = "switch-kind";
        io.flowcatalyst.platform.ingestion.IngestionTestKit.runtime("rt-switch", "[{\"kind\":\"" + kind + "\"}]", null,
                java.time.Instant.now().minusSeconds(210), null);
        try {
            for (var c : List.of(Map.entry("", "PT3M"), Map.entry("240", "PT4M"))) {
                Map<String, String> vars = new HashMap<>(Map.of("FC_API_PORT", "0", "FC_METRICS_PORT", "0",
                        "FC_PLATFORM_ENABLED", "true", "FC_AUTH_ALLOW_TEST_HEADERS", "true", "FC_INGESTION_ENABLED", "true"));
                if (!c.getKey().isEmpty()) vars.put("FC_INGESTION_LEASE_SECONDS", c.getKey());
                var running = new Server(Env.load(vars), new Server.Mode.Platform(Pools.ofSingle(TestPg.dataSource())), Server.Spa.none(),
                        new PrometheusRegistry()).start();
                try {
                    var poll = HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + running.apiPort() + "/api/ingestion-runtime/v1/poll"))
                            .header(Authenticator.TEST_PRINCIPAL, "prn_switchrt00001").header(Authenticator.TEST_SCOPE, "ANCHOR")
                            .header(Authenticator.TEST_PRINCIPAL_TYPE, "SERVICE")
                            .header(Authenticator.TEST_PERMISSIONS, "platform:ingestion:runtime:operate")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"runtimeId\":\"rt-switch-poll\",\"contractVersion\":2}")).build(),
                            HttpResponse.BodyHandlers.ofString());
                    assertThat(poll.statusCode()).as(poll.body()).isEqualTo(200);
                    assertThat(Json.MAPPER.readTree(poll.body()).get("leaseFor").asString()).isEqualTo(c.getValue());
                    io.flowcatalyst.platform.ingestion.IngestionTestKit.deleteRuntime("rt-switch-poll");
                    String kinds = get(running.apiPort(), "/api/ingestion-source-kinds", "platform:ingestion:ingestion:view").body();
                    assertThat(kinds.contains(kind)).as("lease %s", c.getValue()).isEqualTo(c.getKey().equals("240"));
                } finally {
                    running.stop();
                }
            }
        } finally {
            io.flowcatalyst.platform.ingestion.IngestionTestKit.deleteRuntime("rt-switch");
        }
        var off = new Server(Env.load(Map.of("FC_API_PORT", "0", "FC_METRICS_PORT", "0", "FC_PLATFORM_ENABLED", "true")),
                new Server.Mode.Platform(Pools.ofSingle(TestPg.dataSource())), Server.Spa.none(), new PrometheusRegistry());
        assertThat(off.buildApi().registry().registrations()).noneMatch(r -> r.path().startsWith("/api/ingestion-runtime"));
    }

    /// A lease below two minutes is a startup error naming the variable, with
    /// the routes on or off, as Go's `CheckIngestionLease` is.
    @Test
    void aLeaseBelowTwoMinutesDoesNotStart() {
        for (String enabled : List.of("true", "false")) {
            var server = new Server(Env.load(Map.of("FC_API_PORT", "0", "FC_METRICS_PORT", "0", "FC_PLATFORM_ENABLED", "true",
                    "FC_INGESTION_ENABLED", enabled, "FC_INGESTION_LEASE_SECONDS", "119")),
                    new Server.Mode.Platform(Pools.ofSingle(TestPg.dataSource())), Server.Spa.none(), new PrometheusRegistry());
            org.assertj.core.api.Assertions.assertThatThrownBy(server::buildApi).as("enabled %s", enabled)
                    .hasStackTraceContaining("FC_INGESTION_LEASE_SECONDS=119 is too short");
        }
    }

    @Test
    void onTheRoutesAnswerBehindTheirPermission() throws Exception {
        var on = answersWith(Map.of("FC_INGESTION_ENABLED", "true"));
        assertThat(on.ingestions()).as("an anchor holding no permission").isEqualTo(403);
        assertThat(on.ingestionsWithView()).isEqualTo(200);
        assertThat(on.sourceKinds()).isEqualTo(200);
        assertThat(on.feature()).isTrue();
        assertThat(on.housekeeping()).as("the retention sweep and the unheld count run with the switch on").isTrue();
    }
}
