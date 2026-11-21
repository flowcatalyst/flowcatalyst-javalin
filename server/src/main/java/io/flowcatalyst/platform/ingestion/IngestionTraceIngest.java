package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.ingestion.IngestionTrace.LogRecord;
import io.flowcatalyst.platform.ingestion.IngestionTrace.Window;
import io.flowcatalyst.sdk.tsid.Tsid;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/// What the platform does with a batch of trace records a runtime ships
/// (`docs/spec/ingestion.md` §14.5; Go `runtimeapi/traces.go`): the acceptance
/// rule, the clamp of a runtime's clock, the per-ingestion rate cap, the
/// truncations and the ids. Whatever it does not store is counted as dropped,
/// never an error: tracing must not fail a runtime's work.
public final class IngestionTraceIngest {

    /// A runtime-supplied record id that is kept (as `itr_<id>`): a UUID or ULID, or any similar opaque token.
    private static final Pattern RECORD_ID = Pattern.compile("[0-9A-Za-z_-]{16,64}");

    private IngestionTraceIngest() {
    }

    /// One record as the runtime sent it.
    ///
    /// @param id      the runtime's id for the record, the same on every retry of its batch; `""` for none
    /// @param at      unix milliseconds, the runtime's clock
    /// @param rawData the record's `data` exactly as sent (its JSON text); `null` when absent
    public record Sent(String id, String ingestionId, long version, String windowId, String captureId, long at, String kind,
                       String level, String message, String rawData) {
        public Sent {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(ingestionId, "ingestionId");
            Objects.requireNonNull(windowId, "windowId");
            Objects.requireNonNull(captureId, "captureId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(level, "level");
            Objects.requireNonNull(message, "message");
        }
    }

    /// What a batch comes to: the records to store, in the batch's order, and how many were dropped.
    public record Outcome(List<LogRecord> keep, int dropped) {
        public Outcome {
            keep = List.copyOf(keep);
        }
    }

    /// Applies the acceptance rule, the clamp, the truncations and the rate cap
    /// to `records`, as of `now` (the platform's clock, not the database's: a
    /// runtime's `at` is compared with the platform's own time). A record is
    /// kept only for an ingestion that has a window, under that window's id, with
    /// a positive time, a kind of the contract and a capture id, dated (after
    /// the clamp) no later than the window's hard stop plus [IngestionTrace#ACCEPT_SLACK];
    /// an ingestion then takes at most its tokens of [RateLimiter], the rest of
    /// its records dropped. Nothing checks that the runtime holds the
    /// ingestion's lease, carries its kind, or that the window is open now (Go's rule).
    ///
    /// @param windows each named ingestion's window, by ingestion id (none: never switched on)
    public static Outcome accept(String runtimeId, List<Sent> records, Map<String, Window> windows, Instant now,
                                 RateLimiter limiter) {
        List<LogRecord> keep = new ArrayList<>(records.size());
        Map<String, List<Integer>> perIngestion = new LinkedHashMap<>();
        int dropped = 0;
        for (Sent r : records) {
            Window w = windows.get(r.ingestionId());
            if (w == null || !r.windowId().equals(w.windowId()) || r.at() <= 0 || IngestionTrace.Kind.fromWire(r.kind()).isEmpty()
                    || GoText.trimSpace(r.captureId()).isEmpty()) {
                dropped++;
                continue;
            }
            Optional<Instant> at = recordAt(r.at(), now);
            if (at.isEmpty() || at.get().isAfter(w.hardStop().plus(IngestionTrace.ACCEPT_SLACK))) {
                dropped++;
                continue;
            }
            perIngestion.computeIfAbsent(r.ingestionId(), k -> new ArrayList<>()).add(keep.size());
            keep.add(newRecord(runtimeId, r, at.get(), now));
        }
        // The per-ingestion rate cap: the excess counts as dropped.
        boolean[] overRate = new boolean[keep.size()];
        int over = 0;
        for (var e : perIngestion.entrySet()) {
            List<Integer> idx = e.getValue();
            int allowed = limiter.take(e.getKey(), idx.size(), now);
            for (int k = allowed; k < idx.size(); k++) {
                overRate[idx.get(k)] = true;
                over++;
            }
        }
        if (over > 0) {
            List<LogRecord> kept = new ArrayList<>(keep.size() - over);
            for (int k = 0; k < keep.size(); k++) {
                if (!overRate[k]) kept.add(keep.get(k));
            }
            keep = kept;
            dropped += over;
        }
        return new Outcome(keep, dropped);
    }

    /// A record's runtime-supplied time (unix milliseconds) bounded by its
    /// arrival `now` (Go `traceRecordAt`): later than `now` plus
    /// [IngestionTrace#AT_FUTURE_SKEW] is clamped to `now` (a runtime clock
    /// running ahead must not place records in the future, nor pass the
    /// acceptance rule after a window closed); older than `now` less
    /// [IngestionTrace#AT_MAX_AGE] is refused (empty). Retention reads
    /// `created_at`, never this.
    public static Optional<Instant> recordAt(long ms, Instant now) {
        Instant at = Instant.ofEpochMilli(ms);
        if (at.isAfter(now.plus(IngestionTrace.AT_FUTURE_SKEW))) return Optional.of(now);
        if (at.isBefore(now.minus(IngestionTrace.AT_MAX_AGE))) return Optional.empty();
        return Optional.of(at);
    }

    /// The `data` of each record of a batch body exactly as sent, in the order of
    /// `records` (`null` for a record without one): what Go's `json.RawMessage`
    /// holds, whose size the 80 KiB bound measures. The body is valid JSON (it was
    /// read already); the last `records` and the last `data` of a record count, as
    /// the JSON reader keeps the last of a key given twice.
    public static List<String> rawData(String body) {
        List<GoJson.Member> top = GoJson.members(body);
        String records = null;
        if (top != null) {
            for (GoJson.Member m : top) {
                if (m.key().equals("records")) records = m.raw();
            }
        }
        List<String> items = records == null ? null : GoJson.elements(records);
        if (items == null) return List.of();
        List<String> out = new ArrayList<>(items.size());
        for (String item : items) {
            List<GoJson.Member> fields = GoJson.members(item);
            String data = null;
            if (fields != null) {
                for (GoJson.Member m : fields) {
                    if (m.key().equals("data")) data = m.raw();
                }
            }
            out.add(data);
        }
        return out;
    }

    /// The stored id (Go `traceRecordID`): `itr_` and the runtime's id when it sent
    /// a usable one (so a retried batch is stored once: the insert skips an id it
    /// already holds), else a fresh platform id.
    public static String recordId(String runtimeRecordId) {
        if (RECORD_ID.matcher(runtimeRecordId).matches()) return IngestionTrace.RECORD_ID_PREFIX + "_" + runtimeRecordId;
        return Tsid.generateWithPrefix(IngestionTrace.RECORD_ID_PREFIX);
    }

    /// `r` as stored (Go `newTraceRecord`): the truncations of design section 4
    /// and the id. A level that is not `info`, `warn` or `error` is `info`; the
    /// version is clamped to 0..2^30.
    public static LogRecord newRecord(String runtimeId, Sent r, Instant at, Instant now) {
        return new LogRecord(recordId(r.id()), r.ingestionId(), (int) Math.min(Math.max(r.version(), 0), 1L << 30), r.windowId(),
                cutRunes(cleanText(r.captureId()), IngestionTrace.MAX_ID_LENGTH),
                cutRunes(cleanText(runtimeId), IngestionTrace.MAX_ID_LENGTH), r.kind(),
                IngestionTrace.Level.orInfo(r.level()).wire(),
                cutRunes(cleanText(r.message()), IngestionTrace.MAX_MESSAGE), data(r.rawData(), IngestionTrace.MAX_DATA), at, now);
    }

    /// The record's data as stored (Go `traceData`): `null` when absent, `null`
    /// or not JSON; the stub `{"truncated":true,"bytes":N}` when the JSON as sent
    /// (white space trimmed) is over `maxBytes` bytes; else the text as sent with
    /// every NUL escape (backslash, `u0000`) replaced by U+FFFD (Postgres refuses a NUL in `jsonb`).
    /// The replacement is of the six characters wherever they stand, as Go's is.
    public static String data(String raw, int maxBytes) {
        if (raw == null) return null;
        String t = trimJsonSpace(raw);
        if (t.isEmpty() || t.equals("null")) return null;
        int bytes = t.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > maxBytes) return "{\"truncated\":true,\"bytes\":" + bytes + "}";
        return t.replace("\\u0000", "�");
    }

    /// Go's `bytes.TrimSpace` on JSON text, which can only hold ASCII white space outside its value.
    private static String trimJsonSpace(String s) {
        int a = 0;
        int b = s.length();
        while (a < b && isAsciiSpace(s.charAt(a))) a++;
        while (b > a && isAsciiSpace(s.charAt(b - 1))) b--;
        return s.substring(a, b);
    }

    private static boolean isAsciiSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == 0x0B || c == '\f';
    }

    /// Text without NULs (Postgres refuses them in text) and without what is not
    /// UTF-8 (Go `cleanText`): a lone surrogate, which Go's decoder reads as
    /// U+FFFD, is U+FFFD here too.
    public static String cleanText(String s) {
        StringBuilder b = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean pair = Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
            if (c == '\0' || (Character.isSurrogate(c) && !pair)) {
                if (b == null) b = new StringBuilder(s.length()).append(s, 0, i);
                if (c != '\0') b.append('�');
                continue;
            }
            if (b != null) {
                b.append(c);
                if (pair) b.append(s.charAt(++i));
            } else if (pair) {
                i++;
            }
        }
        return b == null ? s : b.toString();
    }

    /// `s` cut to at most `n` characters (code points; Go `cutRunes`).
    public static String cutRunes(String s, int n) {
        if (s.length() <= n || s.codePointCount(0, s.length()) <= n) return s;
        return s.substring(0, s.offsetByCodePoints(0, n));
    }

    /// The per-ingestion token bucket (Go `traceRateLimiter`, design section 4):
    /// [IngestionTrace#MAX_RECORDS_PER_SEC] records a second, a burst of one
    /// second's worth, in memory per platform process. Deliberately not shared:
    /// with N platform instances an ingestion can store up to N times as many. It
    /// bounds a runaway; it is not a quota. Its buckets are never forgotten, as Go's.
    public static final class RateLimiter {

        private static final double RATE = IngestionTrace.MAX_RECORDS_PER_SEC;

        private final Map<String, double[]> tokens = new HashMap<>();
        private final Map<String, Instant> last = new HashMap<>();

        /// Grants up to `n` records to the ingestion at `now`, and answers how many.
        /// Time running backwards refills nothing.
        public synchronized int take(String ingestionId, int n, Instant now) {
            double[] t = tokens.get(ingestionId);
            if (t == null) {
                t = new double[]{RATE};
                tokens.put(ingestionId, t);
                last.put(ingestionId, now);
            }
            Duration d = Duration.between(last.get(ingestionId), now);
            double elapsed = d.getSeconds() + d.getNano() / 1e9;
            if (elapsed > 0) {
                t[0] = Math.min(RATE, t[0] + elapsed * RATE);
                last.put(ingestionId, now);
            }
            int granted = Math.min(n, (int) t[0]);
            t[0] -= granted;
            return granted;
        }
    }
}
