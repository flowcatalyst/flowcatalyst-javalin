package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionRepository;
import io.flowcatalyst.platform.ingestion.IngestionTestRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;

/// The wire shapes of the runtime API (`docs/spec/ingestion.md` §12.7), field
/// for field and in the order of Go's `runtimeapi/dto.go` (the lockfile's
/// `PollResponse`, `RuntimeIngestion`, `RuntimeTest`, `ReleaseResponse`, `StateValue`,
/// `CreateJobsResponse`, `JobResult`, `SecretValue`, `RuntimeTrace`, `IngestionTraceAck`).
/// The requests are read field by field in [IngestionRuntimeApi], after the
/// lockfile's request validation.
public final class IngestionRuntimeDtos {

    private IngestionRuntimeDtos() {
    }

    /// What a runtime should run and try.
    ///
    /// @param leaseFor   how long, from when the runtime sent the poll, it may run the polled ingestions
    ///                   listed without another answer (ISO 8601)
    /// @param tests      the pending test requests for kinds the runtime carries that this poll took
    /// @param traces     the open trace windows of the ingestions listed, for this runtime; `null` (left out)
    ///                   when none is open, so an older runtime is none the wiser
    public record PollResponse(Instant asOf, String leaseFor, List<RuntimeIngestion> ingestions, List<RuntimeTest> tests,
                               List<RuntimeTrace> traces) {
        public PollResponse {
            ingestions = List.copyOf(ingestions);
            tests = List.copyOf(tests);
            traces = traces == null ? null : List.copyOf(traces);
        }
    }

    /// An ingestion in the contract's form: what a runtime needs to run it,
    /// the live version's effective definition (never a config reference).
    public record RuntimeIngestion(String id, int version, String clientId, String clientIdentifier, String applicationCode,
                                   String code, String name, JsonNode source, JsonNode split, JsonNode target,
                                   boolean keepFailedPayloads) {

        static RuntimeIngestion of(IngestionRepository.ListItem item) {
            Ingestion i = item.ingestion();
            ObjectNode d = i.definition().toJson();
            return new RuntimeIngestion(i.id(), i.version(), i.clientId(), item.clientIdentifier(), item.applicationCode(),
                    i.code(), i.definition().name(), d.get("source"), d.get("split"), d.get("target"),
                    i.definition().keepFailedPayloads());
        }

        /// The source a test request tries (Go `fromTest`): the saved ingestion's id
        /// and code, or [#TEST_INGESTION_ID] and `test` for a definition not saved
        /// yet; version 0 either way.
        static RuntimeIngestion of(IngestionTestRequest t) {
            ObjectNode d = t.definition().toJson();
            boolean saved = t.ingestionId() != null;
            return new RuntimeIngestion(saved ? t.ingestionId() : TEST_INGESTION_ID, 0, t.clientId(), t.clientIdentifier(),
                    t.applicationCode(), saved ? t.ingestionCode() : "test", t.definition().name(), d.get("source"),
                    d.get("split"), d.get("target"), t.definition().keepFailedPayloads());
        }
    }

    /// The id of the ingestion in a test of a definition that is not saved (Go `testIngestionID`).
    static final String TEST_INGESTION_ID = "ing_test";

    /// A "test connection" request for a runtime to try once; answer it in the
    /// next report under `tests`.
    public record RuntimeTest(String id, Instant expiresAt, RuntimeIngestion ingestion) {
    }

    /// The outcome of the record at `index`: the job (or, for an EVENT target, the
    /// event) it is, new or the one an earlier request made under the same
    /// externalId, or why it was not made.
    ///
    /// @param id       `null` (left out) when the record made nothing
    /// @param error    `null` (left out) when it did
    /// @param existing `true` when the externalId had already made this job or event; `null` (left out) otherwise
    public record JobResult(int index, String id, String error, Boolean existing) {
    }

    /// The answer to a jobs request, one result per record in order.
    ///
    /// @param kind    `DISPATCH_JOB` or `EVENT`: what the ingestion's target makes of a record
    /// @param created jobs or events made by this request; records answered with an existing one are not counted
    public record CreateJobsResponse(String kind, int created, List<JobResult> results) {
        public CreateJobsResponse {
            results = List.copyOf(results);
        }
    }

    /// A bound secret handed to a runtime. `toString` masks the value.
    public record SecretValue(String value, Instant updatedAt) {
        @Override
        public String toString() {
            return "SecretValue[***, updatedAt=" + updatedAt + "]";
        }
    }

    /// The answer to a release.
    ///
    /// @param released how many of the named leases the runtime held and now has ended
    public record ReleaseResponse(int released) {
    }

    /// A value a polled source keeps with the platform.
    public record StateValue(String value) {
    }

    /// The trace window of one ingestion a runtime should capture under (Go
    /// `RuntimeTrace`, design section 2). A list of its own beside the
    /// ingestions, so that switching tracing does not change an ingestion and
    /// restart its route.
    ///
    /// @param windowSecs      how long the runtime captures, counted from when it first sees this window id
    /// @param sampleEverySecs the runtime starts a capture of this ingestion at most this often
    /// @param hardStop        the runtime never captures past this, and the platform refuses records dated
    ///                        after it (plus a short grace)
    public record RuntimeTrace(String ingestionId, String windowId, int windowSecs, int sampleEverySecs, Instant hardStop) {

        static RuntimeTrace of(io.flowcatalyst.platform.ingestion.IngestionTrace.Window w) {
            return new RuntimeTrace(w.ingestionId(), w.windowId(), w.windowSecs(), w.sampleEverySecs(), w.hardStop());
        }
    }

    /// The answer to a trace batch (202): how many records were stored and how
    /// many dropped (outside the ingestion's window, too old, over the rate cap
    /// or malformed). Dropping is never an error.
    public record IngestionTraceAck(int accepted, int dropped) {
    }
}
