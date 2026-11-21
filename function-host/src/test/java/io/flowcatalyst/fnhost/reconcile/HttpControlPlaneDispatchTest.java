package io.flowcatalyst.fnhost.reconcile;

import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.function.DispatchJob;
import io.flowcatalyst.function.DispatchResult;
import io.flowcatalyst.platform.function.FunctionAddress;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/// [HttpControlPlane#dispatch] (`docs/spec/function-context.md` §3a) against a real local
/// [HttpServer]: the body it posts, the bearer it sends, a 401 refreshed once, and every answer
/// turned into a [DispatchResult], never an exception.
class HttpControlPlaneDispatchTest {

    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        servers.forEach(s -> s.stop(0));
    }

    private HttpServer startServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(null);
        server.createContext("/oauth/token", exchange -> respond(exchange, 200,
                "{\"access_token\":\"tok-" + System.nanoTime() + "\",\"expires_in\":3600}"));
        server.start();
        servers.add(server);
        return server;
    }

    private static String baseUrl(HttpServer server) {
        return "http://localhost:" + server.getAddress().getPort();
    }

    private static HttpControlPlane controlPlane(HttpServer server) {
        return new HttpControlPlane(baseUrl(server),
                new TokenSource(HttpClient.newHttpClient(), baseUrl(server), "client-1", "secret-1"));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static ControlPlane.DispatchRequest request(DispatchJob job) {
        return new ControlPlane.DispatchRequest("host-1", FunctionAddress.parse("billing.svc.creator"), 7, "inv_1",
                "corr-1", job);
    }

    /// Every member the function set reaches the platform, under Java's control wire, with the
    /// payload base64; what it did not set is absent (the platform's default applies). Mutants:
    /// drop a member, send the payload as text.
    @Test
    void theBodyCarriesTheServedVersionTheInvocationAndEveryMemberSet() throws Exception {
        AtomicReference<JsonNode> sent = new AtomicReference<>();
        AtomicReference<String> bearer = new AtomicReference<>();
        HttpServer server = startServer();
        server.createContext(HttpControlPlane.DISPATCH_PATH, exchange -> {
            sent.set(Json.MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 201, "{\"jobId\":\"job_1\"}");
        });
        byte[] payload = "{\"é\":\"✓\"}".getBytes(StandardCharsets.UTF_8);
        DispatchJob job = DispatchJob.to("billing.svc.logger", "/deliver").payload(payload).contentType("application/json")
                .code("billing:x:y").subject("s").messageGroup("g").mode(DispatchJob.Mode.BLOCK_ON_ERROR)
                .correlationId("c").causationId("cause").descriptor("d").maxRetries(0).timeoutSeconds(5).dataOnly(false)
                .metadata("tenant", "acme").metadata("b", "2").build();

        assertThat(controlPlane(server).dispatch(request(job))).isEqualTo(new DispatchResult.Dispatched("job_1"));

        JsonNode body = sent.get();
        assertThat(bearer.get()).startsWith("Bearer tok-");
        assertThat(body.path("hostId").asString()).isEqualTo("host-1");
        assertThat(body.path("address").asString()).isEqualTo("billing.svc.creator");
        assertThat(body.path("version").asInt()).isEqualTo(7);
        assertThat(body.path("invocationId").asString()).isEqualTo("inv_1");
        assertThat(body.path("requestCorrelationId").asString()).isEqualTo("corr-1");
        assertThat(Base64.getDecoder().decode(body.path("payload").asString())).isEqualTo(payload);
        JsonNode d = body.path("dispatch");
        assertThat(d.path("target").asString()).isEqualTo("billing.svc.logger");
        assertThat(d.path("path").asString()).isEqualTo("/deliver");
        assertThat(d.path("code").asString()).isEqualTo("billing:x:y");
        assertThat(d.path("subject").asString()).isEqualTo("s");
        assertThat(d.path("messageGroup").asString()).isEqualTo("g");
        assertThat(d.path("mode").asString()).isEqualTo("BLOCK_ON_ERROR");
        assertThat(d.path("correlationId").asString()).isEqualTo("c");
        assertThat(d.path("causationId").asString()).isEqualTo("cause");
        assertThat(d.path("contentType").asString()).isEqualTo("application/json");
        assertThat(d.path("descriptor").asString()).isEqualTo("d");
        assertThat(d.path("maxRetries").isInt()).isTrue();
        assertThat(d.path("maxRetries").asInt()).as("an explicit 0 is sent, not dropped").isZero();
        assertThat(d.path("timeoutSeconds").asInt()).isEqualTo(5);
        assertThat(d.path("dataOnly").asBoolean(true)).isFalse();
        assertThat(d.path("metadata").toString()).isEqualTo("[{\"key\":\"tenant\",\"value\":\"acme\"},{\"key\":\"b\",\"value\":\"2\"}]");

        controlPlane(server).dispatch(new ControlPlane.DispatchRequest("host-1", FunctionAddress.parse("billing.svc.creator"),
                7, null, null, DispatchJob.to("billing.svc.logger", "/deliver").build()));
        JsonNode bare = sent.get();
        assertThat(bare.has("invocationId")).isFalse();
        assertThat(bare.has("requestCorrelationId")).isFalse();
        assertThat(bare.path("payload").asString()).as("no payload is an empty one").isEmpty();
        assertThat(bare.path("dispatch").propertyNames()).containsExactlyInAnyOrder("target", "path");
    }

    /// A stale host token is refreshed once and the same request sent again.
    @Test
    void a401RefreshesTheTokenOnceAndRetriesTheSameRequest() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<String> bodies = new ArrayList<>();
        HttpServer server = startServer();
        server.createContext(HttpControlPlane.DISPATCH_PATH, exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (calls.incrementAndGet() == 1) {
                respond(exchange, 401, "{}");
            } else {
                respond(exchange, 201, "{\"jobId\":\"job_2\"}");
            }
        });
        assertThat(controlPlane(server).dispatch(request(DispatchJob.to("billing.svc.logger", "/deliver").build())))
                .isEqualTo(new DispatchResult.Dispatched("job_2"));
        assertThat(calls.get()).isEqualTo(2);
        assertThat(bodies.get(1)).isEqualTo(bodies.get(0));
    }

    /// The platform's refusal is the function's result: its code, its status, its reason. Mutant:
    /// a fixed code or status.
    @Test
    void aRefusalCarriesThePlatformsCodeStatusAndReason() throws Exception {
        HttpServer server = startServer();
        server.createContext(HttpControlPlane.DISPATCH_PATH, exchange -> respond(exchange, 409,
                "{\"error\":\"DISPATCH_TARGET_UNAVAILABLE\",\"message\":\"function x has no live version to deliver to\"}"));
        DispatchResult result = controlPlane(server).dispatch(request(DispatchJob.to("billing.svc.logger", "/deliver").build()));
        assertThat(result).isInstanceOfSatisfying(DispatchResult.Refused.class, r -> {
            assertThat(r.code()).isEqualTo("DISPATCH_TARGET_UNAVAILABLE");
            assertThat(r.status()).isEqualTo(409);
            assertThat(r.message()).isEqualTo("dispatch refused: DISPATCH_TARGET_UNAVAILABLE (409): "
                    + "function x has no live version to deliver to");
            assertThat(r.retryable()).isFalse();
        });
        server.removeContext(HttpControlPlane.DISPATCH_PATH);
        server.createContext(HttpControlPlane.DISPATCH_PATH, exchange -> respond(exchange, 500, "boom"));
        assertThat(controlPlane(server).dispatch(request(DispatchJob.to("billing.svc.logger", "/deliver").build())))
                .isInstanceOfSatisfying(DispatchResult.Refused.class, r -> {
                    assertThat(r.code()).isEqualTo("UNKNOWN");
                    assertThat(r.status()).isEqualTo(500);
                    assertThat(r.retryable()).isTrue();
                });
    }

    /// A created job whose answer cannot be read is still created: never a refusal a function
    /// would retry into a second job.
    @Test
    void aCreatedJobWithAnUnreadableAnswerIsStillDispatched() throws Exception {
        HttpServer server = startServer();
        server.createContext(HttpControlPlane.DISPATCH_PATH, exchange -> respond(exchange, 201, "not json"));
        assertThat(controlPlane(server).dispatch(request(DispatchJob.to("billing.svc.logger", "/deliver").build())))
                .isEqualTo(new DispatchResult.Dispatched(""));
    }

    @Test
    void anUnreachablePlatformIsUnavailable503() throws Exception {
        HttpServer tokens = startServer();
        var cp = new HttpControlPlane("http://localhost:1",
                new TokenSource(HttpClient.newHttpClient(), baseUrl(tokens), "client-1", "secret-1"));
        assertThat(cp.dispatch(request(DispatchJob.to("billing.svc.logger", "/deliver").build())))
                .isInstanceOfSatisfying(DispatchResult.Refused.class, r -> {
                    assertThat(r.code()).isEqualTo("UNAVAILABLE");
                    assertThat(r.status()).isEqualTo(503);
                    assertThat(r.retryable()).isTrue();
                });
        var noToken = new HttpControlPlane("http://localhost:1",
                new TokenSource(HttpClient.newHttpClient(), "http://localhost:1", "client-1", "secret-1"));
        assertThat(noToken.dispatch(request(DispatchJob.to("billing.svc.logger", "/deliver").build())))
                .isInstanceOfSatisfying(DispatchResult.Refused.class, r -> assertThat(r.code()).isEqualTo("UNAVAILABLE"));
    }
}
