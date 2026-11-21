package io.flowcatalyst.fnhost.reconcile;

import io.flowcatalyst.function.DispatchJob;
import io.flowcatalyst.function.DispatchResult;
import io.flowcatalyst.function.EmitResult;
import io.flowcatalyst.platform.function.DnsLabel;
import io.flowcatalyst.platform.function.FunctionAddress;

import java.util.List;
import java.util.Objects;

/// The platform surface a function host talks to (`docs/spec/function-api.md`
/// §6, `function-context.md` §3): the desired-state document, the
/// heartbeat, and emitting events and creating dispatch jobs on a loaded function's behalf.
/// [HttpControlPlane] is the real implementation; tests script a fake one
/// (`docs/spec/function-host-reconciler.md` §3).
public interface ControlPlane {

    /// `GET /control/functions/desired-state?pool=<pool>`, `If-None-Match:
    /// <knownEtag>` when `knownEtag` is not `null`.
    ///
    /// @throws ControlPlaneException the request could not be completed —
    ///                                the caller keeps serving what is
    ///                                already loaded (spec §1.2 step 1)
    Fetched desiredState(DnsLabel pool, String knownEtag) throws ControlPlaneException;

    /// `POST /control/functions/heartbeat`.
    ///
    /// @throws ControlPlaneException the request could not be completed — a
    ///                                failed heartbeat is a WARN at the call
    ///                                site, never an exception out of the
    ///                                reconcile loop (spec §1.2 step 5)
    void heartbeat(HeartbeatReport report) throws ControlPlaneException;

    /// `POST /control/functions/events` (spec §3): emits one function's
    /// batch of events, on its behalf, over this host's own credential.
    ///
    /// Answers [EmitResult.Emitted] with the first result's id on a 2xx, else
    /// [EmitResult.Refused]: a non-2xx from the platform carries its code and
    /// status verbatim, a transport failure is `UNAVAILABLE`/503. Never throws
    /// for either (owner ruling 2026-09-25, backlog item 11).
    EmitResult emit(EmitRequest request);

    /// `POST /control/functions/dispatch-jobs` (`function-context.md` §3a): creates one dispatch
    /// job on a loaded function's behalf, over this host's own credential.
    ///
    /// Answers [DispatchResult.Dispatched] with the platform's `jobId` on a 2xx, else
    /// [DispatchResult.Refused]: a non-2xx carries the platform's code and status verbatim, a
    /// transport failure is `UNAVAILABLE`/503. Never throws for either.
    DispatchResult dispatch(DispatchRequest request);

    /// One `POST /control/functions/dispatch-jobs` call: `version` is the loaded version this host
    /// is speaking for, `invocationId` and `requestCorrelationId` the calling invocation's (either
    /// may be `null` outside an invocation).
    record DispatchRequest(String hostId, FunctionAddress address, int version, String invocationId,
                           String requestCorrelationId, DispatchJob job) {
        public DispatchRequest {
            Objects.requireNonNull(hostId, "hostId");
            Objects.requireNonNull(address, "address");
            Objects.requireNonNull(job, "job");
        }
    }

    /// One `POST /control/functions/events` call (spec §3): `version` is
    /// the loaded version this host is speaking for.
    record EmitRequest(String hostId, FunctionAddress address, int version, List<EmitItem> events) {
        public EmitRequest {
            Objects.requireNonNull(hostId, "hostId");
            Objects.requireNonNull(address, "address");
            events = List.copyOf(events);
        }
    }

    /// One event of an [EmitRequest]'s batch (always a batch of one, spec
    /// §3: "one POST (batch of one)"). `data` is the event's `data` member,
    /// as raw JSON text.
    record EmitItem(String type, String subject, String dedupId, String data, String correlationId,
                     String causationId, String messageGroup) {
        public EmitItem {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(dedupId, "dedupId");
            if (dedupId.isBlank()) {
                throw new IllegalArgumentException("dedupId must not be blank");
            }
        }
    }

    /// The outcome of one [#desiredState] call (spec §1.1).
    sealed interface Fetched permits Fetched.NotModified, Fetched.Changed {

        /// `304`: the caller's `knownEtag` is still current — nothing to
        /// re-prepare, re-load or unload this cycle (spec §1.2 step 1).
        record NotModified() implements Fetched {
        }

        /// `200`, with a fresh `ETag` and the parsed document.
        record Changed(String etag, DesiredDocument document) implements Fetched {
            public Changed {
                Objects.requireNonNull(etag, "etag");
                Objects.requireNonNull(document, "document");
            }
        }
    }
}
