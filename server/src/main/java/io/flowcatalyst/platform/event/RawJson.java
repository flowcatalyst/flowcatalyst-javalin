package io.flowcatalyst.platform.event;

import io.flowcatalyst.platform.shared.json.Json;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.util.RawValue;

/// An event's data as the producer sent it, for a response (payload-store spec,
/// "Readers"): the data of an event of the new shape is the `msg_payloads` row's text,
/// byte for byte as received, which JSONB never saw. A response embeds it as a JSON value
/// compacted (whitespace outside strings removed) with everything else kept: the keys in
/// the order sent, a repeated key, the spelling of every number and string escape. A
/// parsed tree would lose the order of nothing but would drop a repeated key and respell
/// numbers, so the value is carried as raw JSON text ([JsonNodeFactory#rawValueNode]),
/// which the shared mapper writes verbatim.
final class RawJson {

    private RawJson() {
    }

    /// `text` as a node a response writes verbatim, compacted; `null` for blank text. Text
    /// that is not one JSON value is a data fault surfaced as a failure, as for the legacy
    /// columns (event spec §9), never read as absent.
    static JsonNode of(String text, String column) {
        if (text == null || text.isBlank()) return null;
        requireOneValue(text, column);
        return JsonNodeFactory.instance.rawValueNode(new RawValue(compact(text)));
    }

    /// Valid JSON, exactly one value: Jackson's streaming parser accepts a repeated key
    /// (the shared mapper does not enable duplicate detection) and rejects trailing content.
    private static void requireOneValue(String text, String column) {
        try (JsonParser p = Json.MAPPER.createParser(text)) {
            if (p.nextToken() == null) throw new IllegalStateException(column + " is not valid JSON");
            p.skipChildren();
            if (p.nextToken() != null) throw new IllegalStateException(column + " is not one JSON value");
        } catch (JacksonException e) {
            throw new IllegalStateException(column + " is not valid JSON", e);
        }
    }

    /// The JSON text with every insignificant whitespace character (space, tab, line feed,
    /// carriage return outside a string) removed and nothing else changed. `text` must be
    /// valid JSON.
    static String compact(String text) {
        var out = new StringBuilder(text.length());
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                out.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            switch (c) {
                case ' ', '\t', '\n', '\r' -> {
                    // insignificant outside a string
                }
                case '"' -> {
                    inString = true;
                    out.append(c);
                }
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
