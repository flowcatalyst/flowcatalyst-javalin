package io.flowcatalyst.platform.dispatchjob.operations;

import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJob.PayloadSource;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle.PayloadEdit;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchjob.ResolvedJob;
import io.flowcatalyst.platform.dispatchjob.operations.DispatchJobEvents.DispatchJobPayloadEdited;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.JoinedPayload;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;
import io.flowcatalyst.platform.shared.payloadstore.Refusal;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.op.Operation;
import io.flowcatalyst.sdk.usecase.op.Plan;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/// The operator's payload edit (spec §2.5): corrects the payload of a job that has not
/// been delivered (`PENDING`) or has failed (`FAILED`, legacy `ERROR`), before the operator
/// requeues it. It changes the payload and, optionally, the content type: never the
/// status, the attempts or the schedule. Any other status is 409 `NOT_EDITABLE`: a `QUEUED`
/// or `PROCESSING` job is being delivered, a `COMPLETED`, `CANCELLED` or `EXPIRED` one is
/// history.
///
/// The phases:
///
/// | Phase | Rule | Error |
/// |---|---|---|
/// | validate | `id` not blank | 400 `ID_REQUIRED` |
/// | validate | `payload` present and not empty | 400 `PAYLOAD_REQUIRED` |
/// | validate | at most [PayloadService#maxPayloadBytes] UTF-8 bytes | 400 `PAYLOAD_TOO_LARGE` |
/// | validate | well-formed text (no unpaired surrogate) with no NUL | 400 `PAYLOAD_NOT_UTF8` |
/// | validate | `payloadContentType`, when given, trimmed: not empty, at most 100 bytes, has a `/` | 400 `CONTENT_TYPE_INVALID` |
/// | authorize | `publicAccess`: the resource check is [Access#loadOwn] | |
/// | execute | [Access#loadOwn] | 404 `DispatchJob_NOT_FOUND`, missing or out of scope alike |
/// | execute | [DispatchJob#editPayload] | 409 `NOT_EDITABLE` |
/// | execute | JSON content type (the given one, else the job's): one valid JSON value | 400 `PAYLOAD_NOT_JSON` |
/// | execute | the previous payload resolved for the audit digest | 500 `PAYLOAD_STORE_UNAVAILABLE` |
/// | execute | the new payload prepared ([DispatchJobLifecycle#prepareEdit]) | 400 `PAYLOAD_TOO_LARGE` / `PAYLOAD_NOT_UTF8`, 500 `PAYLOAD_STORE_UNAVAILABLE` |
///
/// The execute phase runs before the unit of work opens its transaction, so the payload
/// store is read and written with no transaction open. The write is the lifecycle's
/// ([DispatchJobLifecycle#editPayloadWriter]), its status guard in the statement.
public final class EditDispatchJobPayload {

    /// The longest content type accepted, in UTF-8 bytes.
    static final int MAX_CONTENT_TYPE_BYTES = 100;

    private EditDispatchJobPayload() {
    }

    public static Operation<EditPayloadCommand, DispatchJobPayloadEdited> of(DispatchJobRepository repo) {
        PayloadService payloads = repo.payloads();
        return Operation.<EditPayloadCommand, DispatchJobPayloadEdited>named("EditDispatchJobPayload")
                .validate(cmd -> validate(cmd, payloads.maxPayloadBytes()))
                .authorize(Operation.Authorize.publicAccess()) // per-resource check is in Access.loadOwn
                .execute((cmd, ec) -> {
                    DispatchJob loaded = Access.loadOwn(repo, cmd.id());
                    String contentType = cmd.payloadContentType() == null
                            ? loaded.payloadContentType() : cmd.payloadContentType().strip();
                    DispatchJob edited = loaded.editPayload(cmd.payload(), contentType);
                    if (isJsonType(contentType) && !isJson(cmd.payload())) {
                        throw UseCaseException.validation("PAYLOAD_NOT_JSON",
                                "the payload is not valid JSON for content type " + contentType);
                    }
                    Previous previous = previous(repo, loaded);
                    PayloadEdit where = prepare(payloads, edited);
                    byte[] bytes = cmd.payload().getBytes(StandardCharsets.UTF_8);
                    var event = DispatchJobPayloadEdited.of(ec, loaded, edited, previous.size(), previous.sha256(),
                            bytes.length, digest(bytes), payloadIdOf(loaded), payloadIdOf(where));
                    return Plan.save(edited, DispatchJobLifecycle.editPayloadWriter(where), event);
                });
    }

    /// The command-shape checks, in Go's order (`operations/edit_payload.go`).
    static void validate(EditPayloadCommand cmd, long maxPayloadBytes) {
        UseCaseException.requireNonBlank(cmd.id(), "ID_REQUIRED", "id is required");
        if (cmd.payload() == null || cmd.payload().isEmpty()) {
            throw UseCaseException.validation("PAYLOAD_REQUIRED", "payload is required");
        }
        if (cmd.payload().getBytes(StandardCharsets.UTF_8).length > maxPayloadBytes) {
            throw UseCaseException.validation("PAYLOAD_TOO_LARGE",
                    "payload exceeds the " + maxPayloadBytes + "-byte limit");
        }
        if (!isText(cmd.payload())) {
            throw UseCaseException.validation("PAYLOAD_NOT_UTF8", "payload must be valid UTF-8 text with no NUL byte");
        }
        if (cmd.payloadContentType() != null) {
            String ct = cmd.payloadContentType().strip();
            if (ct.isEmpty() || ct.getBytes(StandardCharsets.UTF_8).length > MAX_CONTENT_TYPE_BYTES || !ct.contains("/")) {
                throw UseCaseException.validation("CONTENT_TYPE_INVALID",
                        "payloadContentType must be a media type such as application/json");
            }
        }
    }

    /// Whether `s` is text the payload column and the payload table can hold: every UTF-16
    /// surrogate paired (a JSON body can carry an unpaired one as `\ud800`, which has no
    /// UTF-8 form), and no NUL (a Postgres `TEXT` refuses it).
    static boolean isText(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 0) return false;
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) return false;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    /// Whether a media type is JSON: `application/json` or a `+json` suffix type, its
    /// parameters and case ignored.
    public static boolean isJsonType(String contentType) {
        String mediaType = contentType.toLowerCase(Locale.ROOT);
        int semicolon = mediaType.indexOf(';');
        if (semicolon >= 0) mediaType = mediaType.substring(0, semicolon);
        mediaType = mediaType.strip();
        return mediaType.equals("application/json") || mediaType.endsWith("+json");
    }

    /// Whether `text` is exactly one valid JSON value: the shared mapper's streaming parser,
    /// which rejects trailing content (`{} x`) and accepts a repeated key, as Go's
    /// `json.Valid` does.
    public static boolean isJson(String text) {
        try (JsonParser p = Json.MAPPER.createParser(text)) {
            if (p.nextToken() == null) return false;
            p.skipChildren();
            return p.nextToken() == null;
        } catch (JacksonException e) {
            return false;
        }
    }

    /// Lower-case hex SHA-256 of `bytes`.
    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /// The size and digest of the payload an edit replaces, for the audit event.
    ///
    /// @param sha256 `null` when unknown: the payload is gone, or no store is configured
    private record Previous(int size, String sha256) {
    }

    /// The payload the edit replaces, read as a delivery would read it (an offloaded one
    /// from the payload store). A store that cannot be read right now refuses the edit
    /// (500 `PAYLOAD_STORE_UNAVAILABLE`, try again), so the audit never loses the digest to
    /// a passing fault. A payload that is gone for good, or held in a store this instance
    /// has none of, does not block the edit: that is how an operator repairs a job that
    /// failed `PAYLOAD_MISSING`. Its size is then the payload row's and its digest unknown.
    private static Previous previous(DispatchJobRepository repo, DispatchJob loaded) {
        return switch (repo.resolve(loaded)) {
            case Result.Ok<ResolvedJob, ReadFailure>(ResolvedJob r) -> {
                byte[] bytes = r.hasPayload() ? r.payloadBytes() : new byte[0];
                yield new Previous(bytes.length, digest(bytes));
            }
            case Result.Err<ResolvedJob, ReadFailure>(ReadFailure why) -> switch (why) {
                case ReadFailure.Missing _, ReadFailure.StoreNotConfigured _ ->
                        new Previous(loaded.payloadLength(), null);
                case ReadFailure.StoreUnavailable _ -> throw UseCaseException.internal("PAYLOAD_STORE_UNAVAILABLE",
                        "the job's current payload could not be read from the payload store; try again",
                        new IllegalStateException(why.message()));
            };
        };
    }

    /// The edited payload prepared, or the edit refused with the writers' codes.
    private static PayloadEdit prepare(PayloadService payloads, DispatchJob edited) {
        return switch (DispatchJobLifecycle.prepareEdit(payloads, edited)) {
            case Result.Ok<PayloadEdit, Refusal>(PayloadEdit where) -> where;
            case Result.Err<PayloadEdit, Refusal>(Refusal why) -> throw switch (why) {
                case Refusal.TooLarge _ -> UseCaseException.validation("PAYLOAD_TOO_LARGE", why.message());
                case Refusal.NotText _ -> UseCaseException.validation("PAYLOAD_NOT_UTF8",
                        "payload must be valid UTF-8 text with no NUL byte");
                case Refusal.StoreUnavailable _ -> UseCaseException.internal("PAYLOAD_STORE_UNAVAILABLE",
                        "the edited payload could not be written to the payload store; try again",
                        new IllegalStateException(why.message()));
            };
        };
    }

    /// The payload row the job points at before the edit; `null` for a payload in the
    /// legacy column.
    private static String payloadIdOf(DispatchJob loaded) {
        return switch (loaded.payloadSource()) {
            case PayloadSource.Row(JoinedPayload joined) -> joined.id();
            case PayloadSource.Column _ -> null;
        };
    }

    /// The payload row the edit gives the job; `null` when it writes the column.
    private static String payloadIdOf(PayloadEdit where) {
        return switch (where) {
            case PayloadEdit.Row(PayloadRow row) -> row.id();
            case PayloadEdit.Column _ -> null;
        };
    }
}
