package io.flowcatalyst.outbox;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.outbox.HttpDispatcher.ItemOutcome;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/// [HttpDispatcher]'s requests (spec §6a, Go `processor_cut_test.go`): the cut by rows and by
/// bytes of body as sent, a request of one item at least, the 413 split, a single item's 413
/// as its terminal `BAD_REQUEST`, a failed request stopping the rest of its batch, and an item
/// that is not JSON refused alone. The stub records every request and answers per request.
class HttpDispatcherCutTest {

    private HttpServer server;
    private String baseUrl;
    /// Every request the stub received: the ids of its items, and its body's length in bytes.
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    /// The HTTP status the stub answers for a request carrying these ids; 200 (every item
    /// `SUCCESS`) when it returns 200.
    private volatile Function<List<String>, Integer> statusFor = ids -> 200;

    record Request(List<String> ids, int bytes) {
    }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        List<String> ids = new ArrayList<>();
        for (JsonNode item : Json.MAPPER.readTree(raw).get("items")) {
            ids.add(item.get("id").stringValue());
        }
        requests.add(new Request(List.copyOf(ids), raw.length));
        int status = statusFor.apply(ids);
        var body = new StringBuilder("{\"results\":[");
        for (int i = 0; i < ids.size(); i++) {
            body.append(i > 0 ? "," : "").append("{\"id\":\"").append(ids.get(i)).append("\",\"status\":\"SUCCESS\"}");
        }
        byte[] answer = (status == 200 ? body.append("]}").toString() : "{}").getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, answer.length);
        exchange.getResponseBody().write(answer);
        exchange.close();
    }

    private HttpDispatcher dispatcher() {
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        return new HttpDispatcher(client, baseUrl, Duration.ofSeconds(5), null, "t");
    }

    /// An item whose payload is exactly `bytes` long and names it.
    private static OutboxItem item(String id, int bytes) {
        String head = "{\"id\":\"" + id + "\",\"p\":\"";
        String tail = "\"}";
        return new OutboxItem(id, OutboxItemType.EVENT, null, head + "x".repeat(bytes - head.length() - tail.length()) + tail,
                0, Instant.now());
    }

    private static List<OutboxItem> items(int count, int bytes) {
        return IntStream.range(0, count).mapToObj(i -> item("i" + i, bytes)).toList();
    }

    private List<List<String>> requestIds() {
        return requests.stream().map(Request::ids).toList();
    }

    private static final ItemOutcome OK = new ItemOutcome.Success();

    // ── the cut ─────────────────────────────────────────────────────────

    @Test
    void aBatchIsCutAtTheRowCountInOrder() {
        var outcomes = dispatcher().send(OutboxItemType.EVENT, items(5, 40), 2, 0);

        assertThat(requestIds()).containsExactly(List.of("i0", "i1"), List.of("i2", "i3"), List.of("i4"));
        assertThat(outcomes).containsOnly(OK).hasSize(5);
    }

    /// Two items of 100 bytes need `{"items":[` + 100 + `,` + 100 + `]}` = 213 bytes. At 213
    /// they go together; at 212 one by one. Each request's body is what was counted.
    /// Mutants: the comma not counted (two go together at 212); the envelope not counted.
    @Test
    void aBatchIsCutAtTheBytesOfTheBodyAsSent() {
        assertThat(HttpDispatcher.EMPTY_REQUEST_BYTES).isEqualTo(12);

        dispatcher().send(OutboxItemType.EVENT, items(4, 100), 100, 213);
        assertThat(requestIds()).containsExactly(List.of("i0", "i1"), List.of("i2", "i3"));
        assertThat(requests).extracting(Request::bytes).containsOnly(213);

        requests.clear();
        dispatcher().send(OutboxItemType.EVENT, items(4, 100), 100, 212);
        assertThat(requestIds()).containsExactly(List.of("i0"), List.of("i1"), List.of("i2"), List.of("i3"));
        assertThat(requests).extracting(Request::bytes).containsOnly(112);
    }

    /// A request carries one item at least: one larger than the byte limit goes alone, and the
    /// items around it are not held back. Mutant: drop the "at least one" guard.
    @Test
    void anItemLargerThanTheLimitGoesAlone() {
        var batch = List.of(item("a", 50), item("big", 500), item("b", 50), item("c", 50));

        var outcomes = dispatcher().send(OutboxItemType.EVENT, batch, 100, 200);

        assertThat(requestIds()).containsExactly(List.of("a"), List.of("big"), List.of("b", "c"));
        assertThat(outcomes).containsOnly(OK).hasSize(4);
    }

    // ── 413 ─────────────────────────────────────────────────────────────

    /// The platform takes at most two items here: a request of five is split in halves, in
    /// order, until every half is taken; every item is delivered once.
    @Test
    void a413OnSeveralItemsIsSplitInHalvesInOrderAndDelivered() {
        statusFor = ids -> ids.size() > 2 ? 413 : 200;

        var outcomes = dispatcher().send(OutboxItemType.EVENT, items(5, 40));

        assertThat(requestIds()).containsExactly(List.of("i0", "i1", "i2", "i3", "i4"), List.of("i0", "i1"),
                List.of("i2", "i3", "i4"), List.of("i2"), List.of("i3", "i4"));
        assertThat(outcomes).containsOnly(OK).hasSize(5);
    }

    /// A 413 on one item: the platform will never take it. It is that item's terminal
    /// `BAD_REQUEST` naming its size as sent; the items around it are delivered.
    @Test
    void a413OnOneItemIsItsTerminalBadRequest() {
        statusFor = ids -> ids.contains("big") ? 413 : 200;

        var outcomes = dispatcher().send(OutboxItemType.EVENT, List.of(item("a", 40), item("big", 700), item("c", 40)));

        assertThat(outcomes).containsExactly(OK,
                new ItemOutcome.Failure(OutboxStatus.BAD_REQUEST, "PAYLOAD_TOO_LARGE: the item (700 bytes as sent) is larger "
                        + "than the platform accepts in one request (HTTP 413)"),
                OK);
        assertThat(OutboxStatus.BAD_REQUEST.retryable()).isFalse();
        assertThat(requestIds()).containsExactly(List.of("a", "big", "c"), List.of("a"), List.of("big", "c"),
                List.of("big"), List.of("c"));
    }

    // ── a request that fails as a whole stops its batch ─────────────────

    /// Once a request fails as a whole (retried), the later requests are not sent: their items
    /// are `NotSent`. Mutant: keep sending after a failure (the stub sees `i4`).
    @Test
    void aFailedRequestStopsTheRestOfTheBatch() {
        statusFor = ids -> ids.contains("i2") ? 503 : 200;

        var outcomes = dispatcher().send(OutboxItemType.EVENT, items(5, 40), 2, 0);

        assertThat(requestIds()).containsExactly(List.of("i0", "i1"), List.of("i2", "i3"));
        assertThat(outcomes).containsExactly(OK, OK,
                new ItemOutcome.Failure(OutboxStatus.GATEWAY_ERROR, "503"),
                new ItemOutcome.Failure(OutboxStatus.GATEWAY_ERROR, "503"),
                new ItemOutcome.NotSent(HttpDispatcher.NOT_SENT_EARLIER_FAILED));
    }

    /// A 429 is a failure of the whole request too: the batch stops.
    @Test
    void a429StopsTheRestOfTheBatch() {
        statusFor = ids -> ids.contains("i0") ? 429 : 200;

        var outcomes = dispatcher().send(OutboxItemType.EVENT, items(3, 40), 1, 0);

        assertThat(requestIds()).containsExactly(List.of("i0"));
        assertThat(outcomes).containsExactly(new ItemOutcome.Failure(OutboxStatus.INTERNAL_ERROR, "429"),
                new ItemOutcome.NotSent(HttpDispatcher.NOT_SENT_EARLIER_FAILED),
                new ItemOutcome.NotSent(HttpDispatcher.NOT_SENT_EARLIER_FAILED));
    }

    /// A refusal of a whole request that is terminal (400, 403) is an answer: the next request
    /// is sent.
    @Test
    void aTerminalRefusalOfARequestDoesNotStopTheBatch() {
        statusFor = ids -> ids.contains("i0") ? 400 : ids.contains("i1") ? 403 : 200;

        var outcomes = dispatcher().send(OutboxItemType.EVENT, items(3, 40), 1, 0);

        assertThat(requestIds()).containsExactly(List.of("i0"), List.of("i1"), List.of("i2"));
        assertThat(outcomes).containsExactly(new ItemOutcome.Failure(OutboxStatus.BAD_REQUEST, "400"),
                new ItemOutcome.Failure(OutboxStatus.FORBIDDEN, "403"), OK);
    }

    /// The first half of a split fails as a whole: the second half is not sent.
    @Test
    void aSplitWhoseFirstHalfFailsDoesNotSendTheSecond() {
        statusFor = ids -> ids.size() > 2 ? 413 : ids.contains("i0") ? 502 : 200;

        var outcomes = dispatcher().send(OutboxItemType.EVENT, items(4, 40));

        assertThat(requestIds()).containsExactly(List.of("i0", "i1", "i2", "i3"), List.of("i0", "i1"));
        assertThat(outcomes).containsExactly(new ItemOutcome.Failure(OutboxStatus.GATEWAY_ERROR, "502"),
                new ItemOutcome.Failure(OutboxStatus.GATEWAY_ERROR, "502"),
                new ItemOutcome.NotSent(HttpDispatcher.NOT_SENT_EARLIER_FAILED),
                new ItemOutcome.NotSent(HttpDispatcher.NOT_SENT_EARLIER_FAILED));
    }

    // ── an item that is not JSON ────────────────────────────────────────

    /// Refused alone, never sent; the others go, and the cut counts only what is sent.
    @Test
    void anItemThatIsNotJsonIsRefusedAloneAndTheOthersAreSent() {
        var bad = new OutboxItem("bad", OutboxItemType.EVENT, null, "not { json", 0, Instant.now());

        var outcomes = dispatcher().send(OutboxItemType.EVENT, List.of(item("a", 40), bad, item("c", 40)), 2, 0);

        assertThat(requestIds()).containsExactly(List.of("a", "c"));
        assertThat(outcomes.get(0)).isEqualTo(OK);
        assertThat(outcomes.get(1)).isInstanceOfSatisfying(ItemOutcome.Failure.class, f -> {
            assertThat(f.status()).isEqualTo(OutboxStatus.BAD_REQUEST);
            assertThat(f.message()).startsWith("marshal: item bad payload is not valid JSON: ");
        });
        assertThat(outcomes.get(2)).isEqualTo(OK);
    }
}
