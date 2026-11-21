package io.flowcatalyst.fnhost.context;

import io.flowcatalyst.fnhost.reconcile.ControlPlane;
import io.flowcatalyst.fnhost.reconcile.FakeControlPlane;
import io.flowcatalyst.function.DispatchJob;
import io.flowcatalyst.function.DispatchResult;
import io.flowcatalyst.platform.function.ClientCeilings;
import io.flowcatalyst.platform.function.FunctionAddress;
import io.flowcatalyst.platform.function.FunctionLimits;
import io.flowcatalyst.platform.function.Manifest;
import io.flowcatalyst.platform.function.Runtime;
import io.flowcatalyst.platform.shared.json.Json;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// [ControlPlaneDispatcher] (`docs/spec/function-context.md` §3a): what it refuses before calling
/// the platform, and what it sends when it calls.
class ControlPlaneDispatcherTest {

    private static final FunctionAddress ADDRESS = FunctionAddress.parse("billing.svc.creator");

    private static Manifest manifest() {
        return Manifest.parseStrict(Json.MAPPER.readTree("""
                {"runtime":"jvm","entrypoint":"com.acme.Fn","dispatches":[
                  {"target":"billing.svc.logger","path":"/deliver","connection":"billing-conn"}]}"""),
                Runtime.JVM, FunctionLimits.defaults(), ClientCeilings.of(FunctionLimits.defaults()));
    }

    /// A call for what the loaded version does not declare is refused with the platform's own code,
    /// and the platform is not called. Mutant: skip the local check (the fake would answer
    /// `Dispatched`).
    @Test
    void anUndeclaredTargetIsRefusedWithoutCallingThePlatform() {
        var fake = new FakeControlPlane();
        var dispatcher = new ControlPlaneDispatcher(fake, "host-1", ADDRESS, 3, manifest());

        DispatchResult result = dispatcher.dispatch(DispatchJob.to("billing.svc.logger", "/other").build());

        assertThat(result).isEqualTo(new DispatchResult.Refused("DISPATCH_NOT_DECLARED", 403,
                "dispatch target billing.svc.logger/other is not declared in this version's dispatches"));
        assertThat(fake.dispatches()).isEmpty();
        assertThat(dispatcher.dispatch(DispatchJob.to("other.svc.logger", "/deliver").build()))
                .isInstanceOf(DispatchResult.Refused.class);
        assertThat(fake.dispatches()).isEmpty();
    }

    /// Mutant: drop the size check, or make it exclusive of the limit.
    @Test
    void aPayloadOver256KiBIsRefusedWithoutCallingThePlatform() {
        var fake = new FakeControlPlane();
        var dispatcher = new ControlPlaneDispatcher(fake, "host-1", ADDRESS, 3, manifest());

        assertThat(dispatcher.dispatch(DispatchJob.to("billing.svc.logger", "/deliver")
                .payload(new byte[256 * 1024 + 1]).build()))
                .isEqualTo(new DispatchResult.Refused("DISPATCH_PAYLOAD_TOO_LARGE", 400, "the dispatch payload is over 256 KiB"));
        assertThat(fake.dispatches()).isEmpty();
        assertThat(dispatcher.dispatch(DispatchJob.to("billing.svc.logger", "/deliver")
                .payload(new byte[256 * 1024]).build())).isEqualTo(new DispatchResult.Dispatched("job_fake"));
    }

    /// A declared call names this loaded version and carries the invocation's id and correlation
    /// default; the platform's answer, a refusal included, is the function's result. Mutant: send
    /// the event's correlation as the job's own, or drop the invocation id.
    @Test
    void aDeclaredCallNamesTheVersionAndTheInvocationAndReturnsThePlatformsAnswer() throws Exception {
        var fake = new FakeControlPlane();
        var dispatcher = new ControlPlaneDispatcher(fake, "host-1", ADDRESS, 3, manifest());
        DispatchJob job = DispatchJob.to("billing.svc.logger", "/deliver").subject("s").build();

        DispatchResult inside = ScopedValue.where(InvocationEmitDefaults.CURRENT,
                        new InvocationEmitDefaults.Defaults("corr-9", "evt-1", "inv-9"))
                .call(() -> dispatcher.dispatch(job));

        assertThat(inside).isEqualTo(new DispatchResult.Dispatched("job_fake"));
        ControlPlane.DispatchRequest sent = fake.dispatches().getFirst();
        assertThat(sent).isEqualTo(new ControlPlane.DispatchRequest("host-1", ADDRESS, 3, "inv-9", "corr-9", job));

        fake.dispatchAnswers(r -> new DispatchResult.Refused("CONNECTION_NOT_FOUND", 404, "no connection billing-conn"));
        assertThat(dispatcher.dispatch(job)).isEqualTo(
                new DispatchResult.Refused("CONNECTION_NOT_FOUND", 404, "no connection billing-conn"));
        assertThat(fake.dispatches().getLast().invocationId()).as("outside an invocation there is none").isNull();
        assertThat(fake.dispatches().getLast().requestCorrelationId()).isNull();
    }
}
