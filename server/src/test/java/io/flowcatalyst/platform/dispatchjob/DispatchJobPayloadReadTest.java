package io.flowcatalyst.platform.dispatchjob;

import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.shared.payloadstore.PayloadFixtures;
import io.flowcatalyst.platform.shared.payloadstore.PayloadRow;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.payloadstore.ReadFailure;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.tsid.Tsid;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// The readers of a job's payload accept both shapes (payload-store spec, "Readers"; Go
/// `dispatchjob/payload_read_pg_test.go`): a legacy job has its payload in its own column,
/// one with a `payload_id` in its `msg_payloads` row. No read calls the payload store; a
/// job's bytes are produced by [ResolvedJob], and for a read that returns one job by
/// [DispatchJobRepository#viewPayload]. The rows are written here, so the readers are
/// pinned apart from the writers (`DispatchJobPayloadWriteTest`, behind
/// `FC_PAYLOAD_TABLE_WRITES`) and over rows another implementation wrote.
class DispatchJobPayloadReadTest {

    /// Bytes JSONB would have changed, which a payload row keeps exactly.
    private static final String ODD = "{\"z\": 1,\"a\":  [3, 1] , \"z\":2}";

    /// Newer than any other row, so the debug list's newest-first page holds these jobs.
    private static Instant created() {
        return Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MICROS);
    }

    /// A job with a legacy payload column `payload`, pointed at `payloadId` when given (its
    /// own column then NULL, as the new shape writes it).
    static String job(Instant createdAt, String payload, String payloadId) {
        String id = seedWriteRow(Seed.of(code("pjob")).withCreatedAt(createdAt).withPayload(payload));
        if (payloadId != null) {
            DB.update(MSG_DISPATCH_JOBS).set(MSG_DISPATCH_JOBS.PAYLOAD_ID, payloadId)
                    .where(MSG_DISPATCH_JOBS.ID.eq(id)).execute();
        }
        return id;
    }

    static PayloadRow payloadRow(PayloadService service, Instant createdAt, String payload) {
        PayloadRow row = PayloadFixtures.prepare(service, null, createdAt, payload);
        PayloadFixtures.insert(DB, row);
        return row;
    }

    private static DispatchJob recent(DispatchJobRepository repo, String id) {
        return repo.findRecentRaw(1000).stream().filter(j -> j.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError(id + " not in the debug page"));
    }

    private static String resolved(DispatchJobRepository repo, DispatchJob job) {
        return switch (repo.resolve(job)) {
            case Result.Ok<ResolvedJob, ReadFailure>(ResolvedJob r) -> r.payloadText();
            case Result.Err<ResolvedJob, ReadFailure>(ReadFailure why) -> throw new AssertionError(why.message());
        };
    }

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    void aLegacyJobReadsAsBefore() {
        var memory = PayloadFixtures.memory();
        var repo = new DispatchJobRepository(DS, memory.service());
        String payload = "{\"n\":\"é\"}";
        String id = job(created(), payload, null);

        DispatchJob j = repo.findById(id).orElseThrow();
        assertThat(j.payload()).isEqualTo(payload);
        assertThat(j.payloadSource()).isEqualTo(DispatchJob.PayloadSource.Column.INSTANCE);
        assertThat(j.payloadLength()).as("UTF-8 bytes, not chars").isEqualTo(bytes(payload));
        assertThat(recent(repo, id).payload()).isEqualTo(payload);
        assertThat(repo.findByIds(List.of(id)).getFirst().payload()).isEqualTo(payload);
        assertThat(resolved(repo, j)).isEqualTo(payload);
        assertThat(repo.viewPayload(j)).isEqualTo(new PayloadView.Shown(payload));
        assertThat(memory.reads()).isZero();
    }

    @Test
    void theNewShapeHeldInTheDatabaseIsThePayloadRowsBytes() {
        var memory = PayloadFixtures.memory();
        var repo = new DispatchJobRepository(DS, memory.service());
        Instant at = created();
        PayloadRow row = payloadRow(memory.service(), at, ODD);
        // The job's own column holds something else: a reader of the new shape must not use it.
        String id = job(at, "{\"stale\":true}", row.id());

        for (DispatchJob j : List.of(repo.findById(id).orElseThrow(), recent(repo, id),
                repo.findByIds(List.of(id)).getFirst())) {
            assertThat(j.payload()).as("byte for byte, not the JSONB rendering").isEqualTo(ODD);
            assertThat(j.payloadLength()).isEqualTo(row.size());
            assertThat(j.payloadSource()).isInstanceOf(DispatchJob.PayloadSource.Row.class);
        }
        assertThat(resolved(repo, repo.findById(id).orElseThrow())).isEqualTo(ODD);
        assertThat(memory.reads()).isZero();
    }

    @Test
    void anOffloadedPayloadIsNotReadByAnyLoadAndIsResolvedOnDemand() {
        var memory = PayloadFixtures.memory();
        var repo = new DispatchJobRepository(DS, memory.service());
        Instant at = created();
        String big = PayloadFixtures.oddJson(3 * PayloadFixtures.OFFLOAD_MIN_BYTES, "job");
        PayloadRow row = payloadRow(memory.service(), at, big);
        assertThat(row.offloaded()).isTrue();
        String id = job(at, null, row.id());

        DispatchJob loaded = repo.findById(id).orElseThrow();
        DispatchJob listed = recent(repo, id);
        DispatchJob byIds = repo.findByIds(List.of(id)).getFirst();
        for (DispatchJob j : List.of(loaded, listed, byIds)) {
            assertThat(j.payload()).isNull();
            assertThat(j.payloadLength()).as("the payload row's size, unread").isEqualTo(bytes(big));
        }
        assertThat(memory.reads()).as("no load, single or listed, reads the payload store").isZero();

        assertThat(resolved(repo, loaded)).isEqualTo(big);
        assertThat(memory.reads()).isEqualTo(1);
        assertThat(repo.viewPayload(loaded)).isEqualTo(new PayloadView.Shown(big));
        assertThat(memory.reads()).isEqualTo(2);
    }

    @Test
    void twoJobsSharingOneEventsPayloadBothReadIt() {
        var memory = PayloadFixtures.memory();
        var repo = new DispatchJobRepository(DS, memory.service());
        Instant at = created();
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "shared");
        PayloadRow row = payloadRow(memory.service(), at, big);
        String first = job(at, null, row.id());
        String second = job(at, null, row.id());

        assertThat(resolved(repo, repo.findById(first).orElseThrow())).isEqualTo(big);
        assertThat(resolved(repo, repo.findById(second).orElseThrow())).isEqualTo(big);
        assertThat(repo.findByIds(List.of(first, second))).extracting(DispatchJob::payloadLength)
                .containsExactly(bytes(big), bytes(big));
    }

    @Test
    void aPayloadThatCannotBeProducedIsAnUnavailableViewNotAFailure() {
        var memory = PayloadFixtures.memory();
        var failing = PayloadFixtures.failing();
        Instant at = created();
        String big = PayloadFixtures.oddJson(2 * PayloadFixtures.OFFLOAD_MIN_BYTES, "view");
        PayloadRow row = payloadRow(memory.service(), at, big);
        String offloaded = job(at, null, row.id());
        String noRow = job(at, null, Tsid.generate());

        var failingRepo = new DispatchJobRepository(DS, failing.service());
        assertThat(failingRepo.viewPayload(failingRepo.findById(offloaded).orElseThrow()))
                .isInstanceOfSatisfying(PayloadView.Unavailable.class,
                        u -> assertThat(u.why()).isInstanceOf(ReadFailure.StoreUnavailable.class));

        var noStore = new DispatchJobRepository(DS);
        assertThat(noStore.viewPayload(noStore.findById(offloaded).orElseThrow()))
                .isInstanceOfSatisfying(PayloadView.Unavailable.class,
                        u -> assertThat(u.why()).isInstanceOf(ReadFailure.StoreNotConfigured.class));

        var repo = new DispatchJobRepository(DS, memory.service());
        DispatchJob gone = repo.findById(noRow).orElseThrow();
        assertThat(gone.payloadLength()).isZero();
        assertThat(repo.viewPayload(gone)).isInstanceOfSatisfying(PayloadView.Unavailable.class,
                u -> assertThat(u.why()).isInstanceOf(ReadFailure.Missing.class));
    }

    /// The payload row is read by its primary key with the owner's own `created_at`: a row
    /// with the same id under another `created_at` is not the job's.
    @Test
    void aPayloadRowUnderAnotherCreatedAtIsNotTheJobs() {
        var memory = PayloadFixtures.memory();
        var repo = new DispatchJobRepository(DS, memory.service());
        Instant at = created();
        PayloadRow elsewhere = payloadRow(memory.service(), at.minusSeconds(60), ODD);
        String id = job(at, null, elsewhere.id());

        DispatchJob j = repo.findById(id).orElseThrow();
        assertThat(j.payload()).isNull();
        assertThat(j.payloadLength()).isZero();
        assertThat(repo.viewPayload(j)).isInstanceOfSatisfying(PayloadView.Unavailable.class,
                u -> assertThat(u.why()).isInstanceOf(ReadFailure.Missing.class));
    }

    @Test
    void aRepositoryWithoutTheServiceStillReadsPayloadsHeldInTheDatabase() {
        var memory = PayloadFixtures.memory();
        var repo = new DispatchJobRepository(DS);
        Instant at = created();
        String id = job(at, null, payloadRow(memory.service(), at, ODD).id());
        assertThat(resolved(repo, repo.findById(id).orElseThrow())).isEqualTo(ODD);
    }
}
