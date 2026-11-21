package io.flowcatalyst.platform.function.api;

import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.dispatchjob.DispatchJobKind;
import io.flowcatalyst.platform.dispatchjob.DispatchJobStatus;
import io.flowcatalyst.platform.function.Function;
import io.flowcatalyst.platform.function.FunctionOwner;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.dispatch.DispatchMode;
import io.flowcatalyst.platform.shared.payloadstore.PayloadService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.RUN;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.created;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.dispatches;
import static io.flowcatalyst.platform.function.api.FunctionDispatchFixture.refused;
import static org.assertj.core.api.Assertions.assertThat;

/// `POST /control/functions/dispatch-jobs` (spec `function-context.md` §3a): Go
/// `function/control/dispatch_test.go`, test for test (its 14th, the runner's client against the
/// real route, is `function-host`'s `HttpControlPlaneDispatchIntegrationTest`), on this port's
/// control wire (`hostId`, `address`, `version`). Every refusal is checked to write no job.
class FunctionDispatchTest {

    private static TestHttp http;

    @BeforeAll
    static void start() {
        http = FunctionDispatchFixture.http(PayloadService.none(), true);
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    /// Go `TestDispatch_Success`: every field of the job the route writes. Mutants: drop the
    /// connection, the provenance metadata, the client, or flip `dataOnly`'s default.
    @Test
    void aDeclaredDispatchCreatesTheJob() {
        String client = "cl" + RUN + "s";
        var f = FunctionDispatchFixture.create(new FunctionOwner.Client(client), new FunctionOwner.Client(client));

        DispatchJob job = created(f.req().set("subject", "order/42").set("messageGroup", "g1").set("mode", "IMMEDIATE")
                .metadata("tenant", "acme").payload("{\"order\":42}").requestCorrelation("corr-from-request").post(http));

        assertThat(job.kind()).isEqualTo(DispatchJobKind.TASK);
        assertThat(job.source()).isEqualTo("function:" + f.creator.address().render());
        assertThat(job.code()).as("the default code is owned by the function's application")
                .isEqualTo(f.app + ":function:creator:dispatch");
        assertThat(job.targetUrl()).as("the target's pool, its address and the declared path, never the call's")
                .isEqualTo("http://runner-" + f.pool + ".test:8095/functions/" + f.app + ".svc.logger/deliver");
        assertThat(job.payload()).isEqualTo("{\"order\":42}");
        assertThat(job.payloadContentType()).isEqualTo("application/json");
        assertThat(job.dataOnly()).as("a function target gets the data, not an envelope").isTrue();
        assertThat(job.clientId()).as("the job belongs to the function's client").isEqualTo(client);
        assertThat(job.correlationId()).isEqualTo("corr-from-request");
        assertThat(job.subject()).isEqualTo("order/42");
        assertThat(job.messageGroup()).isEqualTo("g1");
        assertThat(job.mode()).isEqualTo(DispatchMode.IMMEDIATE);
        assertThat(job.status()).isEqualTo(DispatchJobStatus.PENDING);
        assertThat(job.serviceAccountId()).as("no credential travels with the job; the connection's account signs")
                .isNull();
        assertThat(job.connectionId()).as("the job carries its connection").isEqualTo(f.connection.id());
        assertThat(job.dispatchPoolId()).as("no pool declared: the client's default").isNull();
        assertThat(job.subscriptionId()).isNull();
        assertThat(job.idempotencyKey()).isNull();
        assertThat(job.metadata()).as("an array of {key,value}; the provenance is the platform's").containsExactly(
                new DispatchJob.Metadata("tenant", "acme"),
                new DispatchJob.Metadata("fn.address", f.creator.address().render()),
                new DispatchJob.Metadata("fn.version", "1"),
                new DispatchJob.Metadata("fn.invocation", "inv_7"));
        assertThat(f.jobsFrom()).isEqualTo(1);
    }

    /// Go `TestDispatch_GuestCorrelationAndCausationWin`.
    @Test
    void theFunctionsCorrelationWinsAndItsCausationTravelsAsMetadata() {
        var f = FunctionDispatchFixture.create();
        DispatchJob job = created(f.req().set("correlationId", "mine").set("causationId", "cause-1")
                .requestCorrelation("from-request").post(http));
        assertThat(job.correlationId()).isEqualTo("mine");
        assertThat(job.metadata()).contains(new DispatchJob.Metadata("causationId", "cause-1"));
        assertThat(job.metadata().getLast()).as("after the provenance, as Go appends it")
                .isEqualTo(new DispatchJob.Metadata("causationId", "cause-1"));
    }

    /// Go `TestDispatch_ExplicitZeroRetriesIsHonoured`. Mutant: drop the explicit-0 override.
    @Test
    void anExplicitZeroRetriesIsHonouredAndAbsentKeepsTheDefault() {
        var f = FunctionDispatchFixture.create();
        assertThat(created(f.req().set("maxRetries", 0).post(http)).maxRetries()).isZero();
        assertThat(created(f.req().post(http)).maxRetries()).as("absent keeps the platform default").isEqualTo(3);
        assertThat(created(f.req().set("maxRetries", 7).set("timeoutSeconds", 9).post(http)))
                .satisfies(j -> {
                    assertThat(j.maxRetries()).isEqualTo(7);
                    assertThat(j.timeoutSeconds()).isEqualTo(9);
                });
        assertThat(created(f.req().set("dataOnly", false).set("contentType", "text/plain").payload("hello")
                .set("code", f.app + ":custom:code").set("descriptor", "d1").post(http)))
                .satisfies(j -> {
                    assertThat(j.dataOnly()).isFalse();
                    assertThat(j.payloadContentType()).isEqualTo("text/plain");
                    assertThat(j.payload()).isEqualTo("hello");
                    assertThat(j.code()).isEqualTo(f.app + ":custom:code");
                    assertThat(j.descriptor()).isEqualTo("d1");
                });
    }

    /// Go `TestDispatch_NotDeclared`: another target, another path, a URL. Mutant: match on the
    /// target only.
    @Test
    void aTargetOrPathTheVersionDoesNotDeclareIsRefused() {
        var f = FunctionDispatchFixture.create();
        for (var d : List.of(Map.of("target", f.app + ".svc.other", "path", "/deliver"),
                Map.of("target", f.app + ".svc.logger", "path", "/other"),
                Map.of("target", "https://evil.example", "path", "/deliver"))) {
            var r = f.req().set("target", d.get("target")).set("path", d.get("path")).post(http);
            refused(r, 403, "DISPATCH_NOT_DECLARED");
        }
        assertThat(FunctionDispatchFixture.body(f.req().set("path", "/other").post(http)).path("message").asString())
                .isEqualTo("dispatch target " + f.app + ".svc.logger/other is not declared in this version's dispatches");
        assertThat(f.jobsFrom()).as("a refusal writes nothing").isZero();
    }

    /// Go `TestDispatch_DeclaredOnlyByAnotherVersion`: the declaration is per version. Mutant: look
    /// the declaration up in the newest version.
    @Test
    void aDeclarationOfAnotherVersionDoesNotAuthoriseTheCall() {
        var f = FunctionDispatchFixture.create();
        f.creatorVersion(2, dispatches(f.app + ".svc.logger/deliver", f.app + ".svc.logger/extra"));
        refused(f.req().version(1).set("path", "/extra").post(http), 403, "DISPATCH_NOT_DECLARED");
        assertThat(f.jobsFrom()).isZero();
    }

    /// Go `TestDispatch_TargetOfAnotherApplicationIsRefused`: a declaration naming another
    /// application's function (publish refuses it; the route does not rely on that), and an
    /// address that claims the application but whose row is another application's. Mutant: drop
    /// either check.
    @Test
    void aTargetOfAnotherApplicationIsRefusedEvenWhenItsAddressClaimsTheApplication() {
        var f = FunctionDispatchFixture.create();
        var other = FunctionDispatchFixture.create();
        f.creatorVersion(2, dispatches(other.app + ".svc.logger/deliver", f.app + ".svc.sneaky/deliver"));
        refused(f.req().version(2).set("target", other.app + ".svc.logger").post(http), 403, "DISPATCH_TARGET_NOT_OWNED");

        Function sneaky = FunctionDispatchFixture.function(other.appId, f.app, "sneaky", new FunctionOwner.Platform());
        FunctionDispatchFixture.promote(sneaky,
                FunctionDispatchFixture.version(sneaky, 1, f.pool, FunctionDispatchFixture.endpoint("webhook"), "[]"));
        var r = f.req().version(2).set("target", f.app + ".svc.sneaky").post(http);
        refused(r, 403, "DISPATCH_TARGET_NOT_OWNED");
        assertThat(FunctionDispatchFixture.body(r).path("message").asString())
                .isEqualTo("dispatch target " + f.app + ".svc.sneaky is not a function of application " + f.app);
        assertThat(f.jobsFrom()).isZero();
    }

    /// Go `TestDispatch_ForeignTargetDoesNotLeakExistence`: refused as not owned before any lookup.
    @Test
    void aForeignTargetIsNotOwnedEvenWhenNoSuchFunctionExists() {
        var f = FunctionDispatchFixture.create();
        f.creatorVersion(2, dispatches("nobodys.svc.ghost/deliver"));
        refused(f.req().version(2).set("target", "nobodys.svc.ghost").post(http), 403, "DISPATCH_TARGET_NOT_OWNED");
    }

    /// Go `TestDispatch_TargetOfAnotherClientIsRefused`: client to another client, and platform to a
    /// client. Mutant: compare the application only.
    @Test
    void aTargetOfAnotherOwnerIsRefused() {
        String a = "cl" + RUN + "a";
        String b = "cl" + RUN + "b";
        var clientToClient = FunctionDispatchFixture.create(new FunctionOwner.Client(a), new FunctionOwner.Client(b));
        refused(clientToClient.req().post(http), 403, "DISPATCH_TARGET_CLIENT_MISMATCH");
        assertThat(clientToClient.jobsFrom()).isZero();
        var platformToClient = FunctionDispatchFixture.create(new FunctionOwner.Platform(), new FunctionOwner.Client(b));
        var r = platformToClient.req().post(http);
        refused(r, 403, "DISPATCH_TARGET_CLIENT_MISMATCH");
        assertThat(FunctionDispatchFixture.body(r).path("message").asString()).isEqualTo("dispatch target "
                + platformToClient.app + ".svc.logger belongs to a different client than " + platformToClient.creator.address());
        assertThat(platformToClient.jobsFrom()).isZero();
        var clientToPlatform = FunctionDispatchFixture.create(new FunctionOwner.Client(a), new FunctionOwner.Platform());
        refused(clientToPlatform.req().post(http), 403, "DISPATCH_TARGET_CLIENT_MISMATCH");
    }

    /// Go `TestDispatch_TargetMissing`.
    @Test
    void aTargetThatDoesNotExistIsNotFound() {
        var f = FunctionDispatchFixture.create();
        f.creatorVersion(2, dispatches(f.app + ".svc.ghost/deliver"));
        var r = f.req().version(2).set("target", f.app + ".svc.ghost").post(http);
        refused(r, 404, "DISPATCH_TARGET_NOT_FOUND");
        assertThat(FunctionDispatchFixture.body(r).path("message").asString()).isEqualTo("no function " + f.app + ".svc.ghost exists");
    }

    /// Go `TestDispatch_TargetCannotTakeASignedPost`: no live version, a `platform` endpoint at the
    /// path, nothing at the path; and (this port) a disabled target, which no host serves.
    /// Mutants: accept a non-webhook endpoint, or the newest version instead of the live one.
    @Test
    void aTargetThatCannotTakeASignedPostIsUnavailable() {
        var f = FunctionDispatchFixture.create();
        Function noLive = FunctionDispatchFixture.function(f.appId, f.app, "nolive", new FunctionOwner.Platform());
        FunctionDispatchFixture.version(noLive, 1, f.pool, FunctionDispatchFixture.endpoint("webhook"), "[]");
        f.liveFunction("plat", "platform");
        f.liveFunction("bare", "webhook");
        Function disabled = f.liveFunction("off", "webhook");
        FunctionDispatchFixture.UOW.inTransaction(tx -> {
            FunctionDispatchFixture.FUNCTIONS.persist(disabled.disable(Instant.now()), tx.dbTx());
            return null;
        });
        f.creatorVersion(2, dispatches(f.app + ".svc.nolive/deliver", f.app + ".svc.plat/deliver",
                f.app + ".svc.bare/missing", f.app + ".svc.off/deliver"));
        Map<String, String> reasons = new java.util.LinkedHashMap<>();
        reasons.put("nolive|/deliver", "function " + f.app + ".svc.nolive has no live version to deliver to");
        reasons.put("plat|/deliver", "function " + f.app + ".svc.plat's endpoint /deliver is not a webhook endpoint, so it "
                + "cannot verify the delivery's signature");
        reasons.put("bare|/missing", "function " + f.app + ".svc.bare's live version has no endpoint accepting POST /missing");
        reasons.put("off|/deliver", "function " + f.app + ".svc.off is disabled");
        for (var e : reasons.entrySet()) {
            String[] tp = e.getKey().split("\\|");
            var r = f.req().version(2).set("target", f.app + ".svc." + tp[0]).set("path", tp[1]).post(http);
            refused(r, 409, "DISPATCH_TARGET_UNAVAILABLE");
            assertThat(FunctionDispatchFixture.body(r).path("message").asString()).isEqualTo(e.getValue());
        }
        assertThat(f.jobsFrom()).isZero();
    }

    /// Go `TestDispatch_FieldValidation`, case for case, plus the code's 255-byte limit and a
    /// value's byte (not character) count. Each is a 400 with Go's code and writes nothing.
    @Test
    void everyFieldRuleIsAValidationRefusal() {
        var f = FunctionDispatchFixture.create();
        record Case(String name, FunctionDispatchFixture.Req req, String code) {
        }
        List<String> many = new ArrayList<>();
        for (int i = 0; i <= FunctionDispatch.MAX_METADATA; i++) {
            many.add("k" + i);
            many.add("v");
        }
        var cases = List.of(
                new Case("foreign code", f.req().set("code", "other:x:y:z"), "DISPATCH_CODE_NOT_OWNED"),
                new Case("code whitespace", f.req().set("code", f.app + ":x y"), "DISPATCH_CODE_NOT_OWNED"),
                new Case("code over 255", f.req().set("code", f.app + ":" + "c".repeat(256)), "DISPATCH_CODE_NOT_OWNED"),
                new Case("code is the app with no colon", f.req().set("code", f.app + "x"), "DISPATCH_CODE_NOT_OWNED"),
                new Case("bad mode", f.req().set("mode", "FAST"), "DISPATCH_MODE_INVALID"),
                new Case("lower-case mode", f.req().set("mode", "immediate"), "DISPATCH_MODE_INVALID"),
                new Case("negative retries", f.req().set("maxRetries", -1), "DISPATCH_MAX_RETRIES_INVALID"),
                new Case("zero timeout", f.req().set("timeoutSeconds", 0), "DISPATCH_TIMEOUT_INVALID"),
                new Case("not json", f.req().payload("not json"), "DISPATCH_PAYLOAD_NOT_JSON"),
                new Case("trailing json", f.req().payload("{} x"), "DISPATCH_PAYLOAD_NOT_JSON"),
                new Case("empty payload", f.req().payload(""), "DISPATCH_PAYLOAD_NOT_JSON"),
                new Case("+json type", f.req().set("contentType", "application/vnd.x+json; charset=utf-8").payload("nope"),
                        "DISPATCH_PAYLOAD_NOT_JSON"),
                new Case("not utf8", f.req().set("contentType", "application/octet-stream")
                        .payloadBytes(new byte[]{(byte) 0xff, (byte) 0xfe}), "DISPATCH_PAYLOAD_NOT_TEXT"),
                new Case("encoded surrogate", f.req().set("contentType", "text/plain")
                        .payloadBytes(new byte[]{(byte) 0xed, (byte) 0xa0, (byte) 0x80}), "DISPATCH_PAYLOAD_NOT_TEXT"),
                new Case("too large", f.req().set("contentType", "text/plain")
                        .payload("x".repeat(FunctionDispatch.MAX_PAYLOAD_BYTES + 1)), "DISPATCH_PAYLOAD_TOO_LARGE"),
                new Case("reserved metadata", f.req().metadata("fn.address", "forged"), "DISPATCH_METADATA_RESERVED"),
                new Case("reserved upper", f.req().metadata("FN.x", "forged"), "DISPATCH_METADATA_RESERVED"),
                new Case("empty key", f.req().metadata(" ", "v"), "DISPATCH_METADATA_INVALID"),
                new Case("duplicate key", f.req().metadata("a", "1", "a ", "2"), "DISPATCH_METADATA_INVALID"),
                new Case("long key", f.req().metadata("k".repeat(101), "v"), "DISPATCH_METADATA_INVALID"),
                new Case("long value in bytes", f.req().metadata("k", "é".repeat(501)), "DISPATCH_METADATA_INVALID"),
                new Case("too many", f.req().metadata(many.toArray(String[]::new)), "DISPATCH_METADATA_TOO_MANY"),
                new Case("long correlation", f.req().set("correlationId", "c".repeat(101)), "DISPATCH_CORRELATION_TOO_LONG"),
                new Case("long request correlation", f.req().requestCorrelation("c".repeat(101)), "DISPATCH_CORRELATION_TOO_LONG"));
        for (Case c : cases) {
            var r = c.req().post(http);
            assertThat(r.statusCode()).as(c.name() + ": " + r.body()).isEqualTo(400);
            assertThat(FunctionDispatchFixture.body(r).path("error").asString()).as(c.name()).isEqualTo(c.code());
        }
        assertThat(FunctionDispatchFixture.body(f.req().set("contentType", "text/plain")
                .payload("x".repeat(FunctionDispatch.MAX_PAYLOAD_BYTES + 1)).post(http)).path("message").asString())
                .isEqualTo("the dispatch payload is over 256 KiB");
        assertThat(f.jobsFrom()).isZero();
        // The limits are inclusive: exactly 256 KiB, 50 entries, 100-byte key, 1000-byte value, 100-byte correlation.
        many.subList(many.size() - 2, many.size()).clear();
        created(f.req().set("contentType", "text/plain").payload("x".repeat(FunctionDispatch.MAX_PAYLOAD_BYTES))
                .metadata(many.toArray(String[]::new)).set("correlationId", "c".repeat(100)).post(http));
        created(f.req().metadata("k".repeat(100), "é".repeat(500)).post(http));
    }

    /// Go `TestDispatch_RequiresTheRunnerRole`: an anchor without the host permission, no
    /// credential at all (401 here, as on every control route), and a non-anchor holding the
    /// permission.
    @Test
    void onlyAnAnchorHoldingTheHostPermissionMayCall() {
        var f = FunctionDispatchFixture.create();
        String body = f.req().json();
        assertThat(http.post("/control/functions/dispatch-jobs", body, Authenticator.TEST_PRINCIPAL, "prn_x_" + RUN,
                Authenticator.TEST_SCOPE, "ANCHOR", Authenticator.TEST_PERMISSIONS, "platform:function:function:view")
                .statusCode()).isEqualTo(403);
        assertThat(http.post("/control/functions/dispatch-jobs", body).statusCode()).isEqualTo(401);
        assertThat(http.post("/control/functions/dispatch-jobs", body, Authenticator.TEST_PRINCIPAL, "prn_c_" + RUN,
                Authenticator.TEST_SCOPE, "CLIENT", Authenticator.TEST_CLIENTS, "cl" + RUN + "z",
                Authenticator.TEST_PERMISSIONS, "platform:function:host:control").statusCode())
                .as("the control plane is anchor-scoped").isEqualTo(403);
        assertThat(f.jobsFrom()).isZero();
    }

    /// Go `TestDispatch_UnknownFunctionAndVersion`, on this port's wire: an unknown host, an
    /// address or a version the host does not serve, and a call with no target.
    @Test
    void anUnservedFunctionOrVersionAndAMissingTargetAreRefused() {
        var f = FunctionDispatchFixture.create();
        refused(f.req().top(n -> n.put("hostId", "host-nobody-" + RUN)).post(http), 409, "HOST_UNKNOWN");
        refused(f.req().top(n -> n.put("address", f.app + ".svc.missing")).post(http), 409, "FUNCTION_NOT_SERVED_BY_HOST");
        refused(f.req().version(9).post(http), 409, "FUNCTION_NOT_SERVED_BY_HOST");
        refused(f.req().set("target", null).post(http), 400, "DISPATCH_TARGET_REQUIRED");
        refused(f.req().set("path", " ").post(http), 400, "DISPATCH_TARGET_REQUIRED");
        refused(f.req().top(n -> {
            n.remove("dispatch");
            return n;
        }).post(http), 400, "DISPATCH_TARGET_REQUIRED");
        assertThat(f.jobsFrom()).isZero();
    }

    /// A version the host serves only as the newest published candidate (not live) may dispatch,
    /// as it may emit; a version that is neither live nor the newest is not served. Mutant:
    /// check the declaration of a version the host does not serve.
    @Test
    void theHostsServedVersionIsTheOneChecked() {
        var f = FunctionDispatchFixture.create();
        f.creatorVersion(2, dispatches(f.app + ".svc.logger/extra"));
        refused(f.req().version(2).set("path", "/extra").post(http), 409, "DISPATCH_TARGET_UNAVAILABLE");
        f.creatorVersion(3, dispatches(f.app + ".svc.logger/deliver"));
        refused(f.req().version(2).post(http), 409, "FUNCTION_NOT_SERVED_BY_HOST");
        created(f.req().version(3).post(http));
        created(f.req().version(1).post(http));
    }

    /// A platform function's job belongs to no client; the payload survives base64 byte for byte.
    @Test
    void aPlatformFunctionsJobHasNoClientAndItsPayloadIsTheBytesSent() {
        var f = FunctionDispatchFixture.create();
        DispatchJob job = created(f.req().payload("{\"é\": \"✓\" , \"a\":[1, 2]}").post(http));
        assertThat(job.clientId()).isNull();
        assertThat(job.payload()).isEqualTo("{\"é\": \"✓\" , \"a\":[1, 2]}");
        assertThat(job.connectionId()).isEqualTo(f.connection.id());
    }
}
