package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.server.EnvReader;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.LongConsumer;

/// The payload configuration of a deployment (Go hand-off section 5), read once at
/// start-up:
///
/// | Variable | Default | Rule |
/// |---|---|---|
/// | `FC_PAYLOAD_STORE` | empty | empty: no store; `s3://bucket/prefix` or `file:///abs/path` ([ObjectStores]) |
/// | `FC_PAYLOAD_OFFLOAD_MIN_BYTES` | 5120 | a payload larger than this is offloaded; 0 stops offloading; negative or 1 to 2047 refused; with a store, below the inline maximum |
/// | `FC_PAYLOAD_INLINE_MAX_BYTES` | 1048576 | the largest payload kept in the database; 1 to 2 147 483 647 |
/// | `FC_PAYLOAD_MAX_BYTES` | 5000000 | the largest payload while offloading; 1 to 2 147 483 647; with a store, at least the inline maximum |
/// | `FC_PAYLOAD_CODEC` | `zstd` | `zstd` or `none`, exact once trimmed |
/// | `FC_PAYLOAD_CACHE_BYTES` | 67108864 | the cache bound; 0 disables it; negative refused |
/// | `FC_PAYLOAD_TABLE_WRITES` | false | the writers' switch: `1/true/yes/on`, `0/false/no/off`, case-insensitive |
/// | `FC_INGEST_BATCH_MAX_BYTES` | 16777216 | the batch routes' request cap; positive; at least twice [#largestPayload] |
///
/// Unlike the port's other numeric knobs ([EnvReader]'s silent fallback), a value that is
/// not a whole number, a codec or a boolean **stops the server**, and so does a
/// combination [#problems] refuses: these decide where payloads are kept and how large
/// they may be.
///
/// @param store the store URL, trimmed; `""` for none
/// @param offloadMinBytes a payload larger than this is offloaded while a store is configured; 0 never
/// @param inlineMaxBytes the largest payload kept in the database
/// @param maxBytes the largest payload accepted while offloading
/// @param codec the codec of new segments
/// @param cacheBytes the bound of the cache of resolved offloaded payloads; 0 disables it
/// @param tableWrites the writers' switch: store payloads as `msg_payloads` rows
/// @param ingestBatchMaxBytes the request body cap of the batch routes
public record PayloadConfig(String store, long offloadMinBytes, long inlineMaxBytes, long maxBytes,
                            PayloadCodec codec, long cacheBytes, boolean tableWrites, long ingestBatchMaxBytes) {

    public static final long DEFAULT_OFFLOAD_MIN_BYTES = 5120;
    /// The smallest threshold other than 0: under about 2 KB a store round trip costs
    /// more than it saves.
    public static final long MIN_OFFLOAD_MIN_BYTES = 2048;
    public static final long DEFAULT_INLINE_MAX_BYTES = 1L << 20;
    /// 5 MB, not 5 MiB, so a delivery in an envelope still fits a receiver's 5 MiB limit.
    public static final long DEFAULT_MAX_BYTES = 5_000_000;
    public static final long DEFAULT_CACHE_BYTES = 64L << 20;
    public static final long DEFAULT_INGEST_BATCH_MAX_BYTES = 16L << 20;
    /// What a route carrying one payload allows for the rest of its request, over twice
    /// the largest payload ([PayloadService#payloadRequestMaxBytes()]).
    public static final long PAYLOAD_REQUEST_OVERHEAD = 64L << 10;
    /// The largest value `msg_payloads.size` (INTEGER) holds.
    public static final long MAX_SIZE = Integer.MAX_VALUE;

    public PayloadConfig {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(codec, "codec");
    }

    /// Every default, no store, the switch off.
    public static PayloadConfig defaults() {
        return new PayloadConfig("", DEFAULT_OFFLOAD_MIN_BYTES, DEFAULT_INLINE_MAX_BYTES, DEFAULT_MAX_BYTES,
                PayloadCodec.ZSTD, DEFAULT_CACHE_BYTES, false, DEFAULT_INGEST_BATCH_MAX_BYTES);
    }

    /// The configuration the environment gives, over [#defaults()]. Throws
    /// [IllegalStateException] listing every problem (a value that does not parse, then
    /// every rule of [#problems] it breaks, with a store taken to be configured when
    /// `FC_PAYLOAD_STORE` is set), so a bad value stops the server.
    public static PayloadConfig fromEnv(EnvReader env) {
        var problems = new ArrayList<String>();
        var d = defaults();
        String store = env.get("FC_PAYLOAD_STORE").strip();
        long[] offload = {d.offloadMinBytes()};
        long[] inline = {d.inlineMaxBytes()};
        long[] max = {d.maxBytes()};
        long[] cache = {d.cacheBytes()};
        long[] batch = {d.ingestBatchMaxBytes()};
        wholeNumber(env, "FC_PAYLOAD_OFFLOAD_MIN_BYTES", problems, n -> offload[0] = n);
        wholeNumber(env, "FC_PAYLOAD_INLINE_MAX_BYTES", problems, n -> {
            if (n <= 0) {
                problems.add("FC_PAYLOAD_INLINE_MAX_BYTES=" + n + " must be positive");
            } else {
                inline[0] = n;
            }
        });
        wholeNumber(env, "FC_PAYLOAD_MAX_BYTES", problems, n -> {
            if (n <= 0) {
                problems.add("FC_PAYLOAD_MAX_BYTES=" + n + " must be positive");
            } else {
                max[0] = n;
            }
        });
        wholeNumber(env, "FC_PAYLOAD_CACHE_BYTES", problems, n -> cache[0] = n);
        wholeNumber(env, "FC_INGEST_BATCH_MAX_BYTES", problems, n -> {
            if (n <= 0) {
                problems.add("FC_INGEST_BATCH_MAX_BYTES=" + n + " must be positive");
            } else {
                batch[0] = n;
            }
        });
        PayloadCodec codec = d.codec();
        String codecValue = env.get("FC_PAYLOAD_CODEC").strip();
        if (!codecValue.isEmpty()) {
            var parsed = PayloadCodec.parse(codecValue);
            if (parsed.isEmpty()) {
                problems.add("FC_PAYLOAD_CODEC: unknown payload codec \"" + codecValue + "\": zstd or none");
            } else {
                codec = parsed.get();
            }
        }
        boolean tableWrites = d.tableWrites();
        String writes = env.get("FC_PAYLOAD_TABLE_WRITES").strip();
        if (!writes.isEmpty()) {
            switch (writes.toLowerCase(Locale.ROOT)) {
                case "1", "true", "yes", "on" -> tableWrites = true;
                case "0", "false", "no", "off" -> tableWrites = false;
                default -> problems.add("FC_PAYLOAD_TABLE_WRITES=\"" + writes + "\" is not a boolean (true or false)");
            }
        }
        var config = new PayloadConfig(store, offload[0], inline[0], max[0], codec, cache[0], tableWrites, batch[0]);
        if (problems.isEmpty()) {
            problems.addAll(config.problems(!store.isEmpty()));
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("payload configuration: " + String.join("; ", problems));
        }
        return config;
    }

    /// Reads a whole number of bytes when the variable is set; a value that is not one is
    /// a problem, not the default.
    private static void wholeNumber(EnvReader env, String name, List<String> problems, LongConsumer set) {
        String v = env.get(name).strip();
        if (v.isEmpty()) {
            return;
        }
        long n;
        try {
            n = Long.parseLong(v);
        } catch (NumberFormatException _) {
            problems.add(name + "=\"" + v + "\" is not a whole number of bytes");
            return;
        }
        set.accept(n);
    }

    /// The largest payload a deployment configured like this accepts (Go
    /// `largestPayload`, the one definition every limit reads): [#maxBytes] when, and
    /// only when, the switch is on **and** a store is configured **and** the threshold is
    /// not 0, because only then are payloads offloaded; otherwise every payload is kept
    /// in the database, so [#inlineMaxBytes].
    public long largestPayload(boolean hasStore) {
        return tableWrites && hasStore && offloadMinBytes > 0 ? maxBytes : inlineMaxBytes;
    }

    /// Every rule of the configuration this one breaks, empty when it is valid. `hasStore`
    /// says whether a payload store is configured.
    public List<String> problems(boolean hasStore) {
        var errs = new ArrayList<String>();
        if (offloadMinBytes < 0) {
            errs.add("FC_PAYLOAD_OFFLOAD_MIN_BYTES=" + offloadMinBytes + " is negative");
        } else if (offloadMinBytes > 0 && offloadMinBytes < MIN_OFFLOAD_MIN_BYTES) {
            errs.add("FC_PAYLOAD_OFFLOAD_MIN_BYTES=" + offloadMinBytes + " is too small: 0 (never offload) or at least "
                    + MIN_OFFLOAD_MIN_BYTES + " (under about 2 KB a store round trip costs more than it saves)");
        }
        if (inlineMaxBytes <= 0 || inlineMaxBytes > MAX_SIZE) {
            errs.add("FC_PAYLOAD_INLINE_MAX_BYTES=" + inlineMaxBytes + " is out of range: 1 to " + MAX_SIZE);
        }
        if (maxBytes <= 0 || maxBytes > MAX_SIZE) {
            errs.add("FC_PAYLOAD_MAX_BYTES=" + maxBytes + " is out of range: 1 to " + MAX_SIZE);
        }
        if (cacheBytes < 0) {
            errs.add("FC_PAYLOAD_CACHE_BYTES=" + cacheBytes + " is negative");
        }
        // A batch must carry at least one payload of the largest size: the outbox processor
        // sends data as a JSON string, and escaping can nearly double it.
        long largest = largestPayload(hasStore);
        if (ingestBatchMaxBytes < 2 * largest) {
            errs.add("FC_INGEST_BATCH_MAX_BYTES=" + ingestBatchMaxBytes + " is less than twice the largest payload accepted ("
                    + largest + " bytes): a payload sent as a JSON string can nearly double when escaped");
        }
        if (hasStore) {
            if (maxBytes < inlineMaxBytes) {
                errs.add("FC_PAYLOAD_MAX_BYTES=" + maxBytes + " is less than FC_PAYLOAD_INLINE_MAX_BYTES=" + inlineMaxBytes);
            }
            // A payload above the inline maximum must be offloaded, so the threshold must lie below it.
            if (offloadMinBytes > 0 && offloadMinBytes >= inlineMaxBytes) {
                errs.add("FC_PAYLOAD_OFFLOAD_MIN_BYTES=" + offloadMinBytes + " must be less than FC_PAYLOAD_INLINE_MAX_BYTES="
                        + inlineMaxBytes);
            }
        }
        return List.copyOf(errs);
    }
}
