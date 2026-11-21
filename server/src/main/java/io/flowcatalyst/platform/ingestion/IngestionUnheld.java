package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.shared.auth.Visibility;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.flowcatalyst.db.generated.Tables.ING_LEASES;

/// The live polled ingestions no runtime is running (`docs/spec/ingestion.md`
/// §15.2; Go `unheld.go`): a single-owner ingestion that has had no unexpired
/// lease for longer than one lease and [#GRACE] runs nowhere, and nothing says
/// so but this. It feeds an ingestion's runtime notice ("not running: no
/// runtime has held it since …"), the `fc_ingestion_unheld` gauge and its WARN line.
public final class IngestionUnheld {

    private static final Logger LOG = LoggerFactory.getLogger(IngestionUnheld.class);

    /// How long past one lease a live polled ingestion may go without an
    /// unexpired lease before it counts as unheld: a survivor takes an expired
    /// lease at its next poll, a minute at most, so longer than that means no
    /// runtime is taking it.
    public static final Duration GRACE = Duration.ofMinutes(2);
    /// How often the gauge recounts.
    public static final Duration INTERVAL = Duration.ofMinutes(1);
    /// The ids the "ingestions unheld" line names; the rest are counted in its `more`.
    public static final int LOG_IDS = 20;

    private final IngestionRepository repo;
    private final ConfigEntries configs;

    public IngestionUnheld(IngestionRepository repo, ConfigEntries configs) {
        this.repo = Objects.requireNonNull(repo, "repo");
        this.configs = Objects.requireNonNull(configs, "configs");
    }

    /// One lease and [#GRACE] (Go `UnheldAfter`).
    public static Duration after(Duration lease) {
        return lease.plus(GRACE);
    }

    /// The live polled ingestions no runtime has held for longer than
    /// [#after]`(lease)` (Go `Unheld`): every one when `ids` is `null`, else
    /// those of `ids`; for each, the time since which none has. That time is
    /// the later of the end of its last lease and the ingestion's `updated_at`
    /// (a resume or a promote is an update, and an ingestion that was paused,
    /// or never live, owed no runtime anything before it); with no lease row,
    /// `updated_at` alone. An ingestion whose config entry is missing or invalid
    /// runs nowhere by design and is not unheld; nor is one of a client that is
    /// not active, nor a shared (not single-owner) one. Read in one read-only
    /// transaction, as of `asOf` (the database's clock in production).
    public Map<String, Instant> unheld(Collection<String> ids, AsOf asOf, Duration lease) {
        if (ids != null && ids.isEmpty()) return Map.of();
        Duration l = lease == null || !lease.isPositive() ? IngestionRuntime.DEFAULT_LEASE : lease;
        return repo.dsl().transactionResult(cfg -> {
            DSLContext t = DSL.using(cfg);
            t.execute("SET TRANSACTION READ ONLY");
            Instant now = IngestionRuntimeRepository.clock(t, asOf);
            List<ConfigEntries.Listed> listed = new ArrayList<>();
            for (var item : repo.liveIngestions(t, Visibility.Everything.INSTANCE, new IngestionRepository.Applications.All(), ids)) {
                listed.add(new ConfigEntries.Listed(item.ingestion(), item.applicationCode()));
            }
            List<Ingestion> polled = new ArrayList<>();
            for (var l2 : configs.resolveListed(t, listed)) {
                if (l2.ingestion().definition().source().singleOwner()) polled.add(l2.ingestion());
            }
            Map<String, Instant> out = new HashMap<>();
            if (polled.isEmpty()) return out;
            Map<String, Instant> ends = new HashMap<>();
            for (var r : t.select(ING_LEASES.INGESTION_ID, ING_LEASES.EXPIRES_AT).from(ING_LEASES)
                    .where(ING_LEASES.INGESTION_ID.in(polled.stream().map(Ingestion::id).toList())).fetch()) {
                ends.put(r.value1(), r.value2().toInstant());
            }
            for (Ingestion i : polled) {
                Instant since = i.updatedAt();
                Instant end = ends.get(i.id());
                if (end != null) {
                    if (end.isAfter(now)) continue; // held
                    if (end.isAfter(since)) since = end;
                }
                if (Duration.between(since, now).compareTo(after(l)) > 0) out.put(i.id(), since);
            }
            return out;
        });
    }

    /// The runtime notice of an unheld ingestion (Go `UnheldNotice`): it is not
    /// running, since `since` (RFC 3339, whole seconds, UTC).
    public static String notice(Instant since) {
        return "not running: no runtime has held it since "
                + DateTimeFormatter.ISO_INSTANT.format(since.truncatedTo(ChronoUnit.SECONDS));
    }

    /// Sets `fc_ingestion_unheld` to the number of unheld ingestions now (by the
    /// database's clock) and, when there are any, logs one WARN line "ingestions
    /// unheld" with the count, up to [#LOG_IDS] ids (sorted) and how many more
    /// there are (Go `CountUnheld`): the gauge is not scraped everywhere, and a
    /// log metric filter on the line can drive an alarm. Nothing is logged for
    /// none. On error the gauge keeps its last value.
    ///
    /// @return the count
    public int count(Duration lease) {
        Map<String, Instant> unheld = unheld(null, AsOf.database(), lease);
        IngestionMetrics.setUnheld(unheld.size());
        if (!unheld.isEmpty()) {
            List<String> ids = new ArrayList<>(unheld.keySet());
            ids.sort(IngestionRuntime::compareCodePoints);
            int more = Math.max(ids.size() - LOG_IDS, 0);
            LOG.atWarn().setMessage("ingestions unheld").addKeyValue("count", unheld.size())
                    .addKeyValue("ids", List.copyOf(ids.subList(0, ids.size() - more))).addKeyValue("more", more).log();
        }
        return unheld.size();
    }
}
