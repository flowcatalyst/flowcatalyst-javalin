package io.flowcatalyst.platform.ingestion;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.Optional;

/// The pure rules of the runtime's jobs call (`docs/spec/ingestion.md` §13.1;
/// Go `runtimeapi/jobs.go` `item`, `tooLong`, and `runtimeapi/events.go`
/// `eventDedupID`, `eventData`, `isJSONContentType`): what a record must be to
/// become a dispatch job or an event, and the data of the event it becomes.
public final class IngestionRecords {

    /// The most records one jobs request carries (Go `MaxJobRecords`; the
    /// lockfile's `maxItems`).
    public static final int MAX_RECORDS = 1000;

    // The lengths of the columns a record's fields land in, in characters (Go's runes).
    static final int MAX_CONTENT_TYPE = 100;
    static final int MAX_GROUP = 200;
    static final int MAX_EXTERNAL_ID = 100;
    static final int MAX_CORRELATION = 100;
    static final int MAX_SUBJECT = 500;

    /// What `encoding/json`'s scanner nests to at most (Go `maxNestingDepth`).
    static final int MAX_JSON_DEPTH = 10_000;

    private IngestionRecords() {
    }

    /// One record a runtime sends: only the record. Where its job goes, what
    /// signs it and for which client are the ingestion's own target.
    ///
    /// @param payload            the record, as text (`""` when empty)
    /// @param payloadContentType `""` when not given (application/json)
    /// @param messageGroup       `null` when not given; likewise the rest
    public record JobRecord(String payload, String payloadContentType, String messageGroup, String externalId,
                            String correlationId, String subject) {
        public JobRecord {
            payload = payload == null ? "" : payload;
            payloadContentType = payloadContentType == null ? "" : payloadContentType;
        }

        /// Never the payload.
        @Override
        public String toString() {
            return "JobRecord[" + payload.length() + " chars, externalId=" + externalId + "]";
        }
    }

    /// Why `rec` cannot become a job or an event, in Go's words and order; empty
    /// when it can. The limits are in characters (code points), inclusive.
    public static Optional<String> problem(JobRecord rec) {
        if (rec.payload().isEmpty()) return Optional.of("payload is required");
        if (chars(rec.payloadContentType()) > MAX_CONTENT_TYPE) return Optional.of(tooLong("payloadContentType", MAX_CONTENT_TYPE));
        if (exceeds(rec.messageGroup(), MAX_GROUP)) return Optional.of(tooLong("messageGroup", MAX_GROUP));
        if (rec.externalId() != null && GoText.trimSpace(rec.externalId()).isEmpty()) {
            return Optional.of("externalId may not be blank");
        }
        if (exceeds(rec.externalId(), MAX_EXTERNAL_ID)) return Optional.of(tooLong("externalId", MAX_EXTERNAL_ID));
        if (exceeds(rec.correlationId(), MAX_CORRELATION)) return Optional.of(tooLong("correlationId", MAX_CORRELATION));
        if (exceeds(rec.subject(), MAX_SUBJECT)) return Optional.of(tooLong("subject", MAX_SUBJECT));
        return Optional.empty();
    }

    private static String tooLong(String field, int max) {
        return field + " is longer than " + max + " characters";
    }

    private static boolean exceeds(String s, int max) {
        return s != null && chars(s) > max;
    }

    private static int chars(String s) {
        return s.codePointCount(0, s.length());
    }

    /// The deduplication id of the event an ingestion made from a record with
    /// an external id: the ingestion's id keeps two ingestions' ids apart.
    public static String eventDedupId(String ingestionId, String externalId) {
        return "ing:" + ingestionId + ":" + externalId;
    }

    /// What the data of the event a record becomes is, or why it cannot be one.
    public sealed interface EventData {

        /// The record itself: its content type says JSON and it is JSON.
        record Json(String json) implements EventData {
            public Json {
                Objects.requireNonNull(json, "json");
            }
        }

        /// The record as `{"contentType", "body"}`, written as `encoding/json` writes it.
        record Wrapped(String json, String contentType, String body) implements EventData {
            public Wrapped {
                Objects.requireNonNull(json, "json");
                Objects.requireNonNull(contentType, "contentType");
                Objects.requireNonNull(body, "body");
            }
        }

        /// The record is not JSON and the target does not wrap it.
        record Refused(String problem) implements EventData {
            public Refused {
                Objects.requireNonNull(problem, "problem");
            }
        }
    }

    /// The record's words when it is not JSON and the target does not wrap.
    public static final String NOT_JSON = "the record is not JSON and the target's wrapNonJson is off";

    /// The data of the event `rec` becomes (Go `eventData`): the record itself
    /// when its content type is JSON and it is valid JSON, else (`wrapNonJson`)
    /// the record as `{"contentType", "body"}` (`text/plain` when it has no
    /// type), else a refusal.
    public static EventData eventData(JobRecord rec, boolean wrapNonJson) {
        if (isJsonContentType(rec.payloadContentType()) && validJson(rec.payload())) return new EventData.Json(rec.payload());
        if (!wrapNonJson) return new EventData.Refused(NOT_JSON);
        String contentType = rec.payloadContentType().isEmpty() ? "text/plain" : rec.payloadContentType();
        StringBuilder b = new StringBuilder("{\"contentType\":");
        GoJson.string(contentType, b);
        b.append(",\"body\":");
        GoJson.string(rec.payload(), b);
        b.append('}');
        return new EventData.Wrapped(b.toString(), contentType, rec.payload());
    }

    /// Whether a record's content type says JSON (Go `isJSONContentType`):
    /// `application/json` or a `+json` suffix, parameters ignored, case ignored.
    /// An empty (or blank) one is `application/json`, as the jobs request documents.
    /// Go's `mime.ParseMediaType` and its fallback both take the part before the
    /// first `;`, trimmed and lower-cased, so that is what this compares.
    public static boolean isJsonContentType(String contentType) {
        if (GoText.trimSpace(contentType).isEmpty()) return true;
        int semi = contentType.indexOf(';');
        String media = GoText.toLower(GoText.trimSpace(semi < 0 ? contentType : contentType.substring(0, semi)));
        return media.equals("application/json") || media.endsWith("+json");
    }

    /// Whether `s` is one JSON value, as `encoding/json`'s `Valid` judges it:
    /// RFC 8259, surrounding white space (space, tab, LF, CR) allowed, nesting to
    /// 10,000 deep. Iterative, so a deep document costs no stack.
    public static boolean validJson(String s) {
        return new Scanner(s).valid();
    }

    /// `encoding/json`'s scanner, as far as `Valid` reads.
    private static final class Scanner {
        private final String s;
        private int i;
        /// For each open container: `true` an object, `false` an array.
        private final Deque<Boolean> open = new ArrayDeque<>();

        Scanner(String s) {
            this.s = s;
        }

        boolean valid() {
            skipSpace();
            if (!value()) return false;
            skipSpace();
            return i == s.length();
        }

        /// One value, its containers read iteratively.
        private boolean value() {
            while (true) {
                skipSpace();
                if (i >= s.length()) return false;
                char c = s.charAt(i);
                boolean scalarDone;
                if (c == '{' || c == '[') {
                    if (open.size() >= MAX_JSON_DEPTH) return false;
                    i++;
                    open.push(c == '{');
                    skipSpace();
                    if (i < s.length() && s.charAt(i) == (c == '{' ? '}' : ']')) {
                        i++;
                        open.pop();
                        scalarDone = true;
                    } else {
                        if (c == '{' && !key()) return false;
                        continue;
                    }
                } else {
                    if (!scalar()) return false;
                    scalarDone = true;
                }
                // After a value: close containers or move to the next element.
                while (scalarDone) {
                    if (open.isEmpty()) return true;
                    skipSpace();
                    if (i >= s.length()) return false;
                    char d = s.charAt(i);
                    boolean object = open.peek();
                    if (d == ',') {
                        i++;
                        if (object && !key()) return false;
                        scalarDone = false;
                    } else if (d == (object ? '}' : ']')) {
                        i++;
                        open.pop();
                    } else {
                        return false;
                    }
                }
            }
        }

        /// A member's name and its colon.
        private boolean key() {
            skipSpace();
            if (i >= s.length() || s.charAt(i) != '"' || !string()) return false;
            skipSpace();
            if (i >= s.length() || s.charAt(i) != ':') return false;
            i++;
            return true;
        }

        private boolean scalar() {
            char c = s.charAt(i);
            if (c == '"') return string();
            if (c == '-' || (c >= '0' && c <= '9')) return number();
            return literal("true") || literal("false") || literal("null");
        }

        private boolean literal(String word) {
            if (s.startsWith(word, i)) {
                i += word.length();
                return true;
            }
            return false;
        }

        private boolean string() {
            i++; // the opening quote
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return true;
                if (c < 0x20) return false;
                if (c == '\\') {
                    if (i >= s.length()) return false;
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> {
                        }
                        case 'u' -> {
                            for (int k = 0; k < 4; k++) {
                                if (i >= s.length() || Character.digit(s.charAt(i), 16) < 0 || s.charAt(i) > 'f') return false;
                                i++;
                            }
                        }
                        default -> {
                            return false;
                        }
                    }
                }
            }
            return false;
        }

        private boolean number() {
            if (s.charAt(i) == '-') i++;
            if (i >= s.length()) return false;
            if (s.charAt(i) == '0') {
                i++;
            } else if (digit()) {
                while (digit()) i++;
            } else {
                return false;
            }
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                if (!digit()) return false;
                while (digit()) i++;
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                if (!digit()) return false;
                while (digit()) i++;
            }
            return true;
        }

        private boolean digit() {
            return i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9';
        }

        private void skipSpace() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c != ' ' && c != '\t' && c != '\n' && c != '\r') return;
                i++;
            }
        }
    }
}
