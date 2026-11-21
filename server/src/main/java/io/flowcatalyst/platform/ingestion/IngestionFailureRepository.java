package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.db.generated.tables.records.IngFailuresRecord;
import io.flowcatalyst.platform.shared.CorruptRowException;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.sdk.usecase.jdbc.Persist;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.ING_FAILURES;

/// `ing_failures` (`docs/spec/ingestion.md` §8.9): the failures tab, the
/// notices an ingestion shows, and a failure's dismissal. The runtime API
/// writes the rows and retention removes them; a dismissal is the only change
/// persisted here.
public final class IngestionFailureRepository implements Persist<IngestionFailure> {

    private final DSLContext dsl;

    public IngestionFailureRepository(DataSource dataSource) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
    }

    /// What a failures list keeps.
    ///
    /// @param undismissed only the failures nobody has dismissed
    /// @param category    one category; `null` is both
    /// @param after       the [Page#next] of the previous page; `null` starts at the newest
    /// @param limit       the page size: 50 when 0 or less, at most 200
    public record Filter(boolean undismissed, IngestionFailure.Category category, String after, int limit) {
    }

    /// One page of failures, newest first.
    ///
    /// @param next the cursor of the next page; `null` on the last
    public record Page(List<IngestionFailure> items, String next) {
        public Page {
            items = List.copyOf(items);
        }
    }

    /// The ingestion's failures by id, newest first, a page at a time.
    public Page list(String ingestionId, Filter f) {
        int limit = f.limit() <= 0 ? 50 : Math.min(f.limit(), 200);
        Condition where = ING_FAILURES.INGESTION_ID.eq(ingestionId);
        if (f.after() != null && !f.after().isEmpty()) where = where.and(ING_FAILURES.ID.lt(f.after()));
        if (f.undismissed()) where = where.and(ING_FAILURES.DISMISSED_AT.isNull());
        if (f.category() != null) where = where.and(ING_FAILURES.CATEGORY.eq(f.category().wire()));
        var rows = dsl.selectFrom(ING_FAILURES).where(where).orderBy(ING_FAILURES.ID.desc()).limit(limit + 1).fetch();
        List<IngestionFailure> items = new ArrayList<>();
        String next = null;
        for (int n = 0; n < rows.size(); n++) {
            if (n == limit) {
                next = rows.get(limit - 1).getId();
                break;
            }
            items.add(toEntity(rows.get(n)));
        }
        return new Page(items, next);
    }

    /// One of the ingestion's failures; empty when it has none by that id.
    public Optional<IngestionFailure> find(String ingestionId, String id) {
        return dsl.selectFrom(ING_FAILURES).where(ING_FAILURES.INGESTION_ID.eq(ingestionId).and(ING_FAILURES.ID.eq(id)))
                .fetchOptional().map(IngestionFailureRepository::toEntity);
    }

    /// What an ingestion's undismissed notices add up to: how many, and the
    /// newest one's message and time.
    public record Notices(int count, String latestMessage, Instant latestAt) {
        public static final Notices NONE = new Notices(0, null, null);
    }

    /// The undismissed notices of the ingestions named, by ingestion id; an
    /// ingestion without one is absent.
    public Map<String, Notices> noticesOf(List<String> ingestionIds) {
        Map<String, Notices> out = new HashMap<>();
        if (ingestionIds.isEmpty()) return out;
        var latest = DSL.field("(array_agg({0} ORDER BY {1} DESC))[1]", String.class, ING_FAILURES.MESSAGE, ING_FAILURES.ID);
        var at = DSL.max(ING_FAILURES.CREATED_AT);
        for (var r : dsl.select(ING_FAILURES.INGESTION_ID, DSL.count(), latest, at)
                .from(ING_FAILURES)
                .where(ING_FAILURES.INGESTION_ID.in(ingestionIds)
                        .and(ING_FAILURES.CATEGORY.eq(IngestionFailure.Category.REJECTED.wire()))
                        .and(ING_FAILURES.DISMISSED_AT.isNull()))
                .groupBy(ING_FAILURES.INGESTION_ID)
                .fetch()) {
            out.put(r.value1(), new Notices(r.value2(), r.value3(), r.value4().toInstant()));
        }
        return out;
    }

    /// Writes a dismissal, once: a failure someone else dismissed since it was
    /// read is a conflict (`INGESTION_FAILURE_DISMISSED`), so one dismissal is one event.
    @Override
    public void persist(IngestionFailure f, DbTx tx) {
        if (!f.dismissed()) throw new IllegalStateException("ingestion failures: only a dismissal is persisted");
        int n = DSL.using(tx.connection(), SQLDialect.POSTGRES).update(ING_FAILURES)
                .set(ING_FAILURES.DISMISSED_AT, utc(f.dismissedAt()))
                .set(ING_FAILURES.DISMISSED_BY, f.dismissedBy())
                .where(ING_FAILURES.INGESTION_ID.eq(f.ingestionId())
                        .and(ING_FAILURES.ID.eq(f.id()))
                        .and(ING_FAILURES.DISMISSED_AT.isNull()))
                .execute();
        if (n == 0) throw UseCaseException.conflict("INGESTION_FAILURE_DISMISSED", "the failure was dismissed already");
    }

    /// Not a thing a caller does to a failure: retention removes them.
    @Override
    public void delete(IngestionFailure f, DbTx tx) {
        throw new UnsupportedOperationException("ingestion failures are removed by retention only");
    }

    private static IngestionFailure toEntity(IngFailuresRecord row) {
        IngestionFailure.Category category = IngestionFailure.Category.fromWire(row.getCategory()).orElseThrow(() ->
                new CorruptRowException("ingestion failure", row.getId(),
                        new IllegalStateException("category " + row.getCategory() + " is not payload or rejected")));
        return new IngestionFailure(row.getId(), row.getIngestionId(), row.getRuntimeId(), row.getVersion(), row.getKind(),
                category, row.getMessage(), row.getAfterRecords(), row.getExcerpt(), row.getOccurredAt().toInstant(),
                row.getCreatedAt().toInstant(), row.getDismissedAt() == null ? null : row.getDismissedAt().toInstant(),
                row.getDismissedBy());
    }

    private static OffsetDateTime utc(Instant i) {
        return i.atOffset(ZoneOffset.UTC);
    }
}
