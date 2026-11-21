package io.flowcatalyst.server;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.serviceaccount.ServiceAccount;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.database.Pools;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.testpg.TestPg;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// One ingestion's life through the REAL composed platform with
/// `FC_INGESTION_ENABLED=true`, over HTTP only (`docs/spec/ingestion.md` §15.5):
/// an operator creates an ingestion live and binds its secret; a runtime
/// account polls and is given it, fetches the secret, posts a batch of jobs and
/// reports; the operator opens a trace, the runtime is told of it and posts a
/// line, the operator reads it; the ingestion is paused and the next poll no
/// longer lists it. The records an ingestion names (its integration
/// application, client, pool and signing account) are fixtures written through
/// the test kit: their own routes are not the ingestion's.
class IngestionEndToEndTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private static final String OPERATOR_PERMS = String.join(",", "platform:ingestion:ingestion:view", "platform:ingestion:ingestion:create",
            "platform:ingestion:ingestion:update", "platform:ingestion:ingestion:promote", "platform:ingestion:ingestion:bind-secrets",
            "platform:ingestion:trace:manage", "platform:ingestion:trace:view", "platform:ingestion:trace:view-bodies",
            "platform:admin:config:manage");

    private record Call(int status, JsonNode body, String raw) {
    }

    private static Call call(int port, String method, String path, String body, boolean runtime) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Content-Type", "application/json")
                .header(Authenticator.TEST_SCOPE, "ANCHOR");
        if (runtime) {
            b.header(Authenticator.TEST_PRINCIPAL, "prn_e2eruntime001").header(Authenticator.TEST_PRINCIPAL_TYPE, "SERVICE")
                    .header(Authenticator.TEST_PERMISSIONS, "platform:ingestion:runtime:operate");
        } else {
            b.header(Authenticator.TEST_PRINCIPAL, "prn_e2eoperator01").header(Authenticator.TEST_PERMISSIONS, OPERATOR_PERMS);
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        JsonNode json = r.body() == null || r.body().isEmpty() ? Json.MAPPER.nullNode() : Json.MAPPER.readTree(r.body());
        return new Call(r.statusCode(), json, r.body());
    }

    private static List<String> listed(Call poll) {
        List<String> out = new ArrayList<>();
        poll.body().get("ingestions").forEach(i -> out.add(i.get("id").asString()));
        return out;
    }

    @Test
    void anIngestionsLifeOverHttp() throws Exception {
        Application app = IngestionTestKit.integration("e2e");
        Client client = IngestionTestKit.client("E2E");
        String pool = "pool-" + unique();
        IngestionTestKit.pool(pool, null);
        ServiceAccount signer = IngestionTestKit.account("sa-" + unique(), app.id(), List.of());
        String rt = "rt-e2e-" + unique();
        var running = new Server(Env.load(Map.of("FC_API_PORT", "0", "FC_METRICS_PORT", "0", "FC_PLATFORM_ENABLED", "true",
                "FC_AUTH_ALLOW_TEST_HEADERS", "true", "FC_INGESTION_ENABLED", "true", "FLOWCATALYST_APP_KEY", Encryption.generateKey())),
                new Server.Mode.Platform(Pools.ofSingle(TestPg.dataSource())), Server.Spa.none(), new PrometheusRegistry()).start();
        String id = null;
        try {
            int port = running.apiPort();
            // An operator creates the ingestion, live.
            String create = "{\"application\":\"" + app.code() + "\",\"client\":\"" + client.identifier() + "\",\"code\":\"orders-" + unique()
                    + "\",\"name\":\"Orders\",\"source\":{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\","
                    + "\"username\":\"feed\",\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\","
                    + "\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"},\"split\":{\"kind\":\"none\"},"
                    + "\"target\":{\"code\":\"" + app.code() + ":orders:order:received\",\"targetUrl\":\"https://hooks.example.com/orders\","
                    + "\"pool\":\"" + pool + "\",\"mode\":\"NEXT_ON_ERROR\",\"batchSize\":100,\"serviceAccount\":\"" + signer.code() + "\"}}";
            Call created = call(port, "POST", "/api/ingestions", create, false);
            assertThat(created.status()).as(created.raw()).isEqualTo(201);
            id = created.body().get("id").asString();
            assertThat(created.body().get("version").asInt()).as("live").isEqualTo(1);
            // ... and binds its secret, at the ingestion's application and client.
            Call secret = call(port, "PUT", "/api/config/" + app.code() + "/secrets/sftp-password?clientId=" + client.id(),
                    "{\"value\":\"e2e-s3cr3t\",\"valueType\":\"SECRET\"}", false);
            assertThat(secret.status()).as(secret.raw()).isEqualTo(200);

            // A runtime polls and is given it.
            Call poll = call(port, "POST", "/api/ingestion-runtime/v1/poll", "{\"runtimeId\":\"" + rt + "\",\"contractVersion\":2}", true);
            assertThat(poll.status()).as(poll.raw()).isEqualTo(200);
            assertThat(listed(poll)).contains(id);
            assertThat(poll.body().has("traces")).as("nothing traced yet").isFalse();
            // It fetches the bound secret.
            Call fetched = call(port, "GET", "/api/ingestion-runtime/v1/ingestions/" + id + "/secrets/sftp-password?runtimeId=" + rt, null, true);
            assertThat(fetched.status()).as(fetched.raw()).isEqualTo(200);
            assertThat(fetched.body().get("value").asString()).isEqualTo("e2e-s3cr3t");
            // It posts a batch of jobs.
            Call jobs = call(port, "POST", "/api/ingestion-runtime/v1/ingestions/" + id + "/jobs?runtimeId=" + rt,
                    "{\"records\":[{\"payload\":\"{\\\"order\\\":1}\",\"externalId\":\"o-1\"}]}", true);
            assertThat(jobs.status()).as(jobs.raw()).isEqualTo(200);
            assertThat(jobs.body().get("created").asInt()).isEqualTo(1);
            String jobId = jobs.body().get("results").get(0).get("id").asString();
            assertThat(count("SELECT count(*) FROM msg_dispatch_jobs WHERE id = ?", jobId)).isEqualTo(1);
            // It reports.
            String to = Instant.now().toString();
            String from = Instant.now().minusSeconds(60).toString();
            Call report = call(port, "POST", "/api/ingestion-runtime/v1/report", "{\"runtimeId\":\"" + rt + "\",\"routes\":[{\"ingestionId\":\""
                    + id + "\",\"version\":1,\"status\":\"STARTED\"}],\"metrics\":[{\"ingestionId\":\"" + id + "\",\"from\":\"" + from
                    + "\",\"to\":\"" + to + "\",\"completed\":1,\"failed\":0,\"records\":1,\"dispatchJobs\":1}]}", true);
            assertThat(report.status()).as(report.raw()).isEqualTo(204);
            assertThat(count("SELECT count(*) FROM ing_route_states WHERE ingestion_id = ? AND runtime_id = ? AND status = 'STARTED'", id, rt))
                    .isEqualTo(1);

            // The operator opens a trace; the runtime is told of it and posts a line; the operator reads it.
            Call trace = call(port, "PUT", "/api/ingestions/" + id + "/trace", "{}", false);
            assertThat(trace.status()).as(trace.raw()).isEqualTo(200);
            String window = trace.body().get("windowId").asString();
            poll = call(port, "POST", "/api/ingestion-runtime/v1/poll", "{\"runtimeId\":\"" + rt + "\",\"contractVersion\":2}", true);
            assertThat(poll.body().get("traces").get(0).get("windowId").asString()).isEqualTo(window);
            Call shipped = call(port, "POST", "/api/ingestion-runtime/v1/traces", "{\"runtimeId\":\"" + rt + "\",\"records\":[{\"id\":\"e2e-record-"
                    + unique() + "-abcdef\",\"ingestionId\":\"" + id + "\",\"version\":1,\"windowId\":\"" + window + "\",\"captureId\":\"cap-1\",\"at\":"
                    + Instant.now().toEpochMilli() + ",\"kind\":\"poll\",\"level\":\"info\",\"message\":\"poll: 1 file\",\"data\":{\"outcome\":\"ok\"}}]}",
                    true);
            assertThat(shipped.status()).as(shipped.raw()).isEqualTo(202);
            assertThat(shipped.body().get("accepted").asInt()).isEqualTo(1);
            Call log = call(port, "GET", "/api/ingestions/" + id + "/trace-log", null, false);
            assertThat(log.status()).as(log.raw()).isEqualTo(200);
            assertThat(log.body().get("records")).hasSize(1);
            assertThat(log.body().get("records").get(0).get("message").asString()).isEqualTo("poll: 1 file");
            assertThat(log.body().get("records").get(0).get("runtimeId").asString()).isEqualTo(rt);

            // Paused, the next poll no longer lists it.
            Call paused = call(port, "POST", "/api/ingestions/" + id + "/pause", null, false);
            assertThat(paused.status()).as(paused.raw()).isEqualTo(200);
            poll = call(port, "POST", "/api/ingestion-runtime/v1/poll", "{\"runtimeId\":\"" + rt + "\",\"contractVersion\":2}", true);
            assertThat(poll.status()).isEqualTo(200);
            assertThat(listed(poll)).doesNotContain(id);
            assertThat(poll.body().has("traces")).as("nor its window").isFalse();
        } finally {
            running.stop();
            for (String t : List.of("ing_runtimes", "ing_leases", "ing_route_states", "ing_secret_fetches", "ing_exchange_metrics", "ing_kind_requirements")) {
                sql("DELETE FROM " + t + " WHERE runtime_id = ?", rt);
            }
            if (id != null) {
                sql("DELETE FROM ing_job_keys WHERE ingestion_id = ?", id);
                sql("DELETE FROM ing_trace_log WHERE ingestion_id = ?", id);
                sql("DELETE FROM ing_trace_windows WHERE ingestion_id = ?", id);
                sql("UPDATE ing_ingestions SET active = false WHERE id = ?", id);
            }
        }
    }
}
