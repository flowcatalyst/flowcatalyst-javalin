package io.flowcatalyst.platform.shared.secretref;

import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;

/// External secret references (`docs/spec/secret-references.md`): a secret
/// value may be `aws-sm://<name-or-arn>[#key]` or `aws-ps://<parameter>`, a
/// pointer to AWS Secrets Manager or Parameter Store. The platform stores the
/// reference and resolves it each time it hands the secret to a consumer,
/// through a short cache, so rotating the secret in AWS reaches every consumer
/// with nothing to change on the platform.
///
/// One instance per process, built by the composition root
/// ([io.flowcatalyst.server.Server]) and shared by every read point and write
/// check. It holds:
///
/// - **the allow-list** (`FC_SECRET_REFERENCE_ALLOW`, [AllowEntries]),
///   checked at the write ([#checkWrite], [#precheckWrite]) and at every
///   resolve, with the same owner both times;
/// - **the cache**, keyed by the AWS object (a `#key` reference shares its
///   secret's one entry): fresh for the TTL; concurrent misses share one
///   fetch, which runs on a thread of its own so no caller's interruption
///   ends it; a failed refresh serves the last value (WARN) while it is at
///   most `maxStale` old; a failure is remembered for `negativeTtl`;
/// - **the metrics** ([SecretReferenceMetrics]).
///
/// A reference is not a secret: it is logged, audited and answered in
/// errors. A resolved value never is — nothing here logs it, puts it in an
/// error, or prints it from a `toString`.
public final class SecretReferences {

    private static final Logger LOG = LoggerFactory.getLogger(SecretReferences.class);

    public static final String SCHEME_SECRETS_MANAGER = "aws-sm://";
    public static final String SCHEME_PARAMETER_STORE = "aws-ps://";

    /// The external schemes [io.flowcatalyst.platform.shared.encryption.SecretRef]
    /// accepts on the write side that nothing resolves in this build. `env://`
    /// especially must never resolve: it would hand the platform's own
    /// environment to a caller.
    static final List<String> UNRESOLVABLE_SCHEMES = List.of("gcp-sm://", "vault://", "env://");

    /// How long a waiter waits for a shared fetch beyond the fetch's own bound.
    private static final Duration WAIT_MARGIN = Duration.ofSeconds(5);

    private final SecretReferenceConfig config;
    private final SecretStores stores;
    private final Clock clock;
    private final SecretReferenceMetrics metrics = new SecretReferenceMetrics();

    /// Guards `entries` and `flights`; never held across a fetch or a log line.
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<Source, Entry> entries = new HashMap<>();
    private final Map<Source, CompletableFuture<Result<String, SecretReferenceError>>> flights = new HashMap<>();

    public SecretReferences(SecretReferenceConfig config, SecretStores stores, Clock clock) {
        this.config = Objects.requireNonNull(config, "config");
        this.stores = Objects.requireNonNull(stores, "stores");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /// The production resolver: `config` over [AwsSecretStores] (no client is
    /// built until a reference is resolved) and the system clock.
    public static SecretReferences open(SecretReferenceConfig config) {
        return new SecretReferences(config, new AwsSecretStores(), Clock.systemUTC());
    }

    /// The feature off: every reference is refused `SECRET_REFERENCE_NOT_ALLOWED`
    /// at the write and at the read, and nothing is ever fetched.
    public static SecretReferences disabled() {
        return new SecretReferences(SecretReferenceConfig.disabled(), SecretStores.none(), Clock.systemUTC());
    }

    /// Whether `v` is a resolvable reference (`aws-sm://` or `aws-ps://`,
    /// exactly, no surrounding space). A `null` is not.
    public static boolean isReference(String v) {
        return v != null && (v.startsWith(SCHEME_SECRETS_MANAGER) || v.startsWith(SCHEME_PARAMETER_STORE));
    }

    /// How long a resolved value is served without asking AWS again.
    public Duration ttl() {
        return config.ttl();
    }

    public SecretReferenceMetrics metrics() {
        return metrics;
    }

    // ── The allow-list ────────────────────────────────────────────────────

    /// The refusal of `ref` for `owner`, empty when the allow-list admits it
    /// (Go `Allowed`): `ref` starts with a plain entry, or matches a scoped
    /// entry at the owner's own application and client.
    public Optional<SecretReferenceError.NotAllowed> refusal(String ref, SecretOwner owner) {
        Objects.requireNonNull(owner, "owner");
        return refusalBy(ref, entry -> AllowEntries.matches(entry, ref, owner, false));
    }

    private Optional<SecretReferenceError.NotAllowed> refusalBy(String ref, Predicate<String> admits) {
        boolean scoped = false;
        for (String entry : config.allow()) {
            if (admits.test(entry)) return Optional.empty();
            scoped = scoped || AllowEntries.hasPlaceholder(entry);
        }
        String detail = "the platform allows no secret references (FC_SECRET_REFERENCE_ALLOW is empty)";
        if (!config.allow().isEmpty()) {
            detail = "a reference must start with one of: " + String.join(", ", config.allow());
            if (scoped) {
                detail += " ({app} and {client} stand for this application's and client's own path segment, "
                        + "so a reference outside what this application/client may use is refused)";
            }
        }
        return Optional.of(new SecretReferenceError.NotAllowed(ref, detail));
    }

    // ── The write checks ──────────────────────────────────────────────────

    /// The write-side check of a secret value on the paths that hand secrets
    /// out (function secrets, platform-config `SECRET`s): a value that is not
    /// an external reference passes; `gcp-sm://`, `vault://` and `env://` are
    /// 400 `SECRET_REFERENCE_UNSUPPORTED` naming the two schemes that work; an
    /// `aws-sm://` or `aws-ps://` reference the allow-list does not admit for
    /// `owner` is 400 `SECRET_REFERENCE_NOT_ALLOWED` naming the allowed
    /// prefixes. Messages name the scheme or the reference, never a value.
    ///
    /// @throws UseCaseException validation, as above
    public void checkWrite(String value, SecretOwner owner) {
        Objects.requireNonNull(owner, "owner");
        checkWrite(value, ref -> refusal(ref, owner));
    }

    /// [#checkWrite] for a caller that does not know the owner yet (an
    /// operation's validate phase, before the row is loaded): the unsupported
    /// refusal is final, and the allow-list refuses only a reference no owner
    /// could be admitted for. The caller still runs [#checkWrite] once it
    /// knows the row.
    public void precheckWrite(String value) {
        checkWrite(value, ref -> refusalBy(ref, entry -> AllowEntries.matches(entry, ref, SecretOwner.none(), true)));
    }

    private void checkWrite(String value, Function<String, Optional<SecretReferenceError.NotAllowed>> refusal) {
        if (value == null) return;
        String v = value.strip();
        for (String scheme : UNRESOLVABLE_SCHEMES) {
            if (v.startsWith(scheme)) {
                throw UseCaseException.validation(SecretReferenceError.UNSUPPORTED,
                        "secret references of the scheme " + scheme + " are not supported; use "
                                + SCHEME_SECRETS_MANAGER + " or " + SCHEME_PARAMETER_STORE);
            }
        }
        if (!isReference(v)) return;
        refusal.apply(v).ifPresent(e -> {
            throw UseCaseException.validation(SecretReferenceError.NOT_ALLOWED, e.detail());
        });
    }

    // ── Resolve ───────────────────────────────────────────────────────────

    /// The secret `ref` points at, if the allow-list admits `ref` for
    /// `owner`. Served from the cache while fresh; concurrent misses for one
    /// AWS object share one fetch; a failed refresh serves the last value
    /// while it is at most `maxStale` old (WARN-logged); a failure is
    /// remembered for `negativeTtl`. The allow-list is checked before the
    /// cache, so a value cached for one owner is not served to another.
    public Result<ResolvedSecret, SecretReferenceError> resolve(String ref, SecretOwner owner) {
        Objects.requireNonNull(owner, "owner");
        String r = ref == null ? "" : ref.strip();
        Result<Parsed, SecretReferenceError> parsed = parse(r);
        if (parsed instanceof Result.Err<Parsed, SecretReferenceError>(var e)) {
            metrics.failed(e.code());
            return Result.err(e);
        }
        Parsed p = ((Result.Ok<Parsed, SecretReferenceError>) parsed).value();
        Optional<SecretReferenceError.NotAllowed> refused = refusal(r, owner);
        if (refused.isPresent()) {
            metrics.failed(SecretReferenceError.NOT_ALLOWED);
            return Result.err(refused.get());
        }
        return switch (get(r, p.source())) {
            case Result.Err<String, SecretReferenceError>(var e) -> Result.err(e);
            case Result.Ok<String, SecretReferenceError>(var raw) -> {
                if (p.key() == null) yield Result.ok(new ResolvedSecret(raw));
                Result<ResolvedSecret, SecretReferenceError> picked = pickKey(raw, p.key(), r);
                if (picked instanceof Result.Err<ResolvedSecret, SecretReferenceError>(var e)) metrics.failed(e.code());
                yield picked;
            }
        };
    }

    /// One AWS object: a secret or a parameter, by name or ARN.
    private record Source(boolean secretsManager, String name) {
        /// The region of an ARN name, `null` for a bare name (the default chain's).
        String region() {
            String r = regionFromArn(name);
            return r.isEmpty() ? null : r;
        }
    }

    /// A reference taken apart; `key` is `null` when it has no `#`.
    private record Parsed(Source source, String key) {
    }

    private static Result<Parsed, SecretReferenceError> parse(String ref) {
        Source source;
        String key = null;
        if (ref.startsWith(SCHEME_SECRETS_MANAGER)) {
            String name = ref.substring(SCHEME_SECRETS_MANAGER.length());
            int hash = name.indexOf('#');
            if (hash >= 0) {
                key = name.substring(hash + 1);
                name = name.substring(0, hash);
            }
            source = new Source(true, name);
        } else if (ref.startsWith(SCHEME_PARAMETER_STORE)) {
            source = new Source(false, ref.substring(SCHEME_PARAMETER_STORE.length()));
        } else {
            return Result.err(new SecretReferenceError.Unsupported(ref, "not an aws-sm:// or aws-ps:// reference"));
        }
        if (source.name().isEmpty()) {
            return Result.err(new SecretReferenceError.NotFound(ref, "the reference names nothing", null));
        }
        return Result.ok(new Parsed(source, key));
    }

    /// The region of an ARN `arn:partition:service:REGION:account:resource`,
    /// `""` when `s` is not an ARN with a region segment.
    static String regionFromArn(String s) {
        String[] parts = s.split(":", -1);
        if (parts.length < 4 || !parts[0].equals("arn")) return "";
        return parts[3];
    }

    /// Field `key` of `raw` parsed as a JSON object: a string as is, a number
    /// or bool as its JSON text (exactly as written); a missing key, `null`,
    /// an object or an array is `KEY_MISSING`, and so is a secret that is not
    /// one JSON object. A key given twice is its last value. The detail never
    /// carries a field's value.
    static Result<ResolvedSecret, SecretReferenceError> pickKey(String raw, String key, String ref) {
        String found = null;
        boolean present = false;
        boolean usable = false;
        try (JsonParser p = Json.MAPPER.createParser(raw)) {
            if (p.nextToken() != JsonToken.START_OBJECT) return notAnObject(ref, key);
            JsonToken t;
            while ((t = p.nextToken()) == JsonToken.PROPERTY_NAME) {
                String name = p.currentName();
                JsonToken value = p.nextToken();
                if (!name.equals(key)) {
                    p.skipChildren();
                    continue;
                }
                present = true;
                switch (value) {
                    case VALUE_STRING, VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
                        found = p.getString();
                        usable = true;
                    }
                    case VALUE_TRUE, VALUE_FALSE -> {
                        found = value == JsonToken.VALUE_TRUE ? "true" : "false";
                        usable = true;
                    }
                    default -> {
                        p.skipChildren();
                        found = null;
                        usable = false;
                    }
                }
            }
            if (t != JsonToken.END_OBJECT || p.nextToken() != null) return notAnObject(ref, key);
        } catch (JacksonException e) {
            // The parser's message may quote the secret's text: it is not kept.
            return notAnObject(ref, key);
        }
        if (!present) return Result.err(new SecretReferenceError.KeyMissing(ref, "the secret has no key " + key));
        if (!usable) {
            return Result.err(new SecretReferenceError.KeyMissing(ref,
                    "key " + key + " is null, an object or an array, not a string, number or bool"));
        }
        return Result.ok(new ResolvedSecret(found));
    }

    private static Result<ResolvedSecret, SecretReferenceError> notAnObject(String ref, String key) {
        return Result.err(new SecretReferenceError.KeyMissing(ref, "the secret is not a JSON object, so it has no key " + key));
    }

    // ── The cache ─────────────────────────────────────────────────────────

    /// The cache's record of one source. `value` is the last good value,
    /// `null` when there is none; `failure` and `retryAfter` record the last
    /// failed fetch (`null` when the last fetch succeeded): until
    /// `retryAfter` the source is not asked again. `toString` masks the value.
    private record Entry(String value, Instant fetched, SecretReferenceError failure, Instant retryAfter) {
        static Entry fresh(String value, Instant now) {
            return new Entry(value, now, null, null);
        }

        static Entry failed(SecretReferenceError failure, Instant retryAfter) {
            return new Entry(null, null, failure, retryAfter);
        }

        Entry withFailure(SecretReferenceError failure, Instant retryAfter) {
            return new Entry(value, fetched, failure, retryAfter);
        }

        boolean hasValue() {
            return value != null;
        }

        @Override
        public String toString() {
            return "Entry[value=" + (value == null ? "none" : "***") + ", fetched=" + fetched + ", failure="
                    + (failure == null ? "none" : failure.code()) + ", retryAfter=" + retryAfter + "]";
        }
    }

    /// The raw value of `src` through the cache; `ref` is the caller's own
    /// reference, the one an error names.
    private Result<String, SecretReferenceError> get(String ref, Source src) {
        CompletableFuture<Result<String, SecretReferenceError>> flight;
        boolean start = false;
        lock.lock();
        try {
            Entry e = entries.get(src);
            Instant now = clock.instant();
            if (e != null && e.hasValue() && Duration.between(e.fetched(), now).compareTo(config.ttl()) < 0) {
                metrics.resolved(SecretReferenceMetrics.Outcome.HIT);
                return Result.ok(e.value());
            }
            if (e != null && e.retryAfter() != null && now.isBefore(e.retryAfter())) {
                // A fetch failed lately: AWS is not asked again yet.
                if (e.hasValue() && !Duration.between(e.fetched(), now).minus(config.maxStale()).isPositive()) {
                    metrics.resolved(SecretReferenceMetrics.Outcome.STALE);
                    return Result.ok(e.value());
                }
                metrics.failed(e.failure().code());
                return Result.err(e.failure().withReference(ref));
            }
            flight = flights.get(src);
            if (flight == null) {
                flight = new CompletableFuture<>();
                flights.put(src, flight);
                start = true;
            }
        } finally {
            lock.unlock();
        }
        if (start) {
            var f = flight;
            // A thread of its own: the fetch is shared by every caller that misses meanwhile,
            // so the first caller's interruption must not end it. It is bounded by the store's
            // own call timeout (AwsSecretStores.CALL_TIMEOUT) and joined by every waiter below.
            Thread.ofVirtual().name("secret-reference-fetch").start(() -> fetch(ref, src, f));
        }
        try {
            Result<String, SecretReferenceError> out = flight.get(
                    AwsSecretStores.CALL_TIMEOUT.plus(WAIT_MARGIN).toMillis(), TimeUnit.MILLISECONDS);
            return switch (out) {
                case Result.Ok<String, SecretReferenceError> ok -> ok;
                case Result.Err<String, SecretReferenceError>(var e) -> Result.err(e.withReference(ref));
            };
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            metrics.failed(SecretReferenceError.UNAVAILABLE);
            return Result.err(new SecretReferenceError.Unavailable(ref,
                    "interrupted while the secret was being fetched", e));
        } catch (TimeoutException | ExecutionException e) {
            metrics.failed(SecretReferenceError.UNAVAILABLE);
            return Result.err(new SecretReferenceError.Unavailable(ref,
                    "the secret store did not answer in time", e));
        }
    }

    /// Asks the store once for `src` and records the outcome for every waiter.
    private void fetch(String ref, Source src, CompletableFuture<Result<String, SecretReferenceError>> flight) {
        Result<String, SecretReferenceError> fetched;
        Error fatal = null;
        try {
            fetched = backend(ref, src);
        } catch (RuntimeException e) {
            fetched = Result.err(new SecretReferenceError.Unavailable(ref, "the secret store failed", e));
        } catch (Error e) {
            fetched = Result.err(new SecretReferenceError.Unavailable(ref, "the secret store failed", e));
            fatal = e;
        }
        Instant now = clock.instant();
        Result<String, SecretReferenceError> answer;
        Entry staleFrom = null;
        SecretReferenceError staleBecause = null;
        lock.lock();
        try {
            Entry e = entries.get(src);
            switch (fetched) {
                case Result.Ok<String, SecretReferenceError>(var value) -> {
                    entries.put(src, Entry.fresh(value, now));
                    answer = fetched;
                    metrics.resolved(SecretReferenceMetrics.Outcome.MISS);
                }
                case Result.Err<String, SecretReferenceError>(var failure) -> {
                    Instant retryAfter = now.plus(config.negativeTtl());
                    if (e != null && e.hasValue()
                            && !Duration.between(e.fetched(), now).minus(config.maxStale()).isPositive()) {
                        entries.put(src, e.withFailure(failure, retryAfter));
                        answer = Result.ok(e.value());
                        metrics.resolved(SecretReferenceMetrics.Outcome.STALE);
                        staleFrom = e;
                        staleBecause = failure;
                    } else {
                        // Nothing to serve, or what there was is older than maxStale: dropped.
                        entries.put(src, Entry.failed(failure, retryAfter));
                        answer = fetched;
                        metrics.failed(failure.code());
                    }
                }
            }
            flights.remove(src);
        } finally {
            lock.unlock();
        }
        if (staleFrom != null) {
            LOG.atWarn().setMessage("secret reference refresh failed; serving the last value")
                    .addKeyValue("reference", ref)
                    .addKeyValue("code", staleBecause.code())
                    .addKeyValue("age", Duration.between(staleFrom.fetched(), now).toSeconds() + "s")
                    .setCause(staleBecause.cause())
                    .log();
        }
        flight.complete(answer);
        if (fatal != null) throw fatal;
    }

    /// Reads `src` from its store.
    private Result<String, SecretReferenceError> backend(String ref, Source src) {
        if (src.secretsManager()) {
            SecretStores.SecretsManagerReader reader;
            try {
                reader = stores.secretsManager(src.region());
            } catch (RuntimeException e) {
                return Result.err(new SecretReferenceError.Unavailable(ref, "no Secrets Manager client", e));
            }
            String value;
            try {
                value = reader.secretString(src.name());
            } catch (RuntimeException e) {
                return Result.err(classified(ref, "Secrets Manager refused or failed the read", e));
            }
            if (value == null) return Result.err(new SecretReferenceError.NotFound(ref, "the secret has no string value", null));
            return Result.ok(value);
        }
        SecretStores.ParameterStoreReader reader;
        try {
            reader = stores.parameterStore(src.region());
        } catch (RuntimeException e) {
            return Result.err(new SecretReferenceError.Unavailable(ref, "no Parameter Store client", e));
        }
        String value;
        try {
            value = reader.decryptedValue(src.name());
        } catch (RuntimeException e) {
            return Result.err(classified(ref, "Parameter Store refused or failed the read", e));
        }
        if (value == null) return Result.err(new SecretReferenceError.NotFound(ref, "the parameter has no value", null));
        return Result.ok(value);
    }

    private static SecretReferenceError classified(String ref, String detail, RuntimeException e) {
        return switch (classify(e)) {
            case SecretReferenceError.NOT_FOUND -> new SecretReferenceError.NotFound(ref, detail, e);
            case SecretReferenceError.DENIED -> new SecretReferenceError.Denied(ref, detail, e);
            default -> new SecretReferenceError.Unavailable(ref, detail, e);
        };
    }

    /// The code of an AWS failure: plainly "no such thing" is `NOT_FOUND`,
    /// plainly "not permitted" is `DENIED`; anything else (network,
    /// throttling, 5xx, credentials that could not load) is `UNAVAILABLE`,
    /// retryable.
    static String classify(Throwable e) {
        if (e instanceof AwsServiceException a && a.awsErrorDetails() != null && a.awsErrorDetails().errorCode() != null) {
            switch (a.awsErrorDetails().errorCode()) {
                case "ResourceNotFoundException", "ParameterNotFound", "ParameterVersionNotFound" -> {
                    return SecretReferenceError.NOT_FOUND;
                }
                case "AccessDeniedException", "AccessDenied", "DecryptionFailure", "InvalidKeyId",
                     "KMSAccessDeniedException" -> {
                    return SecretReferenceError.DENIED;
                }
                default -> {
                    // every other service error is retryable
                }
            }
        }
        return SecretReferenceError.UNAVAILABLE;
    }
}
