package io.flowcatalyst.outbox;

import io.flowcatalyst.platform.shared.Failures;
import io.flowcatalyst.platform.shared.json.Json;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/// Sends claimed items to a platform ingest batch route and classifies the
/// response into one [ItemOutcome] per item (spec §6). One attempt per
/// item — no retry loop here; [OutboxProcessor] decides retry/requeue from
/// the returned outcomes and the item's own `retryCount`.
///
/// Items go out in as many requests as the limits ask ([#send(OutboxItemType, List, int, long)],
/// spec §6a): cut in order by row count and by bytes of request body, a request the platform
/// refuses as too large (413) split in two, and a single item it refuses so a terminal
/// `BAD_REQUEST`. An item whose payload is not JSON is a terminal `BAD_REQUEST` of its own and
/// is not sent.
public final class HttpDispatcher {

    private static final int MAX_PARSE_ERROR_SNIPPET = 200;

    /// The bytes of a request body around its items: `{"items":[` and `]}`.
    static final int EMPTY_REQUEST_BYTES = "{\"items\":[]}".length();

    /// The reason of an item left unsent because an earlier request of its batch failed as a
    /// whole (Go `notSentEarlierFailed`).
    static final String NOT_SENT_EARLIER_FAILED = "not sent: an earlier request of the batch failed";

    /// Supplies the bearer token for outbound requests — client-credentials,
    /// cached, with an optional [#invalidate()] hook a 401 response calls so
    /// the next send re-fetches (spec §6). Nothing in this port wires one
    /// today (only the static `FC_OUTBOX_PLATFORM_AUTH_TOKEN` exists) — this
    /// is the seam the spec names for when one is.
    @FunctionalInterface
    public interface TokenSource {
        String token() throws Exception;

        default void invalidate() {
        }
    }

    /// One item's outcome (spec §6). Never defaulted: every response branch
    /// below builds one explicitly, and `SKIPPED` (audit-only) reads as
    /// [Success] — a skipped row is deleted exactly like a delivered one.
    public sealed interface ItemOutcome {
        record Success() implements ItemOutcome {
        }

        record Failure(OutboxStatus status, String message) implements ItemOutcome {
        }

        /// Not sent, because an earlier request of the same batch failed as a whole (spec
        /// §6a): no attempt was made, so the row goes back to `PENDING` untouched.
        record NotSent(String reason) implements ItemOutcome {
        }
    }

    /// How a request went as a whole (Go `requestKind`), which decides whether the later
    /// requests of its batch are sent ([#stops()]).
    enum RequestKind {
        /// A 2xx with a result per item, or a refusal of the whole request that is terminal
        /// (400, 403): the next request is sent.
        ANSWERED,
        /// A failure of the whole request that is retried (a transport error, a token that
        /// could not be had, a 401, a 5xx, a 429, any other status, an answer that cannot be
        /// read): the batch stops.
        FAILED,
        /// 413: the platform will not take a body this large; the request is split.
        TOO_LARGE;

        /// Whether a request that went this way stops its batch: its later requests are not
        /// sent.
        boolean stops() {
            return switch (this) {
                case FAILED -> true;
                case ANSWERED, TOO_LARGE -> false;
            };
        }
    }

    /// One item as it goes into a request: its index in the batch and the JSON the batch
    /// route decodes, as UTF-8 bytes exactly as sent.
    private record Part(int index, byte[] body) {
    }

    /// One request's outcomes, in the order of its parts, and how it went as a whole.
    private record Answer(List<ItemOutcome> outcomes, RequestKind kind) {
    }

    private final HttpClient client;
    private final String platformBaseUrl;
    private final Duration requestTimeout;
    private final TokenSource tokenSource;
    private final String staticAuthToken;

    /// @param tokenSource    nullable — when absent, every send falls back
    ///                       to `staticAuthToken` (spec §6)
    /// @param staticAuthToken nullable/blank — `FC_OUTBOX_PLATFORM_AUTH_TOKEN`;
    ///                        an absent token omits the `Authorization` header
    public HttpDispatcher(HttpClient client, String platformBaseUrl, Duration requestTimeout,
                           TokenSource tokenSource, String staticAuthToken) {
        this.client = Objects.requireNonNull(client, "client");
        this.platformBaseUrl = stripTrailingSlash(Objects.requireNonNull(platformBaseUrl, "platformBaseUrl"));
        this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
        this.tokenSource = tokenSource;
        this.staticAuthToken = staticAuthToken;
    }

    /// The client this dispatcher should use in production: no redirects
    /// (a 301/302/303 would downgrade the POST and drop the body — same
    /// reasoning as [io.flowcatalyst.router.pool.HttpMediator#defaultClient]).
    public static HttpClient defaultClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /// Sends every item of `items` (all the same [OutboxItemType]) in one
    /// request, `{"items": [<payload>, …]}` with the payloads passed through
    /// verbatim, split only when the platform answers 413, and returns one
    /// [ItemOutcome] per item, in the same order: `results[]` correlates to
    /// the request "in input order" (`docs/spec/sdk-ingest.md` §2). Never
    /// returns a list shorter than `items`. The processor sends a grouped
    /// item this way, alone.
    public List<ItemOutcome> send(OutboxItemType type, List<OutboxItem> items) {
        return send(type, items, 0, 0);
    }

    /// Sends `items` (all the same [OutboxItemType]) in as many requests as it takes (spec
    /// §6a, Go `sendCut`): they are cut, in order, at `maxItems` items or at `maxBytes` bytes
    /// of request body, whichever comes first (0 or less: no limit of that kind), and a
    /// request always carries at least one item, so an item larger than `maxBytes` is sent on
    /// its own. The requests go one after the other, in order. Once one fails as a whole in a
    /// way that is retried ([RequestKind#FAILED]), the later ones are not sent: their items
    /// are [ItemOutcome.NotSent]. Returns one outcome per item, in the order of `items`.
    public List<ItemOutcome> send(OutboxItemType type, List<OutboxItem> items, int maxItems, long maxBytes) {
        if (items.isEmpty()) {
            return List.of();
        }
        var out = new ItemOutcome[items.size()];
        List<Part> parts = encode(type, items, out);
        boolean stop = false;
        for (List<Part> request : cut(parts, maxItems, maxBytes)) {
            if (stop) {
                markNotSent(request, out);
                continue;
            }
            if (sendParts(type, request, out).stops()) {
                stop = true;
            }
        }
        return List.of(out);
    }

    /// Each item as it goes into a request ([Part]), in order. An item whose payload is not
    /// JSON gets its terminal `BAD_REQUEST` in `out` and no part, so it is never sent and
    /// fails nothing but itself (Go `encodeItems`).
    ///
    /// A payload is spliced into the body as it is, never re-serialised: the spec requires
    /// it pass through verbatim, which a round trip through a JSON tree would not guarantee
    /// (key order, numeric formatting). It is parsed once, and the tree discarded, only to
    /// check that it is JSON. The one exception is a `DISPATCH_JOB` payload whose `metadata`
    /// is an object ([#dispatchJobPayload]).
    private static List<Part> encode(OutboxItemType type, List<OutboxItem> items, ItemOutcome[] out) {
        var parts = new ArrayList<Part>(items.size());
        for (int i = 0; i < items.size(); i++) {
            OutboxItem item = items.get(i);
            try {
                Json.MAPPER.readTree(item.payload());
            } catch (JacksonException e) {
                out[i] = new ItemOutcome.Failure(OutboxStatus.BAD_REQUEST,
                        "marshal: item " + item.id() + " payload is not valid JSON: " + e.getMessage());
                continue;
            }
            String json = type == OutboxItemType.DISPATCH_JOB ? dispatchJobPayload(item.payload()) : item.payload();
            parts.add(new Part(i, json.getBytes(StandardCharsets.UTF_8)));
        }
        return parts;
    }

    /// `parts` cut, in order, into requests of at most `maxItems` parts and `maxBytes` bytes of
    /// body (0 or less: no limit of that kind); a request holds at least one part (Go
    /// `cutParts`).
    private static List<List<Part>> cut(List<Part> parts, int maxItems, long maxBytes) {
        var requests = new ArrayList<List<Part>>();
        int start = 0;
        long bytes = EMPTY_REQUEST_BYTES;
        for (int i = 0; i < parts.size(); i++) {
            int n = i - start;
            long grow = parts.get(i).body().length + (n > 0 ? 1 : 0); // a comma before all but the first
            if (n > 0 && ((maxItems > 0 && n >= maxItems) || (maxBytes > 0 && bytes + grow > maxBytes))) {
                requests.add(List.copyOf(parts.subList(start, i)));
                start = i;
                bytes = EMPTY_REQUEST_BYTES;
                grow = parts.get(i).body().length;
            }
            bytes += grow;
        }
        if (start < parts.size()) {
            requests.add(List.copyOf(parts.subList(start, parts.size())));
        }
        return requests;
    }

    private static void markNotSent(List<Part> parts, ItemOutcome[] out) {
        for (Part p : parts) {
            out[p.index()] = new ItemOutcome.NotSent(NOT_SENT_EARLIER_FAILED);
        }
    }

    /// The message stored for an item the platform refused as too large to take in a request
    /// of its own (413): terminal, like a per-item `PAYLOAD_TOO_LARGE` (Go `tooLargeMessage`).
    static String tooLargeMessage(int size) {
        return "PAYLOAD_TOO_LARGE: the item (" + size + " bytes as sent) is larger than the platform accepts in one request (HTTP 413)";
    }

    /// Sends `parts` in one request and records each part's outcome in `out` (Go
    /// `sendParts`). A 413 of several parts sends the two halves instead, in order; the second
    /// only when the first did not stop, else its parts are [ItemOutcome.NotSent]. A 413 of
    /// one part is that item's terminal `BAD_REQUEST` ([#tooLargeMessage]). Returns how the
    /// batch must go on: the kind of the request that stopped it, or [RequestKind#ANSWERED].
    private RequestKind sendParts(OutboxItemType type, List<Part> parts, ItemOutcome[] out) {
        if (parts.isEmpty()) {
            return RequestKind.ANSWERED;
        }
        Answer answer = post(type, parts);
        if (answer.kind() != RequestKind.TOO_LARGE) {
            for (int i = 0; i < parts.size(); i++) {
                out[parts.get(i).index()] = answer.outcomes().get(i);
            }
            return answer.kind();
        }
        if (parts.size() == 1) {
            Part only = parts.getFirst();
            out[only.index()] = new ItemOutcome.Failure(OutboxStatus.BAD_REQUEST, tooLargeMessage(only.body().length));
            return RequestKind.ANSWERED;
        }
        int half = parts.size() / 2;
        RequestKind first = sendParts(type, parts.subList(0, half), out);
        if (first.stops()) {
            markNotSent(parts.subList(half, parts.size()), out);
            return first;
        }
        return sendParts(type, parts.subList(half, parts.size()), out);
    }

    /// Sends `parts` in one request, `{"items":[p1,p2,…]}` built by concatenation, and maps
    /// the answer to an outcome per part and how the request went as a whole.
    private Answer post(OutboxItemType type, List<Part> parts) {
        int count = parts.size();
        String token;
        try {
            token = tokenSource != null ? tokenSource.token() : staticAuthToken;
        } catch (Exception e) {
            return failed(count, OutboxStatus.GATEWAY_ERROR, "auth: " + Failures.describe(e));
        }
        HttpRequest request = buildRequest(type, body(parts), token);
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            return failed(count, OutboxStatus.GATEWAY_ERROR, "request: " + Failures.describe(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failed(count, OutboxStatus.GATEWAY_ERROR, "request: interrupted");
        }
        return classify(response, count);
    }

    /// The request body carrying `parts`; its length is what the cut counts.
    private static byte[] body(List<Part> parts) {
        int size = EMPTY_REQUEST_BYTES + Math.max(0, parts.size() - 1);
        for (Part p : parts) {
            size += p.body().length;
        }
        var body = new ByteArrayOutputStream(size);
        body.writeBytes("{\"items\":[".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                body.write(',');
            }
            body.writeBytes(parts.get(i).body());
        }
        body.writeBytes("]}".getBytes(StandardCharsets.UTF_8));
        return body.toByteArray();
    }

    /// A `DISPATCH_JOB` row's payload in the shape `POST /api/dispatch-jobs/batch` decodes (Go
    /// `normalizeDispatchJobPayload`). Every field is forwarded as the SDK wrote it (`connectionId`,
    /// `idempotencyKey`, `clientCode`/`clientId` and the rest are batch item fields already) except
    /// `metadata`: the batch takes a list of `{key, value}`, and the Laravel SDK before 2026-11-05 (and
    /// the TypeScript SDK) wrote an object. Such a row would fail its whole batch with a 400 and sit
    /// terminal `BAD_REQUEST`, so an object is turned into the list here, key-sorted (the order the
    /// singular route stores a metadata map in); a non-string value is carried as its JSON text.
    ///
    /// The row's own `client_id` column is not read: it is the outbox's owner (the SDK's configured
    /// FlowCatalyst client), not the job's business client, which the SDK writes in the payload as
    /// `clientCode`/`clientId`.
    ///
    /// Anything that does not parse, or has no object `metadata`, is returned verbatim: the platform's
    /// answer for it is the one to record.
    static String dispatchJobPayload(String raw) {
        try {
            if (!(Json.MAPPER.readTree(raw) instanceof ObjectNode fields) || !(fields.get("metadata") instanceof ObjectNode meta)) {
                return raw; // not an object, no metadata, or already a list / null / not metadata at all
            }
            ArrayNode list = Json.MAPPER.createArrayNode();
            meta.propertyNames().stream().sorted().forEach(key -> {
                JsonNode value = meta.get(key);
                list.addObject().put("key", key).put("value", value.isString() ? value.asString() : value.isNull() ? "" : value.toString());
            });
            fields.set("metadata", list);
            return Json.MAPPER.writeValueAsString(fields);
        } catch (JacksonException e) {
            return raw;
        }
    }

    private HttpRequest buildRequest(OutboxItemType type, byte[] body, String token) {
        var builder = HttpRequest.newBuilder(URI.create(platformBaseUrl + type.apiPath()))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json");
        if (token != null && !token.isEmpty()) {
            // Present-but-empty would be meaningful and distinct from
            // absent; an outbox token is never intentionally empty, so
            // blank is treated as absent.
            builder.header("Authorization", "Bearer " + token);
        }
        return builder.build();
    }

    private Answer classify(HttpResponse<String> response, int expectedCount) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return classifySuccess(response.body(), expectedCount);
        }
        if (status == 401) {
            if (tokenSource != null) {
                tokenSource.invalidate();
            }
            return failed(expectedCount, OutboxStatus.UNAUTHORIZED, "401");
        }
        if (status == 403) {
            return answered(expectedCount, OutboxStatus.FORBIDDEN, "403");
        }
        if (status == 400) {
            return answered(expectedCount, OutboxStatus.BAD_REQUEST, "400");
        }
        if (status == 413) {
            // The body is over the platform's cap: split (sendParts), never sent again as it
            // was. Should these outcomes ever be read, they are the retryable INTERNAL_ERROR
            // any other unmatched status gets.
            return new Answer(sameFailureForAll(expectedCount, OutboxStatus.INTERNAL_ERROR, "413"), RequestKind.TOO_LARGE);
        }
        if (status == 502 || status == 503 || status == 504) {
            return failed(expectedCount, OutboxStatus.GATEWAY_ERROR, String.valueOf(status));
        }
        // 404, 409, 422, 429, and any other 5xx: a transient rejection —
        // retryable, so a 429 burst or a flaky route never blocks a group
        // (spec §6, `TestSend_Transient4xxIsRetryable`).
        return failed(expectedCount, OutboxStatus.INTERNAL_ERROR, String.valueOf(status));
    }

    private Answer classifySuccess(String body, int expectedCount) {
        BatchResponse parsed;
        try {
            parsed = Json.MAPPER.readValue(body, BatchResponse.class);
        } catch (JacksonException e) {
            String snippet = body.length() > MAX_PARSE_ERROR_SNIPPET ? body.substring(0, MAX_PARSE_ERROR_SNIPPET) : body;
            return failed(expectedCount, OutboxStatus.INTERNAL_ERROR, "parse results: " + snippet);
        }
        List<ItemResult> results = parsed == null ? null : parsed.results();
        if (results == null || results.size() != expectedCount) {
            int got = results == null ? 0 : results.size();
            return failed(expectedCount, OutboxStatus.INTERNAL_ERROR,
                    "result count mismatch: got " + got + " for " + expectedCount + " items");
        }
        return new Answer(results.stream().<ItemOutcome>map(HttpDispatcher::toOutcome).toList(), RequestKind.ANSWERED);
    }

    /// The whole request failed in a way that is retried: every item gets `status`, and the
    /// batch stops.
    private static Answer failed(int count, OutboxStatus status, String message) {
        return new Answer(sameFailureForAll(count, status, message), RequestKind.FAILED);
    }

    /// The whole request was refused for good (400, 403): every item gets `status`, and the
    /// batch goes on.
    private static Answer answered(int count, OutboxStatus status, String message) {
        return new Answer(sameFailureForAll(count, status, message), RequestKind.ANSWERED);
    }

    private static ItemOutcome toOutcome(ItemResult r) {
        var status = OutboxStatus.parse(r.status());
        if (status.isEmpty()) {
            return new ItemOutcome.Failure(OutboxStatus.INTERNAL_ERROR, "unknown item status: " + r.status());
        }
        if (status.get() == OutboxStatus.SUCCESS) {
            return new ItemOutcome.Success();
        }
        String message = r.error() != null ? r.error() : r.status();
        return new ItemOutcome.Failure(status.get(), message);
    }

    private static List<ItemOutcome> sameFailureForAll(int count, OutboxStatus status, String message) {
        return Collections.<ItemOutcome>nCopies(count, new ItemOutcome.Failure(status, message));
    }

    private record BatchResponse(List<ItemResult> results) {
    }

    private record ItemResult(String id, String status, String error) {
    }
}
