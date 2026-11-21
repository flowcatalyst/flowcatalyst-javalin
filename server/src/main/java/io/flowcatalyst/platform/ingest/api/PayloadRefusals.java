package io.flowcatalyst.platform.ingest.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;

import java.util.Map;

/// How an ingest route answers a payload the payload service would not store
/// (payload-store spec, "Writers"; `docs/spec/sdk-ingest.md` §2.1). Only the payload
/// table's writes refuse a payload (`FC_PAYLOAD_TABLE_WRITES` on).
///
/// | Refusal | Batch slot | Single route |
/// |---|---|---|
/// | [Refusal.TooLarge] | `BAD_REQUEST`, `PAYLOAD_TOO_LARGE: …` | 400 `PAYLOAD_TOO_LARGE` |
/// | [Refusal.NotText] | `BAD_REQUEST`, `PAYLOAD_NOT_TEXT: …` | 400 `PAYLOAD_NOT_TEXT` |
/// | [Refusal.StoreUnavailable] | `INTERNAL_ERROR`, `PAYLOAD_STORE_UNAVAILABLE: …` | 503 `PAYLOAD_STORE_UNAVAILABLE` |
///
/// `BAD_REQUEST` is terminal for an outbox processor and `INTERNAL_ERROR` retried. The
/// store's own failure is never in the answer: it is logged by the payload service.
public final class PayloadRefusals {

    /// What a caller is told when the store could not be written.
    static final String STORE_UNAVAILABLE_MESSAGE =
            "the payload store could not be written and the payload is too large to keep in the database; send it again later";

    private PayloadRefusals() {
    }

    /// The batch slot of item `id` whose payload was refused: its status and an error
    /// starting with the refusal's code.
    public static IngestApi.BatchResultItem slot(String id, Refusal why) {
        return switch (why) {
            case Refusal.TooLarge _, Refusal.NotText _ ->
                    new IngestApi.BatchResultItem(id, "BAD_REQUEST", why.code() + ": " + why.message());
            case Refusal.StoreUnavailable _ ->
                    new IngestApi.BatchResultItem(id, "INTERNAL_ERROR", why.code() + ": " + STORE_UNAVAILABLE_MESSAGE);
        };
    }

    /// The error of an item whose payload was refused, starting with the refusal's code
    /// (Go `PayloadItemResult`'s message): the ingestion runtime's jobs call answers it in
    /// the record's own result.
    public static String itemError(Refusal why) {
        return switch (why) {
            case Refusal.TooLarge _, Refusal.NotText _ -> why.code() + ": " + why.message();
            case Refusal.StoreUnavailable _ -> why.code() + ": " + STORE_UNAVAILABLE_MESSAGE;
        };
    }

    /// Answers a single route whose payload was refused, in the error envelope.
    public static void write(Exchange ctx, Refusal why) {
        switch (why) {
            case Refusal.TooLarge _, Refusal.NotText _ ->
                    HttpError.write(ctx, 400, why.code(), why.message(), Map.of());
            case Refusal.StoreUnavailable _ ->
                    HttpError.write(ctx, 503, why.code(), STORE_UNAVAILABLE_MESSAGE, Map.of());
        }
    }
}
