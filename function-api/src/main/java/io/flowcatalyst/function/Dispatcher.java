package io.flowcatalyst.function;

/// Creates dispatch jobs on a function's behalf, through the host
/// (`docs/spec/function-context.md` §3a): no platform credential is handed to the function, and
/// a job may only go to a webhook endpoint its own manifest declares under `dispatches`, of a
/// function of its own application. The declaration, not the call, decides the connection the
/// job is delivered (and signed) through and the dispatch pool it waits in.
public interface Dispatcher {

    /// Asks the platform to create `job`, answering [DispatchResult.Dispatched] with the new job's
    /// id, or [DispatchResult.Refused] when the platform refused it (not declared, a target that
    /// cannot take a signed delivery, an unknown connection or pool, a field rule) or could not be
    /// reached. Never throws for either (owner ruling 2026-09-25, backlog item 11).
    DispatchResult dispatch(DispatchJob job);
}
