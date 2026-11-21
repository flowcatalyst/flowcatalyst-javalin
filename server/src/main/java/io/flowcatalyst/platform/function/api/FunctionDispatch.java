package io.flowcatalyst.platform.function.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobKind;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.operations.EditDispatchJobPayload;
import io.flowcatalyst.platform.dispatchpool.DispatchPool;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolRepository;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolStatus;
import io.flowcatalyst.platform.function.Function;
import io.flowcatalyst.platform.function.FunctionAddress;
import io.flowcatalyst.platform.function.FunctionHost;
import io.flowcatalyst.platform.function.FunctionStatus;
import io.flowcatalyst.platform.function.FunctionVersion;
import io.flowcatalyst.platform.function.HttpMethod;
import io.flowcatalyst.platform.function.Manifest;
import io.flowcatalyst.platform.function.PoolUrlTemplate;
import io.flowcatalyst.platform.function.RoutePattern;
import io.flowcatalyst.platform.function.operations.DesiredState;
import io.flowcatalyst.platform.ingest.DispatchJobIngestMapper;
import io.flowcatalyst.platform.ingest.api.PayloadRefusals;
import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/// `POST /control/functions/dispatch-jobs` (spec `function-context.md` §3a; Go
/// `internal/platform/function/control/dispatch.go`): creates a dispatch job on a function's
/// behalf, so the function holds no platform credential and writes only what its manifest
/// declares. Nothing the function sends decides where the job goes or who signs it:
///
///  1. `(target, path)` must be an entry of THIS version's `dispatches` (the version the host
///     says it served, as an emit's version is checked);
///  2. the target must be a function of the function's own application and the same owner
///     (client), so the job is delivered and signed inside one tenant's application;
///  3. the target must exist, be enabled, and have a live version whose endpoint at the path is
///     a `webhook` one (it takes a signed POST), so a job is never created for a URL that cannot
///     verify its signature;
///  4. the URL is built here: `FC_FN_POOL_URL` with the target's live pool,
///     `/functions/<address><path>`, the same builder as promote wiring;
///  5. the declaration's dispatch pool, if it names one, is resolved here ([#resolvePool]) and
///     set on the job; the call carries no pool;
///  6. the declaration's connection, which every declaration names, is resolved the same way
///     ([#resolveConnection]) and set on the job (`connection_id`): its service account signs
///     the delivery, and pausing it holds the job (the scheduler's claim skips a paused
///     connection's jobs). A `PAUSED` connection does not refuse the call.
///
/// The job is built through [DispatchJobIngestMapper], the ingest routes' own mapping (kind
/// `TASK`, `source` `function:<address>`, `fn.*` provenance metadata, `dataOnly` true unless the
/// function says otherwise), its payload prepared through the payload service
/// (`FC_PAYLOAD_TABLE_WRITES`) and inserted with the keyed insert, with no key: a function's job
/// has no idempotency key, as in Go.
public final class FunctionDispatch {

    /// A job is a message, not a transfer (Go `maxDispatchPayloadBytes`).
    static final int MAX_PAYLOAD_BYTES = 256 * 1024;
    static final int MAX_METADATA = 50;
    static final int MAX_METADATA_KEY_BYTES = 100;
    static final int MAX_METADATA_VALUE_BYTES = 1000;
    static final int MAX_CORRELATION_ID_BYTES = 100;
    static final int MAX_CODE_BYTES = 255;
    /// Every function-created job carries `fn.*` provenance entries the function cannot forge or
    /// shadow.
    static final String RESERVED_METADATA_PREFIX = "fn.";

    private FunctionDispatch() {
    }

    /// What the route needs beyond the rest of the control plane. Absent ([FunctionControlApi.State]'s
    /// shorter constructor), the route answers 500 `DISPATCH_UNWIRED`.
    ///
    /// @param jobs        the lifecycle every job writer uses (prepare, then the keyed insert)
    /// @param pools       the dispatch pools a declaration may name
    /// @param connections the connections a declaration names
    /// @param poolUrl     `FC_FN_POOL_URL`, the template a target's delivery URL is built from
    public record Wiring(DispatchJobLifecycle jobs, DispatchPoolRepository pools, ConnectionRepository connections,
                         PoolUrlTemplate poolUrl) {
        public Wiring {
            Objects.requireNonNull(jobs, "jobs");
            Objects.requireNonNull(pools, "pools");
            Objects.requireNonNull(connections, "connections");
            Objects.requireNonNull(poolUrl, "poolUrl");
        }
    }

    // ── Wire (Go `fncontrol.DispatchRequest`, `abi.Dispatch`, with this port's host fields) ──

    /// The host's call. `hostId`/`address`/`version` name the served version as on every control
    /// route here (Java's control wire, not Go's `functionId`). `invocationId` is recorded as
    /// `fn.invocation`; `requestCorrelationId` is the job's `correlationId` unless the function set
    /// its own. `payload` is base64 on the wire.
    public record DispatchRequest(String hostId, String address, Integer version, String invocationId,
                                  String requestCorrelationId, Dispatch dispatch, byte[] payload) {
    }

    /// What the function asked for. `target` and `path` must equal one declaration; everything
    /// else is optional. There is deliberately no pool, connection or URL here.
    public record Dispatch(String target, String path, String code, String subject, String messageGroup, String mode,
                           String correlationId, String causationId, String contentType, String descriptor,
                           Integer maxRetries, Integer timeoutSeconds, Boolean dataOnly, List<KV> metadata) {
    }

    /// One metadata entry: the wire shape is always an array of these.
    public record KV(String key, String value) {
    }

    public record DispatchResponse(String jobId) {
    }

    // ── The route ─────────────────────────────────────────────────────────

    static void create(Exchange ctx, FunctionControlApi.State s, DesiredState desiredState) {
        DispatchRequest req = ctx.bodyAsClass(DispatchRequest.class);
        Dispatch d = req.dispatch() == null ? emptyDispatch() : req.dispatch();
        if (isBlank(d.target()) || isBlank(d.path())) {
            throw UseCaseException.validation("DISPATCH_TARGET_REQUIRED", "dispatch.target and dispatch.path are required");
        }

        FunctionHost host = FunctionControlApi.requireLiveHost(s, req.hostId());
        FunctionControlApi.Served served =
                FunctionControlApi.resolveServedVersion(s, desiredState, host, req.address(), req.version());
        Function fn = served.function();
        String fnAddress = fn.address().render();
        // The function's application code is its address's first label (fixed at create, R1), as
        // publish's DISPATCH_NOT_OWNED reads it and as Go reads its function's stored code.
        String appCode = fn.address().application().value();

        // 1. Declared by THIS version.
        Manifest.DispatchSpec declared = served.version().manifest().dispatchFor(d.target(), d.path())
                .orElseThrow(() -> UseCaseException.authorization("DISPATCH_NOT_DECLARED",
                        "dispatch target " + d.target() + d.path() + " is not declared in this version's dispatches"));

        // 2. Same application (the address's first label is the code; the ids below make it
        // airtight) and the same owner. Refused before the lookup, so the answer does not say
        // whether another application has a function by that name.
        FunctionAddress targetAddress = declared.target();
        if (!targetAddress.application().value().equals(appCode)) {
            throw targetNotOwned(d.target(), appCode);
        }
        Function target = s.functions().findByAddress(targetAddress)
                .orElseThrow(() -> UseCaseException.notFound("DISPATCH_TARGET_NOT_FOUND", "no function " + d.target() + " exists"));
        if (!target.applicationId().equals(fn.applicationId())) {
            throw targetNotOwned(d.target(), appCode);
        }
        if (!target.owner().equals(fn.owner())) {
            throw UseCaseException.authorization("DISPATCH_TARGET_CLIENT_MISMATCH",
                    "dispatch target " + d.target() + " belongs to a different client than " + fnAddress);
        }

        Wiring w = s.dispatching().orElseThrow(() ->
                UseCaseException.internal("DISPATCH_UNWIRED", "the dispatch-job repository is not configured", null));

        // 3. A live version that takes a signed POST at the path.
        String targetUrl = switch (targetFor(s, target, d.path())) {
            case Target.Unavailable(String why) -> throw UseCaseException.businessRule("DISPATCH_TARGET_UNAVAILABLE", why);
            case Target.Live(FunctionVersion live) ->
                    w.poolUrl().resolve(live.manifest().pool()) + "/functions/" + target.address().render() + d.path();
        };

        // 3b. The declared dispatch pool, if any, and the declared connection — both checked per
        // call: a pool or connection may be created, suspended or re-owned after the publish.
        String poolId = resolvePool(w.pools(), fn, appCode, declared.pool());
        Connection connection = resolveConnection(w.connections(), fn, appCode, declared.connection());

        // The job's own fields: validated here or by the mapper; none can change the destination.
        byte[] payloadBytes = req.payload() == null ? new byte[0] : req.payload();
        if (payloadBytes.length > MAX_PAYLOAD_BYTES) {
            throw UseCaseException.validation("DISPATCH_PAYLOAD_TOO_LARGE", "the dispatch payload is over 256 KiB");
        }
        String payload = utf8(payloadBytes).orElseThrow(() ->
                UseCaseException.validation("DISPATCH_PAYLOAD_NOT_TEXT", "the dispatch payload must be UTF-8 text"));
        String contentType = isBlank(d.contentType()) ? "application/json" : d.contentType().strip();
        if (EditDispatchJobPayload.isJsonType(contentType) && !EditDispatchJobPayload.isJson(payload)) {
            throw UseCaseException.validation("DISPATCH_PAYLOAD_NOT_JSON",
                    "the dispatch payload is not valid JSON for content type " + contentType);
        }
        String code = isBlank(d.code()) ? appCode + ":function:" + fn.address().name().value() + ":dispatch" : d.code().strip();
        if (!code.split(":", 2)[0].equals(appCode) || containsAny(code, " \t\r\n") || bytes(code) > MAX_CODE_BYTES) {
            throw UseCaseException.validation("DISPATCH_CODE_NOT_OWNED",
                    "code must start with the function's application (" + appCode + ":) and contain no whitespace");
        }
        if (d.mode() != null && !d.mode().isEmpty() && DispatchMode.tryParseStrict(d.mode()).isEmpty()) {
            throw UseCaseException.validation("DISPATCH_MODE_INVALID", "mode must be IMMEDIATE, NEXT_ON_ERROR or BLOCK_ON_ERROR");
        }
        if (d.maxRetries() != null && d.maxRetries() < 0) {
            throw UseCaseException.validation("DISPATCH_MAX_RETRIES_INVALID", "maxRetries must not be negative");
        }
        if (d.timeoutSeconds() != null && d.timeoutSeconds() <= 0) {
            throw UseCaseException.validation("DISPATCH_TIMEOUT_INVALID", "timeoutSeconds must be positive");
        }
        List<DispatchJob.Metadata> metadata = jobMetadata(d, fnAddress, req);
        String correlation = firstNonBlank(d.correlationId(), req.requestCorrelationId());
        if (correlation != null && bytes(correlation) > MAX_CORRELATION_ID_BYTES) {
            throw UseCaseException.validation("DISPATCH_CORRELATION_TOO_LONG", "correlationId is over 100 characters");
        }

        boolean dataOnly = d.dataOnly() == null || d.dataOnly();
        DispatchJob job = DispatchJobIngestMapper.toJob(new DispatchJobIngestMapper.RawItem(
                null, null, DispatchJobKind.TASK.name(), code, "function:" + fnAddress, nonBlank(d.subject()), targetUrl,
                payload, contentType, dataOnly, null, correlation, fn.owner().clientIdOrNull(), null, null, poolId,
                nonBlank(d.messageGroup()), nonBlank(d.mode()), 0, null,
                d.timeoutSeconds() == null ? 0 : d.timeoutSeconds(), d.maxRetries() == null ? 0 : d.maxRetries(), null,
                metadata, null, nonBlank(d.descriptor()), null));
        job = job.withConnectionId(connection.id());
        if (d.maxRetries() != null && d.maxRetries() == 0) {
            job = job.withMaxRetries(0); // the mapping reads 0 as "default"; an explicit 0 means no retries
        }

        // The payload: the largest-payload cap, then prepared before the insert
        // (FC_PAYLOAD_TABLE_WRITES; the store is written here, outside any transaction). The 256 KiB
        // cap above stays. A refusal is the ingest routes' (PayloadRefusals).
        Optional<Refusal.TooLarge> tooLarge = w.jobs().payloads().checkSize(payloadBytes.length);
        if (tooLarge.isPresent()) {
            PayloadRefusals.write(ctx, tooLarge.get());
            return;
        }
        DispatchJobLifecycle.NewJob prepared;
        switch (w.jobs().prepare(List.of(job)).getFirst()) {
            case Result.Ok<DispatchJobLifecycle.NewJob, Refusal>(var ready) -> prepared = ready;
            case Result.Err<DispatchJobLifecycle.NewJob, Refusal>(Refusal why) -> {
                PayloadRefusals.write(ctx, why);
                return;
            }
        }
        String id = w.jobs().insertKeyed(List.of(prepared), List.of())
                .orElseThrow(r -> new IllegalStateException("insert refused without a supplied id: " + r)).getFirst();
        ctx.status(201).json(new DispatchResponse(id));
    }

    private static Dispatch emptyDispatch() {
        return new Dispatch(null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static UseCaseException targetNotOwned(String target, String appCode) {
        return UseCaseException.authorization("DISPATCH_TARGET_NOT_OWNED",
                "dispatch target " + target + " is not a function of application " + appCode);
    }

    /// Whether `target` can take a signed delivery at `path`, and if so its live version.
    sealed interface Target {
        record Live(FunctionVersion version) implements Target {
        }

        record Unavailable(String reason) implements Target {
        }
    }

    /// A live alias onto a version whose endpoint at the literal path (the most specific match,
    /// as the host routes it) is a `webhook` one, which the host reads as POST only. A disabled
    /// target is unavailable too: no host serves it (`DesiredState` lists `ACTIVE` functions
    /// only), so its job could never be delivered.
    static Target targetFor(FunctionControlApi.State s, Function target, String path) {
        String address = target.address().render();
        if (target.status() != FunctionStatus.ACTIVE) {
            return new Target.Unavailable("function " + address + " is disabled");
        }
        Optional<FunctionVersion> live = target.liveVersionId().flatMap(s.versions()::findById);
        if (live.isEmpty()) {
            return new Target.Unavailable("function " + address + " has no live version to deliver to");
        }
        List<Manifest.Endpoint> endpoints = live.get().manifest().endpoints();
        Optional<RoutePattern.Match> match =
                RoutePattern.firstMatch(endpoints.stream().map(Manifest.Endpoint::path).toList(), path);
        Optional<Manifest.Endpoint> endpoint = match.flatMap(m ->
                endpoints.stream().filter(e -> e.path().equals(m.pattern())).findFirst());
        if (endpoint.isEmpty()) {
            return new Target.Unavailable("function " + address + "'s live version has no endpoint accepting POST " + path);
        }
        return switch (endpoint.get().auth()) {
            case WEBHOOK -> new Target.Live(live.get());
            case PLATFORM, NONE -> endpoint.get().methods().isEmpty() || endpoint.get().methods().contains(HttpMethod.POST)
                    ? new Target.Unavailable("function " + address + "'s endpoint " + endpoint.get().path().value()
                            + " is not a webhook endpoint, so it cannot verify the delivery's signature")
                    : new Target.Unavailable("function " + address + "'s live version has no endpoint accepting POST " + path);
        };
    }

    /// The declared dispatch pool code mapped to the pool's id for a job of `fn`, or `null` for no
    /// declaration (the client's default pool). None of the rules can be influenced by the call:
    ///
    ///   - the pool must be visible to the function's client: its own client's pool with that
    ///     code, else the client-less one; a platform function sees client-less pools only.
    ///     Another client's pool is "not found", so pool codes are not enumerable across tenants;
    ///   - it must be `ACTIVE` (a suspended or archived pool takes no new work), and the first
    ///     match decides (a suspended own-client pool is not skipped for a client-less one);
    ///   - it must be unowned or owned by the function's application.
    static String resolvePool(DispatchPoolRepository pools, Function fn, String appCode, String code) {
        if (code == null) {
            return null;
        }
        String clientId = fn.owner().clientIdOrNull();
        Optional<DispatchPool> pool = clientId == null ? Optional.empty() : pools.findByCode(code, clientId);
        if (pool.isEmpty()) {
            pool = pools.findByCode(code, null);
        }
        DispatchPool p = pool.orElseThrow(() -> UseCaseException.notFound("DISPATCH_POOL_NOT_FOUND",
                "no dispatch pool " + code + " is available to " + fn.address().render()));
        if (p.status() != DispatchPoolStatus.ACTIVE) {
            throw UseCaseException.authorization("DISPATCH_POOL_NOT_ALLOWED",
                    "dispatch pool " + code + " is " + p.status().name() + " and takes no new jobs");
        }
        if (p.applicationId() != null && !p.applicationId().equals(fn.applicationId())) {
            throw UseCaseException.authorization("DISPATCH_POOL_NOT_ALLOWED",
                    "dispatch pool " + code + " is owned by another application than " + appCode);
        }
        return p.id();
    }

    /// The declared connection code mapped to the connection for a job of `fn`, most specific
    /// first: the function's application's connection of its client, then of no client, then the
    /// shared (application-less) connection of the client, then the shared client-less one. A
    /// connection of another application or another client is never matched, so it is "not
    /// found"; the first match decides. Its status is NOT checked: pausing a connection is how an
    /// operator holds work for a system down for maintenance, so the job is created and waits.
    static Connection resolveConnection(ConnectionRepository connections, Function fn, String appCode, String code) {
        String clientId = fn.owner().clientIdOrNull();
        List<String> apps = Arrays.asList(appCode, null);
        List<String> clients = clientId == null ? Arrays.asList((String) null) : Arrays.asList(clientId, null);
        for (String app : apps) {
            for (String client : clients) {
                Optional<Connection> c = connections.findByCode(code, app, client);
                if (c.isPresent()) {
                    return c.get();
                }
            }
        }
        throw UseCaseException.notFound("CONNECTION_NOT_FOUND",
                "no connection " + code + " is available to " + fn.address().render());
    }

    /// The function's entries, checked, then the platform's `fn.*` provenance, which the function
    /// cannot supply, then a `causationId` entry when the function gave one (a job has no
    /// causation column; Go carries the link the same way).
    static List<DispatchJob.Metadata> jobMetadata(Dispatch d, String fnAddress, DispatchRequest req) {
        List<KV> in = d.metadata() == null ? List.of() : d.metadata();
        if (in.size() > MAX_METADATA) {
            throw UseCaseException.validation("DISPATCH_METADATA_TOO_MANY", "metadata is over 50 entries");
        }
        List<DispatchJob.Metadata> out = new ArrayList<>(in.size() + 4);
        Set<String> seen = new HashSet<>();
        for (KV kv : in) {
            String k = kv == null || kv.key() == null ? "" : kv.key().strip();
            String v = kv == null || kv.value() == null ? "" : kv.value();
            if (k.isEmpty()) {
                throw UseCaseException.validation("DISPATCH_METADATA_INVALID", "a metadata key is empty");
            }
            if (bytes(k) > MAX_METADATA_KEY_BYTES || bytes(v) > MAX_METADATA_VALUE_BYTES) {
                throw UseCaseException.validation("DISPATCH_METADATA_INVALID",
                        "metadata key " + k + ": key over 100 or value over 1000 characters");
            }
            if (k.toLowerCase(Locale.ROOT).startsWith(RESERVED_METADATA_PREFIX)) {
                throw UseCaseException.validation("DISPATCH_METADATA_RESERVED",
                        "metadata keys starting with " + RESERVED_METADATA_PREFIX + " are the platform's");
            }
            if (!seen.add(k)) {
                throw UseCaseException.validation("DISPATCH_METADATA_INVALID", "metadata key " + k + " appears twice");
            }
            out.add(new DispatchJob.Metadata(k, v));
        }
        out.add(new DispatchJob.Metadata(RESERVED_METADATA_PREFIX + "address", fnAddress));
        out.add(new DispatchJob.Metadata(RESERVED_METADATA_PREFIX + "version", String.valueOf(req.version())));
        if (!isBlank(req.invocationId())) {
            out.add(new DispatchJob.Metadata(RESERVED_METADATA_PREFIX + "invocation", req.invocationId()));
        }
        if (d.causationId() != null && !d.causationId().isEmpty()) {
            out.add(new DispatchJob.Metadata("causationId", d.causationId()));
        }
        return out;
    }

    /// `bytes` as text, or empty when they are not valid UTF-8 (Go `utf8.Valid`: an encoded
    /// surrogate or an overlong form is invalid too).
    static Optional<String> utf8(byte[] bytes) {
        try {
            return Optional.of(StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString());
        } catch (CharacterCodingException e) {
            return Optional.empty();
        }
    }

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    private static boolean containsAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) return true;
        }
        return false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String nonBlank(String s) {
        return isBlank(s) ? null : s;
    }

    private static String firstNonBlank(String a, String b) {
        if (!isBlank(a)) return a.strip();
        if (!isBlank(b)) return b.strip();
        return null;
    }
}
