package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;

/// The wire shapes of the runtime API (`docs/spec/ingestion.md` §12.7), field
/// for field and in the order of Go's `runtimeapi/dto.go` (the lockfile's
/// `PollResponse`, `RuntimeIngestion`, `ReleaseResponse`, `StateValue`).
/// The requests are read field by field in [IngestionRuntimeApi], after the
/// lockfile's request validation.
public final class IngestionRuntimeDtos {

    private IngestionRuntimeDtos() {
    }

    /// What a runtime should run and try.
    ///
    /// @param leaseFor   how long, from when the runtime sent the poll, it may run the polled ingestions
    ///                   listed without another answer (ISO 8601)
    /// @param tests      pending test requests for kinds the runtime carries: always empty until slice 5b
    /// @param traces     the open trace windows of the listed ingestions: `null` (left out) until slice 6
    public record PollResponse(Instant asOf, String leaseFor, List<RuntimeIngestion> ingestions, List<JsonNode> tests,
                               List<JsonNode> traces) {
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
    }

    /// The answer to a release.
    ///
    /// @param released how many of the named leases the runtime held and now has ended
    public record ReleaseResponse(int released) {
    }

    /// A value a polled source keeps with the platform.
    public record StateValue(String value) {
    }
}
