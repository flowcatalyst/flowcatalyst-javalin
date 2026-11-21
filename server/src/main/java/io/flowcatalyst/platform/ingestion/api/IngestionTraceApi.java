package io.flowcatalyst.platform.ingestion.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.ingestion.GoText;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionTrace;
import io.flowcatalyst.platform.ingestion.IngestionTrace.Cursor;
import io.flowcatalyst.platform.ingestion.IngestionTrace.LogRecord;
import io.flowcatalyst.platform.ingestion.operations.Access;
import io.flowcatalyst.platform.ingestion.operations.DisableTrace;
import io.flowcatalyst.platform.ingestion.operations.DisableTraceCommand;
import io.flowcatalyst.platform.ingestion.operations.EnableTrace;
import io.flowcatalyst.platform.ingestion.operations.EnableTraceCommand;
import io.flowcatalyst.platform.ingestion.operations.TraceState;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.util.RawValue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/// The operator's trace routes (`docs/spec/ingestion.md` §14.4; Go
/// `api/trace.go`), mounted with the ingestion routes.
///
/// | Method | Path | Permission | Status |
/// |---|---|---|---|
/// | GET | `/api/ingestions/{id}/trace` | trace:view | 200 |
/// | PUT | `/api/ingestions/{id}/trace` | trace:manage and trace:view-bodies (the use case's) | 200; 400 `TRACE_WINDOW_INVALID`, `TRACE_SAMPLE_INVALID` |
/// | DELETE | `/api/ingestions/{id}/trace` | trace:manage (the use case's) | 204, also when nothing was open |
/// | GET | `/api/ingestions/{id}/trace-log` | trace:view (the bodies only with trace:view-bodies) | 200; 400 `TRACE_TIME_INVALID`, `TRACE_CURSOR_INVALID` |
///
/// Each by-id route follows the ingestion's reach (404 `INGESTION_NOT_FOUND`,
/// 403 `SCOPE_FORBIDDEN`), as every by-id ingestion route does.
public final class IngestionTraceApi {

    private IngestionTraceApi() {
    }

    static void register(Routes routes, IngestionApi.State s, IngestionTrace.Settings trace) {
        Routes write = routes.in(Group.API_WRITE);
        routes.get("/api/ingestions/{id}/trace", Auth.scoped(ctx -> getTrace(ctx, s)));
        write.put("/api/ingestions/{id}/trace", Auth.scoped(ctx -> putTrace(ctx, s, trace)));
        write.delete("/api/ingestions/{id}/trace", Auth.scoped(ctx -> deleteTrace(ctx, s)));
        routes.get("/api/ingestions/{id}/trace-log", Auth.scoped(ctx -> getTraceLog(ctx, s)));
    }

    // ── shapes (the lockfile's) ────────────────────────────────────────────

    /// An ingestion's trace window. Every field but `live` and `maxWindowSecs` is
    /// `null` when tracing was never switched on.
    public record IngestionTraceStateResponse(boolean live,
                                              @JsonInclude(JsonInclude.Include.ALWAYS) String windowId,
                                              @JsonInclude(JsonInclude.Include.ALWAYS) Integer windowSecs,
                                              @JsonInclude(JsonInclude.Include.ALWAYS) Integer sampleEverySecs,
                                              @JsonInclude(JsonInclude.Include.ALWAYS) Instant enabledAt,
                                              @JsonInclude(JsonInclude.Include.ALWAYS) Instant hardStop,
                                              @JsonInclude(JsonInclude.Include.ALWAYS) String enabledBy,
                                              int maxWindowSecs) {

        static IngestionTraceStateResponse of(TraceState st) {
            var w = st.window();
            if (w == null) return new IngestionTraceStateResponse(st.live(), null, null, null, null, null, null, IngestionTrace.MAX_WINDOW_SECS);
            return new IngestionTraceStateResponse(st.live(), w.windowId(), w.windowSecs(), w.sampleEverySecs(), w.enabledAt(),
                    w.hardStop(), w.enabledBy(), IngestionTrace.MAX_WINDOW_SECS);
        }
    }

    /// One trace-log record. `data` is the record's JSON as stored, or `null`;
    /// `redacted` (left out when false) says the sensitive parts were withheld.
    public record IngestionTraceRecordResponse(String id, Instant at, int version, String windowId, String captureId,
                                               String runtimeId, String kind, String level, String message,
                                               @JsonInclude(JsonInclude.Include.ALWAYS) RawValue data, Boolean redacted) {

        /// `r` as a reader sees it: whole with `withBodies`, else with the sensitive parts withheld.
        static IngestionTraceRecordResponse of(LogRecord r, boolean withBodies) {
            String message = r.message();
            String data = r.data();
            boolean redacted = false;
            if (!withBodies) {
                var shown = IngestionTrace.withhold(r.kind(), r.message(), r.data());
                message = shown.message();
                data = shown.data();
                redacted = shown.redacted();
            }
            return new IngestionTraceRecordResponse(r.id(), r.at(), r.version(), r.windowId(), r.captureId(), r.runtimeId(),
                    r.kind(), r.level(), message, new RawValue(data == null || data.isEmpty() ? "null" : IngestionTrace.compact(data)),
                    redacted ? Boolean.TRUE : null);
        }
    }

    /// A page of the trace log, newest first.
    ///
    /// @param nextCursor the `cursor` of the next (older) page; `null` on the last
    public record IngestionTraceLogResponse(List<IngestionTraceRecordResponse> records,
                                            @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor) {
        public IngestionTraceLogResponse {
            records = List.copyOf(records);
        }
    }

    // ── handlers ───────────────────────────────────────────────────────────

    private static void getTrace(Exchange ctx, IngestionApi.State s) {
        Checks.require(Auth.current(), Permission.INGESTION_TRACE_VIEW);
        ctx.json(IngestionTraceStateResponse.of(DisableTrace.read(s.services(), ctx.pathParam("id")).state()));
    }

    /// Switches tracing on. The permissions (manage and view-bodies) are the use case's.
    private static void putTrace(Exchange ctx, IngestionApi.State s, IngestionTrace.Settings trace) {
        JsonNode b = ctx.bodyAsClass(JsonNode.class);
        var cmd = new EnableTraceCommand(ctx.pathParam("id"), number(b, "windowSecs"), number(b, "sampleEverySecs"));
        TraceState st = EnableTrace.of(s.services(), trace.pickupGrace()).run(s.uow(), cmd, Auth.executionContext());
        ctx.json(IngestionTraceStateResponse.of(st));
    }

    private static void deleteTrace(Exchange ctx, IngestionApi.State s) {
        DisableTrace.of(s.services()).run(s.uow(), new DisableTraceCommand(ctx.pathParam("id")), Auth.executionContext());
        ctx.status(204);
    }

    private static void getTraceLog(Exchange ctx, IngestionApi.State s) {
        AuthContext ac = Auth.current();
        Checks.require(ac, Permission.INGESTION_TRACE_VIEW);
        Ingestion i = Access.load(s.repo(), ctx.pathParam("id"));
        Instant since = traceTime("since", ctx.queryParam("since"));
        Instant until = traceTime("until", ctx.queryParam("until"));
        Cursor after = decodeCursor(ctx.queryParam("cursor"));
        long asked = limit(ctx.queryParam("limit"));
        int limit = asked <= 0 ? IngestionTrace.DEFAULT_LOG_LIMIT : (int) Math.min(asked, IngestionTrace.MAX_LOG_LIMIT);
        // One row more than the page says whether another page exists.
        List<LogRecord> rows = new ArrayList<>(s.repo().traces().query(new IngestionTrace.Filter(i.id(), ctx.queryParam("kind"),
                ctx.queryParam("runtimeId"), ctx.queryParam("captureId"), since, until, after, limit + 1)));
        String next = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            LogRecord last = rows.getLast();
            next = encodeCursor(new Cursor(last.at(), last.id()));
        }
        boolean withBodies = ac.hasPermission(Permission.INGESTION_TRACE_VIEW_BODIES);
        List<IngestionTraceRecordResponse> out = new ArrayList<>(rows.size());
        for (LogRecord r : rows) out.add(IngestionTraceRecordResponse.of(r, withBodies));
        ctx.json(new IngestionTraceLogResponse(out, next));
    }

    // ── the query's values ─────────────────────────────────────────────────

    /// RFC 3339 or unix milliseconds (Go `parseTraceTime`); empty is no bound.
    static Instant traceTime(String name, String raw) {
        String v = raw == null ? "" : GoText.trimSpace(raw);
        if (v.isEmpty()) return null;
        java.util.OptionalLong ms = parseInt(v);
        if (ms.isPresent()) return Instant.ofEpochMilli(ms.getAsLong());
        Instant t = rfc3339(v);
        if (t == null) throw UseCaseException.validation("TRACE_TIME_INVALID", name + " must be RFC 3339 or unix milliseconds");
        return t;
    }

    private static final java.util.regex.Pattern RFC3339 = java.util.regex.Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})(?:[.,](\\d+))?(?:Z|([+-])(\\d{2}):(\\d{2}))");

    /// `v` as Go's `time.Parse(time.RFC3339Nano, v)` reads it: a capital `T` and
    /// `Z`, seconds required, a fraction of any length (after `.` or `,`) cut to
    /// nanoseconds, an offset `±hh:mm` whose hours are at most 24 and minutes at
    /// most 60 (Go's general parser, which a time its fast path refuses falls
    /// back to); `null` when it does not read.
    static Instant rfc3339(String v) {
        var m = RFC3339.matcher(v);
        if (!m.matches()) return null;
        int hour = Integer.parseInt(m.group(4));
        int minute = Integer.parseInt(m.group(5));
        int second = Integer.parseInt(m.group(6));
        if (hour > 23 || minute > 59 || second > 59) return null;
        int nanos = 0;
        if (m.group(7) != null) {
            String f = (m.group(7) + "000000000").substring(0, 9);
            nanos = Integer.parseInt(f);
        }
        int offset = 0;
        if (m.group(8) != null) {
            int oh = Integer.parseInt(m.group(9));
            int om = Integer.parseInt(m.group(10));
            if (oh > 24 || om > 60) return null;
            offset = (oh * 3600 + om * 60) * (m.group(8).equals("-") ? -1 : 1);
        }
        try {
            var local = java.time.LocalDateTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)), hour, minute, second, nanos);
            return local.toInstant(java.time.ZoneOffset.UTC).minusSeconds(offset);
        } catch (java.time.DateTimeException e) {
            return null; // a month or day out of range
        }
    }

    /// The keyset position as base64url, unpadded, of `<unix micros>:<id>` (Go `encodeTraceCursor`).
    static String encodeCursor(Cursor c) {
        long micros = Math.addExact(Math.multiplyExact(c.at().getEpochSecond(), 1_000_000L), c.at().getNano() / 1_000);
        return Base64.getUrlEncoder().withoutPadding().encodeToString((micros + ":" + c.id()).getBytes(StandardCharsets.UTF_8));
    }

    /// A cursor [#encodeCursor] issued (Go `decodeTraceCursor`); empty is none.
    static Cursor decodeCursor(String v) {
        if (v == null || v.isEmpty()) return null;
        byte[] raw;
        // Go's RawURLEncoding: no padding, and line breaks ignored.
        String text = v.replace("\r", "").replace("\n", "");
        if (text.indexOf('=') >= 0) throw notACursor();
        try {
            raw = Base64.getUrlDecoder().decode(text);
        } catch (IllegalArgumentException e) {
            throw notACursor();
        }
        String s = new String(raw, StandardCharsets.UTF_8);
        int colon = s.indexOf(':');
        if (colon < 0) throw notACursor();
        String id = s.substring(colon + 1);
        java.util.OptionalLong parsed = parseInt(s.substring(0, colon));
        if (parsed.isEmpty() || id.isEmpty()) throw notACursor();
        long micros = parsed.getAsLong();
        return new Cursor(Instant.EPOCH.plusSeconds(Math.floorDiv(micros, 1_000_000L)).plusNanos(Math.floorMod(micros, 1_000_000L) * 1_000L), id);
    }

    /// Go's `strconv.ParseInt(v, 10, 64)`: an optional sign and ASCII digits
    /// (not [Long#parseLong], which takes any Unicode digit), within 64 bits.
    static java.util.OptionalLong parseInt(String v) {
        int i = v.startsWith("+") || v.startsWith("-") ? 1 : 0;
        if (i == v.length()) return java.util.OptionalLong.empty();
        for (int k = i; k < v.length(); k++) {
            if (v.charAt(k) < '0' || v.charAt(k) > '9') return java.util.OptionalLong.empty();
        }
        try {
            return java.util.OptionalLong.of(Long.parseLong(v));
        } catch (NumberFormatException e) {
            return java.util.OptionalLong.empty(); // out of range
        }
    }

    private static UseCaseException notACursor() {
        return UseCaseException.validation("TRACE_CURSOR_INVALID", "cursor is not a cursor this API issued");
    }

    /// The `limit` the lockfile has read as an integer; absent is 0.
    private static long limit(String raw) {
        if (raw == null || raw.isEmpty()) return 0;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return raw.startsWith("-") ? Long.MIN_VALUE : Long.MAX_VALUE; // beyond a 64-bit integer
        }
    }

    /// An integer field of the body; absent or `null` is 0 (Go's `omitempty` int).
    private static long number(JsonNode b, String field) {
        JsonNode v = b == null ? null : b.get(field);
        if (v == null || v.isNull()) return 0;
        if (!v.isIntegralNumber() || !v.canConvertToLong()) throw UseCaseException.validation("INVALID_JSON", field + " must be an integer");
        return v.asLong();
    }
}
