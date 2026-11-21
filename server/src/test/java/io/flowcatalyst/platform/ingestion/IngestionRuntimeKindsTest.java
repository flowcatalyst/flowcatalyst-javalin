package io.flowcatalyst.platform.ingestion;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.DS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.deleteRuntime;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// [IngestionRuntimeKinds] (`docs/spec/ingestion.md` §8.6; Go `kinds.go`'s
/// `LiveKinds`, `RequiredPermission`, `AnyLiveRuntimeCarries`, exercised by Go's
/// `TestKindRequiredPermission` over HTTP). Each test writes its own runtimes
/// under fresh ids and kinds, and removes them.
class IngestionRuntimeKindsTest {

    private final List<String> runtimes = new ArrayList<>();
    private final Instant now = Instant.now();
    private final IngestionRuntimeKinds kinds = new IngestionRuntimeKinds(DS, Duration.ofMinutes(3), Clock.systemUTC());

    @AfterEach
    void removeRuntimes() {
        runtimes.forEach(IngestionTestKit::deleteRuntime);
    }

    private String runtime(String kinds, String builtin, Instant seen, Instant left) {
        String id = "rt-" + unique();
        runtimes.add(id);
        IngestionTestKit.runtime(id, kinds, builtin, seen, left);
        return id;
    }

    private static String kind(String name, String description, String permission) {
        return "{\"kind\":\"" + name + "\",\"description\":\"" + description + "\",\"requiredPermission\":\"" + permission + "\"}";
    }

    private RuntimeKind live(String name) {
        return kinds.liveKinds().stream().filter(k -> k.kind().equals(name)).findFirst().orElse(null);
    }

    /// A runtime that polled within one lease and has not said goodbye since
    /// is live; one older than the lease, or gone since its last poll, is not.
    @Test
    void onlyLiveRuntimesReport() {
        String fresh = "mix-" + unique();
        String stale = "old-" + unique();
        String gone = "gone-" + unique();
        String back = "back-" + unique();
        runtime("[" + kind(fresh, "A telematics feed", "") + "]", "[]", now, null);
        runtime("[" + kind(stale, "", "") + "]", "[]", now.minus(Duration.ofMinutes(4)), null);
        runtime("[" + kind(gone, "", "") + "]", "[]", now.minusSeconds(10), now.minusSeconds(5));
        runtime("[" + kind(back, "", "") + "]", "[]", now.minusSeconds(5), now.minusSeconds(10));
        assertThat(live(fresh)).isNotNull().extracting(RuntimeKind::description).isEqualTo("A telematics feed");
        assertThat(live(stale)).as("not polled within the lease").isNull();
        assertThat(live(gone)).as("said goodbye after its last poll").isNull();
        assertThat(live(back)).as("polled again after a goodbye").isNotNull();
    }

    /// One entry per kind: the first runtime's description wins, a required
    /// permission from any runtime is kept, camel-route's built-in requirement
    /// overrides what was reported, and a kind with no name is dropped.
    @Test
    void oneEntryPerKind() {
        String k = "mix-" + unique();
        String route = "camel-route";
        runtime("[" + kind(k, "first", "") + "," + kind(route, "routes", "x:y:z:w") + ",{\"kind\":\"\"}]", "[]", now, null);
        runtime("[" + kind(k, "second", "platform:ingestion:ingestion:mix") + "]", "[]", now, null);
        RuntimeKind got = live(k);
        assertThat(got.description()).isEqualTo("first");
        assertThat(got.requiredPermission()).isEqualTo("platform:ingestion:ingestion:mix");
        assertThat(kinds.liveKinds()).filteredOn(x -> x.kind().equals(k)).hasSize(1);
        assertThat(live(route).requiredPermission()).isEqualTo(SourceKinds.ROUTE_PERMISSION);
        assertThat(kinds.liveKinds()).noneMatch(x -> x.kind().isEmpty());
    }

    /// The built-in requirement first, then a live runtime's, then the last
    /// declared (`ing_kind_requirements`), so a kind does not open up while
    /// every runtime that reports it is down; `""` for none.
    @Test
    void requiredPermission() {
        assertThat(kinds.requiredPermission("camel-route")).isEqualTo(SourceKinds.ROUTE_PERMISSION);
        String k = "mix-" + unique();
        assertThat(kinds.requiredPermission(k)).isEmpty();
        sql("INSERT INTO ing_kind_requirements (kind, required_permission, runtime_id, updated_at) VALUES (?, ?, 'rt-gone', now())",
                k, "platform:ingestion:ingestion:remembered");
        try {
            assertThat(kinds.requiredPermission(k)).as("remembered while no runtime reports it").isEqualTo("platform:ingestion:ingestion:remembered");
            runtime("[" + kind(k, "", "platform:ingestion:ingestion:live") + "]", "[]", now, null);
            assertThat(kinds.requiredPermission(k)).as("a live runtime's wins").isEqualTo("platform:ingestion:ingestion:live");
            String quiet = "quiet-" + unique();
            runtime("[" + kind(quiet, "", "") + "]", "[]", now, null);
            sql("INSERT INTO ing_kind_requirements (kind, required_permission, runtime_id, updated_at) VALUES (?, ?, 'rt-gone', now())",
                    quiet, "platform:ingestion:ingestion:quiet");
            assertThat(kinds.requiredPermission(quiet)).as("a live runtime that declares none does not open a remembered kind")
                    .isEqualTo("platform:ingestion:ingestion:quiet");
        } finally {
            sql("DELETE FROM ing_kind_requirements WHERE kind LIKE 'mix-%' OR kind LIKE 'quiet-%'");
        }
    }

    /// What a live runtime carries ([SourceKinds#carriedKinds]): its declared
    /// built-in kinds (none declared: the baseline), and its extension kinds.
    @Test
    void anyLiveRuntimeCarries() {
        String k = "mix-" + unique();
        runtime("[" + kind(k, "", "") + "]", "[\"sftp\"]", now, null);
        Predicate<String> carries = kinds.anyLiveRuntimeCarries();
        assertThat(carries.test(k)).isTrue();
        assertThat(carries.test("sftp")).isTrue();
        assertThat(carries.test("no-such-kind-" + unique())).isFalse();
        assertThat(carries.test("custom")).isFalse();
        assertThat(carries.test("http")).as("it declared its built-in kinds: sftp only, not the baseline").isFalse();
        String stale = "stale-" + unique();
        runtime("[" + kind(stale, "", "") + "]", null, now.minus(Duration.ofHours(1)), null);
        assertThat(kinds.anyLiveRuntimeCarries().test(stale)).isFalse();
    }

    /// One runtime's report that does not read is skipped; the others still count.
    @Test
    void anUnreadableReportIsSkipped() {
        String k = "mix-" + unique();
        runtime("{\"not\":\"a list\"}", "[]", now, null);
        runtime("[{\"kind\":7}]", "[]", now, null);
        runtime("[" + kind(k, "", "") + "]", "\"not a list\"", now, null);
        String good = "good-" + unique();
        runtime("[" + kind(good, "", "") + "]", "[]", now, null);
        assertThat(live(good)).isNotNull();
        assertThat(live(k)).as("its builtin kinds do not read").isNull();
        assertThat(kinds.anyLiveRuntimeCarries().test(good)).isTrue();
    }

    /// The column read as `encoding/json` reads `[]RuntimeKind`: keys ignoring
    /// case, unknown keys ignored, a missing text field `""`, `null` no kinds.
    @Test
    void theKindsColumnReadsAsGoReadsIt() throws Exception {
        var read = IngestionRuntimeKinds.readKinds(org.jooq.JSONB.jsonb(
                "[{\"KIND\":\"a\",\"Description\":\"d\",\"extra\":1,\"settings\":{\"x\":1}},{\"kind\":\"b\"},null]"));
        assertThat(read).extracting(RuntimeKind::kind).containsExactly("a", "b", "");
        assertThat(read.get(0).description()).isEqualTo("d");
        assertThat(read.get(0).settings().toString()).isEqualTo("{\"x\":1}");
        assertThat(read.get(1).requiredPermission()).isEmpty();
        assertThat(IngestionRuntimeKinds.readKinds(org.jooq.JSONB.jsonb("null"))).isEmpty();
        assertThat(IngestionRuntimeKinds.readBuiltin(null)).isNull();
        assertThat(IngestionRuntimeKinds.readBuiltin(org.jooq.JSONB.jsonb("null"))).isNull();
        assertThat(IngestionRuntimeKinds.readBuiltin(org.jooq.JSONB.jsonb("[]"))).isEmpty();
    }
}
