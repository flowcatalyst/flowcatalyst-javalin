package io.flowcatalyst.platform.ingestion;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Map;

/// Where an ingestion's data comes from (`docs/spec/ingestion.md` §2.4): one
/// of the built-in kinds, an extension's kind ([Custom]), or a reference to a
/// platform config entry that holds the settings ([Configured]). Secrets are
/// always [SecretRef] names, never values.
///
/// The members hold what the definition wrote, as the Go platform does:
/// a text it did not give is `""`, a number it did not give is `0`, and only
/// a setting Go keeps as optional (a pointer there) is `null` when absent.
/// What is missing or out of range is [DefinitionValidator]'s to say, field
/// by field, not a decoding error.
public sealed interface Source {

    /// The kind the source is written with; a [Configured] source answers the
    /// kind it stands for.
    BuiltInKind kind();

    /// Whether exactly one runtime may run it at a time ([BuiltInKind#singleOwner]):
    /// one answer per kind, so a reference answers as its inline source would.
    default boolean singleOwner() {
        return kind().singleOwner();
    }

    /// JSON posted to the endpoint the runtime exposes for the ingestion
    /// (`POST /ingest/{client}/{code}`).
    ///
    /// @param auth      `null` when not given (validation refuses it)
    /// @param rateLimit `null` for no limit
    /// @param accept    `null` for any request
    record Http(HttpAuth auth, RateLimit rateLimit, Accept accept) implements Source {
        @Override
        public BuiltInKind kind() {
            return BuiltInKind.HTTP;
        }
    }

    /// At most `requests` per `per`, counted per runtime.
    record RateLimit(long requests, IsoDuration per) {
        public RateLimit {
            Objects.requireNonNull(per, "per");
        }
    }

    /// What an http source takes: the media types of a request (type/subtype,
    /// parameters and case ignored; none listed is any) and a check of its body.
    ///
    /// @param body as written ([Body]); `""` when not given, which is [Body#NONE]
    record Accept(List<String> contentTypes, String body) {
        public Accept {
            contentTypes = List.copyOf(contentTypes);
            Objects.requireNonNull(body, "body");
        }

        /// Whether every record of an http source that makes one record of the
        /// body is JSON: the body is checked to be.
        public boolean knownJson() {
            return body.equals(Body.JSON.name()) || body.equals(Body.JSON_OBJECT.name());
        }

        /// The check of a body.
        public enum Body {
            /// No check (the default).
            NONE,
            /// It parses as JSON.
            JSON,
            /// A non-empty JSON object, not a scalar, an array or `{}`.
            JSON_OBJECT,
            /// Well-formed XML, read with DTDs and external entities off.
            XML;

            public static Optional<Body> fromWire(String s) {
                return switch (s) {
                    case "NONE" -> Optional.of(NONE);
                    case "JSON" -> Optional.of(JSON);
                    case "JSON_OBJECT" -> Optional.of(JSON_OBJECT);
                    case "XML" -> Optional.of(XML);
                    default -> Optional.empty();
                };
            }
        }
    }

    /// Files polled in a directory of an SFTP server.
    ///
    /// @param knownHosts       the server's host key as a `known_hosts` line; `null` when not given
    /// @param acceptAnyHostKey connect without checking who answers (it then receives the credential)
    /// @param include          a file name pattern such as `*.csv`; `null` takes every file
    record Sftp(String host, long port, String directory, String username, SecretRef credential, String knownHosts,
                boolean acceptAnyHostKey, String include, IsoDuration every) implements Source {
        public Sftp {
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(directory, "directory");
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(credential, "credential");
            Objects.requireNonNull(every, "every");
        }

        @Override
        public BuiltInKind kind() {
            return BuiltInKind.SFTP;
        }
    }

    /// The objects directly under a prefix of a bucket, polled.
    ///
    /// @param prefix     folder names each ending in `/`; `null` is the top of the bucket
    /// @param credential the access key to read with; `null` reads with the runtime's own identity
    record S3(String region, String bucket, String prefix, IsoDuration every, AwsCredential credential) implements Source {
        public S3 {
            Objects.requireNonNull(region, "region");
            Objects.requireNonNull(bucket, "bucket");
            Objects.requireNonNull(every, "every");
        }

        @Override
        public BuiltInKind kind() {
            return BuiltInKind.S3;
        }
    }

    /// Messages consumed from a queue, named, not its URL.
    ///
    /// @param credential `null` reads with the runtime's own identity
    record Sqs(String region, String queue, AwsCredential credential) implements Source {
        public Sqs {
            Objects.requireNonNull(region, "region");
            Objects.requireNonNull(queue, "queue");
        }

        @Override
        public BuiltInKind kind() {
            return BuiltInKind.SQS;
        }
    }

    /// An AWS access key; the secret half is a name.
    record AwsCredential(String accessKeyId, SecretRef secretAccessKey) {
        public AwsCredential {
            Objects.requireNonNull(accessKeyId, "accessKeyId");
            Objects.requireNonNull(secretAccessKey, "secretAccessKey");
        }
    }

    /// Messages consumed from a RabbitMQ queue; `uri` is `amqp://` or
    /// `amqps://` without a login.
    record RabbitMq(String uri, String queue, String username, SecretRef password) implements Source {
        public RabbitMq {
            Objects.requireNonNull(uri, "uri");
            Objects.requireNonNull(queue, "queue");
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(password, "password");
        }

        @Override
        public BuiltInKind kind() {
            return BuiltInKind.RABBITMQ;
        }
    }

    /// The rows of a table or view, polled; each row is one record, so the
    /// split is always none.
    ///
    /// @param track `null` when not given (validation refuses it)
    record DatabasePoll(String jdbcUrl, String username, SecretRef password, String table, Track track, long maxRows,
                        IsoDuration every) implements Source {
        public DatabasePoll {
            Objects.requireNonNull(jdbcUrl, "jdbcUrl");
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(password, "password");
            Objects.requireNonNull(table, "table");
            Objects.requireNonNull(every, "every");
        }

        @Override
        public BuiltInKind kind() {
            return BuiltInKind.DATABASE_POLL;
        }
    }

    /// One request per poll to an HTTP API; its answer is split.
    ///
    /// @param method    as written ([Method]); `""` when not given
    /// @param body      sent with a POST; `null` for none
    /// @param auth      `null` when not given (validation refuses it)
    /// @param results   `null` when not given (validation refuses it)
    /// @param cursor    `null` when the API is not paged
    /// @param every     the wait after an answer with results
    /// @param idleDelay the wait after an answer without
    record ApiPoll(String url, String method, List<Header> headers, String body, ApiAuth auth, Results results,
                   Cursor cursor, IsoDuration every, IsoDuration idleDelay) implements Source {
        public ApiPoll {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(method, "method");
            headers = List.copyOf(headers);
            Objects.requireNonNull(every, "every");
            Objects.requireNonNull(idleDelay, "idleDelay");
        }

        @Override
        public BuiltInKind kind() {
            return BuiltInKind.API_POLL;
        }

        public enum Method {
            GET, POST;

            public static Optional<Method> fromWire(String s) {
                return switch (s) {
                    case "GET" -> Optional.of(GET);
                    case "POST" -> Optional.of(POST);
                    default -> Optional.empty();
                };
            }
        }
    }

    /// A header sent on every request of an api-poll; none of them is secret.
    record Header(String name, String value) {
        public Header {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(value, "value");
        }
    }

    /// What in an answer moves the next request on: `from` is a path such as
    /// `$.next`, `param` the query parameter it is sent in.
    ///
    /// @param initial the first request's value; `null` for none
    record Cursor(String from, String param, String initial) {
        public Cursor {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(param, "param");
        }
    }

    /// A kind a runtime extension supplies, or `camel-route`, which the Camel
    /// runtime reports. The platform stores the settings and knows nothing else
    /// about them; a secret setting is the secret's name.
    ///
    /// @param type     the extension's kind (`mix`); `""` when not given
    /// @param settings in Go's key order; empty when none were given
    record Custom(String type, Map<String, SettingValue> settings) implements Source {
        public Custom {
            Objects.requireNonNull(type, "type");
            settings = SettingValue.sorted(settings);
        }

        @Override
        public BuiltInKind kind() {
            return BuiltInKind.CUSTOM;
        }
    }

    /// A source whose settings are not in the definition but in a platform
    /// config entry of the environment: `{kind, config}` for a built-in kind,
    /// `{kind: custom, type, config}` for an extension's. It reports the kind it
    /// stands for, so everything that routes by kind keeps working; nothing that
    /// reads settings (secret names, addresses, the runtime identity) is ever
    /// given one: each is given the effective definition, once the entry is read.
    ///
    /// @param base   the kind it stands for
    /// @param type   the extension's kind when `base` is custom; `""` otherwise
    /// @param others the settings the definition gave beside `config`, sorted; a
    ///               source holds settings inline or names an entry, never both,
    ///               so validation refuses a definition with any
    record Configured(BuiltInKind base, String type, ConfigRef config, List<String> others) implements Source {
        public Configured {
            Objects.requireNonNull(base, "base");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(config, "config");
            others = List.copyOf(others);
        }

        @Override
        public BuiltInKind kind() {
            return base;
        }
    }
}
