package io.flowcatalyst.outbox;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;

import static io.flowcatalyst.outbox.OutboxFixture.DS;
import static io.flowcatalyst.outbox.OutboxFixture.id;
import static io.flowcatalyst.outbox.OutboxFixture.row;
import static io.flowcatalyst.outbox.OutboxFixture.seedRow;
import static org.assertj.core.api.Assertions.assertThat;

/// [OutboxProcessor]'s byte cut and 413 split through its run loop ([OutboxProcessor#pollOnce])
/// against the real Postgres repository and a stub platform (spec §6a; Go
/// `processor_cut_test.go`, `postgres/cut_pg_test.go`): what is sent in which request, and
/// what each row's status, `retry_count` and `error_message` are afterwards.
///
/// Every payload names its row (`{"id":"<rowId>",…}`) so the stub answers per row. Each test
/// deletes the rows it seeded once its work is done, so the next test's claim sees only its
/// own (no truncation: CONVENTIONS §6).
class OutboxProcessorCutTest {

    private HttpServer server;
    private String baseUrl;
    /// Every request the stub received: the row ids of its items, in order, and its body's size.
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    /// The HTTP status of a request carrying these ids; 200 answers each item per [#itemStatus].
    private volatile Function<List<String>, Integer> statusFor = ids -> 200;
    /// A row's `results[].status` and `error` on a 200; `SUCCESS` when absent.
    private final Map<String, String[]> itemStatus = new ConcurrentHashMap<>();
    private final List<String> seeded = new ArrayList<>();
    private final List<OutboxProcessor> processors = new ArrayList<>();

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
    void cleanUp() {
        processors.forEach(OutboxProcessor::close);
        server.stop(0);
        try (Connection conn = DS.getConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM outbox_messages WHERE id = ANY(?)")) {
            ps.setArray(1, conn.createArrayOf("varchar", seeded.toArray()));
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        List<String> ids = new ArrayList<>();
        for (JsonNode item : Json.MAPPER.readTree(raw).get("items")) {
            ids.add(item.get("id").stringValue());
        }
        requests.add(new Request(List.copyOf(ids), raw.length));
        int status = statusFor.apply(ids);
        var results = Json.MAPPER.createArrayNode();
        for (String id : ids) {
            String[] answer = itemStatus.getOrDefault(id, new String[] {"SUCCESS"});
            var r = results.addObject().put("id", id).put("status", answer[0]);
            if (answer.length > 1) r.put("error", answer[1]);
        }
        byte[] body = (status == 200 ? Json.MAPPER.createObjectNode().set("results", results).toString() : "{}")
                .getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private OutboxProcessor processor(int batchSize, long maxRequestBytes) {
        var config = new OutboxProcessor.Config(batchSize, 1000, Duration.ofSeconds(1), 10, true, 3,
                Duration.ofSeconds(60), Duration.ofMinutes(5), Duration.ofSeconds(5), maxRequestBytes);
        var dispatcher = new HttpDispatcher(HttpDispatcher.defaultClient(), baseUrl, Duration.ofSeconds(5), null, "t");
        var p = new OutboxProcessor(new PostgresOutboxRepository(DS), dispatcher, config, () -> true);
        processors.add(p);
        return p;
    }

    /// Seeds a PENDING row whose payload names it and is exactly `bytes` long; rows seeded
    /// later are claimed later.
    private String seed(String label, String group, int bytes) {
        String rowId = id(label);
        String head = "{\"id\":\"" + rowId + "\",\"p\":\"";
        String tail = "\"}";
        seedRow(rowId, OutboxItemType.EVENT, group, head + "x".repeat(bytes - head.length() - tail.length()) + tail, 0, 0,
                Instant.now().minusSeconds(60).plusMillis(seeded.size()));
        seeded.add(rowId);
        return rowId;
    }

    /// One tick, and every item it claimed resolved.
    private static void tick(OutboxProcessor p) {
        p.pollOnce();
        await(() -> p.inFlight() == 0);
    }

    private static void await(Supplier<Boolean> condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.get()) {
            if (System.nanoTime() > deadline) throw new AssertionError("condition never became true");
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private List<List<String>> requestIds() {
        return requests.stream().map(Request::ids).toList();
    }

    // ── the cut ─────────────────────────────────────────────────────────

    /// `FC_OUTBOX_MAX_REQUEST_BYTES` of zero or less is the default, 8 MiB.
    @Test
    void zeroOrLessMaxRequestBytesIsTheDefault() {
        assertThat(OutboxProcessor.Config.DEFAULT_MAX_REQUEST_BYTES).isEqualTo(8L << 20);
        assertThat(OutboxProcessor.Config.defaults().maxRequestBytes()).isEqualTo(8L << 20);
        var d = OutboxProcessor.Config.defaults();
        for (long given : new long[] {0, -1}) {
            var c = new OutboxProcessor.Config(d.batchSize(), d.maxInFlight(), d.pollInterval(), d.maxConcurrentGroups(),
                    d.blockOnError(), d.maxRetries(), d.recoveryInterval(), d.recoveryThreshold(), d.httpTimeout(), given);
            assertThat(c.maxRequestBytes()).as("given %d", given).isEqualTo(8L << 20);
        }
    }

    /// Rows of 100 bytes and a limit of 330: three to a request (12 + 3 × 100 + 2 = 314), every
    /// body within the limit, every row delivered. The limit is the configured one: at the
    /// default (8 MiB) the five would go in one request. Mutant: the processor ignores
    /// `maxRequestBytes` (one request of five).
    @Test
    void theProcessorCutsABatchAtTheConfiguredBytes() {
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 5; i++) rows.add(seed("cut" + i, null, 100));

        tick(processor(100, 330));

        assertThat(requestIds()).containsExactly(rows.subList(0, 3), rows.subList(3, 5));
        assertThat(requests).extracting(Request::bytes).allSatisfy(b -> assertThat(b).isLessThanOrEqualTo(330));
        assertThat(rows).allSatisfy(r -> assertThat(OutboxFixture.exists(r)).as(r).isFalse());
    }

    /// A row larger than the limit goes alone and is delivered; the rows around it go on.
    @Test
    void aRowLargerThanTheLimitGoesAlone() {
        String a = seed("alone-a", null, 100);
        String big = seed("alone-big", null, 1000);
        String b = seed("alone-b", null, 100);

        tick(processor(100, 400));

        assertThat(requestIds()).containsExactly(List.of(a), List.of(big), List.of(b));
        assertThat(List.of(a, big, b)).allSatisfy(r -> assertThat(OutboxFixture.exists(r)).as(r).isFalse());
    }

    // ── 413 ─────────────────────────────────────────────────────────────

    /// The platform refuses a body over 250 bytes: the request of four is split until each
    /// half is taken, and every row is delivered, none failed.
    @Test
    void a413IsSplitAndEveryRowDelivered() {
        statusFor = ids -> ids.size() > 2 ? 413 : 200;
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 4; i++) rows.add(seed("split" + i, null, 100));
        var p = processor(100, 0);

        tick(p);

        assertThat(requestIds()).containsExactly(rows, rows.subList(0, 2), rows.subList(2, 4));
        assertThat(rows).allSatisfy(r -> assertThat(OutboxFixture.exists(r)).as(r).isFalse());
        assertThat(p.totals().failed()).isZero();
    }

    /// A 413 on one row: terminal `BAD_REQUEST` with the size as sent, `retry_count` 1, and
    /// never claimed again (the stub sees it no more on a second tick). The other row is
    /// delivered. Mutant: a single row's 413 retried (status back to PENDING).
    @Test
    void a413OnOneRowIsTerminalAndNotClaimedAgain() {
        String ok = seed("one-ok", null, 100);
        String big = seed("one-big", null, 900);
        statusFor = ids -> ids.contains(big) ? 413 : 200;
        var p = processor(100, 0);

        tick(p);
        tick(p);

        var r = row(big);
        assertThat(r.status()).isEqualTo(OutboxStatus.BAD_REQUEST.code());
        assertThat(r.retryCount()).isEqualTo(1);
        assertThat(r.errorMessage()).isEqualTo("PAYLOAD_TOO_LARGE: the item (900 bytes as sent) is larger than the platform "
                + "accepts in one request (HTTP 413)");
        assertThat(OutboxFixture.exists(ok)).isFalse();
        assertThat(requests.stream().filter(q -> q.ids().contains(big)).count())
                .as("the first tick's request and its split; nothing on the second").isEqualTo(2);
    }

    // ── a failed request stops the rest ─────────────────────────────────

    /// One row per request; the second request fails (503). Its row is requeued with
    /// `retry_count` 1; the rows after it are never sent and go back to PENDING untouched
    /// (`retry_count` 0, no error). Mutant: send them anyway (the stub sees them).
    @Test
    void aFailedRequestStopsTheRestOfTheCutAndReleasesItsRows() {
        String a = seed("stop-a", null, 100);
        String failing = seed("stop-fail", null, 100);
        String c = seed("stop-c", null, 100);
        String d = seed("stop-d", null, 100);
        statusFor = ids -> ids.contains(failing) ? 503 : 200;

        tick(processor(100, 150));

        assertThat(requestIds()).containsExactly(List.of(a), List.of(failing));
        assertThat(OutboxFixture.exists(a)).isFalse();
        var f = row(failing);
        assertThat(f.status()).as("requeued").isZero();
        assertThat(f.retryCount()).isEqualTo(1);
        assertThat(f.errorMessage()).isEqualTo("503");
        for (String unsent : List.of(c, d)) {
            var r = row(unsent);
            assertThat(r.status()).as(unsent).isZero();
            assertThat(r.retryCount()).as("released, no attempt counted").isZero();
            assertThat(r.errorMessage()).isNull();
        }
    }

    // ── the payload table's per-item refusals ───────────────────────────

    /// `BAD_REQUEST` `PAYLOAD_TOO_LARGE` and `PAYLOAD_NOT_TEXT` are terminal; `INTERNAL_ERROR`
    /// `PAYLOAD_STORE_UNAVAILABLE` is retried: back to PENDING, and claimed and sent again on
    /// the next tick (its `retry_count` goes on to 2).
    @Test
    void thePayloadTablesRefusalsAreTerminalOrRetriedByTheirStatus() {
        String tooLarge = seed("pt-large", null, 100);
        String notText = seed("pt-text", null, 100);
        String unavailable = seed("pt-store", null, 100);
        itemStatus.put(tooLarge, new String[] {"BAD_REQUEST", "PAYLOAD_TOO_LARGE: 2000000 bytes, the largest accepted is 1048576"});
        itemStatus.put(notText, new String[] {"BAD_REQUEST", "PAYLOAD_NOT_TEXT: payload is not UTF-8 text"});
        itemStatus.put(unavailable, new String[] {"INTERNAL_ERROR", "PAYLOAD_STORE_UNAVAILABLE: send it again later"});
        var p = processor(100, 0);

        tick(p);

        assertThat(row(tooLarge).status()).isEqualTo(OutboxStatus.BAD_REQUEST.code());
        assertThat(row(tooLarge).errorMessage()).startsWith("PAYLOAD_TOO_LARGE: ");
        assertThat(row(notText).status()).isEqualTo(OutboxStatus.BAD_REQUEST.code());
        assertThat(row(unavailable).status()).as("requeued").isZero();
        assertThat(row(unavailable).retryCount()).isEqualTo(1);

        tick(p);

        assertThat(row(unavailable).retryCount()).as("claimed and sent again").isEqualTo(2);
        assertThat(row(tooLarge).retryCount()).as("never claimed again").isEqualTo(1);
        assertThat(row(notText).retryCount()).isEqualTo(1);
    }

    // ── a row that is not JSON ──────────────────────────────────────────

    /// Refused alone (terminal `BAD_REQUEST`, never sent); the rows around it are delivered.
    @Test
    void aRowThatIsNotJsonIsRefusedAloneAndTheOthersAreDelivered() {
        String a = seed("nj-a", null, 100);
        String bad = id("nj-bad");
        seedRow(bad, OutboxItemType.EVENT, null, "not { json", 0, 0, Instant.now().minusSeconds(30));
        seeded.add(bad);
        String c = seed("nj-c", null, 100);

        tick(processor(100, 0));

        assertThat(requestIds()).containsExactly(List.of(a, c));
        assertThat(OutboxFixture.exists(a)).isFalse();
        assertThat(OutboxFixture.exists(c)).isFalse();
        assertThat(row(bad).status()).isEqualTo(OutboxStatus.BAD_REQUEST.code());
        assertThat(row(bad).errorMessage()).startsWith("marshal: item " + bad + " payload is not valid JSON: ");
    }

    // ── message groups ──────────────────────────────────────────────────

    /// Neither the cut nor the split can reorder a group, because a group's rows never share a
    /// request: each goes alone, after the one before it. Three rows of one group that would
    /// fit one request together, beside two ungrouped rows: every request holding a group row
    /// holds only it, and the group's rows go in their order. Mutant: route grouped rows into
    /// the ungrouped batch (they share a request).
    @Test
    void aGroupsRowsGoOneToARequestInTheirOrder() {
        String group = id("ord-group");
        String g1 = seed("ord-g1", group, 100);
        String u1 = seed("ord-u1", null, 100);
        String g2 = seed("ord-g2", group, 100);
        String g3 = seed("ord-g3", group, 100);
        String u2 = seed("ord-u2", null, 100);

        tick(processor(100, 0));

        List<String> groupRows = List.of(g1, g2, g3);
        var withGroupRows = requestIds().stream().filter(ids -> ids.stream().anyMatch(groupRows::contains)).toList();
        assertThat(withGroupRows).containsExactly(List.of(g1), List.of(g2), List.of(g3));
        assertThat(requestIds()).contains(List.of(u1, u2));
        assertThat(List.of(g1, g2, g3, u1, u2)).allSatisfy(r -> assertThat(OutboxFixture.exists(r)).as(r).isFalse());
    }

    /// The group's first row is refused as too large on its own (413): it is a terminal
    /// `BAD_REQUEST` that blocks its group, so the later rows of the group are never sent and
    /// go back to PENDING untouched. Mutant: a single row's 413 retried (no block; the group
    /// goes on and the stub sees `g2`).
    @Test
    void aGroupedRowRefusedAsTooLargeBlocksItsGroupAndTheLaterRowsAreNotSent() {
        String group = id("blk-group");
        String g1 = seed("blk-g1", group, 900);
        String g2 = seed("blk-g2", group, 100);
        String g3 = seed("blk-g3", group, 100);
        statusFor = ids -> ids.contains(g1) ? 413 : 200;
        var p = processor(100, 0);

        tick(p);

        assertThat(requestIds()).containsExactly(List.of(g1));
        var head = row(g1);
        assertThat(head.status()).isEqualTo(OutboxStatus.BAD_REQUEST.code());
        assertThat(head.errorMessage()).startsWith("PAYLOAD_TOO_LARGE: the item (900 bytes as sent)");
        assertThat(p.blockedGroups()).extracting(GroupStateManager.GroupInfo::blockedItemId).containsExactly(g1);
        for (String later : List.of(g2, g3)) {
            assertThat(row(later).status()).as(later).isZero();
            assertThat(row(later).retryCount()).as(later).isZero();
        }
    }
}
