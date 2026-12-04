package io.flowcatalyst.stream;

import io.flowcatalyst.db.generated.tables.MsgEvents;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.subscription.PlatformEvents;
import io.flowcatalyst.platform.subscription.Subscription;
import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.stream.jfr.FanOutBatchEvent;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import static io.flowcatalyst.db.generated.Tables.MSG_EVENTS;

/// `event_fan_out` (stream spec §3): claims unfanned `msg_events` rows and,
/// for every claimed event matched against the cached `ACTIVE` subscriptions,
/// inserts one `msg_dispatch_jobs` row per match. One [Projector.Step] call
/// is one claim-and-insert transaction ([StreamTx]); any failure rolls the
/// whole batch back so the events are retried next step.
public final class FanOut implements Projector.Step {

    private static final Logger LOG = LoggerFactory.getLogger(FanOut.class);

    private static final MsgEvents E = MSG_EVENTS;

    /// The exclusive-claim statement (stream spec §3 step 2): one `UPDATE …
    /// FROM (SELECT … FOR UPDATE SKIP LOCKED)` so two concurrent steps can
    /// never claim the same row — a locked row is skipped by the other
    /// transaction's `SELECT`, not raced. Keyed `(id, created_at)` because
    /// `msg_events` is partitioned on `created_at`. An event of the new shape (a
    /// `payload_id`, payload-store spec "Writers") has its data in its payload row, so its
    /// `data` column is not selected.
    private static final String CLAIM_SQL = """
            UPDATE msg_events e
            SET fanned_out_at = now()
            FROM (
                SELECT id, created_at FROM msg_events
                WHERE fanned_out_at IS NULL
                ORDER BY created_at
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            ) claim
            WHERE e.id = claim.id AND e.created_at = claim.created_at
            RETURNING e.id, e.type, e.source, e.subject,
                      CASE WHEN e.payload_id IS NULL THEN e.data::text END AS data, e.payload_id,
                      e.correlation_id, e.message_group, e.client_id, e.context_data::text AS context_data,
                      e.created_at, e.audience_application_code
            """;

    private final DataSource dataSource;
    private final Supplier<List<Subscription>> subscriptionLoader;
    private final Duration subscriptionTtl;
    private final Clock clock;

    /// `null` until the first successful load; a first-load failure
    /// propagates (spec §3 "only a first-load failure fails the step").
    private volatile List<Subscription> cache;
    private volatile Instant cacheLoadedAt = Instant.MIN;

    /// `subscriptionLoader` is a plain supplier — not the concrete
    /// `SubscriptionRepository` — so a test can substitute a scoped or
    /// failing loader without needing distinct global subscription state on
    /// the shared, never-truncated test database (CONVENTIONS §6). Production
    /// wiring ([StreamProcessor]) passes `repository::findActiveOrderedById`.
    public FanOut(DataSource dataSource, Supplier<List<Subscription>> subscriptionLoader, Duration subscriptionTtl,
                  Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.subscriptionLoader = Objects.requireNonNull(subscriptionLoader, "subscriptionLoader");
        this.subscriptionTtl = Objects.requireNonNull(subscriptionTtl, "subscriptionTtl");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public int step(int batchSize) {
        List<Subscription> subs = loadSubscriptions();
        boolean noSubscriptions = subs.isEmpty();
        // A one-element holder so the FanOutResult (event fields) survives
        // StreamTx.run's ToIntFunction<DbTx> contract, which only returns the
        // int Projector.Step needs; the flight-recorder event is committed
        // below, outside the transaction, once it is known to have committed.
        FanOutResult[] captured = new FanOutResult[1];
        int eventsClaimed = StreamTx.run(dataSource, tx -> {
            FanOutResult result = noSubscriptions
                    ? claimNoSubscriptions(tx, batchSize)
                    : claimAndFanOut(tx, subs, batchSize);
            captured[0] = result;
            return result.eventsClaimed();
        });
        if (eventsClaimed > 0) {
            recordBatch(captured[0], subs.size(), noSubscriptions);
        }
        return eventsClaimed;
    }

    /// Records the batch, if anyone is recording (`docs/spec/jfr-events.md`
    /// §1). `shouldCommit()` first so a disabled recording costs one virtual
    /// call and no field writes.
    private static void recordBatch(FanOutResult result, int subscriptions, boolean noSubscriptions) {
        var event = new FanOutBatchEvent();
        if (!event.shouldCommit()) {
            return;
        }
        event.eventsClaimed = result.eventsClaimed();
        event.jobsInserted = result.jobsInserted();
        event.subscriptions = subscriptions;
        event.noSubscriptions = noSubscriptions;
        event.commit();
    }

    /// `claimAndFanOut`/`claimNoSubscriptions`'s result: events claimed
    /// always matters to [Projector.Step]; jobs inserted only matters to the
    /// flight-recorder event, so it rides along rather than needing its own
    /// return path.
    private record FanOutResult(int eventsClaimed, int jobsInserted) {
    }

    /// Reloads the cache when its TTL has lapsed; keeps the previous cache on
    /// a reload failure (spec §3 "a reload failure keeps the previous cache
    /// if there was one").
    private List<Subscription> loadSubscriptions() {
        Instant now = clock.instant();
        List<Subscription> current = cache;
        if (current != null && now.isBefore(cacheLoadedAt.plus(subscriptionTtl))) {
            return current;
        }
        try {
            List<Subscription> fresh = subscriptionLoader.get();
            cache = fresh;
            cacheLoadedAt = now;
            return fresh;
        } catch (RuntimeException e) {
            if (current != null) {
                LOG.warn("subscription cache reload failed; keeping previous cache", e);
                return current;
            }
            throw e;
        }
    }

    /// Stream spec §3 step 1: with zero cached subscriptions, stamp the
    /// oldest `batchSize` unfanned events and discard them — no jobs, no
    /// `SKIP LOCKED` (spec D1/D2).
    private static FanOutResult claimNoSubscriptions(DbTx tx, int batchSize) {
        DSLContext txDsl = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        List<String> ids = txDsl.select(E.ID).from(E).where(E.FANNED_OUT_AT.isNull())
                .orderBy(E.CREATED_AT.asc()).limit(batchSize).fetch(E.ID);
        if (ids.isEmpty()) return new FanOutResult(0, 0);
        int updated = txDsl.update(E).set(E.FANNED_OUT_AT, OffsetDateTime.now(ZoneOffset.UTC))
                .where(E.ID.in(ids)).execute();
        return new FanOutResult(updated, 0);
    }

    /// Stream spec §3 steps 2-4: claim, match, insert, return the number of
    /// **events** claimed (not jobs) alongside how many jobs were inserted.
    private static FanOutResult claimAndFanOut(DbTx tx, List<Subscription> subs, int batchSize) {
        DSLContext txDsl = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        List<ClaimedEvent> claimed = claim(txDsl, batchSize);
        if (claimed.isEmpty()) return new FanOutResult(0, 0);

        var jobs = new ArrayList<DispatchJobLifecycle.FanOutJob>();
        for (ClaimedEvent event : claimed) {
            for (Subscription sub : subs) {
                // An addressed event (an audience, V50 = Go 138) reaches only the
                // subscriptions of the application it names (Subscription#matchesAudience).
                if (!sub.matchesClient(event.clientId()) || !sub.matchesAudience(event.audience())
                        || !sub.matchesEventType(event.type())) {
                    continue;
                }
                // The platform's own events reach an application's subscription only
                // addressed to it, or when the type is delivered unaddressed (V51 = Go 139,
                // Go docs/client-lifecycle-spec.md §4.5, PlatformEvents).
                if (!PlatformEvents.applicationMayReceive(sub.applicationCode(), event.type(), event.audience())) {
                    continue;
                }
                // The raising subscription's queue is copied verbatim onto the job
                // (dispatch-job-priority spec R2) — including `null`, and including
                // legacy text the read side alone tolerates (spec R4).
                // descriptor is the raising subscription's name (catch-up-2026-09-22.md
                // C1, Go fan_out.go `descriptorFor`); metadata is the raising event's
                // context_data, copied verbatim — same `[{key,value}]` shape (spec §3,
                // Go `newJob.Metadata`).
                jobs.add(new DispatchJobLifecycle.FanOutJob(Tsid.generate(), event.type(), event.source(),
                        event.subject(), event.id(), event.correlationId(), event.clientId(), event.messageGroup(),
                        payloadOf(event), sub.endpoint(), sub.dataOnly(), sub.serviceAccountId(), sub.id(),
                        sub.dispatchPoolId(), sub.sequence(), sub.timeoutSeconds(), sub.maxRetries(),
                        sub.mode().name(), event.id() + ":" + sub.id(), sub.queue(), descriptorFor(sub.name()),
                        metadataOf(event.contextData()), event.createdAt()));
            }
        }
        // Born PENDING, in the same transaction as the events' fanned_out_at stamp.
        DispatchJobLifecycle.insertFanOut(tx.connection(), jobs);
        int jobCount = jobs.size();
        return new FanOutResult(claimed.size(), jobCount);
    }

    /// The raised job's payload, by the shape of the event (never the writers' switch: a
    /// backlog holds both shapes when the switch is turned on). A legacy event's job copies
    /// its `data` as text, or the JSON literal `null` when the column is empty (spec §3 job
    /// shape table). An event of the new shape always has a payload row (each writer inserts
    /// it in the same statement as the event, `{}` or the literal `null` for an event with
    /// no data, whatever its legacy shape held), and its jobs share it: the job's payload
    /// column stays NULL and it reads the row under the event's `created_at`, which it takes.
    /// The fan-out never reads or writes a payload row and never calls the store.
    private static DispatchJobLifecycle.FanOutJob.Payload payloadOf(ClaimedEvent event) {
        if (event.payloadId() != null) {
            return new DispatchJobLifecycle.FanOutJob.Payload.Shared(event.payloadId());
        }
        return new DispatchJobLifecycle.FanOutJob.Payload.Column(event.data() == null ? "null" : event.data());
    }

    /// The raised job's `descriptor`: the raising subscription's name,
    /// trimmed, `null` when blank (the column is nullable — absent is the
    /// legacy state, not an empty string), clipped to the `VARCHAR(255)`
    /// column (Go `fan_out.go` `descriptorFor`).
    private static String descriptorFor(String name) {
        if (name == null) return null;
        String trimmed = name.strip();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() > 255 ? trimmed.substring(0, 255) : trimmed;
    }

    /// The raised job's `metadata`: the raising event's `context_data`,
    /// copied verbatim (`[{key,value}]`, the same shape) — `[]` when the
    /// event carries none (Go `fan_out.go`: `Metadata: e.ContextData`,
    /// `COALESCE($23::jsonb, '[]'::jsonb)`).
    private static String metadataOf(String contextData) {
        return contextData == null || contextData.isEmpty() || "null".equals(contextData) ? "[]" : contextData;
    }

    private static List<ClaimedEvent> claim(DSLContext txDsl, int batchSize) {
        return txDsl.fetch(CLAIM_SQL, batchSize).stream()
                .map(r -> new ClaimedEvent(
                        r.get("id", String.class),
                        r.get("type", String.class),
                        r.get("source", String.class),
                        r.get("subject", String.class),
                        r.get("data", String.class),
                        r.get("payload_id", String.class),
                        r.get("correlation_id", String.class),
                        r.get("message_group", String.class),
                        r.get("client_id", String.class),
                        r.get("context_data", String.class),
                        r.get("created_at", OffsetDateTime.class).toInstant(),
                        r.get("audience_application_code", String.class)))
                .toList();
    }

    /// `data` is `null` for an event of the new shape (`payloadId` set) and for a legacy
    /// event with no data. `audience` is the application code the event is addressed to, or
    /// `null` for an event every matching subscription receives.
    private record ClaimedEvent(String id, String type, String source, String subject, String data, String payloadId,
                                 String correlationId, String messageGroup, String clientId, String contextData,
                                 Instant createdAt, String audience) {
    }
}
