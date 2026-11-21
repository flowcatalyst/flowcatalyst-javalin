package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.ConfigEntries;
import io.flowcatalyst.platform.ingestion.IngestionFailureRepository;
import io.flowcatalyst.platform.ingestion.IngestionRepository;
import io.flowcatalyst.platform.ingestion.IngestionResolver;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeKinds;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;

import java.time.Clock;
import java.util.Objects;

/// What the ingestion operations read and write (`docs/spec/ingestion.md` §8.10).
///
/// @param repo           the ingestions and their versions
/// @param failures       the failures runtimes reported
/// @param resolver       the references a definition makes
/// @param kinds          what the live runtimes report of their kinds: the permission a kind
///                       declares, its settings' fields, the secrets it names
/// @param configs        the config entries sources name, and a definition read against its entry
/// @param platformConfig platform config, through which an entry and the secrets an
///                       ingestion binds are written (their rules, storage and references)
/// @param clock          the time a change is stamped with
public record IngestionServices(IngestionRepository repo, IngestionFailureRepository failures, IngestionResolver resolver,
                                IngestionRuntimeKinds kinds, ConfigEntries configs, PlatformConfigRules platformConfig,
                                Clock clock) {
    public IngestionServices {
        Objects.requireNonNull(repo, "repo");
        Objects.requireNonNull(failures, "failures");
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(kinds, "kinds");
        Objects.requireNonNull(configs, "configs");
        Objects.requireNonNull(platformConfig, "platformConfig");
        Objects.requireNonNull(clock, "clock");
    }
}
