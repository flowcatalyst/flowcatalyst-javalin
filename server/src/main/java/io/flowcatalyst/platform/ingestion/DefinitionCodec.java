package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/// The JSON form of a definition, read and written as the Go platform reads
/// and writes it (`docs/spec/ingestion.md` §3), so that the two accept the same
/// definitions, refuse the same ones with the same words where the words are
/// the platform's own, and store what the other reads back.
///
/// Reading is strict: a field a type does not have is an error anywhere in a
/// definition, so a misspelt setting fails loudly instead of being ignored.
/// It follows `encoding/json`'s rules where they decide what is accepted:
///
/// - a field name matches exactly, else ignoring case;
/// - `null` leaves a text, number or flag as not given (`""`, `0`, false), and
///   an optional setting absent; a duration given as `null` is an error;
/// - a whole number field takes an integer literal only (`1.5`, `1e2` are errors);
/// - a mismatched value or an unknown field is remembered and the reading goes
///   on, so the first such problem is the one reported, unless a duration
///   that does not read ends the reading first;
/// - a union (`{"kind": ..., ...}`) reads its kind, then the rest of its
///   fields in key order (Go re-writes the rest as a map, which sorts them);
///   the source and split of a definition are read after its other fields,
///   and an http source's auth, a poll's track, auth and results after theirs.
///
/// One difference from Go is kept (`docs/go-mirror/2026-11-21-ingestion.md`): a
/// key given twice is read once, with its last value; Go also judges the
/// earlier value's type.
final class DefinitionCodec {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private DefinitionCodec() {
    }

    /// The reading ended: `message` is what Go answers, word for word where the
    /// words are the platform's own (union kinds, durations, config references,
    /// unknown fields), and a description of the same mismatch where they are
    /// `encoding/json`'s.
    static final class Failure extends RuntimeException {
        /// Go's `json.UnmarshalTypeError` the reading ended on, when it did:
        /// its field path (`credential.name`) and Go's name of the type the
        /// field wants (`int`, `ingestion.SecretRef`); `null` otherwise.
        final String typeField;
        final String goType;

        Failure(String message) {
            this(message, null, null);
        }

        Failure(String message, String typeField, String goType) {
            super(message, null, false, false);
            this.typeField = typeField;
            this.goType = goType;
        }
    }

    // ── reading ────────────────────────────────────────────────────────────

    /// Reads the text of a definition. Not JSON, or JSON followed by more, is
    /// [Definition.ParseError.NotJson]; JSON that is not a definition is
    /// [Definition.ParseError.NotADefinition].
    static Result<Definition, Definition.ParseError> parse(String text) {
        JsonNode root;
        try (JsonParser p = Json.MAPPER.createParser(text)) {
            root = Json.MAPPER.readTree(p);
            if (root == null || root.isMissingNode()) {
                return Result.err(new Definition.ParseError.NotJson("unexpected end of JSON input"));
            }
            if (p.nextToken() != null) {
                return Result.err(new Definition.ParseError.NotJson("invalid character after top-level value"));
            }
        } catch (JacksonException e) {
            String m = e.getOriginalMessage();
            return Result.err(new Definition.ParseError.NotJson(m == null ? "malformed JSON" : m));
        }
        try {
            return Result.ok(definition(root));
        } catch (Failure f) {
            return Result.err(new Definition.ParseError.NotADefinition(f.getMessage()));
        }
    }

    /// A definition from a JSON value (`null` is the empty definition, as in Go).
    static Definition definition(JsonNode node) {
        var name = new Slot<>("");
        var keep = new Slot<>(false);
        var source = new Slot<JsonNode>(null);
        var split = new Slot<JsonNode>(null);
        var target = new Slot<>(Target.empty());
        Strict st = new Strict();
        if (!node.isNull()) {
            st.fields(node, "definition", List.of(
                    field("name", v -> st.string(v, "name", name)),
                    field("keepFailedPayloads", v -> st.bool(v, "keepFailedPayloads", keep)),
                    field("source", source::set),
                    field("split", split::set),
                    field("target", v -> {
                        if (v.isNull()) return;
                        if (!v.isObject()) {
                            st.mismatch(v, "target", "Target");
                            return;
                        }
                        target.set(targetFields(v, st));
                    })));
        }
        st.finish();
        Source src = source.value == null || source.value.isNull() ? null : source(source.value);
        Split spl = split.value == null || split.value.isNull() ? null : split(split.value);
        return new Definition(name.value, keep.value, src, spl, target.value);
    }

    /// A target column or value, read strictly on its own.
    static Target target(JsonNode node) {
        Strict st = new Strict();
        Target t = Target.empty();
        if (!node.isNull()) {
            if (!node.isObject()) {
                st.mismatch(node, "", "Target");
            } else {
                t = targetFields(node, st);
            }
        }
        st.finish();
        return t;
    }

    private static Target targetFields(JsonNode node, Strict st) {
        var kind = new Slot<>("");
        var code = new Slot<>("");
        var targetUrl = new Slot<>("");
        var pool = new Slot<>("");
        var connection = new Slot<String>(null);
        var serviceAccount = new Slot<String>(null);
        var mode = new Slot<>("");
        var batchSize = new Slot<>(0L);
        var dataOnly = new Slot<>(false);
        var wrapNonJson = new Slot<>(false);
        st.fields(node, "Target", List.of(
                field("kind", v -> st.string(v, "target.kind", kind)),
                field("code", v -> st.string(v, "target.code", code)),
                field("targetUrl", v -> st.string(v, "target.targetUrl", targetUrl)),
                field("pool", v -> st.string(v, "target.pool", pool)),
                field("connection", v -> st.optionalString(v, "target.connection", connection)),
                field("serviceAccount", v -> st.optionalString(v, "target.serviceAccount", serviceAccount)),
                field("mode", v -> st.string(v, "target.mode", mode)),
                field("batchSize", v -> st.integer(v, "target.batchSize", batchSize)),
                field("dataOnly", v -> st.bool(v, "target.dataOnly", dataOnly)),
                field("wrapNonJson", v -> st.bool(v, "target.wrapNonJson", wrapNonJson))));
        return new Target(kind.value, code.value, targetUrl.value, pool.value, connection.value, serviceAccount.value,
                mode.value, batchSize.value, dataOnly.value, wrapNonJson.value);
    }

    /// A source object by its kind; one carrying `config` is a reference
    /// ([Source.Configured]), not a source with settings.
    static Source source(JsonNode node) {
        if (node.isObject() && node.has("config")) {
            return configured(node);
        }
        return tagged(node, "source", Map.of(
                "http", DefinitionCodec::http,
                "sftp", DefinitionCodec::sftp,
                "s3", DefinitionCodec::s3,
                "sqs", DefinitionCodec::sqs,
                "rabbitmq", DefinitionCodec::rabbitMq,
                "database-poll", DefinitionCodec::databasePoll,
                "api-poll", DefinitionCodec::apiPoll,
                "custom", DefinitionCodec::custom));
    }

    /// A split object by its kind.
    static Split split(JsonNode node) {
        return tagged(node, "split", Map.of(
                "none", rest -> {
                    strictEmpty(rest, "None");
                    return new Split.None();
                },
                "csv", rest -> {
                    Strict st = new Strict();
                    var header = new Slot<>(false);
                    st.fields(rest, "CSV", List.of(field("header", v -> st.bool(v, "header", header))));
                    st.finish();
                    return new Split.Csv(header.value);
                },
                "json", rest -> {
                    Strict st = new Strict();
                    var path = new Slot<>("");
                    st.fields(rest, "JSON", List.of(field("arrayPath", v -> st.string(v, "arrayPath", path))));
                    st.finish();
                    return new Split.Json(path.value);
                },
                "xml", rest -> {
                    Strict st = new Strict();
                    var element = new Slot<>("");
                    st.fields(rest, "XML", List.of(field("element", v -> st.string(v, "element", element))));
                    st.finish();
                    return new Split.Xml(element.value);
                }));
    }

    /// The source a config entry's settings make for the built-in kind `base`
    /// (Go `effectiveDefinition`): the settings with the kind added, read as an
    /// inline source is, strictly.
    static Source entrySource(BuiltInKind base, ObjectNode settings) {
        ObjectNode body = NODES.objectNode();
        settings.properties().forEach(e -> body.set(e.getKey(), e.getValue()));
        body.put("kind", base.wire());
        return source(body);
    }

    /// An extension's source from a config entry: the entry's settings are the
    /// object itself, each value as Go's `any` holds it. A number beyond a
    /// float64 is `encoding/json`'s error (Go reads the settings in key order,
    /// each value in its own order), its value as this port renders it.
    static Source.Custom entryCustom(String type, ObjectNode settings) {
        List<String> keys = new ArrayList<>(settings.propertyNames());
        keys.sort(SettingValue.GO_KEY_ORDER);
        Map<String, SettingValue> out = new LinkedHashMap<>();
        for (String k : keys) {
            outOfRange(settings.get(k), "." + k, false);
            out.put(k, new Strict().settingValue(settings.get(k), "settings." + k));
        }
        return new Source.Custom(type, out);
    }

    private static void outOfRange(JsonNode v, String path, boolean indexed) {
        if (v.isNumber() && Double.isInfinite(v.isBigDecimal() ? v.decimalValue().doubleValue() : v.doubleValue())) {
            String lit = v.isBigDecimal() ? goNumber(v.decimalValue()) : v.asString();
            throw new Failure("json: cannot unmarshal number " + lit + " into " + (indexed ? "" : "Go struct field ") + path
                    + " of type float64");
        }
        if (v.isArray()) {
            for (int i = 0; i < v.size(); i++) outOfRange(v.get(i), path + "." + i, true);
        } else if (v.isObject()) {
            for (Map.Entry<String, JsonNode> e : v.properties()) outOfRange(e.getValue(), path + "." + e.getKey(), indexed);
        }
    }

    /// A decimal as JSON wrote it, as near as it is kept: `1e400`.
    private static String goNumber(java.math.BigDecimal d) {
        if (d.scale() >= 0) return d.toPlainString();
        return d.unscaledValue() + "e" + (-d.scale());
    }

    private static Source configured(JsonNode node) {
        JsonNode kindNode = node.get("kind");
        if (kindNode == null || !(kindNode.isString() || kindNode.isNull()) || kindNode.asString("").isEmpty()) {
            throw new Failure("source needs a kind");
        }
        String kind = kindNode.asString();
        BuiltInKind base = BuiltInKind.fromWire(kind)
                .orElseThrow(() -> new Failure("source kind " + GoText.quote(kind) + " is not known"));
        ConfigRef ref = configRef(node.get("config"), kind);
        String type = "";
        List<String> others = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            String name = e.getKey();
            if (name.equals("kind") || name.equals("config")) continue;
            if (name.equals("type") && base == BuiltInKind.CUSTOM) {
                JsonNode t = e.getValue();
                if (t.isNull()) continue;
                if (!t.isString()) throw new Failure("source custom: type must be text");
                type = t.asString();
                continue;
            }
            others.add(name);
        }
        others.sort(SettingValue.GO_KEY_ORDER);
        return new Source.Configured(base, type, ref, others);
    }

    private static ConfigRef configRef(JsonNode v, String kind) {
        if (v != null && v.isBoolean() && v.booleanValue()) return new ConfigRef.Own();
        if (v != null && v.isString()) return new ConfigRef.Key(v.asString());
        throw new Failure("source " + kind + ": config is true (the ingestion's own code) or the key of the entry");
    }

    private static Source http(JsonNode rest) {
        Strict st = new Strict();
        var auth = new Slot<JsonNode>(null);
        var rateLimit = new Slot<Source.RateLimit>(null);
        var accept = new Slot<Source.Accept>(null);
        st.fields(rest, "HTTP", List.of(
                field("auth", auth::set),
                field("rateLimit", v -> st.object(v, "rateLimit", "RateLimit", rateLimit, o -> rateLimit(o, st))),
                field("accept", v -> st.object(v, "accept", "Accept", accept, o -> accept(o, st)))));
        st.finish();
        HttpAuth a = auth.value == null ? null : tagged(auth.value, "auth", Map.of(
                "flowcatalyst-token", r -> {
                    Strict s = new Strict();
                    var application = new Slot<>("");
                    var principal = new Slot<String>(null);
                    s.fields(r, "FlowCatalystToken", List.of(
                            field("application", v -> s.string(v, "application", application)),
                            field("principalId", v -> s.optionalString(v, "principalId", principal))));
                    s.finish();
                    return new HttpAuth.FlowCatalystToken(application.value, principal.value);
                },
                "basic", r -> {
                    Strict s = new Strict();
                    var username = new Slot<>("");
                    var password = new Slot<>(new SecretRef(""));
                    s.fields(r, "BasicAuth", List.of(
                            field("username", v -> s.string(v, "username", username)),
                            field("password", v -> s.secret(v, "password", password))));
                    s.finish();
                    return new HttpAuth.Basic(username.value, password.value);
                },
                "bearer", r -> {
                    Strict s = new Strict();
                    var token = new Slot<>(new SecretRef(""));
                    s.fields(r, "BearerAuth", List.of(field("token", v -> s.secret(v, "token", token))));
                    s.finish();
                    return new HttpAuth.Bearer(token.value);
                }));
        return new Source.Http(a, rateLimit.value, accept.value);
    }

    private static Source.RateLimit rateLimit(JsonNode o, Strict st) {
        var requests = new Slot<>(0L);
        var per = new Slot<>(new IsoDuration(0));
        st.fields(o, "RateLimit", List.of(
                field("requests", v -> st.integer(v, "rateLimit.requests", requests)),
                field("per", v -> st.duration(v, per))));
        return new Source.RateLimit(requests.value, per.value);
    }

    private static Source.Accept accept(JsonNode o, Strict st) {
        var types = new Slot<List<String>>(List.of());
        var body = new Slot<>("");
        st.fields(o, "Accept", List.of(
                field("contentTypes", v -> st.strings(v, "accept.contentTypes", types)),
                field("body", v -> st.string(v, "accept.body", body))));
        return new Source.Accept(types.value, body.value);
    }

    private static Source sftp(JsonNode rest) {
        Strict st = new Strict();
        var host = new Slot<>("");
        var port = new Slot<>(0L);
        var directory = new Slot<>("");
        var username = new Slot<>("");
        var credential = new Slot<>(new SecretRef(""));
        var knownHosts = new Slot<String>(null);
        var acceptAny = new Slot<>(false);
        var include = new Slot<String>(null);
        var every = new Slot<>(new IsoDuration(0));
        st.fields(rest, "Sftp", List.of(
                field("host", v -> st.string(v, "host", host)),
                field("port", v -> st.integer(v, "port", port)),
                field("directory", v -> st.string(v, "directory", directory)),
                field("username", v -> st.string(v, "username", username)),
                field("credential", v -> st.secret(v, "credential", credential)),
                field("knownHosts", v -> st.optionalString(v, "knownHosts", knownHosts)),
                field("acceptAnyHostKey", v -> st.bool(v, "acceptAnyHostKey", acceptAny)),
                field("include", v -> st.optionalString(v, "include", include)),
                field("every", v -> st.duration(v, every))));
        st.finish();
        return new Source.Sftp(host.value, port.value, directory.value, username.value, credential.value, knownHosts.value,
                acceptAny.value, include.value, every.value);
    }

    private static Source s3(JsonNode rest) {
        Strict st = new Strict();
        var region = new Slot<>("");
        var bucket = new Slot<>("");
        var prefix = new Slot<String>(null);
        var every = new Slot<>(new IsoDuration(0));
        var credential = new Slot<Source.AwsCredential>(null);
        st.fields(rest, "S3", List.of(
                field("region", v -> st.string(v, "region", region)),
                field("bucket", v -> st.string(v, "bucket", bucket)),
                field("prefix", v -> st.optionalString(v, "prefix", prefix)),
                field("every", v -> st.duration(v, every)),
                field("credential", v -> st.object(v, "credential", "AWSCredential", credential, o -> awsCredential(o, st)))));
        st.finish();
        return new Source.S3(region.value, bucket.value, prefix.value, every.value, credential.value);
    }

    private static Source sqs(JsonNode rest) {
        Strict st = new Strict();
        var region = new Slot<>("");
        var queue = new Slot<>("");
        var credential = new Slot<Source.AwsCredential>(null);
        st.fields(rest, "Sqs", List.of(
                field("region", v -> st.string(v, "region", region)),
                field("queue", v -> st.string(v, "queue", queue)),
                field("credential", v -> st.object(v, "credential", "AWSCredential", credential, o -> awsCredential(o, st)))));
        st.finish();
        return new Source.Sqs(region.value, queue.value, credential.value);
    }

    private static Source.AwsCredential awsCredential(JsonNode o, Strict st) {
        var id = new Slot<>("");
        var secret = new Slot<>(new SecretRef(""));
        st.fields(o, "AWSCredential", List.of(
                field("accessKeyId", v -> st.string(v, "credential.accessKeyId", id)),
                field("secretAccessKey", v -> st.secret(v, "credential.secretAccessKey", secret))));
        return new Source.AwsCredential(id.value, secret.value);
    }

    private static Source rabbitMq(JsonNode rest) {
        Strict st = new Strict();
        var uri = new Slot<>("");
        var queue = new Slot<>("");
        var username = new Slot<>("");
        var password = new Slot<>(new SecretRef(""));
        st.fields(rest, "RabbitMQ", List.of(
                field("uri", v -> st.string(v, "uri", uri)),
                field("queue", v -> st.string(v, "queue", queue)),
                field("username", v -> st.string(v, "username", username)),
                field("password", v -> st.secret(v, "password", password))));
        st.finish();
        return new Source.RabbitMq(uri.value, queue.value, username.value, password.value);
    }

    private static Source databasePoll(JsonNode rest) {
        Strict st = new Strict();
        var jdbcUrl = new Slot<>("");
        var username = new Slot<>("");
        var password = new Slot<>(new SecretRef(""));
        var table = new Slot<>("");
        var track = new Slot<JsonNode>(null);
        var maxRows = new Slot<>(0L);
        var every = new Slot<>(new IsoDuration(0));
        st.fields(rest, "DatabasePoll", List.of(
                field("jdbcUrl", v -> st.string(v, "jdbcUrl", jdbcUrl)),
                field("username", v -> st.string(v, "username", username)),
                field("password", v -> st.secret(v, "password", password)),
                field("table", v -> st.string(v, "table", table)),
                field("track", track::set),
                field("maxRows", v -> st.integer(v, "maxRows", maxRows)),
                field("every", v -> st.duration(v, every))));
        st.finish();
        Track t = track.value == null ? null : tagged(track.value, "track", Map.of(
                "watermark", r -> {
                    Strict s = new Strict();
                    var column = new Slot<>("");
                    var type = new Slot<>("");
                    s.fields(r, "Watermark", List.of(
                            field("column", v -> s.string(v, "column", column)),
                            field("type", v -> s.string(v, "type", type))));
                    s.finish();
                    return new Track.Watermark(column.value, type.value);
                },
                "status", r -> {
                    Strict s = new Strict();
                    var column = new Slot<>("");
                    var key = new Slot<>("");
                    var pending = new Slot<>("");
                    var processed = new Slot<>("");
                    s.fields(r, "StatusTrack", List.of(
                            field("column", v -> s.string(v, "column", column)),
                            field("keyColumn", v -> s.string(v, "keyColumn", key)),
                            field("pending", v -> s.string(v, "pending", pending)),
                            field("processed", v -> s.string(v, "processed", processed))));
                    s.finish();
                    return new Track.Status(column.value, key.value, pending.value, processed.value);
                }));
        return new Source.DatabasePoll(jdbcUrl.value, username.value, password.value, table.value, t, maxRows.value, every.value);
    }

    private static Source apiPoll(JsonNode rest) {
        Strict st = new Strict();
        var url = new Slot<>("");
        var method = new Slot<>("");
        var headers = new Slot<List<Source.Header>>(List.of());
        var body = new Slot<String>(null);
        var auth = new Slot<JsonNode>(null);
        var results = new Slot<JsonNode>(null);
        var cursor = new Slot<Source.Cursor>(null);
        var every = new Slot<>(new IsoDuration(0));
        var idle = new Slot<>(new IsoDuration(0));
        st.fields(rest, "APIPoll", List.of(
                field("url", v -> st.string(v, "url", url)),
                field("method", v -> st.string(v, "method", method)),
                field("headers", v -> headers.set(headers(v, st))),
                field("body", v -> st.optionalString(v, "body", body)),
                field("auth", auth::set),
                field("results", results::set),
                field("cursor", v -> st.object(v, "cursor", "Cursor", cursor, o -> cursor(o, st))),
                field("every", v -> st.duration(v, every)),
                field("idleDelay", v -> st.duration(v, idle))));
        st.finish();
        ApiAuth a = auth.value == null ? null : apiAuth(auth.value);
        Results r = results.value == null ? null : tagged(results.value, "results", Map.of(
                "records", x -> {
                    strictEmpty(x, "RecordResults");
                    return new Results.Records();
                },
                "json-path", x -> {
                    Strict s = new Strict();
                    var path = new Slot<>("");
                    s.fields(x, "JSONPathResults", List.of(field("path", v -> s.string(v, "path", path))));
                    s.finish();
                    return new Results.JsonPath(path.value);
                },
                "header", x -> {
                    Strict s = new Strict();
                    var name = new Slot<>("");
                    var equals = new Slot<String>(null);
                    s.fields(x, "HeaderResults", List.of(
                            field("name", v -> s.string(v, "name", name)),
                            field("equals", v -> s.optionalString(v, "equals", equals))));
                    s.finish();
                    return new Results.Header(name.value, equals.value);
                }));
        return new Source.ApiPoll(url.value, method.value, headers.value, body.value, a, r, cursor.value, every.value, idle.value);
    }

    private static List<Source.Header> headers(JsonNode v, Strict st) {
        if (v.isNull()) return List.of();
        if (!v.isArray()) {
            st.mismatch(v, "headers", "[]Header");
            return List.of();
        }
        List<Source.Header> out = new ArrayList<>();
        for (JsonNode item : v) {
            var name = new Slot<>("");
            var value = new Slot<>("");
            String at = "headers." + out.size();
            if (item.isObject()) {
                st.fields(item, "Header", List.of(
                        field("name", x -> st.string(x, "headers.name", at + ".name", name)),
                        field("value", x -> st.string(x, "headers.value", at + ".value", value))));
            } else if (!item.isNull()) {
                st.mismatch(item, "headers", at, "Header");
            }
            out.add(new Source.Header(name.value, value.value));
        }
        return out;
    }

    private static Source.Cursor cursor(JsonNode o, Strict st) {
        var from = new Slot<>("");
        var param = new Slot<>("");
        var initial = new Slot<String>(null);
        st.fields(o, "Cursor", List.of(
                field("from", v -> st.string(v, "cursor.from", from)),
                field("param", v -> st.string(v, "cursor.param", param)),
                field("initial", v -> st.optionalString(v, "cursor.initial", initial))));
        return new Source.Cursor(from.value, param.value, initial.value);
    }

    private static ApiAuth apiAuth(JsonNode node) {
        return tagged(node, "auth", Map.of(
                "none", r -> {
                    strictEmpty(r, "NoAuth");
                    return new ApiAuth.None();
                },
                "basic", r -> {
                    Strict s = new Strict();
                    var username = new Slot<>("");
                    var password = new Slot<>(new SecretRef(""));
                    s.fields(r, "APIBasic", List.of(
                            field("username", v -> s.string(v, "username", username)),
                            field("password", v -> s.secret(v, "password", password))));
                    s.finish();
                    return new ApiAuth.Basic(username.value, password.value);
                },
                "bearer", r -> {
                    Strict s = new Strict();
                    var token = new Slot<>(new SecretRef(""));
                    s.fields(r, "APIBearer", List.of(field("token", v -> s.secret(v, "token", token))));
                    s.finish();
                    return new ApiAuth.Bearer(token.value);
                },
                "api-key", r -> {
                    Strict s = new Strict();
                    var header = new Slot<>("");
                    var value = new Slot<>(new SecretRef(""));
                    s.fields(r, "APIKey", List.of(
                            field("header", v -> s.string(v, "header", header)),
                            field("value", v -> s.secret(v, "value", value))));
                    s.finish();
                    return new ApiAuth.ApiKey(header.value, value.value);
                },
                "oauth-client-credentials", r -> {
                    Strict s = new Strict();
                    var tokenUrl = new Slot<>("");
                    var clientId = new Slot<>("");
                    var secret = new Slot<>(new SecretRef(""));
                    var scope = new Slot<String>(null);
                    var audience = new Slot<String>(null);
                    var in = new Slot<>("");
                    s.fields(r, "ClientCredentials", List.of(
                            field("tokenUrl", v -> s.string(v, "tokenUrl", tokenUrl)),
                            field("clientId", v -> s.string(v, "clientId", clientId)),
                            field("clientSecret", v -> s.secret(v, "clientSecret", secret)),
                            field("scope", v -> s.optionalString(v, "scope", scope)),
                            field("audience", v -> s.optionalString(v, "audience", audience)),
                            field("credentialsIn", v -> s.string(v, "credentialsIn", in))));
                    s.finish();
                    return new ApiAuth.ClientCredentials(tokenUrl.value, clientId.value, secret.value, scope.value,
                            audience.value, in.value);
                },
                "login", r -> {
                    Strict s = new Strict();
                    var url = new Slot<>("");
                    var format = new Slot<>("");
                    var usernameField = new Slot<>("");
                    var passwordField = new Slot<>("");
                    var username = new Slot<>("");
                    var password = new Slot<>(new SecretRef(""));
                    var extra = new Slot<Map<String, String>>(Map.of());
                    var tokenPath = new Slot<>("");
                    var expiresIn = new Slot<String>(null);
                    var lifetime = new Slot<>(new IsoDuration(0));
                    var header = new Slot<>("");
                    var prefix = new Slot<>("");
                    s.fields(r, "Login", List.of(
                            field("url", v -> s.string(v, "url", url)),
                            field("format", v -> s.string(v, "format", format)),
                            field("usernameField", v -> s.string(v, "usernameField", usernameField)),
                            field("passwordField", v -> s.string(v, "passwordField", passwordField)),
                            field("username", v -> s.string(v, "username", username)),
                            field("password", v -> s.secret(v, "password", password)),
                            field("extraFields", v -> extra.set(s.stringMap(v, "extraFields"))),
                            field("tokenPath", v -> s.string(v, "tokenPath", tokenPath)),
                            field("expiresInPath", v -> s.optionalString(v, "expiresInPath", expiresIn)),
                            field("lifetime", v -> s.duration(v, lifetime)),
                            field("header", v -> s.string(v, "header", header)),
                            field("prefix", v -> s.string(v, "prefix", prefix))));
                    s.finish();
                    return new ApiAuth.Login(url.value, format.value, usernameField.value, passwordField.value,
                            username.value, password.value, extra.value, tokenPath.value, expiresIn.value,
                            lifetime.value, header.value, prefix.value);
                }));
    }

    private static Source custom(JsonNode rest) {
        Strict st = new Strict();
        var type = new Slot<>("");
        var settings = new Slot<Map<String, SettingValue>>(Map.of());
        st.fields(rest, "Custom", List.of(
                field("type", v -> st.string(v, "type", type)),
                field("settings", v -> {
                    if (v.isNull()) return;
                    if (!v.isObject()) {
                        st.mismatch(v, "settings", "map[string]any");
                        return;
                    }
                    Map<String, SettingValue> out = new LinkedHashMap<>();
                    for (Map.Entry<String, JsonNode> e : v.properties()) {
                        SettingValue sv = st.settingValue(e.getValue(), "settings." + e.getKey());
                        if (sv != null) out.put(e.getKey(), sv);
                    }
                    settings.set(out);
                })));
        st.finish();
        return new Source.Custom(type.value, SettingValue.sorted(settings.value));
    }

    /// Go's `decodeTagged`: the kind, then the member read from the other
    /// fields in key order (Go re-writes them as a map, which sorts them: the
    /// one place the order changes), with the member's error prefixed by what
    /// and kind.
    private static <U> U tagged(JsonNode node, String what, Map<String, Function<ObjectNode, U>> members) {
        if (!node.isObject()) throw new Failure(what + " must be an object with a kind");
        JsonNode k = node.get("kind");
        if (k == null || !(k.isString() || k.isNull()) || k.asString("").isEmpty()) {
            throw new Failure(what + " needs a kind");
        }
        String kind = k.asString();
        Function<ObjectNode, U> decode = members.get(kind);
        if (decode == null) throw new Failure(what + " kind " + GoText.quote(kind) + " is not known");
        ObjectNode rest = NODES.objectNode();
        node.properties().stream()
                .filter(e -> !e.getKey().equals("kind"))
                .sorted((a, b) -> SettingValue.GO_KEY_ORDER.compare(a.getKey(), b.getKey()))
                .forEach(e -> rest.set(e.getKey(), e.getValue()));
        try {
            return decode.apply(rest);
        } catch (Failure f) {
            throw new Failure(what + " " + kind + ": " + f.getMessage(), f.typeField, f.goType);
        }
    }

    /// A member with no fields: anything given is an unknown field.
    private static void strictEmpty(JsonNode rest, String type) {
        Strict st = new Strict();
        st.fields(rest, type, List.of());
        st.finish();
    }

    /// A value slot a field writes into.
    private static final class Slot<T> {
        T value;

        Slot(T initial) {
            this.value = initial;
        }

        void set(T v) {
            this.value = v;
        }
    }

    private record Field(String name, Consumer<JsonNode> sink) {
    }

    private static Field field(String name, Consumer<JsonNode> sink) {
        return new Field(name, sink);
    }

    /// One `encoding/json` decoding pass: the first mismatch or unknown field is
    /// kept and the pass goes on; [#finish] answers it.
    private static final class Strict {
        private String saved;
        private String savedField;
        private String savedType;

        void save(String message) {
            if (saved == null) saved = message;
        }

        void finish() {
            if (saved != null) throw new Failure(saved, savedField, savedType);
        }

        /// Reads the fields of an object in its own order (a union member's are
        /// already in key order: [#tagged] wrote them so), matching a name
        /// exactly, else ignoring case.
        void fields(JsonNode node, String type, List<Field> fields) {
            if (!node.isObject()) {
                mismatch(node, "", type);
                return;
            }
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                Field f = match(fields, e.getKey());
                if (f == null) {
                    save("json: unknown field " + GoText.quote(e.getKey()));
                    continue;
                }
                f.sink().accept(e.getValue());
            }
        }

        private static Field match(List<Field> fields, String key) {
            for (Field f : fields) {
                if (f.name().equals(key)) return f;
            }
            for (Field f : fields) {
                if (f.name().equalsIgnoreCase(key)) return f;
            }
            return null;
        }

        void mismatch(JsonNode v, String field, String type) {
            mismatch(v, field, field, type);
        }

        /// A mismatch whose `encoding/json` field path (`typeField`, with the
        /// index of a list item and the key of a map value) differs from the
        /// field this port names in its message.
        void mismatch(JsonNode v, String field, String typeField, String type) {
            String what = v.isString() ? "string" : v.isBoolean() ? "bool" : v.isArray() ? "array"
                    : v.isObject() ? "object" : v.isNumber() ? "number " + v.asString() : "value";
            if (saved == null) {
                savedField = typeField;
                savedType = goTypeName(type);
            }
            save("json: cannot unmarshal " + what + " into " + (field.isEmpty() ? "a value" : "field " + field) + " of type " + type);
        }

        /// Go's `reflect.Type.String()` of the type named here: a type of the
        /// ingestion package is qualified (`ingestion.SecretRef`, `[]ingestion.Header`),
        /// `any` is `interface {}`.
        private static String goTypeName(String type) {
            String elem = type.startsWith("[]") ? type.substring(2) : type;
            String prefix = type.substring(0, type.length() - elem.length());
            if (!elem.isEmpty() && Character.isUpperCase(elem.charAt(0))) return prefix + "ingestion." + elem;
            return type.replace("any", "interface {}");
        }

        void string(JsonNode v, String field, Slot<String> slot) {
            string(v, field, field, slot);
        }

        void string(JsonNode v, String field, String typeField, Slot<String> slot) {
            if (v.isNull()) return;
            if (v.isString()) slot.set(v.asString());
            else mismatch(v, field, typeField, "string");
        }

        void optionalString(JsonNode v, String field, Slot<String> slot) {
            if (v.isNull()) {
                slot.set(null);
                return;
            }
            if (v.isString()) slot.set(v.asString());
            else mismatch(v, field, "string");
        }

        void bool(JsonNode v, String field, Slot<Boolean> slot) {
            if (v.isNull()) return;
            if (v.isBoolean()) slot.set(v.booleanValue());
            else mismatch(v, field, "bool");
        }

        /// A Go `int`: an integer literal that fits in 64 bits.
        void integer(JsonNode v, String field, Slot<Long> slot) {
            if (v.isNull()) return;
            if (v.isIntegralNumber()) {
                BigInteger n = v.bigIntegerValue();
                if (n.bitLength() < 64) {
                    slot.set(n.longValue());
                    return;
                }
            }
            mismatch(v, field, "int");
        }

        /// A duration ends the pass when it does not read: Go reads it with its
        /// own decoder, whose error is returned at once.
        void duration(JsonNode v, Slot<IsoDuration> slot) {
            if (!v.isNull() && !v.isString()) throw new Failure("a duration is a string such as PT30S");
            String text = v.isNull() ? "" : v.asString();
            switch (IsoDuration.parse(text)) {
                case Result.Ok<IsoDuration, IsoDuration.Invalid>(IsoDuration d) -> slot.set(d);
                case Result.Err<IsoDuration, IsoDuration.Invalid>(IsoDuration.Invalid why) -> throw new Failure(why.message());
            }
        }

        void secret(JsonNode v, String field, Slot<SecretRef> slot) {
            if (v.isNull()) return;
            if (!v.isObject()) {
                mismatch(v, field, "SecretRef");
                return;
            }
            var name = new Slot<>("");
            fields(v, "SecretRef", List.of(field("name", x -> string(x, field + ".name", name))));
            slot.set(new SecretRef(name.value));
        }

        <T> void object(JsonNode v, String field, String type, Slot<T> slot, Function<JsonNode, T> read) {
            if (v.isNull()) {
                slot.set(null);
                return;
            }
            if (!v.isObject()) {
                mismatch(v, field, type);
                return;
            }
            slot.set(read.apply(v));
        }

        void strings(JsonNode v, String field, Slot<List<String>> slot) {
            if (v.isNull()) {
                slot.set(List.of());
                return;
            }
            if (!v.isArray()) {
                mismatch(v, field, "[]string");
                return;
            }
            List<String> out = new ArrayList<>();
            for (JsonNode item : v) {
                if (item.isString()) {
                    out.add(item.asString());
                } else {
                    if (!item.isNull()) mismatch(item, field, field + "." + out.size(), "string");
                    out.add("");
                }
            }
            slot.set(out);
        }

        Map<String, String> stringMap(JsonNode v, String field) {
            if (v.isNull()) return Map.of();
            if (!v.isObject()) {
                mismatch(v, field, "map[string]string");
                return Map.of();
            }
            Map<String, String> out = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : v.properties()) {
                JsonNode x = e.getValue();
                if (x.isString()) {
                    out.put(e.getKey(), x.asString());
                } else {
                    if (!x.isNull()) mismatch(x, field, field + "." + e.getKey(), "string");
                    out.put(e.getKey(), "");
                }
            }
            return out;
        }

        /// Any JSON value, as Go's `any` holds it; `null` when a number is out
        /// of a double's range (a mismatch, as in Go).
        SettingValue settingValue(JsonNode v, String field) {
            if (v.isNull()) return new SettingValue.Null();
            if (v.isString()) return new SettingValue.Text(v.asString());
            if (v.isBoolean()) return new SettingValue.Bool(v.booleanValue());
            if (v.isNumber()) {
                double d = v.doubleValue();
                if (Double.isInfinite(d) || Double.isNaN(d)) {
                    mismatch(v, field, "float64");
                    return null;
                }
                return new SettingValue.Number(d);
            }
            if (v.isArray()) {
                List<SettingValue> items = new ArrayList<>();
                for (JsonNode item : v) {
                    SettingValue sv = settingValue(item, field);
                    items.add(sv == null ? new SettingValue.Null() : sv);
                }
                return new SettingValue.ListOf(items);
            }
            Map<String, SettingValue> members = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> e : v.properties()) {
                SettingValue sv = settingValue(e.getValue(), field + "." + e.getKey());
                if (sv != null) members.put(e.getKey(), sv);
            }
            return new SettingValue.Obj(SettingValue.sorted(members));
        }
    }

    // ── writing ────────────────────────────────────────────────────────────

    /// The JSON value of a definition, in Go's field order and omissions.
    static ObjectNode encode(Definition d) {
        ObjectNode o = NODES.objectNode();
        o.put("name", d.name());
        o.put("keepFailedPayloads", d.keepFailedPayloads());
        o.set("source", d.source() == null ? NODES.nullNode() : encode(d.source()));
        o.set("split", d.split() == null ? NODES.nullNode() : encode(d.split()));
        o.set("target", encode(d.target()));
        return o;
    }

    /// A source column's value: JSON `null` for none, as Go writes a nil source.
    static JsonNode encodeNullable(Source s) {
        return s == null ? NODES.nullNode() : encode(s);
    }

    /// A split column's value: JSON `null` for none.
    static JsonNode encodeNullable(Split s) {
        return s == null ? NODES.nullNode() : encode(s);
    }

    static ObjectNode encode(Target t) {
        ObjectNode o = NODES.objectNode();
        if (!t.kind().isEmpty()) o.put("kind", t.kind());
        o.put("code", t.code());
        if (!t.targetUrl().isEmpty()) o.put("targetUrl", t.targetUrl());
        if (!t.pool().isEmpty()) o.put("pool", t.pool());
        if (t.connection() != null) o.put("connection", t.connection());
        if (t.serviceAccount() != null) o.put("serviceAccount", t.serviceAccount());
        if (!t.mode().isEmpty()) o.put("mode", t.mode());
        o.put("batchSize", t.batchSize());
        if (t.dataOnly()) o.put("dataOnly", true);
        if (t.wrapNonJson()) o.put("wrapNonJson", true);
        return o;
    }

    static ObjectNode encode(Split s) {
        ObjectNode o = tag(s.wireKind());
        switch (s) {
            case Split.None _ -> {
            }
            case Split.Csv c -> o.put("header", c.header());
            case Split.Json j -> o.put("arrayPath", j.arrayPath());
            case Split.Xml x -> o.put("element", x.element());
        }
        return o;
    }

    static ObjectNode encode(Source src) {
        return switch (src) {
            case Source.Http h -> {
                ObjectNode o = tag("http");
                o.set("auth", h.auth() == null ? NODES.nullNode() : encode(h.auth()));
                if (h.rateLimit() != null) {
                    ObjectNode r = NODES.objectNode();
                    r.put("requests", h.rateLimit().requests());
                    r.put("per", h.rateLimit().per().toString());
                    o.set("rateLimit", r);
                }
                if (h.accept() != null) {
                    ObjectNode a = NODES.objectNode();
                    if (!h.accept().contentTypes().isEmpty()) a.set("contentTypes", texts(h.accept().contentTypes()));
                    if (!h.accept().body().isEmpty()) a.put("body", h.accept().body());
                    o.set("accept", a);
                }
                yield o;
            }
            case Source.Sftp s -> {
                ObjectNode o = tag("sftp");
                o.put("host", s.host());
                o.put("port", s.port());
                o.put("directory", s.directory());
                o.put("username", s.username());
                o.set("credential", secret(s.credential()));
                if (s.knownHosts() != null) o.put("knownHosts", s.knownHosts());
                if (s.acceptAnyHostKey()) o.put("acceptAnyHostKey", true);
                if (s.include() != null) o.put("include", s.include());
                o.put("every", s.every().toString());
                yield o;
            }
            case Source.S3 s -> {
                ObjectNode o = tag("s3");
                o.put("region", s.region());
                o.put("bucket", s.bucket());
                if (s.prefix() != null) o.put("prefix", s.prefix());
                o.put("every", s.every().toString());
                if (s.credential() != null) o.set("credential", encode(s.credential()));
                yield o;
            }
            case Source.Sqs s -> {
                ObjectNode o = tag("sqs");
                o.put("region", s.region());
                o.put("queue", s.queue());
                if (s.credential() != null) o.set("credential", encode(s.credential()));
                yield o;
            }
            case Source.RabbitMq s -> {
                ObjectNode o = tag("rabbitmq");
                o.put("uri", s.uri());
                o.put("queue", s.queue());
                o.put("username", s.username());
                o.set("password", secret(s.password()));
                yield o;
            }
            case Source.DatabasePoll s -> {
                ObjectNode o = tag("database-poll");
                o.put("jdbcUrl", s.jdbcUrl());
                o.put("username", s.username());
                o.set("password", secret(s.password()));
                o.put("table", s.table());
                o.set("track", s.track() == null ? NODES.nullNode() : encode(s.track()));
                o.put("maxRows", s.maxRows());
                o.put("every", s.every().toString());
                yield o;
            }
            case Source.ApiPoll s -> {
                ObjectNode o = tag("api-poll");
                o.put("url", s.url());
                o.put("method", s.method());
                if (!s.headers().isEmpty()) {
                    ArrayNode hs = NODES.arrayNode();
                    for (Source.Header h : s.headers()) {
                        ObjectNode x = NODES.objectNode();
                        x.put("name", h.name());
                        x.put("value", h.value());
                        hs.add(x);
                    }
                    o.set("headers", hs);
                }
                if (s.body() != null) o.put("body", s.body());
                o.set("auth", s.auth() == null ? NODES.nullNode() : encode(s.auth()));
                o.set("results", s.results() == null ? NODES.nullNode() : encode(s.results()));
                if (s.cursor() != null) {
                    ObjectNode c = NODES.objectNode();
                    c.put("from", s.cursor().from());
                    c.put("param", s.cursor().param());
                    if (s.cursor().initial() != null) c.put("initial", s.cursor().initial());
                    o.set("cursor", c);
                }
                o.put("every", s.every().toString());
                o.put("idleDelay", s.idleDelay().toString());
                yield o;
            }
            case Source.Custom c -> {
                ObjectNode o = tag("custom");
                o.put("type", c.type());
                if (!c.settings().isEmpty()) o.set("settings", settings(c.settings()));
                yield o;
            }
            case Source.Configured c -> {
                ObjectNode o = tag(c.base().wire());
                if (!c.type().isEmpty()) o.put("type", c.type());
                switch (c.config()) {
                    case ConfigRef.Own _ -> o.put("config", true);
                    case ConfigRef.Key k -> o.put("config", k.key());
                }
                yield o;
            }
        };
    }

    private static ObjectNode encode(HttpAuth a) {
        ObjectNode o = tag(a.wireKind());
        switch (a) {
            case HttpAuth.FlowCatalystToken t -> {
                o.put("application", t.application());
                if (t.principalId() != null) o.put("principalId", t.principalId());
            }
            case HttpAuth.Basic b -> {
                o.put("username", b.username());
                o.set("password", secret(b.password()));
            }
            case HttpAuth.Bearer b -> o.set("token", secret(b.token()));
        }
        return o;
    }

    private static ObjectNode encode(ApiAuth a) {
        ObjectNode o = tag(a.wireKind());
        switch (a) {
            case ApiAuth.None _ -> {
            }
            case ApiAuth.Basic b -> {
                o.put("username", b.username());
                o.set("password", secret(b.password()));
            }
            case ApiAuth.Bearer b -> o.set("token", secret(b.token()));
            case ApiAuth.ApiKey k -> {
                o.put("header", k.header());
                o.set("value", secret(k.value()));
            }
            case ApiAuth.ClientCredentials c -> {
                o.put("tokenUrl", c.tokenUrl());
                o.put("clientId", c.clientId());
                o.set("clientSecret", secret(c.clientSecret()));
                if (c.scope() != null) o.put("scope", c.scope());
                if (c.audience() != null) o.put("audience", c.audience());
                o.put("credentialsIn", c.credentialsIn());
            }
            case ApiAuth.Login l -> {
                o.put("url", l.url());
                o.put("format", l.format());
                o.put("usernameField", l.usernameField());
                o.put("passwordField", l.passwordField());
                o.put("username", l.username());
                o.set("password", secret(l.password()));
                if (!l.extraFields().isEmpty()) {
                    ObjectNode x = NODES.objectNode();
                    l.extraFields().forEach(x::put);
                    o.set("extraFields", x);
                }
                o.put("tokenPath", l.tokenPath());
                if (l.expiresInPath() != null) o.put("expiresInPath", l.expiresInPath());
                o.put("lifetime", l.lifetime().toString());
                o.put("header", l.header());
                o.put("prefix", l.prefix());
            }
        }
        return o;
    }

    private static ObjectNode encode(Track t) {
        ObjectNode o = tag(t.wireKind());
        switch (t) {
            case Track.Watermark w -> {
                o.put("column", w.column());
                o.put("type", w.type());
            }
            case Track.Status s -> {
                o.put("column", s.column());
                o.put("keyColumn", s.keyColumn());
                o.put("pending", s.pending());
                o.put("processed", s.processed());
            }
        }
        return o;
    }

    private static ObjectNode encode(Results r) {
        ObjectNode o = tag(r.wireKind());
        switch (r) {
            case Results.Records _ -> {
            }
            case Results.JsonPath j -> o.put("path", j.path());
            case Results.Header h -> {
                o.put("name", h.name());
                if (h.equals() != null) o.put("equals", h.equals());
            }
        }
        return o;
    }

    private static ObjectNode encode(Source.AwsCredential c) {
        ObjectNode o = NODES.objectNode();
        o.put("accessKeyId", c.accessKeyId());
        o.set("secretAccessKey", secret(c.secretAccessKey()));
        return o;
    }

    private static ObjectNode secret(SecretRef ref) {
        ObjectNode o = NODES.objectNode();
        o.put("name", ref.name());
        return o;
    }

    private static ArrayNode texts(List<String> values) {
        ArrayNode a = NODES.arrayNode();
        values.forEach(a::add);
        return a;
    }

    private static ObjectNode settings(Map<String, SettingValue> settings) {
        ObjectNode o = NODES.objectNode();
        settings.forEach((k, v) -> o.set(k, setting(v)));
        return o;
    }

    private static JsonNode setting(SettingValue v) {
        return switch (v) {
            case SettingValue.Text t -> NODES.stringNode(t.value());
            case SettingValue.Number n -> NODES.numberNode(n.value());
            case SettingValue.Bool b -> NODES.booleanNode(b.value());
            case SettingValue.Null _ -> NODES.nullNode();
            case SettingValue.ListOf l -> {
                ArrayNode a = NODES.arrayNode();
                l.items().forEach(i -> a.add(setting(i)));
                yield a;
            }
            case SettingValue.Obj o -> settings(o.members());
        };
    }

    private static ObjectNode tag(String kind) {
        ObjectNode o = NODES.objectNode();
        o.put("kind", kind);
        return o;
    }
}
