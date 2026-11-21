package io.flowcatalyst.platform.function.api;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.connection.ConnectionCode;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobLifecycle;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.dispatchpool.DispatchPool;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolRepository;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.eventtype.EventTypeRepository;
import io.flowcatalyst.platform.function.ClientCeilings;
import io.flowcatalyst.platform.function.Digest;
import io.flowcatalyst.platform.function.DnsLabel;
import io.flowcatalyst.platform.function.Function;
import io.flowcatalyst.platform.function.FunctionAddress;
import io.flowcatalyst.platform.function.FunctionHost;
import io.flowcatalyst.platform.function.FunctionHostRepository;
import io.flowcatalyst.platform.function.FunctionLimits;
import io.flowcatalyst.platform.function.FunctionOwner;
import io.flowcatalyst.platform.function.FunctionRepository;
import io.flowcatalyst.platform.function.FunctionRouteRepository;
import io.flowcatalyst.platform.function.FunctionSettingsRepository;
import io.flowcatalyst.platform.function.FunctionVersion;
import io.flowcatalyst.platform.function.FunctionVersionRepository;
import io.flowcatalyst.platform.function.Manifest;
import io.flowcatalyst.platform.function.PoolUrlTemplate;
import io.flowcatalyst.platform.function.Runtime;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountRepository;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import javax.sql.DataSource;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import static io.flowcatalyst.db.generated.Tables.MSG_DISPATCH_JOBS;
import static org.assertj.core.api.Assertions.assertThat;

/// One function application for the `POST /control/functions/dispatch-jobs` tests (Go
/// `newDispatchFixture`): a live host in a pool of its own; a `creator` whose v1 (live) declares
/// `<app>.svc.logger/deliver` through the application's ACTIVE connection [#CONNECTION]; and a
/// `logger` target whose live v1 has a `webhook` endpoint at `/deliver`. Rows are written directly,
/// as `FunctionControlApiTest` writes them. Every fixture has its own application, so fixtures in
/// parallel never share a code.
public final class FunctionDispatchFixture {

    public static final DataSource DS = TestPg.dataSource();
    public static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    static final String RUN = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
    private static final AtomicInteger SEQ = new AtomicInteger();

    public static final ApplicationRepository APPLICATIONS = new ApplicationRepository(DS);
    public static final FunctionRepository FUNCTIONS = new FunctionRepository(DS);
    public static final FunctionVersionRepository VERSIONS = new FunctionVersionRepository(DS);
    public static final FunctionHostRepository HOSTS = new FunctionHostRepository(DS);
    public static final DispatchPoolRepository POOLS = new DispatchPoolRepository(DS);
    public static final ConnectionRepository CONNECTIONS = new ConnectionRepository(DS);
    public static final DispatchJobRepository JOBS = new DispatchJobRepository(DS);
    public static final UnitOfWork UOW = new UnitOfWork(DS, new PlatformSink(Json.MAPPER));
    private static final FunctionLimits DEFAULTS = FunctionLimits.defaults();
    private static final ClientCeilings UNRESTRICTED = ClientCeilings.of(DEFAULTS);

    /// The code of the connection every fixture's creator declares: application-scoped, ACTIVE.
    public static final String CONNECTION = "fixture-conn";
    public static final PoolUrlTemplate POOL_URL = PoolUrlTemplate.parse("http://runner-{pool}.test:8095");

    /// The function host's own credential (anchor, `platform:function:host:control`).
    public static final String[] HOST = {
            Authenticator.TEST_PRINCIPAL, "prn_fdhost_" + RUN, Authenticator.TEST_SCOPE, "ANCHOR",
            Authenticator.TEST_PERMISSIONS, "platform:function:host:control"};

    public final String app;
    public final String appId;
    public final String hostId;
    public final String pool;
    public final Function creator;
    public final Function target;
    public final Connection connection;

    private FunctionDispatchFixture(String app, String appId, String hostId, String pool, Function creator,
                                    Function target, Connection connection) {
        this.app = app;
        this.appId = appId;
        this.hostId = hostId;
        this.pool = pool;
        this.creator = creator;
        this.target = target;
        this.connection = connection;
    }

    /// The route over `payloads` (`PayloadService.none()` is the legacy shape, switch off), or with
    /// no dispatch wiring at all when `wired` is false.
    public static TestHttp http(PayloadService payloads, boolean wired) {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var wiring = new FunctionDispatch.Wiring(new DispatchJobLifecycle(DS, payloads), POOLS, CONNECTIONS, POOL_URL);
        return TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before(auth);
            FunctionControlApi.register(routes, new FunctionControlApi.State(FUNCTIONS, VERSIONS, HOSTS, UOW,
                    new ServiceAccountRepository(DS, Optional.empty()), new FunctionSettingsRepository(DS, Optional.empty()),
                    APPLICATIONS, new EventTypeRepository(DS), new EventRepository(DS), new FunctionRouteRepository(DS),
                    Optional.empty(), wired ? Optional.of(wiring) : Optional.empty()));
        });
    }

    public static FunctionDispatchFixture create() {
        return create(new FunctionOwner.Platform(), new FunctionOwner.Platform());
    }

    public static FunctionDispatchFixture create(FunctionOwner creatorOwner, FunctionOwner targetOwner) {
        String app = "fd" + RUN + SEQ.incrementAndGet();
        String appId = persistApplication(app);
        String pool = "p" + app;
        String hostId = "host-" + app;
        Instant now = Instant.now();
        FunctionHost host = FunctionHost.register(hostId, new DnsLabel(pool), now)
                .heartbeat(FunctionHost.HostState.ACTIVE, List.of(), now);
        UOW.inTransaction(tx -> {
            HOSTS.persist(host, tx.dbTx());
            return null;
        });
        Connection connection = persistConnection(Connection.create(ConnectionCode.parse(CONNECTION), CONNECTION,
                "sac_fx" + RUN + SEQ.incrementAndGet()).withApplicationCode(app));
        Function creator = function(appId, app, "creator", creatorOwner);
        creator = promote(creator, version(creator, 1, pool, endpoint("platform"),
                dispatches(app + ".svc.logger/deliver")));
        Function target = function(appId, app, "logger", targetOwner);
        target = promote(target, version(target, 1, pool, endpoint("webhook"), "[]"));
        return new FunctionDispatchFixture(app, appId, hostId, pool, creator, target, connection);
    }

    // ── rows ───────────────────────────────────────────────────────────────

    public static String persistApplication(String code) {
        Application a = Application.create(ApplicationType.APPLICATION, code, "dispatch fixture " + code);
        UOW.inTransaction(tx -> {
            APPLICATIONS.persist(a, tx.dbTx());
            return null;
        });
        return a.id();
    }

    public static Function function(String appId, String app, String name, FunctionOwner owner) {
        FunctionAddress address = FunctionAddress.of(new DnsLabel(app), new DnsLabel("svc"), new DnsLabel(name));
        Function f = Function.create(appId, address, owner, Runtime.JVM, null);
        UOW.inTransaction(tx -> {
            FUNCTIONS.persist(f, tx.dbTx());
            return null;
        });
        return f;
    }

    /// `{"path":"/deliver","auth":<auth>}` as an endpoints array.
    public static String endpoint(String auth) {
        return "[{\"path\":\"/deliver\",\"auth\":\"" + auth + "\"}]";
    }

    /// A `dispatches` array of `"<target>/<path>"` entries through [#CONNECTION].
    public static String dispatches(String... targets) {
        List<String> entries = new ArrayList<>();
        for (String t : targets) {
            int slash = t.indexOf('/');
            entries.add("{\"target\":\"" + t.substring(0, slash) + "\",\"path\":\"" + t.substring(slash)
                    + "\",\"connection\":\"" + CONNECTION + "\"}");
        }
        return "[" + String.join(",", entries) + "]";
    }

    /// Publishes (does not promote) version `n` of `f`.
    public static FunctionVersion version(Function f, int n, String pool, String endpoints, String dispatches) {
        String json = "{\"runtime\":\"jvm\",\"entrypoint\":\"com.acme.Fn\",\"pool\":\"" + pool + "\",\"endpoints\":"
                + endpoints + ",\"dispatches\":" + dispatches + "}";
        Manifest manifest = Manifest.parseStrict(Json.MAPPER.readTree(json), Runtime.JVM, DEFAULTS, UNRESTRICTED);
        FunctionVersion v = FunctionVersion.publish(f.id(), n, "oci://artifact", digest(f.id() + "/" + n), null, null,
                null, manifest, "prn_publisher", Instant.now());
        UOW.inTransaction(tx -> {
            VERSIONS.persist(v, tx.dbTx());
            return null;
        });
        return v;
    }

    public static Function promote(Function f, FunctionVersion v) {
        Function.Promoted p = f.promote(Function.LIVE, v, "prn_promoter", Instant.now());
        UOW.inTransaction(tx -> {
            FUNCTIONS.persist(p.function(), tx.dbTx());
            return null;
        });
        return p.function();
    }

    public static Connection persistConnection(Connection c) {
        UOW.inTransaction(tx -> {
            CONNECTIONS.persist(c, tx.dbTx());
            return null;
        });
        return c;
    }

    public static DispatchPool persistPool(DispatchPool p) {
        UOW.inTransaction(tx -> {
            POOLS.persist(p, tx.dbTx());
            return null;
        });
        return p;
    }

    private static Digest digest(String seed) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest((RUN + seed).getBytes(StandardCharsets.UTF_8));
            return Digest.parse("sha256:" + HexFormat.of().formatHex(hash));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ── this fixture ───────────────────────────────────────────────────────

    /// A function of this application with a live v1 whose endpoint `/deliver` is `auth`.
    public Function liveFunction(String name, String auth) {
        Function f = function(appId, app, name, new FunctionOwner.Platform());
        return promote(f, version(f, 1, pool, endpoint(auth), "[]"));
    }

    /// Publishes version `n` of the creator (not promoted: the newest published version is the
    /// host's candidate, so the host serves it beside the live v1).
    public FunctionVersion creatorVersion(int n, String dispatches) {
        return version(creator, n, pool, endpoint("platform"), dispatches);
    }

    /// The dispatch jobs recorded as created by the creator.
    public int jobsFrom() {
        return DB.fetchCount(MSG_DISPATCH_JOBS, MSG_DISPATCH_JOBS.SOURCE.eq("function:" + creator.address().render()));
    }

    public static DispatchJob job(String id) {
        return JOBS.findById(id).orElseThrow(() -> new AssertionError("no job " + id));
    }

    public Req req() {
        return new Req();
    }

    /// One call of the route: a version-1 request for `<app>.svc.logger/deliver` with payload `{}`,
    /// invocation `inv_7`, each part replaceable.
    public final class Req {
        private int version = 1;
        private final ObjectNode dispatch = Json.MAPPER.createObjectNode();
        private byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
        private String requestCorrelationId;
        private UnaryOperator<ObjectNode> top = UnaryOperator.identity();

        private Req() {
            dispatch.put("target", app + ".svc.logger");
            dispatch.put("path", "/deliver");
        }

        public Req version(int v) {
            this.version = v;
            return this;
        }

        /// Sets (or, with `null`, removes) a member of `dispatch`.
        public Req set(String field, Object value) {
            if (value == null) {
                dispatch.remove(field);
            } else {
                dispatch.set(field, Json.MAPPER.valueToTree(value));
            }
            return this;
        }

        public Req metadata(String... keyValues) {
            ArrayNode list = dispatch.putArray("metadata");
            for (int i = 0; i < keyValues.length; i += 2) {
                list.addObject().put("key", keyValues[i]).put("value", keyValues[i + 1]);
            }
            return this;
        }

        public Req payload(String text) {
            this.payload = text.getBytes(StandardCharsets.UTF_8);
            return this;
        }

        public Req payloadBytes(byte[] bytes) {
            this.payload = bytes;
            return this;
        }

        public Req requestCorrelation(String id) {
            this.requestCorrelationId = id;
            return this;
        }

        /// Changes the top-level object after it is built (a host id, an address, a raw member).
        public Req top(UnaryOperator<ObjectNode> change) {
            this.top = change;
            return this;
        }

        public String json() {
            ObjectNode node = Json.MAPPER.createObjectNode();
            node.put("hostId", hostId);
            node.put("address", creator.address().render());
            node.put("version", version);
            node.put("invocationId", "inv_7");
            if (requestCorrelationId != null) node.put("requestCorrelationId", requestCorrelationId);
            node.set("dispatch", dispatch.deepCopy());
            node.put("payload", Base64.getEncoder().encodeToString(payload));
            return Json.write(top.apply(node));
        }

        public HttpResponse<String> post(TestHttp http) {
            return http.post("/control/functions/dispatch-jobs", json(), HOST);
        }
    }

    // ── answers ────────────────────────────────────────────────────────────

    public static JsonNode body(HttpResponse<String> r) {
        return Json.MAPPER.readTree(r.body());
    }

    /// Asserts a 201 and returns the created job.
    public static DispatchJob created(HttpResponse<String> r) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        String id = body(r).path("jobId").asString();
        assertThat(id).isNotBlank();
        return job(id);
    }

    /// Asserts the status and the error code.
    public static void refused(HttpResponse<String> r, int status, String code) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(status);
        assertThat(body(r).path("error").asString()).as(r.body()).isEqualTo(code);
    }
}
