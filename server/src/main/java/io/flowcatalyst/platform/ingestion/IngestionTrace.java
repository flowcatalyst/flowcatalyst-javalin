package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.server.EnvReader;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/// The platform side of ingestion traces (`docs/spec/ingestion.md` §14; Go
/// `trace.go`, `docs/ingestion-trace-design.md`): the window an operator
/// switches on for an ingestion, the records the runtimes ship, the limits
/// around both, and what a reader without `platform:ingestion:trace:view-bodies`
/// may not see of a record.
public final class IngestionTrace {

    /// The window lengths an operator may choose: 1, 5 and 15 minutes. The
    /// longest is the cap ([#MAX_WINDOW_SECS]).
    public static final int WINDOW_SECS_60 = 60;
    public static final int WINDOW_SECS_300 = 300;
    public static final int WINDOW_SECS_900 = 900;
    public static final int MAX_WINDOW_SECS = WINDOW_SECS_900;

    /// What a request that names neither gets: a minute, a capture every 5 seconds.
    public static final int DEFAULT_WINDOW_SECS = WINDOW_SECS_60;
    public static final int DEFAULT_SAMPLE_EVERY_SECS = 5;
    /// The bounds of `sampleEverySecs`: a runtime starts a capture of an ingestion at most this often.
    public static final int MIN_SAMPLE_EVERY_SECS = 1;
    public static final int MAX_SAMPLE_EVERY_SECS = 60;

    /// What is added to a window's hard stop for a runtime to learn of it
    /// (`FC_INGESTION_TRACE_PICKUP_GRACE`): one production sync, the runtime's
    /// capture counting from the moment it first sees the window.
    public static final Duration DEFAULT_PICKUP_GRACE = Duration.ofMinutes(2);
    /// How long records are kept (`FC_INGESTION_TRACE_RETENTION_DAYS`).
    public static final int DEFAULT_RETENTION_DAYS = 7;

    /// How long after a window's hard stop a record is still accepted: records
    /// captured just before the stop and still queued in a runtime.
    public static final Duration ACCEPT_SLACK = Duration.ofSeconds(10);
    /// A record's runtime-supplied `at` later than its arrival by more than this is
    /// clamped to the arrival (a runtime clock running ahead).
    public static final Duration AT_FUTURE_SKEW = Duration.ofMinutes(1);
    /// A record's `at` older than its arrival by more than this is dropped (a clock
    /// far behind, or a record held through a long outage). Retention never reads `at`.
    public static final Duration AT_MAX_AGE = Duration.ofHours(1);

    /// The limits of one `POST /traces` batch and of one record in it.
    public static final int MAX_BATCH_RECORDS = 500;
    public static final long MAX_BATCH_BYTES = 1L << 20;
    /// Per ingestion, per platform process.
    public static final int MAX_RECORDS_PER_SEC = 50;
    /// Characters of a message.
    public static final int MAX_MESSAGE = 1000;
    /// Bytes of a record's data (its JSON as sent) above which it is stored as a stub.
    public static final int MAX_DATA = 80 << 10;
    /// Characters of a runtime-supplied capture or runtime id.
    public static final int MAX_ID_LENGTH = 100;

    /// The page of a trace-log read.
    public static final int DEFAULT_LOG_LIMIT = 100;
    public static final int MAX_LOG_LIMIT = 500;

    /// The TSID prefix of a window id (`itw_…`).
    public static final String WINDOW_ID_PREFIX = "itw";
    /// The TSID prefix of a stored record (`itr_…`); not an entity type of its own:
    /// a record is append-only and never addressed by a typed client.
    public static final String RECORD_ID_PREFIX = "itr";

    private IngestionTrace() {
    }

    /// The kinds of record a runtime ships (the contract's section 4).
    public enum Kind {
        POLL("poll"), EXCHANGE("exchange"), HTTP("http"), ERROR("error");

        private final String wire;

        Kind(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /// The kind named `s` exactly; empty for any other text (Go `ValidTraceKind`).
        public static Optional<Kind> fromWire(String s) {
            for (Kind k : values()) {
                if (k.wire.equals(s)) return Optional.of(k);
            }
            return Optional.empty();
        }
    }

    /// A record's level; any other text a runtime sends is stored as `info`.
    public enum Level {
        INFO("info"), WARN("warn"), ERROR("error");

        private final String wire;

        Level(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        /// The level named `s` exactly, else [#INFO] (Go `ValidTraceLevel` and the default of `newTraceRecord`).
        public static Level orInfo(String s) {
            for (Level l : values()) {
                if (l.wire.equals(s)) return l;
            }
            return INFO;
        }
    }

    /// Whether `n` is one of the window lengths (Go `ValidTraceWindowSecs`).
    public static boolean validWindowSecs(long n) {
        return n == WINDOW_SECS_60 || n == WINDOW_SECS_300 || n == WINDOW_SECS_900;
    }

    /// The trace settings, read once at startup.
    ///
    /// @param pickupGrace `FC_INGESTION_TRACE_PICKUP_GRACE` (a Go duration such as `2m`): what is added to a
    ///                    window's hard stop; 2 minutes when unset, unparseable or not positive
    /// @param retention   `FC_INGESTION_TRACE_RETENTION_DAYS` days: how long records are kept, and an ended
    ///                    window after it ended; 7 days when unset, unparseable or not positive
    public record Settings(Duration pickupGrace, Duration retention) {
        public Settings {
            Objects.requireNonNull(pickupGrace, "pickupGrace");
            Objects.requireNonNull(retention, "retention");
            if (!pickupGrace.isPositive() || !retention.isPositive()) throw new IllegalArgumentException("trace settings are positive");
        }

        public static Settings defaults() {
            return new Settings(DEFAULT_PICKUP_GRACE, Duration.ofDays(DEFAULT_RETENTION_DAYS));
        }

        /// Go `TracePickupGrace` and `TraceRetention`.
        public static Settings fromEnv(EnvReader env) {
            String g = env.get("FC_INGESTION_TRACE_PICKUP_GRACE");
            Duration grace = (g == null || g.isEmpty() ? Optional.<Duration>empty() : SecretReferenceConfig.parseGoDuration(g))
                    .filter(Duration::isPositive).orElse(DEFAULT_PICKUP_GRACE);
            long days = env.longValue("FC_INGESTION_TRACE_RETENTION_DAYS", DEFAULT_RETENTION_DAYS);
            if (days <= 0) days = DEFAULT_RETENTION_DAYS;
            return new Settings(grace, Duration.ofDays(days));
        }
    }

    /// The row of `ing_trace_windows`: the window an operator last switched on
    /// for an ingestion.
    ///
    /// @param hardStop  when no runtime captures any more: the enable time plus the window plus the pickup
    ///                  grace, or the switch-off time once switched off
    /// @param enabledBy the principal who switched it on; `null` when unknown
    public record Window(String ingestionId, String windowId, int windowSecs, int sampleEverySecs, Instant hardStop,
                         String enabledBy, Instant enabledAt, Instant updatedAt) {
        public Window {
            Objects.requireNonNull(ingestionId, "ingestionId");
            Objects.requireNonNull(windowId, "windowId");
            Objects.requireNonNull(hardStop, "hardStop");
            Objects.requireNonNull(enabledAt, "enabledAt");
            Objects.requireNonNull(updatedAt, "updatedAt");
        }

        /// Whether the window is open at `now`: compared when read, so an expired
        /// window needs no cleanup. The hard stop itself is no longer open.
        public boolean live(Instant now) {
            return hardStop.isAfter(now);
        }
    }

    /// One row of `ing_trace_log`. `kind` and `level` are the stored text (a
    /// row written by another version may hold a kind this one does not name).
    ///
    /// @param data the record's data as JSON text; `null` when none
    public record LogRecord(String id, String ingestionId, int version, String windowId, String captureId, String runtimeId,
                            String kind, String level, String message, String data, Instant at, Instant createdAt) {
        public LogRecord {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(ingestionId, "ingestionId");
            Objects.requireNonNull(windowId, "windowId");
            Objects.requireNonNull(captureId, "captureId");
            Objects.requireNonNull(runtimeId, "runtimeId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(level, "level");
            Objects.requireNonNull(message, "message");
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }

    /// The keyset position (`at`, `id`), newest first.
    public record Cursor(Instant at, String id) {
        public Cursor {
            Objects.requireNonNull(at, "at");
            Objects.requireNonNull(id, "id");
        }
    }

    /// What a trace-log read selects. `null` and empty fields do not filter.
    ///
    /// @param after only rows strictly older than this position
    /// @param limit at most this many rows; 0 or less is [#DEFAULT_LOG_LIMIT]
    public record Filter(String ingestionId, String kind, String runtimeId, String captureId, Instant since, Instant until,
                         Cursor after, int limit) {
        public Filter {
            Objects.requireNonNull(ingestionId, "ingestionId");
        }

        public static Filter of(String ingestionId, int limit) {
            return new Filter(ingestionId, null, null, null, null, null, null, limit);
        }
    }

    // ── what a reader without view-bodies sees ─────────────────────────────

    /// A record's message and data as a reader sees them.
    ///
    /// @param data     JSON text; `null` for none
    /// @param redacted something was withheld
    public record Shown(String message, String data, boolean redacted) {
    }

    /// What a reader without `platform:ingestion:trace:view-bodies` may see of
    /// a record (Go `WithholdTraceDetail`, design section 7): an http record's
    /// client, method, URL path (never host or query), status, sizes, duration,
    /// attempt and failure; an exchange record's counts and outcome; a poll
    /// record whole but for its error; an error record's metadata only (and so
    /// any kind this version does not name). No headers, query strings, bodies,
    /// source headers, payload excerpts or error text. The message of an http,
    /// exchange or error record is rebuilt from what stays, because the
    /// runtime's one-line message can carry the query string, a file name or
    /// the error text. Data that does not read as the kind's shape is dropped,
    /// never passed through.
    ///
    /// @param data the stored JSON text; `null` for none
    public static Shown withhold(String kind, String message, String data) {
        Optional<Kind> k = Kind.fromWire(kind);
        if (k.isEmpty()) return new Shown("", null, true); // a kind this version does not name: as an error record
        return switch (k.get()) {
            case HTTP -> {
                Outbound o = outboundSummary(data);
                String m = GoText.trimSpace(o.method() + " " + o.path());
                if (o.status() != 0) m += " -> " + o.status();
                yield new Shown(m, o.data(), true);
            }
            case EXCHANGE -> {
                Exchange e = exchangeSummary(data);
                yield new Shown(e.outcome().isEmpty() ? "exchange" : "exchange: " + e.outcome(), e.data(), true);
            }
            case POLL -> {
                Poll p = pollSummary(data);
                yield new Shown(message, p.data(), p.withheld());
            }
            case ERROR -> new Shown("", null, true);
        };
    }

    private record Outbound(String data, String method, String path, long status) {
    }

    /// Go `httptrace.OutboundSummary`: the kept fields of an http record's data,
    /// its method, URL path and status; all empty when the data does not read.
    private static Outbound outboundSummary(String data) {
        Outbound none = new Outbound(null, "", "", 0);
        JsonNode root = tree(data);
        if (root == null) return none;
        try {
            GoStruct in = GoStruct.of(root);
            GoStruct req = in.struct("request");
            GoStruct res = in.pointerStruct("response");
            String client = in.string("client");
            String method = req == null ? "" : req.string("method");
            String url = req == null ? "" : req.string("url");
            long reqBytes = req == null ? 0 : req.int64("bodyBytes");
            boolean reqTruncated = req != null && req.bool("bodyTruncated");
            long duration = in.int64("durationMs");
            long attempt = in.int64("attempt");
            String failure = in.pointerString("failure");
            long status = res == null ? 0 : res.int64("status");
            long resBytes = res == null ? 0 : res.int64("bodyBytes");
            boolean resTruncated = res != null && res.bool("bodyTruncated");
            in.finish();

            String path = urlPathOnly(url);
            ObjectNode kept = Json.MAPPER.createObjectNode();
            if (!client.isEmpty()) kept.put("client", client);
            kept.putObject("request").put("method", method).put("url", path).put("bodyBytes", reqBytes).put("bodyTruncated", reqTruncated);
            if (res == null) {
                kept.putNull("response");
            } else {
                kept.putObject("response").put("status", status).put("bodyBytes", resBytes).put("bodyTruncated", resTruncated);
            }
            kept.put("durationMs", duration).put("attempt", attempt);
            if (failure != null) kept.put("failure", failure);
            return new Outbound(GoJson.write(kept), method, path, status);
        } catch (GoStruct.Mismatch e) {
            return none;
        }
    }

    /// Go `urlPathOnly`: the path of a URL (scheme, host, user info and query
    /// dropped); a value that does not parse as a URL is cut at the first `?` or `#`.
    static String urlPathOnly(String raw) {
        Optional<GoUrl> u = GoUrl.parse(raw);
        if (u.isPresent() && (!u.get().scheme().isEmpty() || !u.get().host().isEmpty() || raw.startsWith("/"))) {
            return u.get().escapedPath();
        }
        int cut = -1;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '?' || c == '#') {
                cut = i;
                break;
            }
        }
        return cut >= 0 ? raw.substring(0, cut) : raw;
    }

    private record Exchange(String data, String outcome) {
    }

    /// Go `exchangeTraceSummary`: an exchange record's counts and outcome.
    private static Exchange exchangeSummary(String data) {
        JsonNode root = tree(data);
        if (root == null) return new Exchange(null, "");
        try {
            GoStruct in = GoStruct.of(root);
            long payloadBytes = in.int64("payloadBytes");
            long records = in.int64("records");
            long jobs = in.int64("jobs");
            String outcome = in.string("outcome");
            in.finish();
            ObjectNode kept = Json.MAPPER.createObjectNode().put("payloadBytes", payloadBytes).put("records", records)
                    .put("jobs", jobs).put("outcome", outcome);
            return new Exchange(GoJson.write(kept), outcome);
        } catch (GoStruct.Mismatch e) {
            return new Exchange(null, "");
        }
    }

    private record Poll(String data, boolean withheld) {
    }

    /// Go `pollTraceSummary`: a poll record's data but for its `error`, as a
    /// `map[string]json.RawMessage` is written (keys sorted, each value
    /// compacted), and whether there was an error to withhold.
    private static Poll pollSummary(String data) {
        if (data == null || data.isEmpty()) return new Poll(null, false);
        if (data.strip().equals("null")) return new Poll("null", false); // a nil map, written as null
        List<GoJson.Member> members = GoJson.members(data);
        if (members == null) return new Poll(null, false); // not an object
        boolean had = false;
        // A map holds a key once, its last value.
        Map<String, GoJson.Member> byKey = new java.util.LinkedHashMap<>();
        for (GoJson.Member m : members) {
            if (m.key().equals("error")) {
                had = true;
                continue;
            }
            byKey.put(m.key(), m);
        }
        List<GoJson.Member> kept = new ArrayList<>(byKey.values());
        kept.sort((a, b) -> IngestionRuntime.compareCodePoints(a.key(), b.key()));
        StringBuilder out = new StringBuilder("{");
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) out.append(',');
            GoJson.string(kept.get(i).key(), out);
            out.append(':').append(GoJson.compact(kept.get(i).raw()));
        }
        return new Poll(out.append('}').toString(), had);
    }

    /// `raw` (valid JSON) as `encoding/json` writes a `json.RawMessage`: compacted, `<`, `>`, `&`,
    /// U+2028 and U+2029 inside strings escaped.
    public static String compact(String raw) {
        return GoJson.compact(raw);
    }

    private static JsonNode tree(String data) {
        if (data == null || data.isEmpty()) return null;
        try {
            return Json.MAPPER.readTree(data);
        } catch (JacksonException e) {
            return null;
        }
    }

    /// A JSON object read as `encoding/json` reads it into a Go struct: a key
    /// matches a field exactly, else by Go's case folding, the last match in
    /// the document winning; `null` leaves a value field as it is and sets a
    /// pointer field to nil; any value of the wrong type fails the whole read
    /// ([#finish]), as `json.Unmarshal` answers an error after reading on.
    /// Unknown keys are ignored.
    private static final class GoStruct {

        static final class Mismatch extends Exception {
            Mismatch() {
                super(null, null, false, false);
            }
        }

        private final JsonNode node;
        /// Shared by a struct and the structs inside it: one wrong type anywhere fails the read.
        private final boolean[] mismatch;

        private GoStruct(JsonNode node, boolean[] mismatch) {
            this.node = node;
            this.mismatch = mismatch;
        }

        /// The root: an object, or `null` (read as the zero struct).
        static GoStruct of(JsonNode root) throws Mismatch {
            if (root.isNull()) return new GoStruct(Json.MAPPER.createObjectNode(), new boolean[1]);
            if (!root.isObject()) throw new Mismatch();
            return new GoStruct(root, new boolean[1]);
        }

        void finish() throws Mismatch {
            if (mismatch[0]) throw new Mismatch();
        }

        /// Every value of the field `name` in document order: Go matches a key
        /// exactly first, else by folding, and a key of either kind sets the same
        /// field, the later winning (a `null` between two values matters to a pointer).
        private List<JsonNode> all(String name) {
            List<JsonNode> out = new ArrayList<>();
            String folded = fold(name);
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                if (e.getKey().equals(name) || fold(e.getKey()).equals(folded)) out.add(e.getValue());
            }
            return out;
        }

        String string(String name) {
            String v = "";
            for (JsonNode x : all(name)) {
                if (x.isNull()) continue;
                if (x.isString()) v = x.asString();
                else mismatch[0] = true;
            }
            return v;
        }

        String pointerString(String name) {
            String v = null;
            for (JsonNode x : all(name)) {
                if (x.isNull()) v = null;
                else if (x.isString()) v = x.asString();
                else mismatch[0] = true;
            }
            return v;
        }

        long int64(String name) {
            long v = 0;
            for (JsonNode x : all(name)) {
                if (x.isNull()) continue;
                if (x.isIntegralNumber() && x.canConvertToLong()) v = x.asLong();
                else mismatch[0] = true;
            }
            return v;
        }

        boolean bool(String name) {
            boolean v = false;
            for (JsonNode x : all(name)) {
                if (x.isNull()) continue;
                if (x.isBoolean()) v = x.asBoolean();
                else mismatch[0] = true;
            }
            return v;
        }

        /// A struct field (`null` keeps the zero struct): `null` when no value set it.
        GoStruct struct(String name) {
            GoStruct v = null;
            for (JsonNode x : all(name)) {
                if (x.isNull()) continue;
                if (x.isObject()) v = merged(v, x);
                else mismatch[0] = true;
            }
            return v;
        }

        /// A pointer to a struct (`null` sets it to nil).
        GoStruct pointerStruct(String name) {
            GoStruct v = null;
            for (JsonNode x : all(name)) {
                if (x.isNull()) v = null;
                else if (x.isObject()) v = merged(v, x);
                else mismatch[0] = true;
            }
            return v;
        }

        /// A second object for the same struct field decodes into the struct as
        /// the first left it (encoding/json reuses the value), so its fields add
        /// to the first's.
        private GoStruct merged(GoStruct into, JsonNode x) {
            ObjectNode m = Json.MAPPER.createObjectNode();
            if (into != null) m.setAll((ObjectNode) into.node);
            m.setAll((ObjectNode) x);
            return new GoStruct(m, mismatch);
        }

        /// Go's `foldName`: each ASCII letter upper-cased, each other character
        /// by `unicode.ToUpper(unicode.ToLower(r))`.
        static String fold(String s) {
            StringBuilder b = new StringBuilder(s.length());
            s.codePoints().forEach(cp -> {
                if (cp < 0x80) b.appendCodePoint(cp >= 'a' && cp <= 'z' ? cp - 32 : cp);
                else b.appendCodePoint(Character.toUpperCase(Character.toLowerCase(cp)));
            });
            return b.toString();
        }
    }
}
