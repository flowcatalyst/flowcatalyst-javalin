package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.SQS;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The aggregate's transitions without a database (`docs/spec/ingestion.md`
/// §2.10; Go `entity_test.go`).
class IngestionTest {

    private static final Instant T0 = Instant.parse("2026-11-21T08:00:00.123456789Z");
    private static final Instant T1 = T0.plusSeconds(60);
    private static final Definition A = parse(definition(SQS, NONE));
    private static final Definition B = parse(definition(SQS, "{\"kind\":\"csv\",\"header\":true}"));

    private static Ingestion created(boolean live) {
        return Ingestion.create("app_0000000000001", "clt_0000000000001", "orders", A, live, null, "prn_0000000000001", T0);
    }

    @Test
    void createSavesAndMakesTheFirstVersionLive() {
        Ingestion i = created(true);
        assertThat(i.id()).startsWith("ing_").hasSize(17);
        assertThat(i.version()).isEqualTo(1);
        assertThat(i.latestVersion()).isEqualTo(1);
        assertThat(i.active()).isTrue();
        assertThat(i.isLive()).isTrue();
        assertThat(i.origin()).isEqualTo(new Ingestion.Origin.New());
        assertThat(i.pending()).singleElement().satisfies(v -> {
            assertThat(v.id()).startsWith("inv_").hasSize(17);
            assertThat(v.ingestionId()).isEqualTo(i.id());
            assertThat(v.number()).isEqualTo(1);
            assertThat(v.definition()).isEqualTo(A);
            assertThat(v.createdBy()).isEqualTo("prn_0000000000001");
        });
        assertThat(i.createdAt()).as("stored to the microsecond").isEqualTo(Instant.parse("2026-11-21T08:00:00.123456Z"));
    }

    @Test
    void createNotLiveHasNothingLiveYetAndShowsTheDraft() {
        Ingestion i = created(false);
        assertThat(i.version()).isZero();
        assertThat(i.latestVersion()).isEqualTo(1);
        assertThat(i.isLive()).isFalse();
        assertThat(i.definition()).isEqualTo(A);
    }

    @Test
    void aSavedVersionIsNotRunUntilMadeLive() {
        Ingestion i = created(true);
        Ingestion.VersionSaved saved = i.saveVersion(B, false, "try csv", null, T1);
        assertThat(saved.version().number()).isEqualTo(2);
        assertThat(saved.version().note()).isEqualTo("try csv");
        Ingestion after = saved.ingestion();
        assertThat(after.version()).as("the live pointer did not move").isEqualTo(1);
        assertThat(after.latestVersion()).isEqualTo(2);
        assertThat(after.definition()).as("the row still holds the live definition").isEqualTo(A);
        assertThat(after.pending()).extracting(IngestionVersion::number).containsExactly(1, 2);

        Ingestion live = ((Result.Ok<Ingestion, Ingestion.NotSaved>) after.makeLive(saved.version(), T1)).value();
        assertThat(live.version()).isEqualTo(2);
        assertThat(live.definition()).isEqualTo(B);

        // Rolling back is making an older saved version live again.
        IngestionVersion v1 = after.pending().getFirst();
        Ingestion back = ((Result.Ok<Ingestion, Ingestion.NotSaved>) live.makeLive(v1, T1)).value();
        assertThat(back.version()).isEqualTo(1);
        assertThat(back.latestVersion()).as("latest only grows").isEqualTo(2);
        assertThat(back.definition()).isEqualTo(A);
    }

    @Test
    void aVersionSavedLiveMovesThePointerAndTheDefinition() {
        Ingestion i = created(true).saveVersion(B, true, null, null, T1).ingestion();
        assertThat(i.version()).isEqualTo(2);
        assertThat(i.definition()).isEqualTo(B);
        assertThat(i.updatedAt()).isEqualTo(T1.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    }

    @Test
    void aDraftOverNothingLiveIsWhatTheRowShows() {
        Ingestion i = created(false).saveVersion(B, false, null, null, T1).ingestion();
        assertThat(i.version()).isZero();
        assertThat(i.definition()).isEqualTo(B);
    }

    @Test
    void makeLiveRefusesWhatWasNeverSaved() {
        Ingestion i = created(true);
        IngestionVersion two = new IngestionVersion("inv_0000000000002", i.id(), 2, A, null, null, null, null, T0);
        assertThat(i.makeLive(two, T1)).isEqualTo(Result.err(new Ingestion.NotSaved.NoSuchVersion(i.id(), 2)));
        IngestionVersion elsewhere = new IngestionVersion("inv_0000000000003", "ing_other00000001", 1, A, null, null, null, null, T0);
        assertThat(i.makeLive(elsewhere, T1)).isInstanceOf(Result.Err.class);
        assertThat(i.version()).isEqualTo(1);
    }

    @Test
    void pauseKeepsTheDefinition() {
        Ingestion paused = created(true).pause(T1);
        assertThat(paused.isLive()).isFalse();
        assertThat(paused.active()).isFalse();
        assertThat(paused.version()).isEqualTo(1);
        assertThat(paused.definition()).isEqualTo(A);
        assertThat(paused.resume(T1).isLive()).isTrue();
    }

    @Test
    void aSetTakesTheIngestionAndStampsItsNewVersions() {
        Ingestion i = created(true).takeInto("ins_0000000000001", "isa_0000000000001", T1);
        assertThat(i.managedBy()).isEqualTo("ins_0000000000001");
        assertThat(i.pending()).extracting(IngestionVersion::appliedFrom).containsExactly("isa_0000000000001");
        assertThat(i.release(T1).managedBy()).isNull();
        assertThat(i.release(T1).definition()).isEqualTo(A);
    }

    @Test
    void theLivePointerNeverPassesTheLatest() {
        assertThatThrownBy(() -> new Ingestion("ing_0000000000001", "a", "c", "x", true, 2, 1, A, null, T0, T0,
                new Ingestion.Origin.New(), java.util.List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
