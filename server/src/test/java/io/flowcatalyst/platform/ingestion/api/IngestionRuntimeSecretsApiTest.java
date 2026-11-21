package io.flowcatalyst.platform.ingestion.api;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionMetrics;
import io.flowcatalyst.platform.ingestion.IngestionMetrics.SecretFetchOutcome;
import io.flowcatalyst.platform.ingestion.IngestionRuntimeSettings;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Env;
import io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.Who;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.secretref.FakeSecretStores;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceConfig;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkClientException;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.P;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SFTP;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.SQS;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.anchor;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.conforms;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.env;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.error;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.json;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.listed;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.runtime;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.secretPath;
import static io.flowcatalyst.platform.ingestion.api.RuntimeApiHarness.service;
import static org.assertj.core.api.Assertions.assertThat;

/// The runtime's secret call over HTTP (`docs/spec/ingestion.md` §13.3): Go
/// `runtimeapi/jobs_pg_test.go` `TestSecrets_*`, `secrets_ref_pg_test.go`,
/// `hardening_pg_test.go` `TestJobs_InactiveClientIsRefused`'s secret half and
/// `config_pg_test.go` `TestConfig_SecretsCallAllowsOnlyNamesOfTheEffectiveLiveSource`,
/// test for test. Beyond Go: every refusal in one table with its code, audit
/// row, WARN line and counter; the stale cache serving a value while the store
/// is down and refusing past it; what any runtime account can fetch; and no
/// value in any answer, log line, audit row, fetch row or event.
class IngestionRuntimeSecretsApiTest {

    private static final String VALUE = "s3cr3t-pw-Zq7-never-shown";
    private static final FakeSecretStores AWS = new FakeSecretStores();
    private static final FakeSecretStores.MutableClock CLOCK = new FakeSecretStores.MutableClock(Instant.parse("2030-01-01T00:00:00Z"));
    private static final SecretReferences REFS = new SecretReferences(SecretReferenceConfig.allowing("aws-sm://prod/{app}/{client}/"),
            AWS, CLOCK);
    private static RuntimeApiHarness h;

    @BeforeAll
    static void start() {
        h = new RuntimeApiHarness(PayloadService.none(), IngestionRuntimeSettings.defaults(), REFS);
    }

    @AfterAll
    static void stop() {
        h.close();
    }

    @AfterEach
    void forget() {
        h.forget();
        AWS.failure.set(null);
        AWS.secrets.clear();
    }

    private static HttpResponse<String> fetch(String id, String name, String runtime) {
        return fetch(id, name, runtime, runtime());
    }

    private static HttpResponse<String> fetch(String id, String name, String runtime, Who who) {
        var r = h.send("GET", secretPath(id, name, runtime), null, who);
        if (r.statusCode() == 200) conforms(json(r), "SecretValue");
        return r;
    }

    private static void secret(Env e, String name, String value) {
        IngestionTestKit.secret(e.app().code(), e.client().id(), name, value);
    }

    private static long refusals(String ingestionId, String reason) {
        return count("SELECT count(*) FROM aud_logs WHERE entity_type = 'Ingestion' AND entity_id = ? AND operation = 'SECRET_FETCH_REFUSED' "
                + "AND principal_id = ? AND operation_json->>'reason' = ? AND operation_json->>'runtimeId' IS NOT NULL", ingestionId,
                runtime().id(), reason);
    }

    /// The log events written while `work` runs, every logger at TRACE.
    static List<ILoggingEvent> logs(Runnable work) {
        var root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        var fc = (Logger) LoggerFactory.getLogger("io.flowcatalyst");
        Level rootLevel = root.getLevel();
        Level fcLevel = fc.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        root.addAppender(appender);
        root.setLevel(Level.TRACE);
        fc.setLevel(Level.TRACE);
        try {
            work.run();
        } finally {
            root.detachAppender(appender);
            root.setLevel(rootLevel);
            fc.setLevel(fcLevel);
        }
        return new ArrayList<>(appender.list);
    }

    /// The security lines among `events`.
    static List<ILoggingEvent> securityLines(List<ILoggingEvent> events) {
        return events.stream().filter(ev -> ev.getFormattedMessage().equals(RuntimeSecrets.SECRET_FETCH_EVENT)).toList();
    }

    static Map<String, Object> kv(ILoggingEvent ev) {
        var out = new java.util.HashMap<String, Object>();
        if (ev.getKeyValuePairs() != null) ev.getKeyValuePairs().forEach(p -> out.put(p.key, p.value));
        return out;
    }

    /// No log event, or anything it carries, holds `value`.
    static void noLogHolds(List<ILoggingEvent> events, String value) {
        for (var ev : events) {
            assertThat(ev.getFormattedMessage()).doesNotContain(value);
            if (ev.getKeyValuePairs() != null) ev.getKeyValuePairs().forEach(p -> assertThat(String.valueOf(p.value)).doesNotContain(value));
            ev.getMDCPropertyMap().values().forEach(v -> assertThat(v).doesNotContain(value));
            for (IThrowableProxy t = ev.getThrowableProxy(); t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain(value);
            }
        }
    }

    /// No row the platform wrote of a fetch holds `value`: audit rows, fetch rows, events.
    static void noRowHolds(String value) {
        assertThat(count("SELECT count(*) FROM aud_logs WHERE operation_json::text LIKE ?", "%" + value + "%")).isZero();
        assertThat(count("SELECT count(*) FROM ing_secret_fetches WHERE secret_name LIKE ? OR runtime_id LIKE ?",
                "%" + value + "%", "%" + value + "%")).isZero();
        assertThat(count("SELECT count(*) FROM msg_events WHERE data::text LIKE ?", "%" + value + "%")).isZero();
    }

    // ── jobs_pg_test.go TestSecrets_* ──────────────────────────────────────

    /// A runtime reads the secrets its ingestion's live definition binds, at the
    /// ingestion's client; the answer is not cached. The fetch is security
    /// telemetry, not a config reveal: no `aud_logs` row, one INFO line naming the
    /// ingestion, the application, the client, the secret, the runtime, the
    /// principal and the version (never the value), the counter's success
    /// series, and the last-fetched row, which the ingestion's API shows. (Go's
    /// prune of the row with its runtime is slice 7's.)
    @Test
    void fetchIsSecurityTelemetryNotAnAuditRow() {
        Env e = env();
        Ingestion i = e.save("secrets", SFTP, e.viaAccount(), true);
        secret(e, "sftp-password", VALUE);
        String holder = "rt-" + unique();
        assertThat(listed(h.poll(holder))).contains(i.id());
        long audits = count("SELECT count(*) FROM aud_logs WHERE principal_id = ?", runtime().id());
        long successes = IngestionMetrics.secretFetches(SecretFetchOutcome.SUCCESS);

        List<HttpResponse<String>> answers = new ArrayList<>();
        var events = logs(() -> {
            answers.add(fetch(i.id(), "sftp-password", holder));
            answers.add(fetch(i.id(), "sftp-password", holder));
        });
        var r = answers.getFirst();
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(json(r).get("value").asString()).isEqualTo(VALUE);
        assertThat(json(r).get("updatedAt").asString()).isNotEmpty();
        assertThat(answers.get(1).statusCode()).isEqualTo(200);

        assertThat(count("SELECT count(*) FROM aud_logs WHERE principal_id = ?", runtime().id())).as("no audit row per fetch").isEqualTo(audits);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE operation = 'SECRET_REVEALED' AND entity_id = ?", i.id())).isZero();
        assertThat(IngestionMetrics.secretFetches(SecretFetchOutcome.SUCCESS)).isEqualTo(successes + 2);
        assertThat(scraped("success")).as("the scraped series is the count").isEqualTo(successes + 2);

        var lines = securityLines(events);
        assertThat(lines).hasSize(2);
        var line = lines.getFirst();
        assertThat(line.getLevel()).isEqualTo(Level.INFO);
        var f = kv(line);
        assertThat(f).containsEntry("event", RuntimeSecrets.SECRET_FETCH_EVENT).containsEntry("outcome", "success")
                .containsEntry("ingestionId", i.id()).containsEntry("applicationCode", e.app().code())
                .containsEntry("clientId", e.client().id()).containsEntry("secretName", "sftp-password")
                .containsEntry("runtimeId", holder).containsEntry("principalId", runtime().id()).containsEntry("version", 1);
        noLogHolds(events, VALUE);

        assertThat(count("SELECT count(*) FROM ing_secret_fetches WHERE ingestion_id = ? AND secret_name = 'sftp-password' AND runtime_id = ? "
                + "AND fetch_count = 2 AND version = 1 AND principal_id = ?", i.id(), holder, runtime().id())).as("upserted, counted").isEqualTo(1);

        var listedSecrets = h.send("GET", "/api/ingestions/" + i.id() + "/secrets", null, anchor(P + "view"));
        assertThat(listedSecrets.statusCode()).as(listedSecrets.body()).isEqualTo(200);
        assertThat(listedSecrets.body()).doesNotContain(VALUE);
        JsonNode s = json(listedSecrets).get("secrets");
        assertThat(s).hasSize(1);
        assertThat(s.get(0).get("name").asString()).isEqualTo("sftp-password");
        assertThat(s.get(0).get("bound").asBoolean()).isTrue();
        assertThat(s.get(0).get("fetches")).hasSize(1);
        assertThat(s.get(0).get("fetches").get(0).get("runtimeId").asString()).isEqualTo(holder);
        assertThat(s.get(0).get("fetches").get(0).get("fetchCount").asInt()).isEqualTo(2);
        noRowHolds(VALUE);

        // The record goes with the runtime: pruned once it is unseen for 7 days (slice 7's retention).
        sql("UPDATE ing_runtimes SET last_seen_at = now() - interval '8 days' WHERE runtime_id = ?", holder);
        var pruned = new io.flowcatalyst.platform.ingestion.IngestionRetention(IngestionTestKit.REPO,
                io.flowcatalyst.platform.ingestion.IngestionRetention.Settings.defaults()).prune(java.time.Instant.now());
        assertThat(pruned.secretFetches()).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_secret_fetches WHERE runtime_id = ?", holder)).isZero();
    }

    /// Only a name the live definition references is read; the platform config
    /// is otherwise out of the runtime's reach, and there is no global fallback.
    @Test
    void unreferencedAndUnsetNamesAreNotFound() {
        Env e = env();
        Ingestion i = e.save("secrets", SFTP, e.viaAccount(), true);
        secret(e, "other-secret", "not-yours");
        IngestionTestKit.secret(e.app().code(), null, "sftp-password", "global-only");
        String holder = "rt-" + unique();
        h.poll(holder);
        var r = fetch(i.id(), "other-secret", holder);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(404);
        assertThat(error(r)).isEqualTo("SECRET_NOT_FOUND");
        assertThat(json(r).get("message").asString()).isEqualTo("the ingestion's live definition binds no secret other-secret");
        assertThat(r.body()).doesNotContain("not-yours");
        r = fetch(i.id(), "sftp-password", holder);
        assertThat(r.statusCode()).as("named, but set only globally: %s", r.body()).isEqualTo(404);
        assertThat(json(r).get("message").asString()).isEqualTo("the secret sftp-password has no value at the ingestion's client");
        assertThat(r.body()).doesNotContain("global-only");
        assertThat(count("SELECT count(*) FROM aud_logs WHERE operation = 'SECRET_REVEALED' AND entity_id = ?", i.id())).isZero();
        assertThat(fetch("ing_nothing0000", "sftp-password", holder).statusCode()).isEqualTo(404);
    }

    /// The runtime must carry the kind and, for a polled source, hold the lease;
    /// the ingestion must be live.
    @Test
    void runtimeMustCarryTheKindAndHoldTheLease() {
        Env e = env();
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        Ingestion shared = e.save("shared", "{\"kind\":\"rabbitmq\",\"uri\":\"amqps://mq.example.com\",\"queue\":\"orders\",\"username\":\"feed\","
                + "\"password\":{\"name\":\"mq-password\"}}", e.viaAccount(), true);
        secret(e, "sftp-password", VALUE);
        secret(e, "mq-password", "mq-pw");
        String holder = "rt-h-" + unique(), other = "rt-o-" + unique(), limited = "rt-l-" + unique();
        assertThat(listed(h.poll(holder))).contains(polled.id(), shared.id());
        h.poll(other);
        h.poll(limited, "{\"kind\":\"http\"}");

        assertThat(fetch(polled.id(), "sftp-password", holder).statusCode()).isEqualTo(200);
        var r = fetch(polled.id(), "sftp-password", other);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("LEASE_NOT_HELD");
        r = fetch(shared.id(), "mq-password", limited);
        assertThat(r.statusCode()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("RUNTIME_KIND_NOT_CARRIED");
        assertThat(error(fetch(shared.id(), "mq-password", "rt-never-" + unique()))).isEqualTo("RUNTIME_KIND_NOT_CARRIED");
        assertThat(fetch(shared.id(), "mq-password", other).statusCode()).as("a shared source is any carrier's").isEqualTo(200);
        e.pause(shared.id());
        assertThat(error(fetch(shared.id(), "mq-password", other))).isEqualTo("INGESTION_NOT_LIVE");
    }

    /// A refused fetch is audited (`SECRET_FETCH_REFUSED`, on the ingestion, so it
    /// reads in its history), logged at WARN with the reason and counted as
    /// refused. No value is in any of them, and the fetch record is not touched.
    @Test
    void refusalIsAuditedAndLogged() {
        Env e = env();
        Ingestion i = e.save("secrets", SFTP, e.viaAccount(), true);
        secret(e, "sftp-password", VALUE);
        secret(e, "other-secret", "not-yours-Zq7");
        String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
        h.poll(holder);
        h.poll(other);
        long refused = IngestionMetrics.secretFetches(SecretFetchOutcome.REFUSED);
        List<HttpResponse<String>> answers = new ArrayList<>();
        var events = logs(() -> {
            answers.add(fetch(i.id(), "other-secret", holder));
            answers.add(fetch(i.id(), "sftp-password", other));
            e.suspendClient();
            answers.add(fetch(i.id(), "sftp-password", holder));
        });
        assertThat(answers.get(0).statusCode()).isEqualTo(404);
        assertThat(error(answers.get(0))).isEqualTo("SECRET_NOT_FOUND");
        assertThat(refusals(i.id(), "SECRET_NOT_FOUND")).as("a name the live definition does not bind").isEqualTo(1);
        assertThat(error(answers.get(1))).isEqualTo("LEASE_NOT_HELD");
        assertThat(refusals(i.id(), "LEASE_NOT_HELD")).as("no lease where one is needed").isEqualTo(1);
        assertThat(error(answers.get(2))).isEqualTo("CLIENT_NOT_ACTIVE");
        assertThat(refusals(i.id(), "CLIENT_NOT_ACTIVE")).as("an inactive client").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'SECRET_FETCH_REFUSED' AND client_id = ? "
                + "AND application_id = ?", i.id(), e.client().id(), e.app().id())).as("the ingestion's client and application").isEqualTo(3);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'SECRET_FETCH_REFUSED' "
                + "AND operation_json->>'applicationCode' = ?", i.id(), e.app().code()))
                .as("the application's code once it was read: after the lease and client checks, as in Go").isEqualTo(1);

        assertThat(IngestionMetrics.secretFetches(SecretFetchOutcome.REFUSED)).isEqualTo(refused + 3);
        var lines = securityLines(events);
        assertThat(lines).hasSize(3);
        for (var l : lines) {
            assertThat(l.getLevel()).isEqualTo(Level.WARN);
            assertThat(kv(l)).containsEntry("outcome", "refused").containsEntry("ingestionId", i.id());
            assertThat(kv(l).get("reason")).isNotNull();
        }
        noLogHolds(events, VALUE);
        noLogHolds(events, "not-yours-Zq7");
        assertThat(count("SELECT count(*) FROM ing_secret_fetches WHERE ingestion_id = ?", i.id())).as("a refusal is no fetch").isZero();

        var history = h.send("GET", "/api/ingestions/" + i.id() + "/history", null, anchor(P + "view"));
        assertThat(history.statusCode()).as(history.body()).isEqualTo(200);
        assertThat(history.body()).contains("SECRET_FETCH_REFUSED");
    }

    /// Reach and the runtime permission apply to secrets as to everything else:
    /// platform config's reveal grants do not open this route. A refusal of a
    /// caller that is not a runtime is audited too.
    @Test
    void permissionAndReach() {
        Env e = env();
        Ingestion i = e.save("secrets", SFTP, e.viaAccount(), true);
        secret(e, "sftp-password", VALUE);
        String holder = "rt-" + unique();
        h.poll(holder);
        var r = fetch(i.id(), "sftp-password", holder, service(P + "view", "platform:admin:config:reveal",
                "platform:application-service:config:reveal"));
        assertThat(r.statusCode()).as("the reveal grants of platform config do not open this route").isEqualTo(403);
        assertThat(error(fetch(i.id(), "sftp-password", holder, runtime().atClient(e.client().id())))).isEqualTo("INGESTION_RUNTIME_ANCHOR_REQUIRED");
        assertThat(error(fetch(i.id(), "sftp-password", holder, runtime().boundTo(e.app().id())))).isEqualTo("INGESTION_RUNTIME_APPLICATION_BOUND");
        assertThat(fetch(i.id(), "sftp-password", holder).statusCode()).as("the runtime role is platform-wide").isEqualTo(200);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'SECRET_FETCH_REFUSED' AND operation_json->>'reason' "
                + "IN ('PERMISSION_REQUIRED', 'INGESTION_RUNTIME_ANCHOR_REQUIRED', 'INGESTION_RUNTIME_APPLICATION_BOUND')", i.id())).isEqualTo(3);
    }

    // ── secrets_ref_pg_test.go ─────────────────────────────────────────────

    /// A secret that is a reference is resolved for the ingestion's application
    /// and client when the runtime fetches it. One that does not resolve is
    /// answered 409 with its reference code or, when the secret store cannot be
    /// reached, 503 `SECRET_REFERENCE_UNAVAILABLE` (retryable; counted as an
    /// error and not audited, as Go does); no value is in a response or a log.
    @Test
    void referenceResolvedAndFailuresMapped() {
        Env e = env();
        Ingestion i = e.save("secretref", SFTP, e.viaAccount(), true);
        String prefix = "aws-sm://prod/" + e.app().code() + "/" + e.client().id() + "/";
        String resolved = "pw-from-aws-do-not-log-Zq7";
        AWS.secrets.put("prod/" + e.app().code() + "/" + e.client().id() + "/sftp", resolved);
        secret(e, "sftp-password", prefix + "sftp");
        String holder = "rt-" + unique();
        h.poll(holder);
        long errors = IngestionMetrics.secretFetches(SecretFetchOutcome.ERROR);
        List<HttpResponse<String>> answers = new ArrayList<>();
        var events = logs(() -> {
            answers.add(fetch(i.id(), "sftp-password", holder));
            secret(e, "sftp-password", prefix + "gone");
            answers.add(fetch(i.id(), "sftp-password", holder));
            secret(e, "sftp-password", prefix + "down");
            AWS.failures.put("prod/" + e.app().code() + "/" + e.client().id() + "/down", SdkClientException.create("connection reset"));
            answers.add(fetch(i.id(), "sftp-password", holder));
            // Outside the allow-list for this owner: another application's path.
            secret(e, "sftp-password", "aws-sm://prod/other-app/" + e.client().id() + "/sftp");
            answers.add(fetch(i.id(), "sftp-password", holder));
        });
        assertThat(answers.get(0).statusCode()).as(answers.get(0).body()).isEqualTo(200);
        assertThat(json(answers.get(0)).get("value").asString()).isEqualTo(resolved);

        assertThat(answers.get(1).statusCode()).as("not found in AWS: a refusal").isEqualTo(409);
        assertThat(error(answers.get(1))).isEqualTo("SECRET_REFERENCE_NOT_FOUND");
        assertThat(refusals(i.id(), "SECRET_REFERENCE_NOT_FOUND")).isEqualTo(1);

        assertThat(answers.get(2).statusCode()).as("the store cannot be reached: 503, retryable").isEqualTo(503);
        assertThat(error(answers.get(2))).isEqualTo("SECRET_REFERENCE_UNAVAILABLE");
        assertThat(refusals(i.id(), "SECRET_REFERENCE_UNAVAILABLE")).as("an error, not a refusal: not audited").isZero();
        assertThat(IngestionMetrics.secretFetches(SecretFetchOutcome.ERROR)).isEqualTo(errors + 1);

        assertThat(answers.get(3).statusCode()).isEqualTo(409);
        assertThat(error(answers.get(3))).isEqualTo("SECRET_REFERENCE_NOT_ALLOWED");
        for (var a : answers.subList(1, 4)) assertThat(a.body()).doesNotContain(resolved);
        noLogHolds(events, resolved);
        noRowHolds(resolved);
    }

    /// While the store is down, a value fetched within the last
    /// `FC_SECRET_REFERENCE_MAX_STALE` (an hour) is still handed out (the
    /// resolver's stale cache); past it the fetch is 503.
    @Test
    void theStaleCacheServesAValueWhileTheStoreIsDownUntilItIsTooOld() {
        Env e = env();
        Ingestion i = e.save("stale", SFTP, e.viaAccount(), true);
        String prefix = "aws-sm://prod/" + e.app().code() + "/" + e.client().id() + "/";
        AWS.secrets.put("prod/" + e.app().code() + "/" + e.client().id() + "/stale", "cached-Zq7");
        secret(e, "sftp-password", prefix + "stale");
        String holder = "rt-" + unique();
        h.poll(holder);
        assertThat(json(fetch(i.id(), "sftp-password", holder)).get("value").asString()).isEqualTo("cached-Zq7");
        AWS.failure.set(SdkClientException.create("connection reset"));
        CLOCK.advance(Duration.ofMinutes(10)); // past the 5-minute TTL
        var r = fetch(i.id(), "sftp-password", holder);
        assertThat(r.statusCode()).as("stale but within an hour: %s", r.body()).isEqualTo(200);
        assertThat(json(r).get("value").asString()).isEqualTo("cached-Zq7");
        CLOCK.advance(Duration.ofHours(1));
        r = fetch(i.id(), "sftp-password", holder);
        assertThat(r.statusCode()).as("too old: %s", r.body()).isEqualTo(503);
        assertThat(error(r)).isEqualTo("SECRET_REFERENCE_UNAVAILABLE");
    }

    // ── config_pg_test.go, hardening_pg_test.go ────────────────────────────

    /// The secret call answers the secrets of the effective live source: a name
    /// the entry's value binds, and no other. While the entry is missing the
    /// ingestion is not listed, and a runtime that asks anyway is refused.
    @Test
    void secretsCallAllowsOnlyNamesOfTheEffectiveLiveSource() {
        Env e = env();
        String key = "vendor-" + unique();
        Ingestion i = e.save("feed", "{\"kind\":\"sqs\",\"config\":\"" + key + "\"}", e.viaAccount(), true);
        secret(e, "vendor-password", "pw-1");
        secret(e, "other-password", "pw-2");
        String rt = "rt-" + unique();
        h.poll(rt);
        var r = fetch(i.id(), "vendor-password", rt);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_CONFIG_NOT_READY");

        IngestionTestKit.entry(e.app().code(), e.client().id(), key, sqsEntry("vendor-password"));
        assertThat(listed(h.poll(rt))).contains(i.id());
        r = fetch(i.id(), "vendor-password", rt);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("value").asString()).isEqualTo("pw-1");
        r = fetch(i.id(), "other-password", rt);
        assertThat(r.statusCode()).as("a secret the effective source does not name").isEqualTo(404);
        assertThat(error(r)).isEqualTo("SECRET_NOT_FOUND");

        // The value changes which secret is bound; the old name stops answering.
        IngestionTestKit.entry(e.app().code(), e.client().id(), key, sqsEntry("other-password"));
        assertThat(fetch(i.id(), "vendor-password", rt).statusCode()).isEqualTo(404);
        assertThat(json(fetch(i.id(), "other-password", rt)).get("value").asString()).isEqualTo("pw-2");
    }

    private static String sqsEntry(String secret) {
        return "{\"region\":\"eu-west-1\",\"queue\":\"orders\",\"credential\":{\"accessKeyId\":\"AKIAEXAMPLE\","
                + "\"secretAccessKey\":{\"name\":\"" + secret + "\"}}}";
    }

    /// A suspended client's ingestions reveal no secrets, even to the runtime
    /// holding the lease.
    @Test
    void inactiveClientRevealsNoSecret() {
        Env e = env();
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        secret(e, "sftp-password", VALUE);
        String rt = "rt-" + unique();
        assertThat(listed(h.poll(rt))).contains(polled.id());
        e.suspendClient();
        var r = fetch(polled.id(), "sftp-password", rt);
        assertThat(r.statusCode()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("CLIENT_NOT_ACTIVE");
    }

    // ── beyond Go: every refusal ───────────────────────────────────────────

    /// Every way a fetch is refused, each with its status and code, an audit row
    /// naming the reason and no value in the answer: no lease, an expired lease,
    /// another runtime's lease, a paused, a deleted and a draft-only ingestion, a
    /// name the effective source does not use, a name only another
    /// application's or another client's ingestion binds (and whose value is set
    /// only there), a secret that is not set, a `PLAIN` value under the name.
    @Test
    void everyRefusal() {
        Env e = env();
        h.now.set(Instant.now().truncatedTo(ChronoUnit.MICROS));
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        Ingestion paused = e.save("paused", SFTP.replace("sftp-password", "paused-pw"), e.viaAccount(), true);
        Ingestion deleted = e.save("deleted", SFTP.replace("sftp-password", "deleted-pw"), e.viaAccount(), true);
        Ingestion draft = e.save("draft", SFTP.replace("sftp-password", "draft-pw"), e.viaAccount(), false);
        Ingestion plain = e.save("plain", SQS.replace("}", ",\"credential\":{\"accessKeyId\":\"AKIA\",\"secretAccessKey\":{\"name\":\"plain-pw\"}}}"),
                e.viaAccount(), true);
        Ingestion unset = e.save("unset", SQS.replace("}", ",\"credential\":{\"accessKeyId\":\"AKIA\",\"secretAccessKey\":{\"name\":\"unset-pw\"}}}"),
                e.viaAccount(), true);
        secret(e, "sftp-password", VALUE);
        secret(e, "paused-pw", VALUE);
        secret(e, "deleted-pw", VALUE);
        secret(e, "draft-pw", VALUE);
        var plainAt = io.flowcatalyst.platform.platformconfig.ConfigCoordinate.of(e.app().code(),
                io.flowcatalyst.platform.ingestion.SecretSlots.SECRETS_SECTION, "plain-pw", e.client().id());
        IngestionTestKit.tx(t -> IngestionTestKit.PLATFORM_CONFIGS.persist(
                io.flowcatalyst.platform.platformconfig.PlatformConfig.create(plainAt, VALUE), t));
        Ingestion scoped = e.save("scoped", SFTP.replace("sftp-password", "elsewhere-pw"), e.viaAccount(), true);
        // Another application's ingestion at this client, and this application's at another client,
        // bind "elsewhere-pw", whose value is set only for them.
        Env otherApp = new Env(IngestionTestKit.integration("ing5b-o"), e.client(), e.pool(), e.account(), e.connection());
        IngestionTestKit.secret(otherApp.app().code(), e.client().id(), "elsewhere-pw", VALUE);
        var otherClient = IngestionTestKit.client("Other");
        IngestionTestKit.secret(e.app().code(), otherClient.id(), "elsewhere-pw", VALUE);

        String holder = "rt-h-" + unique(), other = "rt-o-" + unique();
        assertThat(listed(h.poll(holder))).contains(polled.id(), paused.id(), deleted.id(), plain.id(), unset.id(), scoped.id());
        h.poll(other);
        e.pause(paused.id());
        IngestionTestKit.sql("DELETE FROM ing_ingestions WHERE id = ?", deleted.id());

        record Case(String name, String id, String secret, String runtime, int status, String code) {
        }
        List<Case> cases = new ArrayList<>(List.of(
                new Case("never polled", polled.id(), "sftp-password", "rt-never-" + unique(), 409, "RUNTIME_KIND_NOT_CARRIED"),
                new Case("another runtime's lease", polled.id(), "sftp-password", other, 409, "LEASE_NOT_HELD"),
                new Case("paused", paused.id(), "paused-pw", holder, 409, "INGESTION_NOT_LIVE"),
                new Case("deleted", deleted.id(), "deleted-pw", holder, 404, "INGESTION_NOT_FOUND"),
                new Case("draft only", draft.id(), "draft-pw", holder, 409, "INGESTION_NOT_LIVE"),
                new Case("a name the source does not use", polled.id(), "paused-pw", holder, 404, "SECRET_NOT_FOUND"),
                new Case("a name only others bind", polled.id(), "elsewhere-pw", holder, 404, "SECRET_NOT_FOUND"),
                new Case("set only for another application or client", scoped.id(), "elsewhere-pw", holder, 404, "SECRET_NOT_FOUND"),
                new Case("not set", unset.id(), "unset-pw", holder, 404, "SECRET_NOT_FOUND"),
                new Case("a PLAIN value", plain.id(), "plain-pw", holder, 400, "NOT_A_SECRET")));
        for (Case c : cases) {
            var r = fetch(c.id(), c.secret(), c.runtime());
            assertThat(r.statusCode()).as("%s: %s", c.name(), r.body()).isEqualTo(c.status());
            assertThat(error(r)).as(c.name()).isEqualTo(c.code());
            assertThat(r.body()).as(c.name()).doesNotContain(VALUE);
            assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'SECRET_FETCH_REFUSED' "
                    + "AND operation_json->>'reason' = ? AND operation_json->>'secretName' = ?", c.id(), c.code(), c.secret()))
                    .as("%s is audited", c.name()).isGreaterThanOrEqualTo(1);
        }
        // An expired lease: the holder's own, once it has run out unrenewed.
        h.now.set(h.now.get().plus(Duration.ofMinutes(4)));
        var r = fetch(polled.id(), "sftp-password", holder);
        assertThat(error(r)).as("an expired lease").isEqualTo("LEASE_NOT_HELD");
        assertThat(count("SELECT count(*) FROM ing_secret_fetches WHERE ingestion_id IN (?, ?, ?, ?, ?, ?)", polled.id(), paused.id(),
                deleted.id(), draft.id(), plain.id(), unset.id())).as("no refusal is a fetch").isZero();
        noRowHolds(VALUE);
    }

    /// What any runtime account can fetch: the routes trust the `runtimeId` a
    /// request names (Go's design), so a runtime account that names the holder's
    /// id is given the holder's polled secrets, and any runtime id that polled
    /// with the kind is given a shared source's. Recorded for the owner.
    @Test
    void aRuntimeAccountActsAsWhateverRuntimeIdItNames() {
        Env e = env();
        Ingestion polled = e.save("polled", SFTP, e.viaAccount(), true);
        secret(e, "sftp-password", VALUE);
        String holder = "rt-h-" + unique();
        assertThat(listed(h.poll(holder))).contains(polled.id());
        Who another = new Who("prn_another000001", "SERVICE", "ANCHOR", List.of(), true, List.of(), List.of(RuntimeApiHarness.RUNTIME));
        var r = fetch(polled.id(), "sftp-password", holder, another);
        assertThat(r.statusCode()).as("another runtime account naming the holder's id").isEqualTo(200);
        assertThat(count("SELECT count(*) FROM ing_secret_fetches WHERE ingestion_id = ? AND principal_id = ?", polled.id(), another.id()))
                .as("the fetch row names the account that made it").isEqualTo(1);
    }

    /// `fc_ingestion_secret_fetch_total{outcome}` as the registry scrapes it.
    private static double scraped(String outcome) {
        for (var snap : IngestionMetrics.collector().collect()) {
            for (var dp : ((io.prometheus.metrics.model.snapshots.CounterSnapshot) snap).getDataPoints()) {
                if (outcome.equals(dp.getLabels().get("outcome"))) return dp.getValue();
            }
        }
        throw new AssertionError("no series for " + outcome);
    }
}
