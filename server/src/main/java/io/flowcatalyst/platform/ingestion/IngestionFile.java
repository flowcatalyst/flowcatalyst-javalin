package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/// An ingestion as a definition file (`docs/spec/ingestion.md` §9; Go
/// `ingestion.File`): the form `fcdev ingest apply` reads, the export route
/// writes and a set apply is given, the fields the API takes to create one
/// without what the platform adds (id, versions, times, the owning set).
///
/// @param application the owning application's code
/// @param client      the client's id (`clt_…`) or identifier, or [#ALL_CLIENTS]
/// @param code        the ingestion's code
/// @param active      `null` when the file does not say: an apply then creates
///                    the ingestion paused when its source names a config entry
///                    and active otherwise, and leaves an existing one's state as it is
/// @param definition  the definition's own fields
public record IngestionFile(String application, String client, String code, Boolean active, Definition definition) {

    /// A definition's client written `clients: "*"`: every client there is
    /// when the set is applied, whatever its status. A client made after an
    /// apply gets its ingestion at the next apply.
    public static final String ALL_CLIENTS = "*";

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /// A JSON reader without Jackson's nesting limit of 500: `encoding/json`
    /// reads and writes values nested up to 10,000 deep, and a file's
    /// settings may be nested that far.
    static final tools.jackson.core.json.JsonFactory DEEP = tools.jackson.core.json.JsonFactory.builder()
            .streamReadConstraints(tools.jackson.core.StreamReadConstraints.builder()
                    .maxNestingDepth(100_000).maxStringLength(Integer.MAX_VALUE).maxNumberLength(Integer.MAX_VALUE).build())
            .build();

    /// A mapper over [#DEEP].
    static final tools.jackson.databind.json.JsonMapper DEEP_MAPPER = tools.jackson.databind.json.JsonMapper.builder(DEEP).build();

    public IngestionFile {
        Objects.requireNonNull(application, "application");
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(definition, "definition");
    }

    /// The same file for another client (an every-client item planned for one).
    public IngestionFile withClient(String c) {
        return new IngestionFile(application, c, code, active, definition);
    }

    public Problems validate() {
        return definition.validate();
    }

    // ── the JSON form (Go File.MarshalJSON / UnmarshalJSON) ────────────────

    /// The JSON form: the definition's own fields beside the identity, keys in
    /// Go's order (a map's, sorted), `active` only when the file says.
    public ObjectNode toJson() {
        ObjectNode d = definition.toJson();
        TreeMap<String, JsonNode> fields = new TreeMap<>(SettingValue.GO_KEY_ORDER);
        d.properties().forEach(e -> fields.put(e.getKey(), e.getValue()));
        fields.put("application", NODES.stringNode(application));
        fields.put("client", NODES.stringNode(client));
        fields.put("code", NODES.stringNode(code));
        if (active != null) fields.put("active", NODES.booleanNode(active));
        ObjectNode out = NODES.objectNode();
        fields.forEach(out::set);
        return out;
    }

    /// [#toJson] as text, byte for byte what Go writes.
    public String toJsonText() {
        return GoJson.write(toJson());
    }

    /// Reads the JSON form strictly, as the API form of the same fields: the
    /// identity's types checked (`code: json: cannot unmarshal number into Go
    /// value of type string`), everything else read as the definition.
    public static Result<IngestionFile, String> fromJson(JsonNode node) {
        if (node == null || !node.isObject()) return Result.err("a definition is an object");
        Map<String, JsonNode> fields = new LinkedHashMap<>();
        node.properties().forEach(e -> fields.put(e.getKey(), e.getValue()));
        String[] identity = {"", "", ""};
        Boolean active = null;
        // Go reads the four from a map, so with two of them wrong either may be
        // the one reported; this port names the first in this order.
        List<String> names = List.of("application", "client", "code");
        for (int n = 0; n < names.size(); n++) {
            JsonNode v = fields.remove(names.get(n));
            if (v == null || v.isNull()) continue;
            if (!v.isString()) return Result.err(names.get(n) + ": json: cannot unmarshal " + jsonKind(v) + " into Go value of type string");
            identity[n] = v.asString();
        }
        JsonNode a = fields.remove("active");
        if (a != null && !a.isNull()) {
            if (!a.isBoolean()) return Result.err("active: json: cannot unmarshal " + jsonKind(a) + " into Go value of type bool");
            active = a.asBoolean();
        }
        TreeMap<String, JsonNode> rest = new TreeMap<>(SettingValue.GO_KEY_ORDER);
        rest.putAll(fields);
        ObjectNode def = NODES.objectNode();
        rest.forEach(def::set);
        try {
            return Result.ok(new IngestionFile(identity[0], identity[1], identity[2], active, DefinitionCodec.definition(def)));
        } catch (DefinitionCodec.Failure f) {
            return Result.err(f.getMessage());
        }
    }

    private static String jsonKind(JsonNode v) {
        if (v.isNumber()) return "number";
        if (v.isBoolean()) return "bool";
        if (v.isArray()) return "array";
        if (v.isObject()) return "object";
        return "string";
    }

    // ── reading YAML (Go ParseFiles) ───────────────────────────────────────

    /// Reads every YAML document of a definition file. A document that lists
    /// clients (`clients: [...]`) in place of `client` gives one definition per
    /// client, in the order listed; `clients: "*"` gives one whose client is
    /// [#ALL_CLIENTS]. An extension's source is written flat, its type as the
    /// kind and its settings beside it (`kind: camel-route`, `yaml: ...`); a
    /// built-in kind or `kind: custom` is read as it is. Unknown fields are
    /// errors. An empty document is skipped. The error names the document
    /// (`document 2: …`), counting from 1.
    public static Result<List<IngestionFile>, String> parseFiles(byte[] data) {
        try {
            String text = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(data)).toString();
            return parseFiles(text);
        } catch (java.nio.charset.CharacterCodingException e) {
            // libyaml refuses the stream where its reader reaches the bad octet; this port
            // refuses it whole, before any document is read.
            return Result.err("document 1: yaml: invalid leading UTF-8 octet");
        }
    }

    /// [#parseFiles(byte[])] of text already decoded.
    public static Result<List<IngestionFile>, String> parseFiles(String text) {
        List<IngestionFile> files = new ArrayList<>();
        GoYaml.Documents docs = new GoYaml.Documents(text);
        for (int n = 1; ; n++) {
            Object doc;
            try {
                Optional<Object> next = docs.next();
                if (next.isEmpty()) return Result.ok(List.copyOf(files));
                doc = next.get();
            } catch (GoYaml.Failure f) {
                return Result.err("document " + n + ": " + f.getMessage());
            }
            if (doc == GoYaml.NOTHING) continue; // an empty document, e.g. a leading ---
            List<Object> perDocument = new ArrayList<>();
            if (doc instanceof LinkedHashMap<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) m;
                Result<List<Map<String, Object>>, String> expanded = expandClients(map);
                switch (expanded) {
                    case Result.Ok<List<Map<String, Object>>, String>(List<Map<String, Object>> list) -> {
                        for (Map<String, Object> d : list) {
                            unflattenSource(d);
                            perDocument.add(d);
                        }
                    }
                    case Result.Err<List<Map<String, Object>>, String>(String why) -> {
                        return Result.err("document " + n + ": " + why);
                    }
                }
            } else {
                perDocument.add(doc);
            }
            for (Object d : perDocument) {
                Result<IngestionFile, String> read = docs.lastWasDeep() ? GoYaml.onDeepStack(() -> read(d)) : read(d);
                switch (read) {
                    case Result.Ok<IngestionFile, String>(IngestionFile f) -> files.add(f);
                    case Result.Err<IngestionFile, String>(String why) -> {
                        return Result.err("document " + n + ": " + why);
                    }
                }
            }
        }
    }

    /// One decoded document as `json.Marshal` then `File.UnmarshalJSON` read it.
    private static Result<IngestionFile, String> read(Object doc) {
        JsonNode json;
        try {
            json = GoYaml.toJson(doc);
        } catch (GoYaml.Failure f) {
            return Result.err(f.getMessage());
        }
        return fromJson(json);
    }

    /// One document per listed client, each with that client and everything
    /// else the same; `clients: "*"` as one whose client is [#ALL_CLIENTS].
    private static Result<List<Map<String, Object>>, String> expandClients(Map<String, Object> doc) {
        if (!doc.containsKey("clients")) return Result.ok(List.of(doc));
        Object raw = doc.get("clients");
        if (doc.containsKey("client")) return Result.err("client and clients: give one or the other");
        if (ALL_CLIENTS.equals(raw)) {
            Map<String, Object> one = new LinkedHashMap<>(doc);
            one.remove("clients");
            one.put("client", ALL_CLIENTS);
            return Result.ok(List.of(one));
        }
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return Result.err("clients: a list of client ids or identifiers, at least one, or \"*\" for every client");
        }
        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof String ref) || GoText.isBlank(ref)) {
                return Result.err("clients[" + i + "]: a client id or identifier");
            }
            if (GoText.trimSpace(ref).equals(ALL_CLIENTS)) {
                return Result.err("clients[" + i + "]: \"*\" is every client, written alone (clients: \"*\"), not in a list");
            }
            if (!seen.add(GoText.toLower(GoText.trimSpace(ref)))) return Result.err("clients[" + i + "]: " + ref + " is listed twice");
            Map<String, Object> one = new LinkedHashMap<>(doc);
            one.remove("clients");
            one.put("client", ref);
            out.add(one);
        }
        return Result.ok(out);
    }

    /// A flat extension source as `{kind: custom, type, settings}`, or `{kind:
    /// custom, type, config}` when it names a config entry (anything else
    /// written beside `config` is kept where it is, for validation to refuse).
    private static void unflattenSource(Map<String, Object> doc) {
        if (!(doc.get("source") instanceof LinkedHashMap<?, ?> m)) return;
        @SuppressWarnings("unchecked")
        Map<String, Object> src = (Map<String, Object>) m;
        if (!(src.get("kind") instanceof String kind) || BuiltInKind.isBuiltIn(kind)) return;
        if (src.containsKey("config")) {
            LinkedHashMap<String, Object> flat = new LinkedHashMap<>(src);
            flat.put("kind", BuiltInKind.CUSTOM.wire());
            flat.put("type", kind);
            doc.put("source", flat);
            return;
        }
        LinkedHashMap<String, Object> settings = new LinkedHashMap<>();
        src.forEach((k, v) -> {
            if (!k.equals("kind")) settings.put(k, v);
        });
        LinkedHashMap<String, Object> custom = new LinkedHashMap<>();
        custom.put("kind", BuiltInKind.CUSTOM.wire());
        custom.put("type", kind);
        custom.put("settings", settings);
        doc.put("source", custom);
    }

    // ── writing YAML (Go File.YAML) ────────────────────────────────────────

    /// Why a file does not render as YAML.
    public record RenderError(String message) {
    }

    /// The file as YAML: fields in a fixed order (application, client, code,
    /// name, active when the file says, keepFailedPayloads only when on,
    /// source, split, target), an extension's source flat, text holding a
    /// line break as a literal block. Reading the output gives the same file.
    ///
    /// Refused, as Go refuses it: an extension's source with no settings
    /// (Go holds none as a missing map, which its flat form cannot write).
    public Result<String, RenderError> yaml() {
        String source = switch (definition.source()) {
            case Source.Custom c -> {
                if (c.settings().isEmpty()) {
                    yield null;
                }
                ObjectNode settings = DefinitionCodec.encode(c).deepCopy();
                settings.remove(List.of("kind", "type"));
                yield "{\"kind\":" + GoText.quote(c.type()) + "," + GoJson.write(settings.get("settings")).substring(1);
            }
            case Source.Configured c when c.base() == BuiltInKind.CUSTOM -> "{\"kind\":" + GoText.quote(c.type()) + ",\"config\":"
                    + switch (c.config()) {
                        case ConfigRef.Own _ -> "true";
                        case ConfigRef.Key k -> GoJson.write(NODES.stringNode(k.key()));
                    } + "}";
            case null -> "null";
            default -> GoJson.write(DefinitionCodec.encode(definition.source()));
        };
        if (source == null) {
            return Result.err(new RenderError("source: json: error calling MarshalJSON for type *jsontext.Value: "
                    + "an extension's source with no settings does not render"));
        }
        List<GoYamlEmitter.Node> root = new ArrayList<>();
        try {
            add(root, "application", GoJson.write(NODES.stringNode(application)));
            add(root, "client", GoJson.write(NODES.stringNode(client)));
            add(root, "code", GoJson.write(NODES.stringNode(code)));
            add(root, "name", GoJson.write(NODES.stringNode(definition.name())));
            if (active != null) add(root, "active", active.toString());
            if (definition.keepFailedPayloads()) add(root, "keepFailedPayloads", "true");
            add(root, "source", source);
            add(root, "split", GoJson.write(DefinitionCodec.encodeNullable(definition.split())));
            add(root, "target", GoJson.write(DefinitionCodec.encode(definition.target())));
        } catch (JacksonException e) {
            return Result.err(new RenderError("source: " + e.getOriginalMessage()));
        }
        return Result.ok(GoYamlEmitter.write(new GoYamlEmitter.Mapping(root)));
    }

    private static void add(List<GoYamlEmitter.Node> root, String key, String json) {
        root.add(new GoYamlEmitter.Scalar(GoYaml.STR, key, false));
        try (JsonParser p = DEEP.createParser(tools.jackson.core.ObjectReadContext.empty(), json)) {
            p.nextToken();
            root.add(node(p));
            if (p.nextToken() != null) throw new IllegalStateException("trailing JSON after " + key);
        }
    }

    /// Go's `jsonNode`: a YAML node from JSON tokens, keeping the object key
    /// order (and a key given twice, as Go's token reader does).
    private static GoYamlEmitter.Node node(JsonParser p) {
        JsonToken t = p.currentToken();
        return switch (t) {
            case START_OBJECT -> {
                List<GoYamlEmitter.Node> content = new ArrayList<>();
                while (p.nextToken() != JsonToken.END_OBJECT) {
                    content.add(new GoYamlEmitter.Scalar(GoYaml.STR, p.currentName(), false));
                    p.nextToken();
                    content.add(node(p));
                }
                yield new GoYamlEmitter.Mapping(content);
            }
            case START_ARRAY -> {
                List<GoYamlEmitter.Node> items = new ArrayList<>();
                while (p.nextToken() != JsonToken.END_ARRAY) items.add(node(p));
                yield new GoYamlEmitter.Sequence(items);
            }
            case VALUE_STRING -> {
                String s = p.getString();
                yield new GoYamlEmitter.Scalar(GoYaml.STR, s, s.contains("\n"));
            }
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
                String text = p.getString();
                boolean f = text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0;
                yield new GoYamlEmitter.Scalar(f ? GoYaml.FLOAT : GoYaml.INT, text, false);
            }
            case VALUE_TRUE, VALUE_FALSE -> new GoYamlEmitter.Scalar(GoYaml.BOOL, Boolean.toString(t == JsonToken.VALUE_TRUE), false);
            case VALUE_NULL -> new GoYamlEmitter.Scalar(GoYaml.NULL, "null", false);
            default -> throw new IllegalStateException("unexpected JSON token " + t);
        };
    }
}
