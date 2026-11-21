package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.client.ClientIdentifier;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.shared.CorruptRowException;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.testpg.TestPg;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.sourceCase;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.sqsDef;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [IngestionRepository] against the embedded Postgres (`docs/spec/ingestion.md`
/// §5.3; Go `repository_pg_test.go`, its repository half). Each test makes its
/// own integration application and client, so tests share the database
/// without seeing each other's rows.
class IngestionRepositoryTest {

    private static final DataSource DS = TestPg.dataSource();
    private static final IngestionRepository REPO = new IngestionRepository(DS);
    private static final UnitOfWork UOW = new UnitOfWork(DS, new PlatformSink(Json.MAPPER));
    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime());
    private static final Instant NOW = Instant.parse("2026-11-21T09:00:00Z");

    private static String unique() {
        return Long.toString(SEQ.incrementAndGet(), 36).toLowerCase(Locale.ROOT);
    }

    private record Env(Application app, Client client) {
        Ingestion create(String code, Definition def, boolean live) {
            return Ingestion.create(app.id(), client.id(), code, def, live, null, null, NOW);
        }
    }

    private static Client client(String name) {
        Client c = Client.create(name, ClientIdentifier.parse(name.toLowerCase(Locale.ROOT) + "-" + unique()));
        tx(t -> new ClientRepository(DS).persist(c, t));
        return c;
    }

    private static Env env() {
        Application app = Application.create(ApplicationType.INTEGRATION, "ing-" + unique(), "Ingest");
        tx(t -> new ApplicationRepository(DS).persist(app, t));
        return new Env(app, client("Acme"));
    }

    private interface Work {
        void run(io.flowcatalyst.sdk.usecase.jdbc.DbTx tx) throws Exception;
    }

    private static void tx(Work w) {
        UOW.inTransaction(t -> {
            try {
                w.run(t.dbTx());
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return null;
        });
    }

    private static void save(Ingestion i) {
        tx(t -> REPO.persist(i, t));
    }

    private static Ingestion find(String id) {
        return REPO.findById(id).orElseThrow(() -> new AssertionError("ingestion " + id + " not found"));
    }

    private static String conflictCode(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            UseCaseError err = UseCaseException.find(e).orElseThrow(() -> e);
            assertThat(err).isInstanceOf(UseCaseError.Conflict.class);
            return err.code();
        }
        throw new AssertionError("no conflict");
    }

    private static void sql(String statement, Object... args) {
        try (Connection c = DS.getConnection(); PreparedStatement ps = c.prepareStatement(statement)) {
            for (int n = 0; n < args.length; n++) ps.setObject(n + 1, args[n]);
            ps.execute();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static long count(String table, String ingestionId) {
        try (Connection c = DS.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM " + table + " WHERE ingestion_id = ?")) {
            ps.setString(1, ingestionId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void anIngestionRoundTrips() {
        Env e = env();
        Definition def = sourceCase("sftp").definition();
        Ingestion i = e.create("orders-sftp", def, true);
        save(i);

        Ingestion byId = find(i.id());
        assertThat(byId.applicationId()).isEqualTo(e.app().id());
        assertThat(byId.clientId()).isEqualTo(e.client().id());
        assertThat(byId.code()).isEqualTo("orders-sftp");
        assertThat(byId.active()).isTrue();
        assertThat(byId.version()).isEqualTo(1);
        assertThat(byId.latestVersion()).isEqualTo(1);
        assertThat(byId.definition()).as("source, split and target survive the JSONB round trip").isEqualTo(def);
        assertThat(byId.origin()).isEqualTo(new Ingestion.Origin.Read(1, 1));
        assertThat(byId.createdAt()).isEqualTo(NOW);

        assertThat(REPO.findByCode(e.app().id(), e.client().id(), "orders-sftp")).map(Ingestion::id).contains(i.id());
        assertThat(REPO.findByCode(e.app().id(), e.client().id(), "nope")).isEmpty();
        assertThat(REPO.findById("ing_0000000000000")).isEmpty();
        assertThat(REPO.countByApplication(e.app().id())).isEqualTo(1);

        List<IngestionVersion> versions = REPO.listVersions(i.id());
        assertThat(versions).singleElement().satisfies(v -> {
            assertThat(v.number()).isEqualTo(1);
            assertThat(v.definition()).isEqualTo(def);
            assertThat(v.digest()).as("computed by the database").hasSize(64);
        });
    }

    @Test
    void everySourceKindSurvivesTheColumns() {
        Env e = env();
        int n = 0;
        for (var c : IngestionFixtures.SOURCE_CASES) {
            Ingestion i = e.create("kind-" + n++, c.definition(), true);
            save(i);
            assertThat(find(i.id()).definition()).as(c.name()).isEqualTo(c.definition());
            assertThat(REPO.findVersion(i.id(), 1).orElseThrow().definition()).as(c.name()).isEqualTo(c.definition());
        }
    }

    @Test
    void theCodeIsUniquePerApplicationAndClient() {
        Env e = env();
        Definition def = sqsDef("Orders", "orders");
        save(e.create("orders", def, true));
        assertThat(conflictCode(() -> save(e.create("orders", def, true)))).isEqualTo("INGESTION_CODE_EXISTS");

        Env other = env();
        save(Ingestion.create(e.app().id(), other.client().id(), "orders", def, true, null, null, NOW));
        save(Ingestion.create(other.app().id(), e.client().id(), "orders", def, true, null, null, NOW));
    }

    @Test
    void aConcurrentUpdateIsAConflictNotALostUpdate() {
        Env e = env();
        Ingestion i = e.create("orders", sqsDef("Orders", "orders"), true);
        save(i);
        Ingestion first = find(i.id());
        Ingestion second = find(i.id());
        save(first.saveVersion(sqsDef("Orders v2", "orders-2"), true, null, null, NOW).ingestion());

        Ingestion losing = second.saveVersion(sqsDef("Orders other v2", "orders-3"), true, null, null, NOW).ingestion();
        assertThat(conflictCode(() -> save(losing))).isEqualTo("INGESTION_VERSION_CONFLICT");

        Ingestion got = find(i.id());
        assertThat(got.definition().name()).isEqualTo("Orders v2");
        assertThat(got.version()).isEqualTo(2);
        assertThat(REPO.listVersions(i.id())).as("nothing of the losing write is stored").hasSize(2);
    }

    @Test
    void aPauseAfterAConcurrentSaveConflicts() {
        Env e = env();
        Ingestion i = e.create("orders", sqsDef("Orders", "orders"), true);
        save(i);
        Ingestion pauser = find(i.id());
        Ingestion saver = find(i.id());
        save(saver.saveVersion(sqsDef("Orders v2", "orders-2"), false, null, null, NOW).ingestion()); // moves latest_version
        assertThat(conflictCode(() -> save(pauser.pause(NOW)))).isEqualTo("INGESTION_VERSION_CONFLICT");
        assertThat(find(i.id()).active()).isTrue();
    }

    @Test
    void versionsAndTheLivePointer() {
        Env e = env();
        Definition v1def = sqsDef("Orders", "orders");
        Definition v2def = sqsDef("Orders v2", "orders-2");
        Ingestion i = e.create("orders", v1def, true);
        save(i);

        save(find(i.id()).saveVersion(v2def, false, "try the new queue", "prn_0000000000001", NOW).ingestion());
        Ingestion got = find(i.id());
        assertThat(got.version()).as("live did not move").isEqualTo(1);
        assertThat(got.latestVersion()).isEqualTo(2);
        assertThat(got.definition()).isEqualTo(v1def);

        IngestionVersion v2 = REPO.findVersion(i.id(), 2).orElseThrow();
        assertThat(v2.definition()).isEqualTo(v2def);
        assertThat(v2.note()).isEqualTo("try the new queue");
        assertThat(v2.createdBy()).isEqualTo("prn_0000000000001");
        assertThat(REPO.findVersion(i.id(), 3)).isEmpty();

        save(live(got, v2));
        got = find(i.id());
        assertThat(got.version()).isEqualTo(2);
        assertThat(got.definition()).isEqualTo(v2def);

        save(live(got, REPO.findVersion(i.id(), 1).orElseThrow()));
        got = find(i.id());
        assertThat(got.version()).isEqualTo(1);
        assertThat(got.latestVersion()).isEqualTo(2);
        assertThat(got.definition()).isEqualTo(v1def);
        assertThat(REPO.listVersions(i.id())).extracting(IngestionVersion::number).as("newest first").containsExactly(2, 1);
    }

    private static Ingestion live(Ingestion i, IngestionVersion v) {
        return switch (i.makeLive(v, NOW)) {
            case Result.Ok<Ingestion, Ingestion.NotSaved>(Ingestion made) -> made;
            case Result.Err<Ingestion, Ingestion.NotSaved>(Ingestion.NotSaved why) -> throw new AssertionError(why.toString());
        };
    }

    @Test
    void createdNotLiveHasNoLiveVersion() {
        Env e = env();
        Definition def = sqsDef("Orders", "orders");
        Ingestion i = e.create("orders", def, false);
        save(i);
        Ingestion got = find(i.id());
        assertThat(got.version()).isZero();
        assertThat(got.latestVersion()).isEqualTo(1);
        assertThat(got.isLive()).isFalse();
        assertThat(got.definition()).isEqualTo(def);
        save(live(got, REPO.findVersion(i.id(), 1).orElseThrow()));
        assertThat(find(i.id()).isLive()).isTrue();
    }

    @Test
    void deleteTakesTheVersionsStateAndRuntimeRowsWithIt() {
        Env e = env();
        Ingestion keep = e.create("keep", sqsDef("Keep", "keep"), true);
        Ingestion i = e.create("orders", sqsDef("Orders", "orders"), true);
        save(keep);
        save(i);
        for (Ingestion x : List.of(i, keep)) {
            sql("INSERT INTO ing_state (ingestion_id, key, value, updated_at) VALUES (?, 'watermark', '5', now())", x.id());
            sql("INSERT INTO ing_leases (ingestion_id, runtime_id, acquired_at, expires_at) VALUES (?, 'rt-1', now(), now())", x.id());
            sql("INSERT INTO ing_route_states (ingestion_id, runtime_id, version, status, updated_at) VALUES (?, 'rt-1', 1, 'STARTED', now())", x.id());
            sql("INSERT INTO ing_secret_fetches (ingestion_id, secret_name, runtime_id, version, last_fetched_at) VALUES (?, 's', 'rt-1', 1, now())", x.id());
            sql("INSERT INTO ing_trace_windows (ingestion_id, window_id, window_secs, sample_every_secs, hard_stop, enabled_at, updated_at) VALUES (?, 'w', 60, 1, now(), now(), now())", x.id());
            sql("INSERT INTO ing_trace_log (id, ingestion_id, version, window_id, capture_id, runtime_id, kind, level, message, at, created_at) VALUES (?, ?, 1, 'w', 'c', 'rt-1', 'k', 'INFO', 'm', now(), now())",
                    "itl" + unique() + x.id(), x.id());
            sql("INSERT INTO ing_failures (id, ingestion_id, kind, message, occurred_at, created_at) VALUES (?, ?, 'k', 'm', now(), now())",
                    "ifl_" + unique(), x.id());
        }
        tx(t -> REPO.delete(i, t));

        assertThat(REPO.findById(i.id())).isEmpty();
        assertThat(REPO.listVersions(i.id())).isEmpty();
        for (String table : List.of("ing_state", "ing_leases", "ing_route_states", "ing_secret_fetches", "ing_trace_windows", "ing_trace_log")) {
            assertThat(count(table, i.id())).as(table + " of the deleted ingestion").isZero();
            assertThat(count(table, keep.id())).as(table + " of another ingestion").isEqualTo(1);
        }
        assertThat(count("ing_failures", i.id())).as("failures are left for retention").isEqualTo(1);
        assertThat(REPO.findById(keep.id())).isPresent();
    }

    @Test
    void aCorruptDefinitionFailsTheReadLoudly() {
        Env e = env();
        Ingestion i = e.create("orders", sqsDef("Orders", "orders"), true);
        save(i);
        sql("UPDATE ing_ingestions SET source = '{\"kind\":\"ftp\"}' WHERE id = ?", i.id());
        assertThatThrownBy(() -> REPO.findById(i.id())).isInstanceOf(CorruptRowException.class)
                .hasMessageContaining(i.id()).hasMessageContaining("source kind \"ftp\" is not known");

        Ingestion j = e.create("orders-2", sqsDef("Orders", "orders"), true);
        save(j);
        sql("UPDATE ing_versions SET definition = '{\"name\":\"x\",\"bogus\":1}' WHERE ingestion_id = ?", j.id());
        assertThatThrownBy(() -> REPO.listVersions(j.id())).isInstanceOf(CorruptRowException.class).hasMessageContaining("unknown field");
        assertThatThrownBy(() -> REPO.findVersion(j.id(), 1)).isInstanceOf(CorruptRowException.class);
    }

    @Test
    void aRowGoWroteReadsBack() {
        // As Go writes the columns: its own field order and number forms. jsonb keeps neither,
        // so this is what any reader sees; a row written with other key orders reads the same.
        Env e = env();
        Ingestion i = e.create("orders", sqsDef("Orders", "orders"), true);
        save(i);
        sql("UPDATE ing_ingestions SET source = ?::jsonb, split = ?::jsonb, target = ?::jsonb WHERE id = ?",
                "{\"queue\":\"q\",\"region\":\"eu-west-1\",\"kind\":\"sqs\",\"credential\":{\"secretAccessKey\":{\"name\":\"aws\"},\"accessKeyId\":\"AKIA1234\"}}",
                "{\"arrayPath\":\"$.items\",\"kind\":\"json\"}",
                "{\"batchSize\":100,\"mode\":\"IMMEDIATE\",\"pool\":\"orders\",\"targetUrl\":\"https://hooks.example.com/o\",\"code\":\"acme:orders:order:received\",\"kind\":\"DISPATCH_JOB\"}",
                i.id());
        Definition d = find(i.id()).definition();
        assertThat(d.source()).isEqualTo(new Source.Sqs("eu-west-1", "q", new Source.AwsCredential("AKIA1234", new SecretRef("aws"))));
        assertThat(d.split()).isEqualTo(new Split.Json("$.items"));
        assertThat(d.target().kind()).isEqualTo("DISPATCH_JOB");
        assertThat(d.validate().errors()).isEmpty();
    }

    @Test
    void aSaveFindsTheVersionThatSaysTheSameByTheDatabasesDigest() {
        Env e = env();
        Definition a = sqsDef("Orders", "orders");
        Definition b = sqsDef("Orders", "orders-b");
        Ingestion i = e.create("orders", a, true);
        save(i);
        save(find(i.id()).saveVersion(b, false, null, null, NOW).ingestion());

        assertThat(REPO.findVersionByDefinition(i.id(), a)).map(IngestionVersion::number).contains(1);
        assertThat(REPO.findVersionByDefinition(i.id(), b)).map(IngestionVersion::number).contains(2);
        // Written in another key order it says the same: the digest is of the jsonb text.
        Definition reordered = parse("{\"target\":" + IngestionFixtures.GOOD_TARGET + ",\"split\":{\"kind\":\"none\"},"
                + "\"source\":{\"queue\":\"orders\",\"region\":\"eu-west-1\",\"kind\":\"sqs\"},\"name\":\"Orders\"}");
        assertThat(REPO.findVersionByDefinition(i.id(), reordered)).map(IngestionVersion::number).contains(1);
        assertThat(REPO.findVersionByDefinition(i.id(), sqsDef("Orders", "other"))).isEmpty();
        assertThat(REPO.findVersionByDefinition(i.id(), sqsDef("Other name", "orders"))).isEmpty();

        // The newest of two versions that say the same is the one found.
        save(find(i.id()).saveVersion(a, false, null, null, NOW).ingestion());
        assertThat(REPO.findVersionByDefinition(i.id(), a)).map(IngestionVersion::number).contains(3);

        // The digest is Go 093's: sha256 of the jsonb text, hex. Go wrote the same text for
        // the same definition (IngestionGoVectorsTest), so its rows and ours share digests.
        String stored = REPO.findVersion(i.id(), 1).orElseThrow().digest();
        try (Connection c = DS.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT encode(sha256(convert_to((?::jsonb)::text, 'UTF8')), 'hex')")) {
            ps.setString(1, a.toJsonText());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertThat(stored).isEqualTo(rs.getString(1));
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    @Test
    void aListPagesByIdWithoutMissingOrRepeating() {
        Env e = env();
        List<String> want = new ArrayList<>();
        for (String code : List.of("a1", "a2", "a3", "a4", "a5")) {
            Ingestion i = e.create(code, sqsDef("Orders " + code, "q-" + code), true);
            save(i);
            want.add(i.id());
        }
        List<String> got = new ArrayList<>();
        String after = null;
        int pages = 0;
        while (true) {
            var page = REPO.list(filter(e, f -> f.after = null).withAfter(after, 2));
            pages++;
            for (var item : page.items()) {
                got.add(item.ingestion().id());
                assertThat(item.applicationCode()).isEqualTo(e.app().code());
                assertThat(item.clientIdentifier()).isEqualTo(e.client().identifier());
            }
            if (page.next() == null) break;
            assertThat(page.items()).as("a page with a next page is full").hasSize(2);
            after = page.next();
        }
        assertThat(pages).isEqualTo(3);
        assertThat(got).containsExactlyElementsOf(want.stream().sorted().toList());
        var exact = REPO.list(filter(e, f -> f.after = null).withAfter(null, 5));
        assertThat(exact.items()).hasSize(5);
        assertThat(exact.next()).as("a page that ends at the last row has no next").isNull();
    }

    /// A mutable builder of a [IngestionRepository.ListFilter] scoped to the env's application.
    private static final class F {
        String applicationCode;
        String clientId;
        String q;
        IngestionRepository.Status status;
        String kind;
        Visibility clients = Visibility.Everything.INSTANCE;
        IngestionRepository.Applications applications = new IngestionRepository.Applications.All();
        String after;
        int limit;

        IngestionRepository.ListFilter build() {
            return new IngestionRepository.ListFilter(applicationCode, clientId, q, status, kind, clients, applications, after, limit);
        }

        IngestionRepository.ListFilter withAfter(String a, int l) {
            after = a;
            limit = l;
            return build();
        }
    }

    private static F filter(Env e, Consumer<F> edit) {
        F f = new F();
        f.applicationCode = e.app().code();
        f.clientId = e.client().id();
        edit.accept(f);
        return f;
    }

    @Test
    void aListFilters() {
        Env e = env();
        Client otherClient = client("Other");
        Definition sftp = sourceCase("sftp").definition();
        sftp = new Definition("Warehouse files", false, sftp.source(), sftp.split(), sftp.target());
        Definition mix = sourceCase("custom kind").definition();
        mix = new Definition("Fleet positions", false, mix.source(), mix.split(), mix.target());
        Definition sqs = sqsDef("Order 100% queue", "orders");
        save(e.create("wh-files", sftp, true));
        save(e.create("fleet", mix, true));
        save(e.create("order-queue", sqs, true));
        save(e.create("paused-one", sqsDef("Paused", "paused"), true).pause(NOW));
        save(Ingestion.create(e.app().id(), otherClient.id(), "elsewhere", sqs, true, null, null, NOW));

        java.util.function.Function<Consumer<F>, List<String>> codes = edit -> {
            F f = new F();
            f.applicationCode = e.app().code(); // every case stays inside this test's application
            edit.accept(f);
            return REPO.list(f.build()).items().stream().map(item -> item.ingestion().code()).toList();
        };

        assertThat(codes.apply(f -> {})).containsExactlyInAnyOrder("wh-files", "fleet", "order-queue", "paused-one", "elsewhere");
        assertThat(codes.apply(f -> f.clientId = otherClient.id())).containsExactly("elsewhere");
        assertThat(codes.apply(f -> f.clientId = e.client().id())).containsExactlyInAnyOrder("wh-files", "fleet", "order-queue", "paused-one");
        assertThat(codes.apply(f -> f.applicationCode = "no-such-app")).isEmpty();
        // q matches the code or the name, ignoring case, and is not a pattern
        assertThat(codes.apply(f -> f.q = "WAREHOUSE")).containsExactly("wh-files");
        assertThat(codes.apply(f -> f.q = "fleet")).containsExactly("fleet");
        assertThat(codes.apply(f -> f.q = "order-q")).containsExactly("order-queue");
        assertThat(codes.apply(f -> f.q = "100%")).containsExactlyInAnyOrder("order-queue", "elsewhere");
        assertThat(codes.apply(f -> f.q = "%")).as("% is a literal").containsExactlyInAnyOrder("order-queue", "elsewhere");
        assertThat(codes.apply(f -> f.q = "wh_files")).as("_ is not a wildcard").isEmpty();
        assertThat(codes.apply(f -> f.q = "   ")).as("a blank q is no filter").hasSize(5);
        // status
        assertThat(codes.apply(f -> f.status = IngestionRepository.Status.PAUSED)).containsExactly("paused-one");
        assertThat(codes.apply(f -> f.status = IngestionRepository.Status.ACTIVE)).hasSize(4).doesNotContain("paused-one");
        assertThatThrownBy(() -> IngestionRepository.Status.parseWire("RUNNING"))
                .isInstanceOf(UseCaseException.class).hasMessageContaining("status must be ACTIVE or PAUSED")
                .extracting(x -> ((UseCaseException) x).code()).isEqualTo("INGESTION_FILTER_INVALID");
        // kind: a custom source matches by its type too
        assertThat(codes.apply(f -> f.kind = "sftp")).containsExactly("wh-files");
        assertThat(codes.apply(f -> f.kind = "sqs")).containsExactlyInAnyOrder("order-queue", "paused-one", "elsewhere");
        assertThat(codes.apply(f -> f.kind = "custom")).containsExactly("fleet");
        assertThat(codes.apply(f -> f.kind = "mix")).containsExactly("fleet");
        // reach
        assertThat(codes.apply(f -> f.clients = new Visibility.Tenants(List.of(otherClient.id())))).containsExactly("elsewhere");
        assertThat(codes.apply(f -> f.clients = new Visibility.Tenants(List.of()))).as("an empty reach sees nothing").isEmpty();
        assertThat(codes.apply(f -> f.applications = new IngestionRepository.Applications.Only(List.of("app_0000000000000")))).isEmpty();
        assertThat(codes.apply(f -> f.applications = new IngestionRepository.Applications.Only(List.of(e.app().id())))).hasSize(5);
        // filters combine
        assertThat(codes.apply(f -> {
            f.clientId = e.client().id();
            f.kind = "sqs";
            f.status = IngestionRepository.Status.ACTIVE;
        })).containsExactly("order-queue");
    }
}
