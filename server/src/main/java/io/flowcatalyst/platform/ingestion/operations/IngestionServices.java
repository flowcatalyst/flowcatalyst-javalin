package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.ConfigEntries;
import io.flowcatalyst.platform.ingestion.IngestionAuthoring;
import io.flowcatalyst.platform.ingestion.IngestionFailureRepository;
import io.flowcatalyst.platform.ingestion.IngestionRepository;
import io.flowcatalyst.platform.ingestion.IngestionResolver;

import java.time.Clock;
import java.util.Objects;

/// What the ingestion operations read and write (`docs/spec/ingestion.md` §8.10).
///
/// @param repo     the ingestions and their versions
/// @param failures the failures runtimes reported
/// @param resolver the references a definition makes
/// @param kinds    the permission a runtime extension's kind declares
/// @param configs  a definition read against the config entry its source names
/// @param clock    the time a change is stamped with
public record IngestionServices(IngestionRepository repo, IngestionFailureRepository failures, IngestionResolver resolver,
                                IngestionAuthoring.KindRequirements kinds, ConfigEntries configs, Clock clock) {
    public IngestionServices {
        Objects.requireNonNull(repo, "repo");
        Objects.requireNonNull(failures, "failures");
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(kinds, "kinds");
        Objects.requireNonNull(configs, "configs");
        Objects.requireNonNull(clock, "clock");
    }
}
