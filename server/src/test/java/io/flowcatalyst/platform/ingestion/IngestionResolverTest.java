package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationType;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.dispatchpool.DispatchPool;
import io.flowcatalyst.platform.eventtype.EventType;
import io.flowcatalyst.platform.serviceaccount.ServiceAccount;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.RESOLVER;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.account;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.client;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.connection;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.deactivated;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.eventType;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.integration;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.pool;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.save;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [IngestionResolver] against the embedded Postgres (`docs/spec/ingestion.md`
/// §8.8; Go `repository_pg_test.go`'s `TestResolver_*`, test for test).
class IngestionResolverTest {

    private record Env(Application app, Client client) {
        /// A target of the application: its job code names it, as a target's must.
        Target target(String pool) {
            return new Target("", app.code() + ":orders:order:received", "https://hooks.example.com/orders", pool, null, null,
                    "IMMEDIATE", 100, false, false);
        }

        Target with(Target t, String connection, String serviceAccount) {
            return new Target(t.kind(), t.code(), t.targetUrl(), t.pool(), connection, serviceAccount, t.mode(), t.batchSize(),
                    t.dataOnly(), t.wrapNonJson());
        }

        Target withCode(Target t, String code) {
            return new Target(t.kind(), code, t.targetUrl(), t.pool(), t.connection(), t.serviceAccount(), t.mode(), t.batchSize(),
                    t.dataOnly(), t.wrapNonJson());
        }

        IngestionResolver.ResolvedTarget resolve(Target t) {
            return RESOLVER.target(app.code(), client.id(), t);
        }

        /// An account of the application, linked to no client.
        ServiceAccount account() {
            return IngestionTestKit.account("sa-" + unique(), app.id(), List.of());
        }
    }

    private static Env env() {
        return new Env(integration("ingr"), client("Acme"));
    }

    private static void invalidTarget(Runnable r, String contains) {
        assertThatThrownBy(r::run).isInstanceOfSatisfying(UseCaseException.class, e -> {
            assertThat(e.error()).isInstanceOf(UseCaseError.Validation.class);
            assertThat(e.code()).isEqualTo("INGESTION_TARGET_INVALID");
            assertThat(e.error().message()).contains(contains);
        });
    }

    private static String code(Runnable r) {
        try {
            r.run();
        } catch (UseCaseException e) {
            assertThat(e.error()).isInstanceOf(UseCaseError.Validation.class);
            return e.code() + ": " + e.error().message();
        }
        throw new AssertionError("not refused");
    }

    /// Go `TestResolver_Application`, and the order of its refusals: missing,
    /// not an integration, not active.
    @Test
    void application() {
        Env e = env();
        assertThat(RESOLVER.application(e.app().code()).id()).isEqualTo(e.app().id());
        String missing = "no-such-app-" + unique();
        assertThat(code(() -> RESOLVER.application(missing)))
                .isEqualTo("INGESTION_APPLICATION_INVALID: no application with code \"" + missing + "\"");
        Application plain = IngestionTestKit.application(ApplicationType.APPLICATION, "plain");
        assertThat(code(() -> RESOLVER.application(plain.code())))
                .isEqualTo("INGESTION_APPLICATION_INVALID: application \"" + plain.code() + "\" is not of type INTEGRATION");
        Application off = deactivated(integration("off"));
        assertThat(code(() -> RESOLVER.application(off.code())))
                .isEqualTo("INGESTION_APPLICATION_INVALID: application \"" + off.code() + "\" is not active");
        assertThat(RESOLVER.applicationById(off.id())).as("an existing ingestion's application is not checked for being active")
                .hasValueSatisfying(a -> assertThat(a.active()).isFalse());
        assertThat(RESOLVER.applicationById("app_nosuchapp0001")).isEmpty();
    }

    /// Go `TestResolver_Client`: by id or identifier; a `clt_` prefix is read as an id.
    @Test
    void client_() {
        Env e = env();
        assertThat(RESOLVER.client(e.client().id()).id()).isEqualTo(e.client().id());
        assertThat(RESOLVER.client(e.client().identifier()).id()).isEqualTo(e.client().id());
        String nobody = "nobody-" + unique();
        assertThat(code(() -> RESOLVER.client(nobody))).isEqualTo("INGESTION_CLIENT_INVALID: no client \"" + nobody + "\"");
        assertThat(code(() -> RESOLVER.client("clt_" + e.client().identifier()))).as("an id is never looked up as an identifier")
                .startsWith("INGESTION_CLIENT_INVALID");
        assertThat(RESOLVER.clients()).extracting(Client::identifier).contains(e.client().identifier()).isSorted();
    }

    /// Go `TestResolver_TargetResolvesCodesToIds`.
    @Test
    void theTargetResolvesCodesToIds() {
        Env e = env();
        DispatchPool p = pool("pool-" + unique(), e.client().id());
        ServiceAccount sa = e.account();
        Connection conn = connection("conn-" + unique(), e.app().code(), null);

        Target tg = e.target(p.code());
        var got = e.resolve(tg);
        assertThat(got.poolId()).isEqualTo(p.id());
        assertThat(got.connectionId()).isNull();
        assertThat(got.serviceAccountId()).isNull();
        assertThat(got.eventTypeId()).isNull();

        assertThat(e.resolve(e.with(tg, conn.code(), null)).connectionId()).isEqualTo(conn.id());
        assertThat(e.resolve(e.with(tg, null, sa.code())).serviceAccountId()).isEqualTo(sa.id());
    }

    /// Go `TestResolver_PoolOfNoClientServesEveryClient`; the client's own pool wins over one of no client.
    @Test
    void aPoolOfNoClientServesEveryClient() {
        Env e = env();
        DispatchPool shared = pool("shared-" + unique(), null);
        assertThat(e.resolve(e.target(shared.code())).poolId()).isEqualTo(shared.id());
        DispatchPool own = pool(shared.code(), e.client().id());
        assertThat(e.resolve(e.target(shared.code())).poolId()).as("the client's own first").isEqualTo(own.id());
    }

    /// Go `TestResolver_PoolErrors`: missing, another client's, suspended (and archived).
    @Test
    void poolErrors() {
        Env e = env();
        invalidTarget(() -> e.resolve(e.target("no-such-pool-" + unique())), "no dispatch pool with code");
        DispatchPool theirs = pool("theirs-" + unique(), client("Other").id());
        invalidTarget(() -> e.resolve(e.target(theirs.code())), "target.pool: no dispatch pool with code \"" + theirs.code()
                + "\" usable by this client");
        DispatchPool suspended = save(pool("susp-" + unique(), e.client().id()).suspend());
        invalidTarget(() -> e.resolve(e.target(suspended.code())), "target.pool: dispatch pool \"" + suspended.code() + "\" is suspended");
        DispatchPool archived = save(pool("arch-" + unique(), e.client().id()).archive());
        invalidTarget(() -> e.resolve(e.target(archived.code())), "is archived");
    }

    /// Go `TestResolver_ConnectionAndServiceAccountTogether`.
    @Test
    void aConnectionAndAServiceAccountExcludeEachOther() {
        Env e = env();
        DispatchPool p = pool("pool-" + unique(), e.client().id());
        ServiceAccount sa = e.account();
        Connection conn = connection("conn-" + unique(), null, null);
        invalidTarget(() -> e.resolve(e.with(e.target(p.code()), conn.code(), sa.code())),
                "target.serviceAccount may not be set with a connection: the connection's service account signs");
    }

    /// Go `TestResolver_BadURLs` under the Java ruling (owner, 2026-09-25: delivery
    /// URLs are the operator's own, checked as `http(s)://` with a host only, by
    /// the definition's validation): the addresses Go's `netguard.Default` refuses
    /// here resolve in this port. `ftp://` and `not a url` are refused by
    /// [Definition#validate] before the resolver is reached (see
    /// `DefinitionValidationTest`).
    @ParameterizedTest
    @ValueSource(strings = {
            "http://169.254.169.254/latest/meta-data",
            "http://127.0.0.1:8080/hook",
            "http://10.1.2.3/hook",
            "http://localhost/hook",
            "https://user:pw@hooks.example.com/x"})
    void theDeliveryUrlIsNotGuardedHere(String url) {
        Env e = env();
        DispatchPool p = pool("pool-" + unique(), e.client().id());
        Target t = e.target(p.code());
        Target withUrl = new Target(t.kind(), t.code(), url, t.pool(), null, null, t.mode(), t.batchSize(), false, false);
        assertThat(e.resolve(withUrl).poolId()).isEqualTo(p.id());
    }

    /// Go `TestResolver_ConnectionLookup`: another application's or another
    /// client's connection is not usable; a shared one is; the most specific scope wins.
    @Test
    void connectionLookup() {
        Env e = env();
        DispatchPool p = pool("pool-" + unique(), e.client().id());
        Target tg = e.target(p.code());
        invalidTarget(() -> e.resolve(e.with(tg, "no-such-conn-" + unique(), null)), "no connection with code");

        Connection foreignApp = connection("fa-" + unique(), "other-app-" + unique(), null);
        invalidTarget(() -> e.resolve(e.with(tg, foreignApp.code(), null)),
                "target.connection: no connection with code \"" + foreignApp.code() + "\" usable by this application and client");
        Connection foreignClient = connection("fc-" + unique(), null, client("Other").id());
        invalidTarget(() -> e.resolve(e.with(tg, foreignClient.code(), null)), "no connection with code");

        String code = "sh-" + unique();
        Connection shared = connection(code, null, null);
        assertThat(e.resolve(e.with(tg, code, null)).connectionId()).isEqualTo(shared.id());
        Connection ofClient = connection(code, null, e.client().id());
        assertThat(e.resolve(e.with(tg, code, null)).connectionId()).as("this client before shared").isEqualTo(ofClient.id());
        Connection ofApp = connection(code, e.app().code(), null);
        assertThat(e.resolve(e.with(tg, code, null)).connectionId()).as("this application before this client").isEqualTo(ofApp.id());
        Connection ofBoth = connection(code, e.app().code(), e.client().id());
        assertThat(e.resolve(e.with(tg, code, null)).connectionId()).as("this application and client first").isEqualTo(ofBoth.id());
    }

    /// Go `TestResolver_ServiceAccountErrors`.
    @Test
    void serviceAccountErrors() {
        Env e = env();
        Target tg = e.target(pool("pool-" + unique(), e.client().id()).code());
        invalidTarget(() -> e.resolve(e.with(tg, null, "no-such-sa-" + unique())), "no service account with code");
        ServiceAccount inactive = save(e.account().deactivate());
        invalidTarget(() -> e.resolve(e.with(tg, null, inactive.code())),
                "target.serviceAccount: service account \"" + inactive.code() + "\" is not active");
        ServiceAccount narrow = account("sa-" + unique(), e.app().id(), List.of(client("Other").id()));
        invalidTarget(() -> e.resolve(e.with(tg, null, narrow.code())), "does not reach this client");
        ServiceAccount reaching = account("sa-" + unique(), e.app().id(), List.of(e.client().id()));
        assertThat(e.resolve(e.with(tg, null, reaching.code())).serviceAccountId()).isEqualTo(reaching.id());
    }

    /// Go `TestResolver_ServiceAccountBelongsToTheApplication` (owner ruling R4c).
    @Test
    void theSigningAccountIsTheApplicationsOwn() {
        Env e = env();
        Target tg = e.target(pool("pool-" + unique(), e.client().id()).code());
        ServiceAccount platform = account("sa-" + unique(), null, List.of());
        invalidTarget(() -> e.resolve(e.with(tg, null, platform.code())),
                "service account \"" + platform.code() + "\" belongs to no application; use one of application \"" + e.app().code() + "\"'s");
        ServiceAccount theirs = account("sa-" + unique(), integration("else").id(), List.of(e.client().id()));
        invalidTarget(() -> e.resolve(e.with(tg, null, theirs.code())), "belongs to another application");
        ServiceAccount everyClient = e.account();
        assertThat(e.resolve(e.with(tg, null, everyClient.code())).serviceAccountId())
                .as("bound to this application and linked to no client: all its clients").isEqualTo(everyClient.id());
    }

    /// Go `TestResolver_JobCodeBelongsToTheApplication` (owner ruling R4e).
    @Test
    void theJobCodeBelongsToTheApplication() {
        Env e = env();
        Target tg = e.target(pool("pool-" + unique(), e.client().id()).code());
        Application other = integration("other");
        invalidTarget(() -> e.resolve(e.withCode(tg, other.code() + ":orders:order:received")), "target.code");
        invalidTarget(() -> e.resolve(e.withCode(tg, "platform:ingestion:ingestion:created")),
                "target.code: \"platform:ingestion:ingestion:created\" belongs to application \"platform\"; an ingestion of \""
                        + e.app().code() + "\" makes jobs of its own application only");
        String cased = e.app().code().substring(0, 1).toUpperCase() + e.app().code().substring(1) + ":orders:order:received";
        assertThat(e.resolve(e.withCode(tg, cased)).poolId()).as("an application's code matches whatever its case").isNotNull();
    }

    /// Go `TestResolver_EventTarget`.
    @Test
    void eventTarget() {
        Env e = env();
        String code = e.app().code() + ":orders:order:received";
        EventType et = eventType(code);
        var got = e.resolve(new Target("EVENT", code, "", "", null, null, "", 100, false, false));
        assertThat(got.eventTypeId()).isEqualTo(et.id());
        assertThat(got.poolId()).isNull();
        invalidTarget(() -> e.resolve(new Target("EVENT", e.app().code() + ":orders:order:missing", "", "", null, null, "", 100, false, false)),
                "target.code: no event type with code");
        save(et.archive());
        invalidTarget(() -> e.resolve(new Target("EVENT", code, "", "", null, null, "", 100, false, false)),
                "target.code: event type \"" + code + "\" is archived");
    }
}
