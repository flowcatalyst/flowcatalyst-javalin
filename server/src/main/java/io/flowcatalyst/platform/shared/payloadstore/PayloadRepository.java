package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;

/// `msg_payloads` (V37): rows are inserted once, on a caller's transaction, and read by
/// primary key `(id, created_at)`, where `created_at` is the pointing row's own. Nothing
/// here calls the payload store; [PayloadService#resolve] turns what [#find] returns into
/// the payload.
///
/// A writer that must insert a payload row and its owner in one statement (so that a
/// payload row exists only when its owner row was written) builds that statement itself
/// from [PayloadRow#dataColumn()] and [PayloadRow#refColumn()]; [#insert] is for a
/// payload row inserted on its own.
public final class PayloadRepository {

    private final DSLContext dsl;

    public PayloadRepository(DataSource dataSource) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
    }

    /// Inserts `rows` on the caller's transaction in one round trip: they commit or roll
    /// back with it. A duplicate key, or a row the CHECK refuses, fails the batch.
    public void insert(DbTx tx, List<PayloadRow> rows) {
        if (rows.isEmpty()) {
            return;
        }
        DSLContext txDsl = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        List<Query> queries = rows.stream().<Query>map(r -> txDsl.insertInto(MSG_PAYLOADS)
                .set(MSG_PAYLOADS.ID, r.id())
                .set(MSG_PAYLOADS.CREATED_AT, r.createdAt().atOffset(ZoneOffset.UTC))
                .set(MSG_PAYLOADS.DATA, r.dataColumn())
                .set(MSG_PAYLOADS.REF, r.refColumn())
                .set(MSG_PAYLOADS.SIZE, r.size())).toList();
        if (queries.size() == 1) {
            queries.getFirst().execute();
        } else {
            txDsl.batch(queries).execute();
        }
    }

    /// The payload row `id` stored under its owner's `createdAt`, by primary key; an
    /// [StoredPayload.Absent] when there is none (another `created_at` finds nothing).
    public StoredPayload find(String id, Instant createdAt) {
        return dsl.select(MSG_PAYLOADS.DATA, MSG_PAYLOADS.REF, MSG_PAYLOADS.SIZE)
                .from(MSG_PAYLOADS)
                .where(MSG_PAYLOADS.ID.eq(id))
                .and(MSG_PAYLOADS.CREATED_AT.eq(createdAt.atOffset(ZoneOffset.UTC)))
                .fetchOptional()
                .map(r -> StoredPayload.of(id, r.value1(), r.value2(), r.value3()))
                .orElseGet(() -> new StoredPayload.Absent(id, "no payload row under its created_at"));
    }
}
