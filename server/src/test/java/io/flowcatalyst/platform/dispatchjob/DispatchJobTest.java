package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The pure rules of the aggregate (spec §1–2): the requeue transition, the
/// lenient enum readers, terminality and the code-derived facets. No
/// database; the envelope and persistence are covered by the operations and
/// repository tests.
class DispatchJobTest {

    private static final Instant CREATED = Instant.parse("2026-03-01T10:00:00.000000Z");

    /// A `FAILED` job that consumed its budget and carries every terminal stamp.
    private static DispatchJob failedJob() {
        return job(DispatchJobStatus.FAILED);
    }

    /// A job in `status` that consumed its budget and carries every terminal stamp.
    private static DispatchJob job(DispatchJobStatus status) {
        return new DispatchJob(Tsid.generate(), "ext-1", DispatchJobKind.EVENT, "orders:fulfillment:shipment:shipped",
                "orders", "shipment-1", "https://hook.example/in", Protocol.HTTP_WEBHOOK, "{\"a\":1}",
                "application/json", true, "evt1", "corr-1", "cli_1", "sub_1", "sa_1", "dpl_1", "group-1",
                DispatchMode.BLOCK_ON_ERROR, 3, 30, null, 3, RetryStrategy.EXPONENTIAL, status,
                3, "boom", List.of(new DispatchJob.Metadata("k", "v")), "idem-1", "Notify orders of shipment", "HIGH_PRIORITY", CREATED,
                CREATED.plusSeconds(60), CREATED.plusSeconds(30), CREATED.plusSeconds(3600), CREATED.plusSeconds(50),
                CREATED.plusSeconds(60), 1234L);
    }

    // ── requeue (spec §2) ──────────────────────────────────────────────────

    @Test
    void requeueResetsTheDeliveryStateAndKeepsTheMessage() {
        DispatchJob before = failedJob();
        DispatchJob after = before.requeue();

        assertThat(after.status()).isEqualTo(DispatchJobStatus.PENDING);
        assertThat(after.scheduledFor()).as("immediately eligible").isNull();
        assertThat(after.attemptCount()).as("full budget").isZero();
        assertThat(after.lastError()).isNull();
        assertThat(after.completedAt()).isNull();
        assertThat(after.durationMillis()).isNull();
        assertThat(after.updatedAt()).isAfter(before.updatedAt());

        // untouched: identity, routing, message, history stamps that are not terminal
        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.createdAt()).as("partition key never changes").isEqualTo(CREATED);
        assertThat(after.code()).isEqualTo(before.code());
        assertThat(after.payload()).isEqualTo(before.payload());
        assertThat(after.metadata()).isEqualTo(before.metadata());
        assertThat(after.messageGroup()).isEqualTo("group-1");
        assertThat(after.maxRetries()).isEqualTo(3);
        assertThat(after.expiresAt()).isEqualTo(before.expiresAt());
        assertThat(after.lastAttemptAt()).isEqualTo(before.lastAttemptAt());
        assertThat(after.queue()).as("the job's own priority claim is never mutated by requeue").isEqualTo("HIGH_PRIORITY");
    }

    /// Total — no precondition (spec §2, open question 2): every status, terminal or in flight, resets.
    @ParameterizedTest(name = "requeue from {0} resets to PENDING")
    @EnumSource(DispatchJobStatus.class)
    void requeueIsTotalSoAnyStatusResets(DispatchJobStatus status) {
        assertThat(job(status).requeue().status()).isEqualTo(DispatchJobStatus.PENDING);
    }

    // ── cancel / complete (spec §8) ─────────────────────────────────────────

    @Test
    void cancelFlipsToCancelledAndStampsCompletedAtButKeepsTheFailureEvidence() {
        DispatchJob before = failedJob();
        DispatchJob after = before.cancel();

        assertThat(after.status()).isEqualTo(DispatchJobStatus.CANCELLED);
        assertThat(after.completedAt()).isAfterOrEqualTo(before.completedAt().minusSeconds(1));
        assertThat(after.updatedAt()).isAfter(before.updatedAt());
        // preserved, not cleared — Go's Cancel() touches only status/completedAt/updatedAt
        assertThat(after.lastError()).isEqualTo("boom");
        assertThat(after.attemptCount()).isEqualTo(3);
        assertThat(after.scheduledFor()).isEqualTo(before.scheduledFor());
        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.queue()).isEqualTo("HIGH_PRIORITY");
    }

    @Test
    void completeFlipsToCompletedAndStampsCompletedAtButKeepsTheFailureEvidence() {
        DispatchJob before = failedJob();
        DispatchJob after = before.complete();

        assertThat(after.status()).isEqualTo(DispatchJobStatus.COMPLETED);
        assertThat(after.updatedAt()).isAfter(before.updatedAt());
        assertThat(after.lastError()).isEqualTo("boom");
        assertThat(after.attemptCount()).isEqualTo(3);
    }

    // ── payload edit (spec §2.5) ────────────────────────────────────────────

    /// The edit writes the payload and the content type and nothing else of the delivery
    /// state. Mutants: the copy resets the status, the attempts or `lastError`; it keeps the
    /// old payload or content type.
    @Test
    void editPayloadChangesThePayloadAndContentTypeOnly() {
        DispatchJob before = failedJob();
        DispatchJob after = before.editPayload("<fixed/>", "application/xml");

        assertThat(after.payload()).isEqualTo("<fixed/>");
        assertThat(after.payloadContentType()).isEqualTo("application/xml");
        assertThat(after.payloadSource()).isEqualTo(DispatchJob.PayloadSource.Column.INSTANCE);
        assertThat(after.updatedAt()).isAfter(before.updatedAt());
        assertThat(after.status()).isEqualTo(DispatchJobStatus.FAILED);
        assertThat(after.attemptCount()).isEqualTo(3);
        assertThat(after.lastError()).isEqualTo("boom");
        assertThat(after.scheduledFor()).isEqualTo(before.scheduledFor());
        assertThat(after.completedAt()).isEqualTo(before.completedAt());
        assertThat(after.createdAt()).isEqualTo(CREATED);
        assertThat(after.clientId()).isEqualTo(before.clientId());
    }

    /// Every status, editable or refused (Go `EditableStatuses`: PENDING, FAILED and the
    /// legacy ERROR, which reads as FAILED). Mutant: any status added to or dropped from
    /// [DispatchJobStatus#payloadEditable].
    @ParameterizedTest(name = "{0} editable: {1}")
    @CsvSource({
            "PENDING, true", "FAILED, true",
            "QUEUED, false", "PROCESSING, false", "COMPLETED, false", "CANCELLED, false", "EXPIRED, false"})
    void editPayloadOnlyWhileNotBeingDeliveredAndNotHistory(DispatchJobStatus status, boolean editable) {
        DispatchJob j = job(status);
        if (editable) {
            assertThat(j.editPayload("{}", "application/json").status()).isEqualTo(status);
        } else {
            assertThatThrownBy(() -> j.editPayload("{}", "application/json"))
                    .isInstanceOfSatisfying(io.flowcatalyst.sdk.usecase.UseCaseException.class, e -> {
                        assertThat(e.error()).isInstanceOf(io.flowcatalyst.sdk.usecase.UseCaseError.Conflict.class);
                        assertThat(e.error().code()).isEqualTo("NOT_EDITABLE");
                        assertThat(e.error().message()).isEqualTo("dispatch job is " + status
                                + "; a payload can be edited only while the job is PENDING or FAILED");
                    });
        }
    }

    /// The aggregate's rule and the lifecycle statement's guard are one set: every stored
    /// value the CHECK constraint allows is editable in memory exactly when the guard admits
    /// it. Mutant: `ERROR` (or any other) dropped from or added to the guard.
    @ParameterizedTest(name = "stored {0}")
    @ValueSource(strings = {"PENDING", "QUEUED", "PROCESSING", "IN_PROGRESS", "COMPLETED", "FAILED", "ERROR",
            "CANCELLED", "EXPIRED"})
    void theStatementGuardsTheSameStatusesTheAggregateEdits(String stored) {
        assertThat(DispatchJobLifecycle.PAYLOAD_EDITABLE.contains(stored))
                .isEqualTo(DispatchJobStatus.parse(stored).payloadEditable());
    }

    @Test
    void metadataIsDefensivelyCopiedAndNeverNull() {
        DispatchJob j = failedJob();
        DispatchJob none = new DispatchJob(j.id(), null, j.kind(), j.code(), null, null, j.targetUrl(), j.protocol(),
                null, j.payloadContentType(), false, null, null, null, null, null, null, null, DispatchMode.IMMEDIATE,
                99, 30, null, 3, RetryStrategy.EXPONENTIAL, DispatchJobStatus.PENDING, 0, null, null, null, null, null,
                CREATED, CREATED, null, null, null, null, null);
        assertThat(none.metadata()).isEmpty();
        assertThat(none.isTerminal()).isFalse();
    }

    // ── Enums (spec §1.1, §1.2, §2) ────────────────────────────────────────

    @ParameterizedTest(name = "status ''{0}'' reads as {1}")
    @CsvSource(value = {
            "PENDING, PENDING",
            "QUEUED, QUEUED",
            "PROCESSING, PROCESSING",
            "IN_PROGRESS, PROCESSING",
            "COMPLETED, COMPLETED",
            "FAILED, FAILED",
            "ERROR, FAILED",
            "CANCELLED, CANCELLED",
            "EXPIRED, EXPIRED"})
    void statusParsesStrictlyWithOnlyTheDocumentedLegacyAliases(String stored, DispatchJobStatus expected) {
        assertThat(DispatchJobStatus.parse(stored)).isEqualTo(expected);
    }

    /// X-06: a value outside the recognised/legacy set is a loud read
    /// failure, never a silent default to `PENDING` — a corrupted terminal
    /// status silently reappearing as `PENDING` could resurrect a job that
    /// already completed or failed (dispatch-seam spec §4).
    @Test
    void statusRejectsAnUnrecognisedOrMissingValue() {
        assertThatThrownBy(() -> DispatchJobStatus.parse("bogus"))
                .isInstanceOf(DispatchJobStatus.UnrecognisedStatusException.class);
        assertThatThrownBy(() -> DispatchJobStatus.parse(null))
                .isInstanceOf(DispatchJobStatus.UnrecognisedStatusException.class);
    }

    @ParameterizedTest(name = "{0} terminal = {1}")
    @CsvSource({
            "PENDING, false", "QUEUED, false", "PROCESSING, false",
            "COMPLETED, true", "FAILED, true", "CANCELLED, true", "EXPIRED, true"})
    void terminalityIsTheFourFinalStates(DispatchJobStatus status, boolean terminal) {
        assertThat(status.isTerminal()).isEqualTo(terminal);
    }

    // X-06 (ruled 2026-09-01): these stored readers used to default silently
    // on an unrecognised value; they now fail loudly (see
    // DispatchJobRepositoryTest / PrincipalRepositoryTest for the corrupt-row
    // wiring). Mutation check: restoring the old `default -> EVENT` (etc.)
    // branch makes the "rejects" test below fail, since it would return a
    // value instead of throwing.

    @ParameterizedTest(name = "kind ''{0}'' reads as {1}")
    @CsvSource({"EVENT, EVENT", "TASK, TASK"})
    void kindReadsStrictly(String stored, DispatchJobKind expected) {
        assertThat(DispatchJobKind.parse(stored)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "EVENTX", ""})
    @NullSource
    void kindRejectsAnyUnrecognisedOrNullStoredValue(String stored) {
        assertThatThrownBy(() -> DispatchJobKind.parse(stored))
                .isInstanceOf(DispatchJobKind.UnrecognisedDispatchJobKindException.class);
    }

    @ParameterizedTest(name = "retry strategy ''{0}'' reads as {1} (wire ''{2}'')")
    @CsvSource({
            "immediate, IMMEDIATE, immediate",
            "IMMEDIATE, IMMEDIATE, immediate",
            "fixed, FIXED, fixed",
            "FIXED_DELAY, FIXED, fixed",
            "exponential, EXPONENTIAL, exponential"})
    void retryStrategyReadsStrictlyAndWritesLowercase(String stored, RetryStrategy expected, String wire) {
        assertThat(RetryStrategy.parse(stored)).isEqualTo(expected);
        assertThat(expected.wire()).isEqualTo(wire);
    }

    /// `retry_strategy` is nullable specifically so this default applies
    /// (migration `V7`'s check constraint: "nullable (defaults to
    /// exponential when unset)") — `null` is the column's documented unset
    /// state, not a corrupt value, so it alone still defaults.
    @Test
    void retryStrategyDefaultsOnlyTheDocumentedNullUnsetState() {
        assertThat(RetryStrategy.parse(null)).isEqualTo(RetryStrategy.EXPONENTIAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"linear", "EXPONENTIAL", "", "Immediate"})
    void retryStrategyRejectsAnyOtherUnrecognisedValue(String stored) {
        assertThatThrownBy(() -> RetryStrategy.parse(stored))
                .isInstanceOf(RetryStrategy.UnrecognisedRetryStrategyException.class);
    }

    @ParameterizedTest(name = "error type ''{0}'' reads as {1}")
    @CsvSource({"CONNECTION, CONNECTION", "TIMEOUT, TIMEOUT", "HTTP_ERROR, HTTP_ERROR", "VALIDATION, VALIDATION",
            "UNKNOWN, UNKNOWN"})
    void errorTypeReadsStrictly(String stored, AttemptErrorType expected) {
        assertThat(AttemptErrorType.parse(stored)).isEqualTo(expected);
    }

    /// The repository maps a `NULL` column to "no error type" *before*
    /// calling `parse` (a `NULL` never reaches here in production); a direct
    /// null call is therefore treated as the programming error it would be,
    /// not as "no error type".
    @ParameterizedTest
    @ValueSource(strings = {"weird", ""})
    @NullSource
    void errorTypeRejectsAnyUnrecognisedOrNullStoredValue(String stored) {
        assertThatThrownBy(() -> AttemptErrorType.parse(stored))
                .isInstanceOf(AttemptErrorType.UnrecognisedAttemptErrorTypeException.class);
    }

    @Test
    void protocolIsAlwaysHttpWebhook() {
        assertThat(Protocol.parse("SMTP")).isEqualTo(Protocol.HTTP_WEBHOOK);
        assertThat(Protocol.parse(null)).isEqualTo(Protocol.HTTP_WEBHOOK);
    }

    // ── Code facets (spec §1.3) ────────────────────────────────────────────

    @ParameterizedTest(name = "''{0}'' → {1} / {2} / {3}")
    @CsvSource(nullValues = "NULL", value = {
            "orders:fulfillment:shipment:shipped, orders, fulfillment, shipment",
            "orders:fulfillment, orders, fulfillment, NULL",
            "orders, orders, NULL, NULL",
            ":fulfillment:shipment, NULL, fulfillment, shipment",
            "'', NULL, NULL, NULL",
            "NULL, NULL, NULL, NULL"})
    void codeFacetsAreTheFirstThreeSegmentsWithEmptyOnesAbsent(String code, String app, String sub, String agg) {
        assertThat(CodeFacets.of(code)).isEqualTo(new CodeFacets(app, sub, agg));
    }
}
