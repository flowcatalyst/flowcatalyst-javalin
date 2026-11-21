package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.db.generated.tables.IngSetApplies;
import io.flowcatalyst.db.generated.tables.IngSets;
import io.flowcatalyst.db.generated.tables.records.IngSetAppliesRecord;
import io.flowcatalyst.platform.shared.CorruptRowException;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import tools.jackson.core.JacksonException;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.ING_INGESTIONS;
import static io.flowcatalyst.db.generated.Tables.ING_SETS;
import static io.flowcatalyst.db.generated.Tables.ING_SET_APPLIES;

/// `ing_sets` and `ing_set_applies` via jOOQ (`docs/spec/ingestion.md` §10.3;
/// Go `set_repository.go`). Reads go through the pool; writes only on the
/// caller's transaction. A set is not an aggregate with events of its own
/// rows: its apply and release emit the set's events, and its rows are written
/// beside the ingestions they change, in the same transaction.
public final class IngestionSetRepository {

    private static final IngSets S = ING_SETS;
    private static final IngSetApplies A = ING_SET_APPLIES;

    private final DSLContext dsl;

    public IngestionSetRepository(DataSource dataSource) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
    }

    /// The set of this unique name.
    public Optional<IngestionSet> findByName(String name) {
        return dsl.selectFrom(S).where(S.NAME.eq(name)).fetchOptional()
                .map(r -> new IngestionSet(r.getId(), r.getName(), r.getCreatedAt().toInstant(), r.getUpdatedAt().toInstant(), 0));
    }

    /// The names of the sets with these ids, by id.
    public Map<String, String> names(List<String> setIds) {
        Map<String, String> out = new HashMap<>();
        dsl.select(S.ID, S.NAME).from(S).where(S.ID.in(setIds)).fetch().forEach(r -> out.put(r.get(S.ID), r.get(S.NAME)));
        return out;
    }

    /// Every set by name, with how many ingestions each owns.
    public List<IngestionSet> list() {
        var owned = DSL.count(ING_INGESTIONS.ID);
        return dsl.select(S.ID, S.NAME, S.CREATED_AT, S.UPDATED_AT, owned)
                .from(S)
                .leftJoin(ING_INGESTIONS).on(ING_INGESTIONS.MANAGED_BY.eq(S.ID))
                .groupBy(S.ID)
                .orderBy(S.NAME)
                .fetch(r -> new IngestionSet(r.get(S.ID), r.get(S.NAME), r.get(S.CREATED_AT).toInstant(),
                        r.get(S.UPDATED_AT).toInstant(), r.get(owned)));
    }

    /// A set's kept applies, newest first.
    public List<IngestionSet.Apply> listApplies(String setId) {
        return dsl.selectFrom(A).where(A.SET_ID.eq(setId)).orderBy(A.APPLIED_AT.desc(), A.ID.desc()).fetch(IngestionSetRepository::toApply);
    }

    /// One kept apply of a set; empty when it never had one or it was forgotten.
    public Optional<IngestionSet.Apply> findApply(String setId, String applyId) {
        return dsl.selectFrom(A).where(A.SET_ID.eq(setId).and(A.ID.eq(applyId))).fetchOptional().map(IngestionSetRepository::toApply);
    }

    // ── Writes (inside the caller's transaction) ───────────────────────────

    /// Serialises the applies and releases of every set until the transaction
    /// ends, so two sets cannot take the same ingestion at once and two applies
    /// of one set wait for each other. The same lock as Go's, so a Go and a
    /// Java server on one database wait for each other too.
    public void lockSets(DbTx tx) {
        DSL.using(tx.connection(), SQLDialect.POSTGRES).execute("SELECT pg_advisory_xact_lock(hashtext('ingestion-sets'))");
    }

    public void insert(DbTx tx, IngestionSet s) {
        DSL.using(tx.connection(), SQLDialect.POSTGRES).insertInto(S)
                .set(S.ID, s.id()).set(S.NAME, s.name()).set(S.CREATED_AT, utc(s.createdAt())).set(S.UPDATED_AT, utc(s.updatedAt()))
                .execute();
    }

    /// Records that the set was applied.
    public void touch(DbTx tx, String setId, Instant at) {
        DSL.using(tx.connection(), SQLDialect.POSTGRES).update(S).set(S.UPDATED_AT, utc(at)).where(S.ID.eq(setId)).execute();
    }

    /// Saves an apply, then forgets the applies beyond the newest
    /// [IngestionSet#MAX_APPLIES], answering the digests of the archives to
    /// remove from the store once the transaction has committed.
    public List<String> recordApply(DbTx tx, IngestionSet.Apply a) {
        DSLContext t = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        t.insertInto(A)
                .set(A.ID, a.id()).set(A.SET_ID, a.setId()).set(A.ARCHIVE_URI, a.archiveDigest())
                .set(A.SUMMARY, JSONB.jsonb(GoJson.write(a.summary().toJson())))
                .set(A.APPLIED_BY, a.appliedBy()).set(A.APPLIED_AT, utc(a.appliedAt()))
                .execute();
        var kept = DSL.select(A.ID).from(A).where(A.SET_ID.eq(a.setId())).orderBy(A.APPLIED_AT.desc(), A.ID.desc())
                .limit(IngestionSet.MAX_APPLIES);
        return t.deleteFrom(A).where(A.SET_ID.eq(a.setId()).and(A.ID.notIn(kept))).returning(A.ARCHIVE_URI).fetch(A.ARCHIVE_URI)
                .stream().filter(Objects::nonNull).toList();
    }

    private static IngestionSet.Apply toApply(IngSetAppliesRecord r) {
        IngestionSet.ApplySummary summary;
        try {
            summary = IngestionSet.ApplySummary.fromJson(Json.MAPPER.readTree(r.getSummary().data()));
        } catch (JacksonException | IllegalArgumentException e) {
            throw new CorruptRowException("ingestion set apply", r.getId(), e);
        }
        return new IngestionSet.Apply(r.getId(), r.getSetId(), r.getArchiveUri() == null ? "" : r.getArchiveUri(), summary,
                r.getAppliedBy(), r.getAppliedAt().toInstant());
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
