package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.platformconfig.ConfigCoordinate;
import io.flowcatalyst.platform.platformconfig.ConfigValueType;
import io.flowcatalyst.platform.platformconfig.PlatformConfig;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.client.ClientIdentifier;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.connection.ConnectionCode;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchpool.DispatchPool;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolRepository;
import io.flowcatalyst.platform.eventtype.EventType;
import io.flowcatalyst.platform.eventtype.EventTypeRepository;
import io.flowcatalyst.platform.ingestion.operations.IngestionServices;
import io.flowcatalyst.platform.serviceaccount.ServiceAccount;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountCode;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountRepository;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.testpg.TestPg;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/// The records an ingestion names, made fresh for each test on the embedded
/// Postgres (`docs/spec/ingestion.md` §8): integration applications, clients,
/// dispatch pools, connections, service accounts and event types, and the
/// services the operations and routes run on. Public so the operations and
/// API tests in the subpackages share it.
public final class IngestionTestKit {

    public static final DataSource DS = TestPg.dataSource();
    public static final UnitOfWork UOW = new UnitOfWork(DS, new PlatformSink(Json.MAPPER));
    public static final ApplicationRepository APPS = new ApplicationRepository(DS);
    public static final ClientRepository CLIENTS = new ClientRepository(DS);
    public static final DispatchPoolRepository POOLS = new DispatchPoolRepository(DS);
    public static final ConnectionRepository CONNECTIONS = new ConnectionRepository(DS);
    public static final ServiceAccountRepository ACCOUNTS = new ServiceAccountRepository(DS, Optional.empty());
    public static final EventTypeRepository EVENT_TYPES = new EventTypeRepository(DS);
    public static final IngestionRepository REPO = new IngestionRepository(DS);
    public static final IngestionFailureRepository FAILURES = new IngestionFailureRepository(DS);
    public static final IngestionRuntimeKinds RUNTIME_KINDS = new IngestionRuntimeKinds(DS);
    public static final IngestionResolver RESOLVER = new IngestionResolver(APPS, CLIENTS, POOLS, CONNECTIONS, ACCOUNTS, EVENT_TYPES);
    /// The key `SECRET` values are sealed under in these tests.
    public static final Encryption KEY = Encryption.withKey(Encryption.generateKey());
    public static final PlatformConfigRepository PLATFORM_CONFIGS = new PlatformConfigRepository(DS, Optional.of(KEY));
    public static final ConfigEntries CONFIGS = new ConfigEntries(DS, REPO);

    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime());

    private IngestionTestKit() {
    }

    /// The services the operations run on, with secret references off.
    public static IngestionServices services() {
        return services(SecretReferences.disabled());
    }

    /// The services the operations run on, resolving and checking secret references with `references`.
    public static IngestionServices services(SecretReferences references) {
        return services(references, Clock.systemUTC());
    }

    /// [#services(SecretReferences)] whose operations stamp their changes with `clock`.
    public static IngestionServices services(SecretReferences references, Clock clock) {
        return new IngestionServices(REPO, FAILURES, RESOLVER, RUNTIME_KINDS, CONFIGS, new PlatformConfigRules(PLATFORM_CONFIGS,
                CLIENTS, Optional.of(new AuditLogRepository(DS)), Clock.systemUTC(), references), clock);
    }

    /// A clock a test sets.
    public static final class SettableClock extends Clock {
        private volatile Instant now;

        public SettableClock(Instant now) {
            this.now = now;
        }

        public void set(Instant now) {
            this.now = now;
        }

        public void advance(java.time.Duration d) {
            this.now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /// Writes the config entry `key` of the application at the client, as the
    /// platform config repository stores it (a `PLAIN` value).
    public static void entry(String applicationCode, String clientId, String key, String value) {
        var at = ConfigCoordinate.of(applicationCode, ConfigEntries.SECTION, key, clientId);
        PlatformConfig c = PLATFORM_CONFIGS.findByCoordinate(at).map(e -> e.set(value, ConfigValueType.PLAIN, null))
                .orElseGet(() -> PlatformConfig.create(at, value));
        tx(t -> PLATFORM_CONFIGS.persist(c, t));
    }

    /// Writes the secret `name` of the application at the client, sealed, as SetProperty would.
    public static void secret(String applicationCode, String clientId, String name, String value) {
        var at = ConfigCoordinate.of(applicationCode, SecretSlots.SECRETS_SECTION, name, clientId);
        PlatformConfig c = PLATFORM_CONFIGS.findByCoordinate(at).map(e -> e.set(value, ConfigValueType.SECRET, null))
                .orElseGet(() -> PlatformConfig.create(at, value).set(value, ConfigValueType.SECRET, null));
        tx(t -> PLATFORM_CONFIGS.persist(c, t));
    }

    public static String unique() {
        return Long.toString(SEQ.incrementAndGet(), 36).toLowerCase(Locale.ROOT);
    }

    public interface Work {
        void run(DbTx tx) throws Exception;
    }

    public static void tx(Work w) {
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

    public static Application integration(String prefix) {
        return application(ApplicationType.INTEGRATION, prefix);
    }

    public static Application application(ApplicationType type, String prefix) {
        Application app = Application.create(type, prefix + "-" + unique(), "Ingest " + prefix);
        tx(t -> APPS.persist(app, t));
        return app;
    }

    public static Application deactivated(Application app) {
        Application off = new Application(app.id(), app.type(), app.code(), app.name(), app.description(), app.iconUrl(),
                app.website(), app.logo(), app.logoMimeType(), app.defaultBaseUrl(), app.serviceAccountId(), false,
                app.createdAt(), app.updatedAt());
        tx(t -> APPS.persist(off, t));
        return off;
    }

    public static Client client(String name) {
        Client c = Client.create(name, ClientIdentifier.parse(name.toLowerCase(Locale.ROOT) + "-" + unique()));
        tx(t -> CLIENTS.persist(c, t));
        return c;
    }

    /// A pool of the client (`null`: of no client).
    public static DispatchPool pool(String code, String clientId) {
        DispatchPool p = DispatchPool.create(code, code);
        DispatchPool scoped = clientId == null ? p : p.withClientId(clientId);
        tx(t -> POOLS.persist(scoped, t));
        return scoped;
    }

    public static DispatchPool save(DispatchPool p) {
        tx(t -> POOLS.persist(p, t));
        return p;
    }

    /// A service account bound to the application (`null`: to none), linked to the clients given.
    public static ServiceAccount account(String code, String applicationId, List<String> clientIds) {
        ServiceAccount sa = ServiceAccount.create(ServiceAccountCode.parse(code), code).withApplicationId(applicationId)
                .withClientIds(clientIds);
        tx(t -> ACCOUNTS.persist(sa, t));
        return sa;
    }

    public static ServiceAccount save(ServiceAccount sa) {
        tx(t -> ACCOUNTS.persist(sa, t));
        return sa;
    }

    /// A connection of the application code and client (either `null`).
    public static Connection connection(String code, String applicationCode, String clientId) {
        ServiceAccount signer = account("sig-" + unique(), null, List.of());
        Connection c = Connection.create(ConnectionCode.parse(code), code, signer.id()).withApplicationCode(applicationCode);
        Connection scoped = clientId == null ? c : c.withClientId(clientId);
        tx(t -> CONNECTIONS.persist(scoped, t));
        return scoped;
    }

    public static EventType eventType(String code) {
        EventType et = EventType.create(code, "Event " + code);
        tx(t -> EVENT_TYPES.persist(et, t));
        return et;
    }

    public static EventType save(EventType et) {
        tx(t -> EVENT_TYPES.persist(et, t));
        return et;
    }

    public static void save(Ingestion i) {
        tx(t -> REPO.persist(i, t));
    }

    public static Ingestion find(String id) {
        return REPO.findById(id).orElseThrow(() -> new AssertionError("ingestion " + id + " not found"));
    }

    public static void sql(String statement, Object... args) {
        try (java.sql.Connection c = DS.getConnection(); PreparedStatement ps = c.prepareStatement(statement)) {
            for (int n = 0; n < args.length; n++) ps.setObject(n + 1, args[n]);
            ps.execute();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static long count(String query, Object... args) {
        try (java.sql.Connection c = DS.getConnection(); PreparedStatement ps = c.prepareStatement(query)) {
            for (int n = 0; n < args.length; n++) ps.setObject(n + 1, args[n]);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /// A failure as a runtime reports one; returns its id.
    public static String failure(String ingestionId, String category, String message, Instant at) {
        String id = EntityType.INGESTION_FAILURE.generate();
        sql("INSERT INTO ing_failures (id, ingestion_id, kind, category, message, after_records, occurred_at, created_at) "
                + "VALUES (?, ?, 'NOT_DISPATCHED', ?, ?, 0, ?, ?)", id, ingestionId, category, message,
                java.sql.Timestamp.from(at), java.sql.Timestamp.from(at));
        return id;
    }

    /// A runtime that reported these kinds (JSON) and built-in kinds (`null`: none declared), last seen at `seen`.
    public static void runtime(String runtimeId, String kinds, String builtin, Instant seen, Instant left) {
        sql("INSERT INTO ing_runtimes (runtime_id, kinds, contract_version, first_seen_at, last_seen_at, builtin_kinds, left_at) "
                        + "VALUES (?, ?::jsonb, 2, ?, ?, ?::jsonb, ?) ON CONFLICT (runtime_id) DO UPDATE SET kinds = EXCLUDED.kinds, "
                        + "last_seen_at = EXCLUDED.last_seen_at, builtin_kinds = EXCLUDED.builtin_kinds, left_at = EXCLUDED.left_at",
                runtimeId, kinds, java.sql.Timestamp.from(seen), java.sql.Timestamp.from(seen), builtin,
                left == null ? null : java.sql.Timestamp.from(left));
    }

    public static void deleteRuntime(String runtimeId) {
        sql("DELETE FROM ing_runtimes WHERE runtime_id = ?", runtimeId);
    }
}
