package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.platform.shared.Failures;
import io.flowcatalyst.platform.shared.LogThrottle;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.zip.CRC32C;

/// Packs, stores and resolves the payloads of events and dispatch jobs (Go hand-off
/// `docs/java-handoff-2026-11-20-payload-table.md`). Built once at start-up and shared;
/// safe for concurrent use.
///
/// A payload is one `msg_payloads` row, written once. A row holds the payload's bytes as
/// text, or, when it was offloaded, a [PayloadRef] into a segment of the payload store.
/// [#prepare] decides per payload, packs the offloaded payloads of one write into one
/// segment per client and writes the segments **before** it returns any row, so a
/// reference is never inserted before its object exists; it never touches the database.
/// [#resolve] turns a row a reader selected back into the payload.
///
/// [#prepare] and [#resolve] block on the store: call them from a virtual thread or a
/// request worker, never from a Vert.x event loop, and never with a database transaction
/// open around [#prepare] (a writer inside one uses [#prepareInline]).
///
/// Payload bytes are never logged.
public final class PayloadService {

    private static final Logger LOG = LoggerFactory.getLogger(PayloadService.class);

    /// One "segment write failed" line per minute at most: it can fire per request while
    /// the store is down.
    private static final LogThrottle STORE_FAILURE_LOG = new LogThrottle(Duration.ofMinutes(1));

    private final PayloadConfig config;
    /// `null`: no store is configured, nothing is offloaded.
    private final ObjectStore store;
    private final PayloadCache cache;
    private final PayloadMetrics metrics = new PayloadMetrics();
    /// The outcomes of the store's operations, for [#health].
    private final PayloadHealth health = new PayloadHealth();
    private final Clock clock;
    private final Supplier<String> ids;

    private PayloadService(PayloadConfig config, ObjectStore store, Clock clock, Supplier<String> ids) {
        this.config = Objects.requireNonNull(config, "config");
        this.store = store;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.cache = new PayloadCache(config.cacheBytes());
    }

    /// The service a validated configuration describes, opening the store its URL names.
    /// An invalid configuration or an unusable store URL throws [IllegalStateException],
    /// so the server does not start. A store that is configured but cannot be used does
    /// not: the one check made of it here ([#checkAtStartup]) is recorded for [#health].
    /// Blocks for that check (up to a few seconds for S3's credential chain): call it at
    /// start-up, never from an event loop.
    public static PayloadService open(PayloadConfig config, Clock clock) {
        requireValid(config, !config.store().isEmpty());
        var service = new PayloadService(config, ObjectStores.open(config.store()).orElse(null), clock, Tsid::generate);
        service.logConfig();
        service.checkAtStartup();
        return service;
    }

    /// The service of a component built without the platform's (a test, a tool, a
    /// repository constructed over a bare data source): the default configuration and no
    /// store. It resolves a payload held in the database and answers an offloaded one with
    /// [ReadFailure.StoreNotConfigured], so such a component still reads legacy rows and
    /// rows whose payload is in the database. It logs nothing at construction.
    public static PayloadService none() {
        return new PayloadService(PayloadConfig.defaults(), null, Clock.systemUTC(), Tsid::generate);
    }

    /// The service over `store` (`null` for none) instead of the one the configuration
    /// names: for tests, with an in-memory or a failing store, a fixed clock and fixed ids.
    static PayloadService withStore(PayloadConfig config, ObjectStore store, Clock clock, Supplier<String> ids) {
        requireValid(config, store != null);
        return new PayloadService(config, store, clock, ids);
    }

    private static void requireValid(PayloadConfig config, boolean hasStore) {
        var problems = config.problems(hasStore);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("payload configuration: " + String.join("; ", problems));
        }
    }

    private void logConfig() {
        var log = LOG.atInfo()
                .addKeyValue("table_writes", config.tableWrites())
                .addKeyValue("inline_max_bytes", config.inlineMaxBytes())
                .addKeyValue("largest_payload_bytes", maxPayloadBytes())
                .addKeyValue("ingest_batch_max_bytes", config.ingestBatchMaxBytes());
        if (store == null) {
            log.setMessage("payload store: none configured; payloads are kept in the database").log();
            return;
        }
        log.setMessage("payload store: configured")
                .addKeyValue("store_kind", store.kind().wireName())
                .addKeyValue("location", store.location())
                .addKeyValue("offload_min_bytes", config.offloadMinBytes())
                .addKeyValue("max_bytes", config.maxBytes())
                .addKeyValue("codec", config.codec().wireName())
                .addKeyValue("cache_bytes", config.cacheBytes())
                .log();
    }

    // ── what the configuration decides ───────────────────────────────────

    /// The writers' switch (`FC_PAYLOAD_TABLE_WRITES`): store each payload as a
    /// `msg_payloads` row and point the event or job at it. The one place the switch is
    /// read. Off: the writers write the legacy shape.
    public boolean tableWrites() {
        return config.tableWrites();
    }

    /// Whether a payload store is configured. References are readable only when it is.
    public boolean storeConfigured() {
        return store != null;
    }

    /// The store's kind, when one is configured.
    public Optional<StoreKind> storeKind() {
        return store == null ? Optional.empty() : Optional.of(store.kind());
    }

    /// Whether payloads over the threshold go to the store: a store, and a threshold that
    /// is not 0.
    boolean offloading() {
        return store != null && config.offloadMinBytes() > 0;
    }

    /// The largest payload accepted ([PayloadConfig#largestPayload]): the offloading
    /// maximum only with the switch on, a store and a threshold that is not 0; the inline
    /// maximum otherwise. It holds whatever the switch says: a route refuses a larger
    /// payload with `PAYLOAD_TOO_LARGE` ([#checkSize]) before it writes either shape.
    public long maxPayloadBytes() {
        return config.largestPayload(store != null);
    }

    /// The largest payload [#prepare] stores: [#maxPayloadBytes] as if the switch were on.
    private long storableBytes() {
        return offloading() ? config.maxBytes() : config.inlineMaxBytes();
    }

    /// A payload of `n` bytes refused for being larger than [#maxPayloadBytes]; empty when
    /// it is not.
    public Optional<Refusal.TooLarge> checkSize(long n) {
        long limit = maxPayloadBytes();
        return n > limit ? Optional.of(new Refusal.TooLarge(n, limit)) : Optional.empty();
    }

    /// The request body cap of a route that takes a batch of payloads
    /// (`FC_INGEST_BATCH_MAX_BYTES`), at least twice [#maxPayloadBytes].
    public long batchRequestMaxBytes() {
        return config.ingestBatchMaxBytes();
    }

    /// The request body cap of a route that carries one payload: twice
    /// [#maxPayloadBytes], because a payload sent as a JSON string can nearly double when
    /// escaped, plus [PayloadConfig#PAYLOAD_REQUEST_OVERHEAD] for the rest of the request.
    public long payloadRequestMaxBytes() {
        return 2 * maxPayloadBytes() + PayloadConfig.PAYLOAD_REQUEST_OVERHEAD;
    }

    /// The service's series, for the shared registry.
    public PayloadMetrics metrics() {
        return metrics;
    }

    // ── health ───────────────────────────────────────────────────────────

    /// The store's health at the service clock's current time (Go hand-off section 13):
    /// no store is [PayloadHealth.Status#NOT_CONFIGURED], a healthy state; a write, read or
    /// start-up check that failed within [PayloadHealth#WINDOW] is
    /// [PayloadHealth.Status#DEGRADED]; anything else [PayloadHealth.Status#UP]. Derived
    /// from the outcomes of the operations already made: it never calls the store and
    /// holds a lock for a few field reads only.
    public PayloadHealth.Report health() {
        if (store == null) {
            return PayloadHealth.notConfigured();
        }
        return health.report(clock.instant(), store.kind().wireName(), config.tableWrites() && offloading());
    }

    /// The store's one start-up check ([ObjectStore#startupCheck]), its outcome recorded
    /// for [#health]. Never fails the start: a store that cannot be used is reported
    /// `DEGRADED` and its writes fall back to the database.
    void checkAtStartup() {
        if (store == null) {
            return;
        }
        switch (store.startupCheck()) {
            case ObjectStore.StartupCheck.Proven _ -> health.success(clock.instant());
            case ObjectStore.StartupCheck.Unproven _ -> {
                // nothing shown either way: health learns from the first write or read
            }
            case ObjectStore.StartupCheck.Failed(String reason) -> {
                health.failure(clock.instant(), PayloadHealth.Operation.STARTUP);
                LOG.atError().setMessage("payload store: start-up check failed; health reports the store DEGRADED "
                                + "and writes fall back to the database")
                        .addKeyValue("store_kind", store.kind().wireName())
                        .addKeyValue("reason", reason)
                        .log();
            }
        }
    }

    // ── writing ──────────────────────────────────────────────────────────

    /// Decides, for each payload of one write (one batch, one request), whether it is
    /// kept in the database or offloaded, writes the offloaded ones to the store, and
    /// returns, in the order of `items`, the row to insert or the reason it cannot be
    /// stored. It inserts nothing.
    ///
    ///   1. Larger than the largest payload with the switch on: [Refusal.TooLarge].
    ///   2. Not UTF-8, or a NUL byte: [Refusal.NotText].
    ///   3. A new payload id. With a store, a threshold that is not 0 and a length greater
    ///      than the threshold (exactly the threshold stays): to be offloaded, grouped by
    ///      client in order of first appearance. Otherwise the row holds the bytes.
    ///   4. Each client's group is compressed payload by payload into one segment, keyed
    ///      `v1/<client segment>/<UTC date of this write>/<segment id>`, and written.
    ///      Written: each row holds its reference. Not written: each payload up to the
    ///      inline maximum is kept in its row instead (counted in
    ///      `fc_payload_inline_fallback_total`), a larger one is
    ///      [Refusal.StoreUnavailable], retryable.
    ///
    /// Every store write is finished before this returns.
    public List<Result<PayloadRow, Refusal>> prepare(List<PayloadItem> items) {
        var out = new ArrayList<Result<PayloadRow, Refusal>>(items.size());
        long max = storableBytes();
        // Offloaded items by client (the raw id, null for none), clients in order of first appearance.
        var groups = new LinkedHashMap<String, List<Integer>>();
        var ids = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            byte[] data = items.get(i).bytes();
            out.add(null);
            if (data.length > max) {
                out.set(i, Result.err(new Refusal.TooLarge(data.length, max)));
                continue;
            }
            String text;
            switch (text(data)) {
                case Result.Ok<String, Refusal.NotText>(String s) -> text = s;
                case Result.Err<String, Refusal.NotText>(Refusal.NotText why) -> {
                    out.set(i, Result.err(why));
                    continue;
                }
            }
            ids[i] = this.ids.get();
            if (offloading() && data.length > config.offloadMinBytes()) {
                groups.computeIfAbsent(items.get(i).clientId(), _ -> new ArrayList<>()).add(i);
                continue;
            }
            out.set(i, Result.ok(inlineRow(ids[i], items.get(i), text)));
        }
        if (groups.isEmpty()) {
            return out;
        }

        LocalDate writeDate = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        int failedSegments = 0;
        int keptInline = 0;
        int refused = 0;
        IOException firstFailure = null;
        for (var group : groups.entrySet()) {
            List<Integer> idx = group.getValue();
            String key = PayloadKeys.segmentKey(group.getKey(), writeDate, this.ids.get());
            List<PayloadRef> refs;
            try {
                refs = writeSegment(key, items, idx);
            } catch (IOException e) {
                failedSegments++;
                if (firstFailure == null) {
                    firstFailure = e;
                }
                for (int i : idx) {
                    var item = items.get(i);
                    if (item.bytes().length <= config.inlineMaxBytes()) {
                        out.set(i, Result.ok(inlineRow(ids[i], item, new String(item.bytes(), StandardCharsets.UTF_8))));
                        metrics.inlineFallback.increment();
                        keptInline++;
                    } else {
                        out.set(i, Result.err(new Refusal.StoreUnavailable(item.bytes().length, config.inlineMaxBytes(),
                                Failures.describe(e))));
                        refused++;
                    }
                }
                continue;
            }
            for (int j = 0; j < idx.size(); j++) {
                int i = idx.get(j);
                var item = items.get(i);
                PayloadRef ref = refs.get(j);
                out.set(i, Result.ok(new PayloadRow(ids[i], item.createdAt(), new PayloadRow.Content.Offloaded(ref),
                        item.bytes().length)));
                metrics.offloaded.increment();
                metrics.offloadedRawBytes.add(item.bytes().length);
                metrics.offloadedStoredBytes.add(ref.length());
            }
        }
        if (firstFailure != null) {
            var held = STORE_FAILURE_LOG.admit();
            if (held.isPresent()) {
                LOG.atWarn().setMessage("payload store: segment write failed; payloads kept in the database where they fit")
                        .addKeyValue("segments_failed", failedSegments)
                        .addKeyValue("kept_inline", keptInline)
                        .addKeyValue("refused", refused)
                        .addKeyValue("held_back", held.getAsLong())
                        .setCause(firstFailure)
                        .log();
            }
        }
        return out;
    }

    /// [#prepare] for a writer that may not call the store: one inside a database
    /// transaction (the platform's own events, written in the use case's transaction).
    /// Every row holds its bytes, whatever the threshold; over the inline maximum is
    /// [Refusal.TooLarge], not text is [Refusal.NotText]. Nothing is written anywhere.
    public List<Result<PayloadRow, Refusal>> prepareInline(List<PayloadItem> items) {
        var out = new ArrayList<Result<PayloadRow, Refusal>>(items.size());
        for (var item : items) {
            byte[] data = item.bytes();
            if (data.length > config.inlineMaxBytes()) {
                out.add(Result.err(new Refusal.TooLarge(data.length, config.inlineMaxBytes())));
                continue;
            }
            out.add(switch (text(data)) {
                case Result.Ok<String, Refusal.NotText>(String s) -> Result.ok(inlineRow(ids.get(), item, s));
                case Result.Err<String, Refusal.NotText>(Refusal.NotText why) -> Result.err(why);
            });
        }
        return out;
    }

    private static PayloadRow inlineRow(String id, PayloadItem item, String text) {
        return new PayloadRow(id, item.createdAt(), new PayloadRow.Content.Inline(text), item.bytes().length);
    }

    /// The payload as text, or why `msg_payloads.data` (TEXT) cannot hold it: bytes that
    /// are not valid UTF-8 (strictly: no overlong forms, no surrogates), or a NUL byte.
    /// Checked for an offloaded payload too.
    static Result<String, Refusal.NotText> text(byte[] data) {
        for (byte b : data) {
            if (b == 0) {
                return Result.err(new Refusal.NotText("contains a NUL byte"));
            }
        }
        try {
            String s = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data))
                    .toString();
            return Result.ok(s);
        } catch (CharacterCodingException _) {
            return Result.err(new Refusal.NotText("not valid UTF-8"));
        }
    }

    /// Compresses `items[idx…]` one after the other into one segment (no header, no index,
    /// no padding: each reference carries its own range), writes it under `key` and
    /// returns each payload's reference.
    private List<PayloadRef> writeSegment(String key, List<PayloadItem> items, List<Integer> idx) throws IOException {
        var segment = new ByteArrayOutputStream();
        var refs = new ArrayList<PayloadRef>(idx.size());
        for (int i : idx) {
            byte[] stored = config.codec().encode(items.get(i).bytes());
            refs.add(new PayloadRef(key, segment.size(), stored.length, config.codec(), crc32c(stored)));
            segment.writeBytes(stored);
        }
        long start = System.nanoTime();
        try {
            store.put(key, segment.toByteArray());
        } catch (IOException e) {
            metrics.putErrors.increment();
            health.failure(clock.instant(), PayloadHealth.Operation.PUT);
            throw e;
        } finally {
            metrics.put.observe((System.nanoTime() - start) / 1e9);
        }
        health.success(clock.instant());
        return refs;
    }

    static int crc32c(byte[] bytes) {
        var crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }

    // ── reading ──────────────────────────────────────────────────────────

    /// The payload of a row a reader selected (Go hand-off section 4.4), in this order:
    ///
    ///   1. The row holds the bytes: they are the payload. No row, or neither data nor
    ///      ref: [ReadFailure.Missing].
    ///   2. A reference and no store configured: [ReadFailure.StoreNotConfigured].
    ///   3. The cache, by payload id.
    ///   4. The reference parsed; malformed is missing.
    ///   5. `length` bytes read at `offset`: no such object is missing, any other store
    ///      failure is [ReadFailure.StoreUnavailable] (retryable).
    ///   6. Fewer or more bytes than `length`: missing.
    ///   7. Their CRC-32C not the reference's: missing.
    ///   8. Decoded into at most the row's `size` bytes; a decode error or another length
    ///      is missing.
    ///   9. Cached (a copy), returned.
    ///
    /// A missing payload is counted (`fc_payload_missing_total`) and logged at error with
    /// the payload id, the key and the reason, never the bytes.
    public Result<byte[], ReadFailure> resolve(StoredPayload stored) {
        return switch (stored) {
            case StoredPayload.Inline(String _, String data) -> Result.ok(data.getBytes(StandardCharsets.UTF_8));
            case StoredPayload.Absent(String id, String reason) -> missing(id, null, reason);
            case StoredPayload.Offloaded(String id, String ref, int size) -> resolveOffloaded(id, ref, size);
        };
    }

    private Result<byte[], ReadFailure> resolveOffloaded(String id, String storedRef, int size) {
        if (store == null) {
            return Result.err(new ReadFailure.StoreNotConfigured(id));
        }
        var cached = cache.get(id);
        if (cached.isPresent()) {
            metrics.cacheHits.increment();
            return Result.ok(cached.get());
        }
        PayloadRef ref;
        switch (PayloadRef.parse(storedRef)) {
            case Result.Ok<PayloadRef, PayloadRef.Malformed>(PayloadRef r) -> ref = r;
            case Result.Err<PayloadRef, PayloadRef.Malformed>(PayloadRef.Malformed m) -> {
                return missing(id, null, m.reason());
            }
        }
        ObjectStore.Range range;
        long start = System.nanoTime();
        try {
            range = store.getRange(ref.key(), ref.offset(), ref.length());
        } catch (IOException e) {
            metrics.getErrors.increment();
            health.failure(clock.instant(), PayloadHealth.Operation.GET);
            return Result.err(new ReadFailure.StoreUnavailable(id, Failures.describe(e)));
        } finally {
            metrics.get.observe((System.nanoTime() - start) / 1e9);
        }
        // The store answered: an object that is not there, or whose bytes are then found
        // short, damaged or undecodable, is a missing payload, not an unreachable store.
        health.success(clock.instant());
        byte[] bytes;
        switch (range) {
            case ObjectStore.Range.NotFound _ -> {
                return missing(id, ref.key(), "object not found");
            }
            case ObjectStore.Range.Bytes(byte[] b) -> bytes = b;
        }
        if (bytes.length != ref.length()) {
            return missing(id, ref.key(), "range read " + bytes.length + " bytes, want " + ref.length());
        }
        if (crc32c(bytes) != ref.crc32c()) {
            return missing(id, ref.key(), "checksum mismatch");
        }
        return switch (ref.codec().decode(bytes, size)) {
            case Result.Err<byte[], PayloadCodec.Undecodable>(PayloadCodec.Undecodable why) ->
                    missing(id, ref.key(), why.reason());
            case Result.Ok<byte[], PayloadCodec.Undecodable>(byte[] payload) -> {
                cache.put(id, payload); // the cache keeps a copy of its own
                yield Result.ok(payload);
            }
        };
    }

    private Result<byte[], ReadFailure> missing(String id, String key, String reason) {
        metrics.missing.increment();
        // Per payload, unthrottled: each one names a payload an operator must repair.
        LOG.atError().setMessage("payload missing")
                .addKeyValue("payload_id", id)
                .addKeyValue("key", key == null ? "" : key)
                .addKeyValue("reason", reason)
                .log();
        return Result.err(new ReadFailure.Missing(id, key, reason));
    }

    /// The cache: for tests.
    PayloadCache cache() {
        return cache;
    }
}
