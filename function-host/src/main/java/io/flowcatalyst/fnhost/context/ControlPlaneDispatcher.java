package io.flowcatalyst.fnhost.context;

import io.flowcatalyst.fnhost.reconcile.ControlPlane;
import io.flowcatalyst.function.DispatchJob;
import io.flowcatalyst.function.DispatchResult;
import io.flowcatalyst.function.Dispatcher;
import io.flowcatalyst.platform.function.FunctionAddress;
import io.flowcatalyst.platform.function.Manifest;

import java.util.Objects;

/// [Dispatcher] over [ControlPlane#dispatch] (spec `function-context.md` §3a): one
/// `POST /control/functions/dispatch-jobs` per call, naming this loaded version (host, address,
/// version) so the platform checks the call against the version it actually serves, and carrying
/// the invocation's id and correlation default ([InvocationEmitDefaults], bound per invocation by
/// [io.flowcatalyst.fnhost.http.InvocationRunner]; `null` outside one).
///
/// Before calling, it refuses what the platform would refuse without looking anything up (Go's
/// runner does the same): a `(target, path)` this version's manifest does not declare
/// (`DISPATCH_NOT_DECLARED`, 403) and a payload over 256 KiB (`DISPATCH_PAYLOAD_TOO_LARGE`, 400),
/// with the platform's own codes and messages, so a function branches on one vocabulary. The
/// platform repeats both checks and decides everything else.
final class ControlPlaneDispatcher implements Dispatcher {

    static final int MAX_PAYLOAD_BYTES = 256 * 1024;

    private final ControlPlane controlPlane;
    private final String hostId;
    private final FunctionAddress address;
    private final int version;
    private final Manifest manifest;

    ControlPlaneDispatcher(ControlPlane controlPlane, String hostId, FunctionAddress address, int version,
                           Manifest manifest) {
        this.controlPlane = Objects.requireNonNull(controlPlane, "controlPlane");
        this.hostId = Objects.requireNonNull(hostId, "hostId");
        this.address = Objects.requireNonNull(address, "address");
        this.version = version;
        this.manifest = Objects.requireNonNull(manifest, "manifest");
    }

    @Override
    public DispatchResult dispatch(DispatchJob job) {
        Objects.requireNonNull(job, "job");
        if (manifest.dispatchFor(job.target(), job.path()).isEmpty()) {
            return new DispatchResult.Refused("DISPATCH_NOT_DECLARED", 403,
                    "dispatch target " + job.target() + job.path() + " is not declared in this version's dispatches");
        }
        byte[] payload = job.payload();
        if (payload != null && payload.length > MAX_PAYLOAD_BYTES) {
            return new DispatchResult.Refused("DISPATCH_PAYLOAD_TOO_LARGE", 400, "the dispatch payload is over 256 KiB");
        }
        InvocationEmitDefaults.Defaults defaults = InvocationEmitDefaults.current();
        return controlPlane.dispatch(new ControlPlane.DispatchRequest(hostId, address, version, defaults.invocationId(),
                defaults.correlationId(), job));
    }
}
