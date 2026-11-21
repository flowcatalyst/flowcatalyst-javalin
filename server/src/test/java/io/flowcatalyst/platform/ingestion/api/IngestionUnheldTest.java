package io.flowcatalyst.platform.ingestion.api;

import ch.qos.logback.classic.Level;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionMetrics;
import io.flowcatalyst.platform.ingestion.IngestionRuntime;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeRepository.AsOf;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.IngestionUnheld;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Env;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.P;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SFTP;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SQS;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.anchor;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.conforms;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.env;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.json;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.listed;
import static org.assertj.core.api.Assertions.assertThat;

/// The unheld count (`docs/spec/ingestion.md` §15.2): Go
/// `robustness_pg_test.go` `TestUnheld`, `TestUnheldGauge`,
/// `TestCountUnheld_LogsOneLine` and `runtimeapi/robustness_pg_test.go`
/// `TestIngestion_UnheldNotice`, test for test, and each case that is never
/// unheld. Every poll is the harness's, as of a day of its own in the future.
class IngestionUnheldTest {

    private static final Duration LEASE = IngestionRuntime.DEFAULT_LEASE;
    private static RuntimeApiHarness h;
    private static IngestionUnheld unheld;

    @BeforeAll
    static void start() {
        h = new RuntimeApiHarness();
        unheld = new IngestionUnheld(IngestionTestKit.REPO, IngestionTestKit.CONFIGS);
    }

    @AfterAll
    static void stop() {
        h.close();
    }

    @AfterEach
    void forget() {
        h.forget();
    }

    private static String custom(String kind) {
        return "{\"kind\":\"custom\",\"type\":\"" + kind + "\",\"settings\":{}}";
    }

    private static Map<String, Instant> unheldAt(List<String> only, Instant at) {
        return unheld.unheld(only, AsOf.at(at), LEASE);
    }

    private static void updatedAgo(String id, String interval) {
        sql("UPDATE ing_ingestions SET updated_at = now() - interval '" + interval + "' WHERE id = ?", id);
    }

    /// Go `TestUnheld`: a live polled ingestion with no unexpired lease for longer
    /// than a lease and two minutes is unheld, since the end of its last lease (or
    /// its updated_at when never leased). A shared one, a paused one, a held one,
    /// one whose entry is missing and one of a client that is not active never are.
    @Test
    void unheld() {
        Env e = env();
        Instant t0 = Instant.now().plus(Duration.ofDays(12)).truncatedTo(ChronoUnit.SECONDS);
        Ingestion leased = e.save("unheld-leased", SFTP, e.viaAccount(), true);
        Ingestion never = e.save("unheld-never", custom("nobody-" + unique()), e.viaAccount(), true);
        Ingestion shared = e.save("unheld-shared", SQS, e.viaAccount(), true);
        Ingestion paused = e.save("unheld-paused", SFTP, e.viaAccount(), true);
        e.pause(paused.id());
        Ingestion needsSettings = e.save("unheld-entry", "{\"kind\":\"custom\",\"type\":\"nobody-" + unique() + "\",\"config\":\"absent\"}",
                e.viaAccount(), true);
        Env suspended = env();
        Ingestion ofSuspended = suspended.save("unheld-suspended", SFTP, suspended.viaAccount(), true);
        suspended.suspendClient();
        Ingestion draft = e.save("unheld-draft", SFTP, e.viaAccount(), false);
        List<String> only = List.of(leased.id(), never.id(), shared.id(), paused.id(), needsSettings.id(), ofSuspended.id(), draft.id());

        // Leased at t0 (until t0+3m); the other polled one is of a kind nobody carries.
        h.now.set(t0);
        assertThat(listed(h.poll("rt-unheld-" + unique()))).contains(leased.id());
        Instant end = t0.plus(LEASE);
        Duration threshold = IngestionUnheld.after(LEASE);
        assertThat(threshold).isEqualTo(Duration.ofMinutes(5));

        Map<String, Instant> got = unheldAt(only, t0.plusSeconds(60));
        assertThat(got.keySet()).as("only the ids asked for").isSubsetOf(only);
        assertThat(got).as("held").doesNotContainKey(leased.id());
        assertThat(got).as("a shared source has no lease").doesNotContainKey(shared.id());
        assertThat(got).as("a paused one runs nowhere by design").doesNotContainKey(paused.id());
        assertThat(got).as("one whose entry is missing runs nowhere by design").doesNotContainKey(needsSettings.id());
        assertThat(got).as("a suspended client's runs nowhere").doesNotContainKey(ofSuspended.id());
        assertThat(got).as("a draft is not live").doesNotContainKey(draft.id());
        assertThat(got).as("never leased: unheld since its updated_at").containsEntry(never.id(), IngestionTestKit.find(never.id()).updatedAt());

        assertThat(unheldAt(only, end.plus(threshold).minusSeconds(1))).as("not yet: within a lease and two minutes of the lease's end")
                .doesNotContainKey(leased.id());
        assertThat(unheldAt(only, end.plus(threshold))).as("exactly at the threshold: not yet (Go's >)").doesNotContainKey(leased.id());
        assertThat(unheldAt(List.of(leased.id()), end.plus(threshold).plusSeconds(1)).keySet()).containsExactly(leased.id());
        got = unheldAt(only, end.plus(threshold).plusSeconds(1));
        assertThat(got).as("since the end of its last lease").containsEntry(leased.id(), end);
        assertThat(IngestionUnheld.notice(got.get(leased.id()))).isEqualTo("not running: no runtime has held it since " + end);
        assertThat(IngestionUnheld.notice(Instant.parse("2026-10-30T10:00:00.987654Z")))
                .as("RFC 3339 in whole seconds").isEqualTo("not running: no runtime has held it since 2026-10-30T10:00:00Z");

        // A lease that ended before the ingestion was last updated: unheld since the update.
        sql("UPDATE ing_ingestions SET updated_at = ? WHERE id = ?", java.sql.Timestamp.from(end.plusSeconds(30)), leased.id());
        assertThat(unheldAt(only, end.plus(threshold).plusSeconds(31))).containsEntry(leased.id(), end.plusSeconds(30));
        assertThat(unheldAt(only, end.plus(threshold).plusSeconds(29))).doesNotContainKey(leased.id());

        Map<String, Instant> all = unheld.unheld(null, AsOf.at(end.plus(threshold).plusSeconds(31)), LEASE);
        assertThat(all).as("null ids: every live polled ingestion").containsKey(leased.id());
        assertThat(unheld.unheld(List.of(), AsOf.at(end.plus(threshold).plusSeconds(31)), LEASE)).isEmpty();
        assertThat(unheld.unheld(only, AsOf.at(end.plus(threshold).plusSeconds(31)), Duration.ZERO))
                .as("no lease is the default lease").containsKey(leased.id());
        assertThat(unheld.unheld(only, AsOf.at(end.plus(Duration.ofMinutes(10)).plusSeconds(31)), Duration.ofMinutes(10)))
                .as("a longer lease waits longer").doesNotContainKey(leased.id());
    }

    private static double scraped() {
        for (var s : IngestionMetrics.collector().collect()) {
            if (s.getMetadata().getName().equals("fc_ingestion_unheld")) return ((GaugeSnapshot) s).getDataPoints().getFirst().getValue();
        }
        throw new AssertionError("fc_ingestion_unheld is not collected");
    }

    /// Go `TestUnheldGauge`: the gauge counts the unheld ingestions as the read does, by the database's clock.
    @Test
    void theGaugeCountsThem() {
        Env e = env();
        Ingestion i = e.save("gauge", SFTP, e.viaAccount(), true);
        updatedAgo(i.id(), "1 hour");
        int n = unheld.count(LEASE);
        Map<String, Instant> want = unheld.unheld(null, AsOf.database(), LEASE);
        assertThat(want).containsKey(i.id());
        assertThat(n).isEqualTo(want.size());
        assertThat(IngestionMetrics.unheld()).isEqualTo(want.size());
        assertThat(scraped()).as("fc_ingestion_unheld counts the unheld ingestions").isEqualTo(want.size());
        e.pause(i.id());
        unheld.count(LEASE);
        assertThat(IngestionMetrics.unheld()).as("recounted").isEqualTo(want.size() - 1);
    }

    /// Go `TestCountUnheld_LogsOneLine`: the recount also logs one WARN line when
    /// something is unheld, for a log metric filter: count a number, the ids
    /// capped, and nothing at all when nothing is unheld. The other tests'
    /// ingestions are paused first, as Go's runs on a database of its own.
    @Test
    void theCountLogsOneLine() {
        sql("UPDATE ing_ingestions SET active = false");
        var events = IngestionRuntimeSecretsApiTest.logs(() -> unheld.count(LEASE));
        assertThat(lines(events)).as("nothing unheld: nothing logged").isEmpty();
        assertThat(IngestionMetrics.unheld()).isZero();

        Env e = env();
        Ingestion i = e.save("unheld-log", SFTP, e.viaAccount(), true);
        updatedAgo(i.id(), "1 hour");
        var got = lines(IngestionRuntimeSecretsApiTest.logs(() -> unheld.count(LEASE)));
        assertThat(got).hasSize(1);
        assertThat(got.getFirst().getLevel()).isEqualTo(Level.WARN);
        Map<String, Object> kv = IngestionRuntimeSecretsApiTest.kv(got.getFirst());
        assertThat(kv).containsEntry("count", 1).containsEntry("ids", List.of(i.id())).containsEntry("more", 0);

        List<String> ids = new ArrayList<>(List.of(i.id()));
        for (int n = 0; n < IngestionUnheld.LOG_IDS + 2; n++) {
            Ingestion extra = e.save("unheld-log-" + n, SFTP, e.viaAccount(), true);
            updatedAgo(extra.id(), "1 hour");
            ids.add(extra.id());
        }
        got = lines(IngestionRuntimeSecretsApiTest.logs(() -> unheld.count(LEASE)));
        assertThat(got).hasSize(1);
        kv = IngestionRuntimeSecretsApiTest.kv(got.getFirst());
        assertThat(kv).containsEntry("count", IngestionUnheld.LOG_IDS + 3).containsEntry("more", 3);
        ids.sort(IngestionRuntime::compareCodePoints);
        assertThat(kv.get("ids")).as("the first ids, sorted").isEqualTo(ids.subList(0, IngestionUnheld.LOG_IDS));
        assertThat(IngestionMetrics.unheld()).isEqualTo(IngestionUnheld.LOG_IDS + 3);
    }

    private static List<ch.qos.logback.classic.spi.ILoggingEvent> lines(List<ch.qos.logback.classic.spi.ILoggingEvent> events) {
        return events.stream().filter(ev -> ev.getFormattedMessage().equals("ingestions unheld")).toList();
    }

    /// Go `TestIngestion_UnheldNotice`: a running polled ingestion that no runtime
    /// has held for a lease and two minutes reads as not running, while a runtime
    /// carries its kind; "no runtime carries this kind" comes first; a held one,
    /// a paused one and a shared one have no notice.
    @Test
    void theRuntimeNotice() {
        Env e = env();
        Ingestion i = e.save("unheld", SFTP, e.viaAccount(), true);
        updatedAgo(i.id(), "10 minutes");
        Ingestion nobody = e.save("unheld-nobody", custom("nobody-" + unique()), e.viaAccount(), true);
        updatedAgo(nobody.id(), "10 minutes");
        Ingestion shared = e.save("unheld-shared", SQS, e.viaAccount(), true);
        updatedAgo(shared.id(), "10 minutes");
        String carrier = "rt-carrier-" + unique();
        sql("INSERT INTO ing_runtimes (runtime_id, contract_version, first_seen_at, last_seen_at) VALUES (?, 2, now(), now())", carrier);
        var who = anchor(P + "view");

        var r = h.send("GET", "/api/ingestions/" + i.id(), null, who);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        conforms(json(r), "IngestionResponse");
        String notice = json(r).get("runtimeNotice").asString();
        assertThat(notice).startsWith("not running: no runtime has held it since ");
        assertThat(Instant.parse(notice.substring("not running: no runtime has held it since ".length())))
                .isEqualTo(IngestionTestKit.find(i.id()).updatedAt().truncatedTo(ChronoUnit.SECONDS));
        assertThat(json(h.send("GET", "/api/ingestions/" + nobody.id(), null, who)).get("runtimeNotice").asString())
                .as("no carrier: that notice first").isEqualTo("no runtime carries this kind");
        assertThat(json(h.send("GET", "/api/ingestions/" + shared.id(), null, who)).has("runtimeNotice")).as("a shared one").isFalse();

        var list = h.send("GET", "/api/ingestions?applicationCode=" + e.app().code(), null, who);
        assertThat(list.statusCode()).as(list.body()).isEqualTo(200);
        Map<String, JsonNode> rows = new java.util.HashMap<>();
        json(list).get("ingestions").forEach(x -> rows.put(x.get("id").asString(), x));
        assertThat(rows.get(i.id()).get("runtimeNotice").asString()).startsWith("not running: no runtime has held it since ");
        assertThat(rows.get(nobody.id()).get("runtimeNotice").asString()).isEqualTo("no runtime carries this kind");
        assertThat(rows.get(shared.id()).has("runtimeNotice")).isFalse();

        // Held: no notice. Paused: none either.
        h.poll(carrier);
        assertThat(json(h.send("GET", "/api/ingestions/" + i.id(), null, who)).has("runtimeNotice")).as("held").isFalse();
        sql("DELETE FROM ing_leases WHERE ingestion_id = ?", i.id());
        e.pause(i.id());
        assertThat(json(h.send("GET", "/api/ingestions/" + i.id(), null, who)).has("runtimeNotice")).as("paused").isFalse();
    }
}
