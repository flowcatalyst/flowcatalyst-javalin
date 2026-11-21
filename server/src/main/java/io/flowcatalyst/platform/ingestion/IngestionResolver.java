package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.application.ApplicationRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.connection.Connection;
import io.flowcatalyst.platform.connection.ConnectionRepository;
import io.flowcatalyst.platform.dispatchpool.DispatchPool;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolRepository;
import io.flowcatalyst.platform.dispatchpool.DispatchPoolStatus;
import io.flowcatalyst.platform.eventtype.EventType;
import io.flowcatalyst.platform.eventtype.EventTypeRepository;
import io.flowcatalyst.platform.eventtype.EventTypeStatus;
import io.flowcatalyst.platform.serviceaccount.ServiceAccount;
import io.flowcatalyst.platform.serviceaccount.ServiceAccountRepository;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/// Checks the references an ingestion makes and turns codes into records
/// (`docs/spec/ingestion.md` §8.8). The operations call it at save, so a bad
/// reference is a 400 then, not a failure in a runtime later. Nothing stores
/// what it resolves: the target keeps its codes, so a definition file ports
/// between environments.
///
/// The delivery URL is not checked here beyond the definition's own
/// `http(s)://` with a host: delivery URLs are the operator's own (owner ruling
/// 2026-09-25, `docs/backlog.md` "SSRF policy for delivery URLs": "leave as
/// is"). Go also refuses an embedded login, a loopback name and an IP literal
/// that is loopback, link-local, unspecified, multicast, private or reserved
/// (its `netguard.Default`); see §8.8.
public final class IngestionResolver {

    /// A target's codes as ids. `eventTypeId` for an event target; the others for a dispatch job's.
    public record ResolvedTarget(String eventTypeId, String poolId, String connectionId, String serviceAccountId) {
    }

    private final ApplicationRepository applications;
    private final ClientRepository clients;
    private final DispatchPoolRepository pools;
    private final ConnectionRepository connections;
    private final ServiceAccountRepository serviceAccounts;
    private final EventTypeRepository eventTypes;

    public IngestionResolver(ApplicationRepository applications, ClientRepository clients, DispatchPoolRepository pools,
                             ConnectionRepository connections, ServiceAccountRepository serviceAccounts,
                             EventTypeRepository eventTypes) {
        this.applications = Objects.requireNonNull(applications, "applications");
        this.clients = Objects.requireNonNull(clients, "clients");
        this.pools = Objects.requireNonNull(pools, "pools");
        this.connections = Objects.requireNonNull(connections, "connections");
        this.serviceAccounts = Objects.requireNonNull(serviceAccounts, "serviceAccounts");
        this.eventTypes = Objects.requireNonNull(eventTypes, "eventTypes");
    }

    private static UseCaseException invalid(String code, String message) {
        return UseCaseException.validation(code, message);
    }

    /// The owning application by code: it must exist, be of type
    /// `INTEGRATION`, and be active (400 `INGESTION_APPLICATION_INVALID`, in that order).
    public Application application(String code) {
        Application app = applications.findByCode(code).orElseThrow(() ->
                invalid("INGESTION_APPLICATION_INVALID", "no application with code " + GoText.quote(code)));
        if (!app.isIntegration()) {
            throw invalid("INGESTION_APPLICATION_INVALID", "application " + GoText.quote(code) + " is not of type INTEGRATION");
        }
        if (!app.active()) {
            throw invalid("INGESTION_APPLICATION_INVALID", "application " + GoText.quote(code) + " is not active");
        }
        return app;
    }

    /// An existing ingestion's application by id, not checked for being
    /// active: a deactivated application does not freeze the ingestions it owns.
    public Optional<Application> applicationById(String id) {
        return applications.findById(id);
    }

    /// A client by its id (a `clt_` prefix) or its identifier (400 `INGESTION_CLIENT_INVALID`).
    public Client client(String idOrIdentifier) {
        Optional<Client> c = isClientId(idOrIdentifier)
                ? clients.findById(idOrIdentifier)
                : clients.findByIdentifier(idOrIdentifier);
        return c.orElseThrow(() -> invalid("INGESTION_CLIENT_INVALID", "no client " + GoText.quote(idOrIdentifier)));
    }

    /// Every client, whatever its status, by identifier: what a definition
    /// for every client is applied for (the sets slice).
    public List<Client> clients() {
        return clients.findAll().stream().sorted(Comparator.comparing(Client::identifier)).toList();
    }

    /// Go `ids.ParseClientID`: the client prefix and something after it.
    private static boolean isClientId(String s) {
        return s != null && s.length() > "clt_".length() && s.startsWith("clt_");
    }

    /// Checks the target of an ingestion of this application and client and
    /// answers its references as ids (400 `INGESTION_TARGET_INVALID`).
    ///
    /// An event target names an event type that exists and is not archived.
    /// A dispatch job's code belongs to the ingestion's own application (the
    /// batch dispatch API's rule for an application's credential, so an
    /// ingestion cannot make jobs that read as another application's); its
    /// pool is the client's, else one of no client, and active; its connection
    /// the most specific by scope; its service account the application's own,
    /// active and reaching the client. A connection and a service account
    /// exclude each other.
    public ResolvedTarget target(String applicationCode, String clientId, Target t) {
        if (t.isEvent()) {
            EventType et = eventTypes.findByCode(t.code()).orElseThrow(() ->
                    invalid("INGESTION_TARGET_INVALID", "target.code: no event type with code " + GoText.quote(t.code())));
            if (et.status() == EventTypeStatus.ARCHIVED) {
                throw invalid("INGESTION_TARGET_INVALID", "target.code: event type " + GoText.quote(t.code()) + " is archived");
            }
            return new ResolvedTarget(et.id(), null, null, null);
        }

        String owner = t.code().contains(":") ? t.code().substring(0, t.code().indexOf(':')) : t.code();
        if (!equalFold(owner, applicationCode)) {
            throw invalid("INGESTION_TARGET_INVALID", "target.code: " + GoText.quote(t.code()) + " belongs to application "
                    + GoText.quote(owner) + "; an ingestion of " + GoText.quote(applicationCode) + " makes jobs of its own application only");
        }
        if (t.connection() != null && t.serviceAccount() != null) {
            throw invalid("INGESTION_TARGET_INVALID",
                    "target.serviceAccount may not be set with a connection: the connection's service account signs");
        }

        // A pool of the ingestion's client first, then a pool of no client, which every client may use.
        DispatchPool pool = pools.findByCode(t.pool(), clientId).or(() -> pools.findByCode(t.pool(), null)).orElseThrow(() ->
                invalid("INGESTION_TARGET_INVALID", "target.pool: no dispatch pool with code " + GoText.quote(t.pool()) + " usable by this client"));
        if (pool.status() != DispatchPoolStatus.ACTIVE) {
            throw invalid("INGESTION_TARGET_INVALID", "target.pool: dispatch pool " + GoText.quote(t.pool()) + " is "
                    + pool.status().name().toLowerCase(Locale.ROOT));
        }

        String connectionId = null;
        if (t.connection() != null) {
            connectionId = findConnection(t.connection(), applicationCode, clientId).map(Connection::id).orElseThrow(() ->
                    invalid("INGESTION_TARGET_INVALID", "target.connection: no connection with code " + GoText.quote(t.connection())
                            + " usable by this application and client"));
        }
        String serviceAccountId = t.serviceAccount() == null ? null : signer(t.serviceAccount(), applicationCode, clientId);
        return new ResolvedTarget(null, pool.id(), connectionId, serviceAccountId);
    }

    /// A target's explicit service account signs the jobs, so it must be one of
    /// the ingestion's application's own accounts and reach the client. One
    /// linked to no client reaches all of its application's clients, acceptable
    /// only because it is bound to this application; a platform account (bound
    /// to none) or another application's is refused.
    private String signer(String code, String applicationCode, String clientId) {
        ServiceAccount sa = serviceAccounts.findByCode(code).orElseThrow(() ->
                invalid("INGESTION_TARGET_INVALID", "target.serviceAccount: no service account with code " + GoText.quote(code)));
        if (!sa.active()) {
            throw invalid("INGESTION_TARGET_INVALID", "target.serviceAccount: service account " + GoText.quote(code) + " is not active");
        }
        if (sa.applicationId() == null) {
            throw invalid("INGESTION_TARGET_INVALID", "target.serviceAccount: service account " + GoText.quote(code)
                    + " belongs to no application; use one of application " + GoText.quote(applicationCode) + "'s");
        }
        Optional<Application> app = applications.findByCode(applicationCode);
        if (app.isEmpty() || !sa.applicationId().equals(app.get().id())) {
            throw invalid("INGESTION_TARGET_INVALID", "target.serviceAccount: service account " + GoText.quote(code)
                    + " belongs to another application; use one of application " + GoText.quote(applicationCode) + "'s");
        }
        if (!sa.clientIds().isEmpty() && !sa.clientIds().contains(clientId)) {
            throw invalid("INGESTION_TARGET_INVALID", "target.serviceAccount: service account " + GoText.quote(code)
                    + " does not reach this client");
        }
        return sa.id();
    }

    /// The connection by code, from the most specific scope to the least: this
    /// application and client, this application, this client, then a shared one.
    private Optional<Connection> findConnection(String code, String applicationCode, String clientId) {
        return connections.findByCode(code, applicationCode, clientId)
                .or(() -> connections.findByCode(code, applicationCode, null))
                .or(() -> connections.findByCode(code, null, clientId))
                .or(() -> connections.findByCode(code, null, null));
    }

    /// Go `strings.EqualFold`: equal under Unicode simple case folding.
    private static boolean equalFold(String a, String b) {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i);
            int y = b.codePointAt(j);
            if (x != y && fold(x) != fold(y)) return false;
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return i == a.length() && j == b.length();
    }

    private static int fold(int cp) {
        return Character.toLowerCase(Character.toUpperCase(cp));
    }
}
