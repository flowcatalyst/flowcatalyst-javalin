package io.flowcatalyst.platform.application.operations;

/// How many ingestions an application owns (spec §3.1): an integration that
/// owns any may not stop being one. The ingestion repository answers it; the
/// ingestion package depends on this one, so the count is a dependency here
/// rather than an import.
@FunctionalInterface
public interface IngestionCounter {
    int countByApplication(String applicationId);
}
