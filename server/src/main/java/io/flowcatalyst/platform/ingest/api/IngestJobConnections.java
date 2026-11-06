package io.flowcatalyst.platform.ingest.api;

import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.dispatchjob.DispatchJob;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.subscription.Subscription;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/// Resolves and checks the `connectionId` an SDK-created dispatch job names
/// (Go `sdk.JobConnections`, `docs/wire-contract.md` "Dispatch-job
/// connection"), memoised for the life of one request: a batch of jobs for
/// one connection costs one lookup. Not thread-safe; build one per request.
///
/// The connection is the job's own (`connection_id`): pausing it holds the
/// job `PENDING`, and with no subscription it is the connection's service
/// account that signs the delivery (`DeliveryCredentials`, step 2b). The rules:
///
///   - it must exist: `400 CONNECTION_NOT_FOUND`;
///   - it must be in the job's scope, the rule a subscription sync holds a
///     `connectionId` to ([Connection#scopeProblem]): global or the job's own
///     client, shared or the job's own application (the first segment of its
///     `code`). The job's client and application are themselves checked
///     against the caller, so the connection is one the caller reaches:
///     `400 CONNECTION_SCOPE_MISMATCH`;
///   - if the job also names a subscription, the subscription's connection
///     must be this one (a subscription's job is signed through the
///     subscription, so a different `connectionId` would be silently
///     ignored): `400 CONNECTION_MISMATCH`;
///   - its status is NOT checked: a `PAUSED` connection holds work, so the
///     job is created and waits.
final class IngestJobConnections {

    private final Function<String, Optional<Connection>> connections;
    private final Function<String, Optional<Subscription>> subscriptions;
    private final Map<String, Optional<Connection>> cache = new HashMap<>();

    IngestJobConnections(Function<String, Optional<Connection>> connections,
                         Function<String, Optional<Subscription>> subscriptions) {
        this.connections = connections;
        this.subscriptions = subscriptions;
    }

    /// `job` delivered through `connectionId` (absent, `null` or blank is none), or a 400. `job`'s
    /// client and code must already be final.
    DispatchJob apply(DispatchJob job, String connectionId) {
        if (IngestClients.nonBlank(connectionId) == null) {
            return job.withConnectionId(null);
        }
        String id = connectionId.strip();
        Connection connection = cache.computeIfAbsent(id, connections).orElse(null);
        if (connection == null) {
            throw HttpError.badRequest("CONNECTION_NOT_FOUND", "Connection not found: " + id);
        }
        String problem = connection.scopeProblem(IngestAppScope.firstSegment(job.code()), job.clientId());
        if (problem != null) {
            throw HttpError.badRequest("CONNECTION_SCOPE_MISMATCH",
                    "connection " + id + " " + problem + " than dispatch job " + job.code());
        }
        String subscriptionId = IngestClients.nonBlank(job.subscriptionId());
        if (subscriptionId != null) {
            String subscriptionConnection = subscriptions.apply(subscriptionId).map(Subscription::connectionId).orElse(null);
            if (subscriptionConnection == null || !subscriptionConnection.equals(connection.id())) {
                throw HttpError.badRequest("CONNECTION_MISMATCH", "connectionId " + id + " is not the connection of subscription "
                        + subscriptionId + "; a subscription's job is delivered through the subscription's connection");
            }
        }
        return job.withConnectionId(connection.id());
    }
}
