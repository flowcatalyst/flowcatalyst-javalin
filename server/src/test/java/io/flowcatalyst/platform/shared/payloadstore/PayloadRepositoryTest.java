package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.sdk.tsid.Tsid;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.exception.DataAccessException;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static io.flowcatalyst.platform.shared.payloadstore.Payloads.ok;
import static io.flowcatalyst.platform.shared.payloadstore.Payloads.payloadOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// `msg_payloads` against the migrated schema (V37): rows from [PayloadService#prepare]
/// inserted on a caller's transaction, read back by primary key and resolved, the CHECK,
/// and a row landing in its owner's monthly partition.
class PayloadRepositoryTest {

    private static final DataSource DS = TestPg.dataSource();
    private static final PayloadRepository REPO = new PayloadRepository(DS);

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    @Test
    void insertOnACallersTransactionAndReadByPrimaryKey() throws Exception {
        var store = new MemoryObjectStore();
        var s = Payloads.service(PayloadConfig.defaults(), store);
        Instant createdAt = now();
        byte[] small = "{\"order\":\"SO-1\",\"note\":\"small\"}".getBytes();
        byte[] large = payloadOf(50_000, 3);
        var rows = new ArrayList<PayloadRow>();
        for (var r : s.prepare(List.of(new PayloadItem("clt_PGTEST000001", createdAt, small),
                new PayloadItem("clt_PGTEST000001", createdAt, large),
                new PayloadItem("clt_PGTEST000001", createdAt, new byte[0])))) {
            rows.add(ok(r));
        }
        assertThat(rows.get(0).offloaded()).isFalse();
        assertThat(rows.get(1).offloaded()).isTrue();

        try (Connection c = DS.getConnection()) {
            c.setAutoCommit(false);
            REPO.insert(DbTx.wrapForBootstrap(c), rows);
            assertThat(REPO.find(rows.get(0).id(), createdAt)).as("not committed yet")
                    .isInstanceOf(StoredPayload.Absent.class);
            c.commit();
        }

        assertThat(ok(s.resolve(REPO.find(rows.get(0).id(), createdAt)))).isEqualTo(small);
        assertThat(ok(s.resolve(REPO.find(rows.get(1).id(), createdAt)))).isEqualTo(large);
        assertThat(ok(s.resolve(REPO.find(rows.get(2).id(), createdAt)))).as("an empty payload").isEmpty();

        // What the table holds: the reference and the size as sent, no data.
        var offloaded = REPO.find(rows.get(1).id(), createdAt);
        assertThat(offloaded).isEqualTo(new StoredPayload.Offloaded(rows.get(1).id(), rows.get(1).refColumn(), 50_000));

        // By primary key: another created_at finds nothing.
        assertThat(REPO.find(rows.get(0).id(), createdAt.plusSeconds(1))).isInstanceOf(StoredPayload.Absent.class);
    }

    @Test
    void aRolledBackInsertLeavesNoRow() throws Exception {
        Instant createdAt = now();
        var row = new PayloadRow(Tsid.generate(), createdAt, new PayloadRow.Content.Inline("{}"), 2);
        try (Connection c = DS.getConnection()) {
            c.setAutoCommit(false);
            REPO.insert(DbTx.wrapForBootstrap(c), List.of(row));
            c.rollback();
        }
        assertThat(REPO.find(row.id(), createdAt)).isInstanceOf(StoredPayload.Absent.class);
    }

    @Test
    void aDuplicateKeyFailsTheInsert() throws Exception {
        var row = new PayloadRow(Tsid.generate(), now(), new PayloadRow.Content.Inline("1"), 1);
        insertCommitted(List.of(row));
        assertThatThrownBy(() -> insertCommitted(List.of(row))).isInstanceOf(DataAccessException.class);
        // In a batch too.
        var fresh = new PayloadRow(Tsid.generate(), now(), new PayloadRow.Content.Inline("2"), 1);
        assertThatThrownBy(() -> insertCommitted(List.of(fresh, row))).isInstanceOf(DataAccessException.class);
        assertThat(REPO.find(fresh.id(), fresh.createdAt())).as("the batch rolled back whole")
                .isInstanceOf(StoredPayload.Absent.class);
    }

    /// Exactly one of data and ref: the CHECK refuses neither and both.
    @Test
    void theCheckRefusesNeitherAndBoth() throws Exception {
        String sql = "INSERT INTO msg_payloads (id, created_at, data, ref, size) VALUES (?, ?, ?, ?, ?)";
        try (Connection c = DS.getConnection()) {
            assertThatThrownBy(() -> raw(c, sql, null, null)).hasMessageContaining("chk_msg_payloads_data_or_ref");
            assertThatThrownBy(() -> raw(c, sql, "{}", "v1:k:0:1:zstd:00000000")).hasMessageContaining("chk_msg_payloads_data_or_ref");
            raw(c, sql, "{}", null);
            raw(c, sql, null, "v1:k:0:1:zstd:00000000");
        }
    }

    /// A row is stored in its owner's month: the partition V37 made for that month.
    @Test
    void aRowLandsInItsOwnersMonthlyPartition() throws Exception {
        Instant createdAt = now();
        var row = new PayloadRow(Tsid.generate(), createdAt, new PayloadRow.Content.Inline("{}"), 2);
        insertCommitted(List.of(row));
        try (Connection c = DS.getConnection();
             PreparedStatement st = c.prepareStatement(
                     "SELECT tableoid::regclass::text FROM msg_payloads WHERE id = ? AND created_at = ?")) {
            st.setString(1, row.id());
            st.setTimestamp(2, Timestamp.from(createdAt));
            try (var rs = st.executeQuery()) {
                assertThat(rs.next()).isTrue();
                var month = createdAt.atZone(java.time.ZoneOffset.UTC);
                assertThat(rs.getString(1)).isEqualTo(String.format("msg_payloads_%04d_%02d", month.getYear(), month.getMonthValue()));
            }
        }
    }

    private static void insertCommitted(List<PayloadRow> rows) throws SQLException {
        try (Connection c = DS.getConnection()) {
            c.setAutoCommit(false);
            try {
                REPO.insert(DbTx.wrapForBootstrap(c), rows);
                c.commit();
            } catch (RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static void raw(Connection c, String sql, String data, String ref) throws SQLException {
        try (PreparedStatement st = c.prepareStatement(sql)) {
            st.setString(1, Tsid.generate());
            st.setTimestamp(2, Timestamp.from(Instant.now()));
            st.setString(3, data);
            st.setString(4, ref);
            st.setInt(5, 2);
            st.executeUpdate();
        }
    }
}
