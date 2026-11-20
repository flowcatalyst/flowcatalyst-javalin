package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.db.generated.tables.MsgPayloads;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.SelectField;
import org.jooq.Table;
import org.jooq.impl.DSL;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.MSG_PAYLOADS;

/// The join every reader of an event or a dispatch job adds to the rows it selected
/// (payload-store spec, "Readers"): each row is joined to its `msg_payloads` row by
/// primary key, `(payload_id, the row's own created_at)`, and a row without a
/// `payload_id` (the legacy shape) is not joined at all.
///
/// The reader selects its rows first, in a derived table with its own filters, order and
/// limit, and joins only those, so the join cannot change which rows a list returns and
/// costs one primary-key probe per row returned. It is a `LEFT JOIN LATERAL` so that it
/// stays one probe per row whatever the planner thinks of the tables' sizes:
///
/// ```sql
/// LEFT JOIN LATERAL (SELECT p.data AS payload_data, p.ref AS payload_ref, p.size AS payload_size
///                      FROM msg_payloads p
///                     WHERE <payload_id> IS NOT NULL AND p.id = <payload_id> AND p.created_at = <created_at>) pl ON TRUE
/// ```
///
/// Nothing here calls the payload store.
///
/// @param table the lateral derived table to `LEFT JOIN ... ON TRUE`
/// @param data  `msg_payloads.data` of the joined row
/// @param ref   `msg_payloads.ref` of the joined row
/// @param size  `msg_payloads.size` of the joined row
public record PayloadJoin(Table<?> table, Field<String> data, Field<String> ref, Field<Integer> size) {

    public PayloadJoin {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(size, "size");
    }

    /// The join of the rows whose `payload_id` and `created_at` are these two fields of
    /// the reader's derived table.
    public static PayloadJoin on(Field<String> payloadId, Field<OffsetDateTime> createdAt) {
        MsgPayloads p = MSG_PAYLOADS.as("p");
        Table<?> lateral = DSL.lateral(DSL.select(
                                p.DATA.as("payload_data"), p.REF.as("payload_ref"), p.SIZE.as("payload_size"))
                        .from(p)
                        .where(payloadId.isNotNull())
                        .and(p.ID.eq(payloadId))
                        .and(p.CREATED_AT.eq(createdAt))
                        .asTable("pl"));
        return new PayloadJoin(lateral,
                lateral.field("payload_data", String.class),
                lateral.field("payload_ref", String.class),
                lateral.field("payload_size", Integer.class));
    }

    /// The three joined columns, to select after the reader's own.
    public List<SelectField<?>> fields() {
        return List.of(data, ref, size);
    }

    /// The joined row of a selected record whose `payload_id` is `payloadId`; empty for a
    /// legacy row (`payloadId` `null`).
    public Optional<JoinedPayload> read(Record r, String payloadId) {
        return JoinedPayload.of(payloadId, r.get(data), r.get(ref), r.get(size));
    }
}
