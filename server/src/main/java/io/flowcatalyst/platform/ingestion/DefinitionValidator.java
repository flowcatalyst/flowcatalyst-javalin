package io.flowcatalyst.platform.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/// The shape checks of a definition (`docs/spec/ingestion.md` §4.1), every
/// problem at once, field by field, with the Go platform's codes and words.
/// The order of the checks is the order the problems are reported in: the
/// name, the target, the split, the source, then the source's addresses.
///
/// A pattern here is matched against the whole value ([java.util.regex.Matcher#matches]):
/// Go's `^…$` does not let a trailing newline through, and Java's `$` would.
final class DefinitionValidator {

    private static Pattern p(String regex) {
        return Pattern.compile(regex);
    }

    static final Pattern CODE = p("[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?");
    /// A reference to another record by code: pool, connection, service account.
    private static final Pattern REF = p("[A-Za-z0-9][A-Za-z0-9_.:-]{0,99}");
    private static final Pattern JOB_CODE = p("[a-z0-9-]+(:[a-z0-9-]+){3}");
    /// An event type's code has the same four parts as a job's.
    private static final Pattern EVENT_TYPE_CODE = JOB_CODE;
    private static final Pattern MEDIA_TYPE = p("[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]{0,126}");
    private static final Pattern HOST = p("[A-Za-z0-9.-]{1,253}");
    private static final Pattern DIRECTORY = p("/?[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*");
    private static final Pattern REGION = p("[a-z]{2}(-[a-z]+)+-\\d");
    private static final Pattern SQS_QUEUE = p("[A-Za-z0-9_-]{1,80}(\\.fifo)?");
    private static final Pattern BUCKET = p("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]");
    private static final Pattern S3_PREFIX = p("[A-Za-z0-9!_*'()-][A-Za-z0-9!_.*'()-]*/([A-Za-z0-9!_.*'()-]+/)*");
    private static final Pattern TABLE = p("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");
    private static final Pattern COLUMN = p("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern JSON_PATH = p("\\$(\\.[A-Za-z0-9_-]+)*");
    private static final Pattern XML_NAME = p("[A-Za-z_][A-Za-z0-9._:-]*");
    /// `$` then `.field` or `[n]` steps; a negative index counts from the end.
    private static final Pattern API_PATH = p("\\$(\\.[A-Za-z0-9_-]+|\\[-?\\d{1,6}\\])*");
    private static final Pattern HEADER_NAME = p("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}");
    private static final Pattern QUERY_NAME = p("[A-Za-z0-9._~\\[\\]-]{1,100}");
    /// A path the runtime's client sends as it is: plain characters, no `//`,
    /// no `.` or `..` segments.
    private static final Pattern URL_PATH = p("(/[A-Za-z0-9._~!$&'()*+,;=:@-]*)*");
    private static final Pattern DOT_SEGMENT = p("(^|/)\\.{1,2}(/|$)");
    /// An application's code in a token's applications claim: no `:`.
    private static final Pattern APPLICATION_CODE = p("[A-Za-z0-9_-]{1,64}");
    private static final Pattern PRINCIPAL_ID = p("prn_[A-Za-z0-9]{1,64}");
    private static final Pattern ACCESS_KEY_ID = p("[A-Za-z0-9]{4,128}");
    private static final Pattern SECRET_NAME = p("[a-z0-9]+(-[a-z0-9]+)*");
    private static final Pattern SECRET_STORE = p("[a-z][a-z0-9-]*");
    /// A custom source's type: lowercase words joined by `-`.
    static final Pattern CUSTOM_TYPE = p("[a-z][a-z0-9]*(-[a-z0-9]+)*");
    private static final Pattern SETTING_NAME = p("[a-zA-Z][a-zA-Z0-9]*");

    private static final Set<String> RESERVED_HEADERS = Set.of(
            "authorization", "host", "content-length", "transfer-encoding", "connection", "cookie");

    private static final long MILLI = 1_000_000L;
    private static final long SECOND = 1_000_000_000L;
    private static final long DAY = 24 * 3600 * SECOND;

    private static final String BAD_API_ADDRESS = "must be an http or https address, without a login or a #fragment";
    private static final String API_PATH_MESSAGE = "must be $ followed by .field or [n] steps";

    private final List<Problems.FieldError> problems = new ArrayList<>();

    static Problems validate(Definition d) {
        DefinitionValidator v = new DefinitionValidator();
        v.require("name", !GoText.isBlank(d.name()) && GoText.utf8Length(d.name()) <= 200, "must be 1 to 200 characters");
        boolean byConfig = d.source() instanceof Source.Configured;
        v.target(d.target(), byConfig, d.source(), d.split());
        v.split(d.split());
        v.source(d.source(), d.split());
        // Where the source sends the runtime is checked here too, so a save and a
        // test refuse a loopback, link-local or metadata address the same way.
        SourceAddressGuard.addresses(v, d.source());
        return v.problems();
    }

    /// The code of an ingestion: lowercase letters, digits and `-`, not at
    /// either end, at most 64.
    static Problems validateCode(String code) {
        DefinitionValidator v = new DefinitionValidator();
        v.matches("code", code, CODE, "must be lowercase letters, digits and '-', not at either end, at most 64");
        return v.problems();
    }

    Problems problems() {
        return new Problems(problems);
    }

    void add(String field, Problems.Code code, String message) {
        problems.add(new Problems.FieldError(field, code, message));
    }

    private void require(String field, boolean ok, String message) {
        if (!ok) add(field, Problems.Code.INVALID, message);
    }

    private void matches(String field, String value, Pattern p, String message) {
        require(field, p.matcher(value).matches(), message);
    }

    // ── target ─────────────────────────────────────────────────────────────

    /// A source that names a config entry may leave the delivery URL to the
    /// entry's value (`byConfig`); the source and split say whether the records
    /// are known to be JSON, which an event target needs to know.
    private void target(Target t, boolean byConfig, Source src, Split split) {
        switch (t.kind()) {
            case "", "DISPATCH_JOB" -> dispatchJobTarget(t, byConfig);
            case "EVENT" -> eventTarget(t, src, split);
            default -> {
                add("target.kind", Problems.Code.INVALID, "must be DISPATCH_JOB or EVENT");
                return;
            }
        }
        require("target.batchSize", t.batchSize() >= 1 && t.batchSize() <= 1000, "must be 1 to 1000");
    }

    private void dispatchJobTarget(Target t, boolean byConfig) {
        matches("target.code", t.code(), JOB_CODE, "must be application:subdomain:aggregate:action");
        if (!t.targetUrl().isEmpty() || !byConfig) {
            require("target.targetUrl", webAddress(t.targetUrl()), "must be an http or https address");
        }
        matches("target.pool", t.pool(), REF, "must be a dispatch pool's code");
        if (t.connection() != null) {
            matches("target.connection", t.connection(), REF, "must be a connection's code");
        }
        if (t.serviceAccount() != null) {
            matches("target.serviceAccount", t.serviceAccount(), REF, "must be a service account's code");
        }
        require("target.serviceAccount", t.connection() == null || t.serviceAccount() == null,
                "may not be set with a connection: the connection's service account signs");
        if (Target.Mode.fromWire(t.mode()).isEmpty()) {
            add("target.mode", Problems.Code.INVALID, "must be IMMEDIATE, NEXT_ON_ERROR or BLOCK_ON_ERROR");
        }
        require("target.wrapNonJson", !t.wrapNonJson(), "is for an EVENT target only");
    }

    /// Whether the event type exists is the resolver's to say; here only its
    /// form, and that nothing of a dispatch job's delivery is set.
    private void eventTarget(Target t, Source src, Split split) {
        matches("target.code", t.code(), EVENT_TYPE_CODE, "must be an event type's code, application:subdomain:aggregate:event");
        final String notForEvent = "is for a DISPATCH_JOB target only: the subscriptions decide where an event goes";
        require("target.targetUrl", t.targetUrl().isEmpty(), notForEvent);
        require("target.pool", t.pool().isEmpty(), notForEvent);
        require("target.connection", t.connection() == null, notForEvent);
        require("target.serviceAccount", t.serviceAccount() == null, notForEvent);
        require("target.mode", t.mode().isEmpty(), notForEvent);
        require("target.dataOnly", !t.dataOnly(), "is for a DISPATCH_JOB target only");
        require("target.wrapNonJson", t.wrapNonJson() || recordsKnownJson(src, split),
                "these records are not known to be JSON; set wrapNonJson to true to deliver each as {\"contentType\", \"body\"}");
    }

    /// Every record the source and split make is known to be JSON: a JSON
    /// split, or one record of a body an http source checked to be JSON.
    static boolean recordsKnownJson(Source src, Split split) {
        return switch (split) {
            case Split.Json _ -> true;
            case Split.None _ -> src instanceof Source.Http h && h.accept() != null && h.accept().knownJson();
            case Split.Csv _, Split.Xml _ -> false;
            case null -> false;
        };
    }

    // ── split ──────────────────────────────────────────────────────────────

    private void split(Split s) {
        switch (s) {
            case null -> add("split", Problems.Code.NOT_NULL, "is required");
            case Split.Json j -> matches("split.arrayPath", j.arrayPath(), JSON_PATH, "must be $ or $.field.field");
            case Split.Xml x -> matches("split.element", x.element(), XML_NAME, "must be an element name");
            case Split.None _, Split.Csv _ -> {
                // nothing to check
            }
        }
    }

    // ── source ─────────────────────────────────────────────────────────────

    private void source(Source src, Split split) {
        switch (src) {
            case null -> add("source", Problems.Code.NOT_NULL, "is required");
            case Source.Http s -> http(s);
            case Source.Sftp s -> {
                matches("source.host", s.host(), HOST, "must be a host name");
                require("source.port", s.port() >= 1 && s.port() <= 65535, "must be 1 to 65535");
                matches("source.directory", s.directory(), DIRECTORY, "may hold only letters, digits, '.', '_', '-' and '/'");
                require("source.username", !GoText.isBlank(s.username()), "is required");
                secret("source.credential", s.credential());
                every("source.every", s.every());
                require("source.acceptAnyHostKey", !s.acceptAnyHostKey() || s.knownHosts() == null,
                        "may not be set with knownHosts: the server's key is checked against it");
            }
            case Source.RabbitMq s -> {
                GoUrl u = GoUrl.parse(s.uri()).orElse(null);
                require("source.uri", u != null && (u.scheme().equals("amqp") || u.scheme().equals("amqps"))
                        && !u.host().isEmpty() && !u.hasUser(), "must be amqp://host or amqps://host, without a login");
                require("source.queue", !GoText.isBlank(s.queue()) && GoText.utf8Length(s.queue()) <= 255, "is required");
                require("source.username", !GoText.isBlank(s.username()), "is required");
                secret("source.password", s.password());
            }
            case Source.Sqs s -> {
                matches("source.region", s.region(), REGION, "must be an AWS region");
                matches("source.queue", s.queue(), SQS_QUEUE, "must be a queue name, not its URL");
                credential(s.credential());
            }
            case Source.S3 s -> {
                matches("source.region", s.region(), REGION, "must be an AWS region");
                matches("source.bucket", s.bucket(), BUCKET, "must be a bucket name");
                if (s.prefix() != null) {
                    matches("source.prefix", s.prefix(), S3_PREFIX, "must be folder names, each ending in '/', not starting with '.'");
                }
                every("source.every", s.every());
                credential(s.credential());
            }
            case Source.DatabasePoll s -> databasePoll(s, split);
            case Source.ApiPoll s -> apiPoll(s);
            case Source.Custom s -> custom(s);
            case Source.Configured s -> configured(s);
        }
    }

    private void http(Source.Http s) {
        switch (s.auth()) {
            case null -> add("source.auth", Problems.Code.NOT_NULL, "is required");
            case HttpAuth.FlowCatalystToken a -> {
                matches("source.auth.application", a.application(), APPLICATION_CODE, "must be an application's code");
                if (a.principalId() != null) {
                    matches("source.auth.principalId", a.principalId(), PRINCIPAL_ID,
                            "must be a principal id, prn_...; a service account's sac_ id is not in its tokens");
                }
            }
            case HttpAuth.Basic a -> {
                require("source.auth.username", !GoText.isBlank(a.username()) && !a.username().contains(":"),
                        "is required and may not contain ':'");
                secret("source.auth.password", a.password());
            }
            case HttpAuth.Bearer a -> secret("source.auth.token", a.token());
        }
        Source.Accept a = s.accept();
        if (a != null) {
            for (int i = 0; i < a.contentTypes().size(); i++) {
                matches("source.accept.contentTypes." + i, a.contentTypes().get(i), MEDIA_TYPE,
                        "must be a media type, type/subtype, without parameters");
            }
            if (!a.body().isEmpty() && Source.Accept.Body.fromWire(a.body()).isEmpty()) {
                add("source.accept.body", Problems.Code.INVALID, "must be NONE, JSON, JSON_OBJECT or XML");
            }
        }
        Source.RateLimit r = s.rateLimit();
        if (r != null) {
            long per = r.per().nanos();
            require("source.rateLimit.requests", r.requests() >= 1 && r.requests() <= 1_000_000, "must be 1 to 1000000");
            require("source.rateLimit.per", per >= MILLI && per <= DAY, "must be 1ms to 1 day");
            require("source.rateLimit", r.requests() < 1 || per / r.requests() >= 1_000,
                    "may not allow more than one request a microsecond");
        }
    }

    private void databasePoll(Source.DatabasePoll p, Split split) {
        require("source.jdbcUrl", p.jdbcUrl().startsWith("jdbc:"), "must start with 'jdbc:'");
        require("source.username", !GoText.isBlank(p.username()), "is required");
        secret("source.password", p.password());
        matches("source.table", p.table(), TABLE, "must be a plain name, or schema.table");
        switch (p.track()) {
            case null -> add("source.track", Problems.Code.NOT_NULL, "is required");
            case Track.Watermark t -> {
                matches("source.track.column", t.column(), COLUMN, "must be a plain column name");
                require("source.track.type", Track.Watermark.Type.fromWire(t.type()).isPresent(), "must be NUMBER or TIMESTAMP");
            }
            case Track.Status t -> {
                matches("source.track.column", t.column(), COLUMN, "must be a plain column name");
                matches("source.track.keyColumn", t.keyColumn(), COLUMN, "must be a plain column name");
                require("source.track.pending", !t.pending().isEmpty(), "is required");
                require("source.track.processed", !t.processed().isEmpty() && !t.processed().equals(t.pending()),
                        "is required and must differ from the pending value");
            }
        }
        require("source.maxRows", p.maxRows() >= 1 && p.maxRows() <= 10_000, "must be 1 to 10000");
        every("source.every", p.every());
        if (split != null) {
            require("split", split instanceof Split.None, "must be 'none' for a database poll: each row is one record");
        }
    }

    private void apiPoll(Source.ApiPoll p) {
        require("source.url", apiAddress(p.url()), BAD_API_ADDRESS);
        require("source.method", Source.ApiPoll.Method.fromWire(p.method()).isPresent(), "must be GET or POST");
        for (int i = 0; i < p.headers().size(); i++) {
            Source.Header h = p.headers().get(i);
            String field = "source.headers." + i;
            matches(field + ".name", h.name(), HEADER_NAME, "must be a header name");
            require(field + ".name", !RESERVED_HEADERS.contains(GoText.toLower(h.name())), "is set by the runtime; credentials go in the login");
            require(field + ".value", !containsAny(h.value(), "\r\n\u0000"), "may not hold a line break");
        }
        require("source.body", p.body() == null || p.method().equals("POST"), "is sent with a POST only");
        apiAuth(p.auth());
        switch (p.results()) {
            case null -> add("source.results", Problems.Code.NOT_NULL, "is required");
            case Results.JsonPath r -> matches("source.results.path", r.path(), API_PATH, API_PATH_MESSAGE);
            case Results.Header r -> matches("source.results.name", r.name(), HEADER_NAME, "must be a header name");
            case Results.Records _ -> {
                // nothing to check
            }
        }
        Source.Cursor c = p.cursor();
        if (c != null) {
            matches("source.cursor.from", c.from(), API_PATH, API_PATH_MESSAGE);
            matches("source.cursor.param", c.param(), QUERY_NAME, "must be a query parameter name");
        }
        every("source.every", p.every());
        every("source.idleDelay", p.idleDelay());
    }

    private void apiAuth(ApiAuth a) {
        switch (a) {
            case null -> add("source.auth", Problems.Code.NOT_NULL, "is required");
            case ApiAuth.None _ -> {
                // no credentials to check
            }
            case ApiAuth.Basic b -> {
                require("source.auth.username", !GoText.isBlank(b.username()) && !b.username().contains(":"),
                        "is required and may not contain ':'");
                secret("source.auth.password", b.password());
            }
            case ApiAuth.Bearer b -> secret("source.auth.token", b.token());
            case ApiAuth.ApiKey k -> {
                matches("source.auth.header", k.header(), HEADER_NAME, "must be a header name");
                secret("source.auth.value", k.value());
            }
            case ApiAuth.ClientCredentials c -> {
                require("source.auth.tokenUrl", apiAddress(c.tokenUrl()), BAD_API_ADDRESS);
                require("source.auth.clientId", !GoText.isBlank(c.clientId()), "is required");
                secret("source.auth.clientSecret", c.clientSecret());
                require("source.auth.credentialsIn", ApiAuth.ClientCredentials.CredentialsIn.fromWire(c.credentialsIn()).isPresent(),
                        "must be BASIC_HEADER or BODY");
            }
            case ApiAuth.Login l -> {
                require("source.auth.url", apiAddress(l.url()), BAD_API_ADDRESS);
                require("source.auth.format", ApiAuth.Login.Format.fromWire(l.format()).isPresent(), "must be FORM or JSON");
                require("source.auth.usernameField", !GoText.isBlank(l.usernameField()), "is required");
                require("source.auth.passwordField", !GoText.isBlank(l.passwordField()), "is required");
                require("source.auth.username", !GoText.isBlank(l.username()), "is required");
                secret("source.auth.password", l.password());
                matches("source.auth.tokenPath", l.tokenPath(), API_PATH, API_PATH_MESSAGE);
                if (l.expiresInPath() != null) {
                    matches("source.auth.expiresInPath", l.expiresInPath(), API_PATH, API_PATH_MESSAGE);
                }
                long lifetime = l.lifetime().nanos();
                require("source.auth.lifetime", lifetime >= 10 * SECOND && lifetime <= DAY, "must be 10 seconds to a day");
                matches("source.auth.header", l.header(), HEADER_NAME, "must be a header name");
                require("source.auth.prefix", !containsAny(l.prefix(), "\r\n"), "may not hold a line break");
            }
        }
    }

    /// What the platform can know of an extension's kind: its type's form, and
    /// that the settings are plain values. The kind's own fields are the
    /// runtime's to validate.
    private void custom(Source.Custom c) {
        if (!CUSTOM_TYPE.matcher(c.type()).matches()) {
            add("source.type", Problems.Code.INVALID, "must be lowercase words joined by '-', such as camel-route");
            return;
        }
        require("source.type", !BuiltInKind.isBuiltIn(c.type()), "is a built-in kind: write it with that kind");
        for (Map.Entry<String, SettingValue> e : c.settings().entrySet()) {
            String field = "source.settings." + e.getKey();
            matches(field, e.getKey(), SETTING_NAME, "must be a letter then letters and digits");
            require(field, !e.getKey().equals("kind"), "is the kind's own key in a definition file");
            require(field, plainSetting(e.getValue()), "must be text, a number, true or false, or a list of text");
        }
    }

    /// Text, a number, a boolean, or a list of text.
    static boolean plainSetting(SettingValue v) {
        return switch (v) {
            case SettingValue.Text _, SettingValue.Number _, SettingValue.Bool _ -> true;
            case SettingValue.ListOf l -> l.items().stream().allMatch(SettingValue.Text.class::isInstance);
            case SettingValue.Null _, SettingValue.Obj _ -> false;
        };
    }

    /// The shape of a reference: the key follows the rules of a code, an
    /// extension's type those of a custom source's, nothing else beside config.
    private void configured(Source.Configured c) {
        if (!c.others().isEmpty()) {
            add("source.config", Problems.Code.INVALID, "a source holds its settings inline or names a config entry, never both: remove "
                    + String.join(", ", c.others()) + ", or remove config");
        }
        if (c.config() instanceof ConfigRef.Key k) {
            matches("source.config", k.key(), CODE,
                    "must be true (the ingestion's own code) or a key: lowercase letters, digits and '-', not at either end, at most 64");
        }
        if (c.base() == BuiltInKind.CUSTOM) {
            if (!CUSTOM_TYPE.matcher(c.type()).matches()) {
                add("source.type", Problems.Code.INVALID, "must be lowercase words joined by '-', such as camel-route");
            } else {
                require("source.type", !BuiltInKind.isBuiltIn(c.type()), "is a built-in kind: write it with that kind");
            }
        }
    }

    private void credential(Source.AwsCredential c) {
        if (c == null) return;
        matches("source.credential.accessKeyId", c.accessKeyId(), ACCESS_KEY_ID, "must be an access key id");
        secret("source.credential.secretAccessKey", c.secretAccessKey());
    }

    private void every(String field, IsoDuration d) {
        require(field, d.nanos() >= SECOND && d.nanos() <= DAY, "must be between one second and one day");
    }

    /// A secret is named, never given: `name` or `store:name`.
    private void secret(String field, SecretRef ref) {
        if (ref.name().isEmpty()) {
            add(field, Problems.Code.NOT_NULL, "must name a secret");
            return;
        }
        if (!validSecretName(ref.name())) {
            add(field + ".name", Problems.Code.INVALID, "must be a secret's name, such as sftp-password or files:sftp-password");
        }
    }

    /// `name` or `store:name`, each part at most 100 bytes.
    static boolean validSecretName(String s) {
        int colon = s.indexOf(':');
        String name = s;
        if (colon >= 0) {
            String store = s.substring(0, colon);
            name = s.substring(colon + 1);
            if (GoText.utf8Length(store) > 100 || !SECRET_STORE.matcher(store).matches()) return false;
        }
        return GoText.utf8Length(name) <= 100 && SECRET_NAME.matcher(name).matches();
    }

    private static boolean containsAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) return true;
        }
        return false;
    }

    /// An absolute http or https URL with a host.
    static boolean webAddress(String s) {
        return GoUrl.parse(s).filter(u -> (u.scheme().equals("http") || u.scheme().equals("https")) && !u.host().isEmpty()).isPresent();
    }

    /// A [#webAddress] without a login or a fragment, whose path is plain
    /// characters with no `//` and no `.` or `..` segments.
    static boolean apiAddress(String s) {
        GoUrl u = GoUrl.parse(s).orElse(null);
        if (u == null || !(u.scheme().equals("http") || u.scheme().equals("https")) || u.host().isEmpty()
                || u.hasUser() || !u.fragment().isEmpty()) {
            return false;
        }
        String path = u.escapedPath();
        return URL_PATH.matcher(path).matches() && !path.contains("//") && !DOT_SEGMENT.matcher(path).find();
    }
}
