package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.server.EnvReader;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/// The runtime API's settings (`docs/spec/ingestion.md` §12.8), read once at
/// startup with Go's defaults and bounds.
///
/// @param lease             `FC_INGESTION_LEASE_SECONDS`: how long a lease lasts without a renewal, and how
///                          long after its last poll a runtime counts as live; 3 minutes when unset,
///                          unparseable or not positive; below 2 minutes the server does not start
/// @param unhealthyCooldown `FC_INGESTION_UNHEALTHY_COOLDOWN` (a Go duration, `10m`): how long a FAILED or
///                          FAILING route keeps an ingestion away from the runtime that reported it
/// @param recentWindow      `FC_INGESTION_RECENT_WINDOW` (a Go duration): how far back a runtime returning
///                          after a gap looks for the fleet whose share caps its new claims
/// @param reportMaxBytes    `FC_INGESTION_REPORT_MAX_BYTES`: the largest report body; 4 MiB when unset,
///                          unparseable or not positive
/// @param jobsMaxBytes      `FC_INGESTION_JOBS_MAX_BYTES`: the largest jobs request body; 10 MiB when unset,
///                          unparseable or not positive
public record IngestionRuntimeSettings(Duration lease, Duration unhealthyCooldown, Duration recentWindow,
                                       long reportMaxBytes, long jobsMaxBytes) {

    /// A report holds up to 500 failures with their excerpts and 2,000 windows
    /// and route states (Go `DefaultReportMaxBytes`).
    public static final long DEFAULT_REPORT_MAX_BYTES = 4L << 20;

    /// A jobs request holds up to 1,000 records, so the limit is per request, not
    /// per record: 10 MiB (owner ruling) is about 10 KB a record at the most (Go
    /// `DefaultJobsMaxBytes`).
    public static final long DEFAULT_JOBS_MAX_BYTES = 10L << 20;

    public IngestionRuntimeSettings {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(unhealthyCooldown, "unhealthyCooldown");
        Objects.requireNonNull(recentWindow, "recentWindow");
        if (lease.compareTo(IngestionRuntime.MIN_LEASE) < 0) throw new IllegalArgumentException(tooShort(lease));
        if (!unhealthyCooldown.isPositive() || !recentWindow.isPositive() || reportMaxBytes <= 0 || jobsMaxBytes <= 0) {
            throw new IllegalArgumentException("ingestion runtime windows and limits are positive");
        }
    }

    /// Go's defaults.
    public static IngestionRuntimeSettings defaults() {
        return new IngestionRuntimeSettings(IngestionRuntime.DEFAULT_LEASE, IngestionRuntime.DEFAULT_UNHEALTHY_COOLDOWN,
                IngestionRuntime.DEFAULT_RECENT_WINDOW, DEFAULT_REPORT_MAX_BYTES, DEFAULT_JOBS_MAX_BYTES);
    }

    /// These settings with the report's limit `bytes` (tests).
    public IngestionRuntimeSettings withReportMaxBytes(long bytes) {
        return new IngestionRuntimeSettings(lease, unhealthyCooldown, recentWindow, bytes, jobsMaxBytes);
    }

    /// These settings with the jobs request's limit `bytes` (tests).
    public IngestionRuntimeSettings withJobsMaxBytes(long bytes) {
        return new IngestionRuntimeSettings(lease, unhealthyCooldown, recentWindow, reportMaxBytes, bytes);
    }

    /// The settings from the environment (Go `LoadEnv`'s `IngestionLease`,
    /// `CheckIngestionLease`, `UnhealthyCooldown`, `RecentWindow`, `bodyLimit` of the
    /// report and the jobs calls).
    ///
    /// @throws IllegalArgumentException `FC_INGESTION_LEASE_SECONDS` below 120: a startup error naming the variable
    public static IngestionRuntimeSettings fromEnv(EnvReader env) {
        long seconds = env.longValue("FC_INGESTION_LEASE_SECONDS", 0);
        Duration lease = seconds > 0 ? Duration.ofSeconds(seconds) : IngestionRuntime.DEFAULT_LEASE;
        long report = env.longValue("FC_INGESTION_REPORT_MAX_BYTES", 0);
        long jobs = env.longValue("FC_INGESTION_JOBS_MAX_BYTES", 0);
        return new IngestionRuntimeSettings(lease,
                goDuration(env, "FC_INGESTION_UNHEALTHY_COOLDOWN", IngestionRuntime.DEFAULT_UNHEALTHY_COOLDOWN),
                goDuration(env, "FC_INGESTION_RECENT_WINDOW", IngestionRuntime.DEFAULT_RECENT_WINDOW),
                report > 0 ? report : DEFAULT_REPORT_MAX_BYTES, jobs > 0 ? jobs : DEFAULT_JOBS_MAX_BYTES);
    }

    /// A Go duration (`10m`), or `def` when unset, unparseable or not positive.
    private static Duration goDuration(EnvReader env, String name, Duration def) {
        String v = env.get(name);
        Optional<Duration> d = v == null || v.isEmpty() ? Optional.empty() : SecretReferenceConfig.parseGoDuration(v);
        return d.filter(Duration::isPositive).orElse(def);
    }

    private static String tooShort(Duration lease) {
        return "FC_INGESTION_LEASE_SECONDS=" + lease.toSeconds() + " is too short: a lease is at least "
                + IngestionRuntime.MIN_LEASE.toSeconds()
                + " seconds (the runtime polls every minute and must stop a single-owner route before its lease ends)";
    }
}
