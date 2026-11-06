package io.flowcatalyst.platform.connection;

import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.HasId;

import java.time.Instant;
import java.util.Objects;

/// The connection aggregate root (spec: `docs/spec/connection.md`,
/// `docs/spec/code-first-connections.md` §2): an outbound webhook delivery
/// target owned by a service account, optionally bound to one client and
/// optionally owned by one application. Identified by its normalised code,
/// unique per `(applicationCode, clientId)` — not per client alone.
///
/// Immutable record: each transition returns a copy, so an operation is just
/// load → transition → event. The repository persists whatever copy it is
/// handed and stamps `updatedAt` itself.
///
/// @param id               `con_…` TSID
/// @param code             normalised code (see [ConnectionCode]); unique per
///                         `(applicationCode, clientId)` (spec
///                         `code-first-connections.md` §2), NOT per client alone
/// @param applicationCode  optional owning application; `null` = shared (no
///                         application), set-if-provided on update, never cleared
/// @param name             human-readable name, trimmed
/// @param description      optional description (`null` when absent)
/// @param externalId       optional external reference (`null` when absent)
/// @param status           `ACTIVE` | `PAUSED`
/// @param source           who authored this row — `CODE` | `API` | `UI`
///                         (spec `code-first-connections.md`); create/update
///                         always produce `UI`
/// @param serviceAccountId the owning service account (not validated today, spec §1)
/// @param clientId         optional client scope; `null` = platform-wide
/// @param clientIdentifier optional; set from the client id by admin create (2026-10-10) and by the code-first sync on the rows it creates (2026-10-11 F5)
/// @param createdAt        creation time
/// @param updatedAt        last change
public record Connection(
        String id,
        String code,
        String applicationCode,
        String name,
        String description,
        String externalId,
        ConnectionStatus status,
        ConnectionSource source,
        String serviceAccountId,
        String clientId,
        String clientIdentifier,
        Instant createdAt,
        Instant updatedAt) implements HasId {

    public Connection {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(serviceAccountId, "serviceAccountId");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    /// A fresh `ACTIVE`, platform-wide, shared (no application), `UI`-sourced
    /// connection. The code is normalised and validated by
    /// [ConnectionCode#parse]; the name is trimmed. The create operation's
    /// `applicationCode` (spec §3) is applied afterwards via [#withApplicationCode].
    public static Connection create(ConnectionCode code, String name, String serviceAccountId) {
        Instant now = Instant.now();
        return new Connection(EntityType.CONNECTION.generate(), code.value(), null, name.strip(), null, null,
                ConnectionStatus.ACTIVE, ConnectionSource.UI, serviceAccountId, null, null, now, now);
    }

    public boolean isActive() {
        return status == ConnectionStatus.ACTIVE;
    }

    public boolean isPaused() {
        return status == ConnectionStatus.PAUSED;
    }

    /// Why this connection may not deliver work of `applicationCode` and `clientId`, or `null` when it may
    /// (owner ruling 2026-09-21 #5). A connection signs deliveries with its service account, so an id must
    /// not reach across tenants or applications:
    ///
    ///   - its client must be absent (a global connection), or equal `clientId`;
    ///   - its application must be absent (a shared connection), or equal `applicationCode`.
    ///
    /// Used wherever a connection is named by a bare id (a subscription sync's `connectionId`, an
    /// SDK-created dispatch job's `connectionId`); a lookup by code already searches only the caller's
    /// own scopes.
    public String scopeProblem(String applicationCode, String clientId) {
        if (this.clientId != null && (clientId == null || !this.clientId.equals(clientId))) {
            return "is scoped to a different client";
        }
        if (this.applicationCode != null && !this.applicationCode.equals(applicationCode)) {
            return "belongs to a different application";
        }
        return null;
    }

    // ── Transitions (spec §2) ──────────────────────────────────────────────

    /// → `PAUSED`. Idempotent: pausing a paused connection is not an error
    /// (spec §2, open question 3).
    public Connection pause() {
        return withStatus(ConnectionStatus.PAUSED);
    }

    /// → `ACTIVE`. Idempotent (spec §2, open question 3).
    public Connection activate() {
        return withStatus(ConnectionStatus.ACTIVE);
    }

    // ── Copies ─────────────────────────────────────────────────────────────

    /// The name is trimmed (spec §1: trimmed on create and update).
    public Connection withName(String newName) {
        return new Connection(id, code, applicationCode, newName.strip(), description, externalId, status,
                source, serviceAccountId, clientId, clientIdentifier, createdAt, updatedAt);
    }

    /// `null` clears (spec §3: update is a full replace).
    public Connection withDescription(String newDescription) {
        return new Connection(id, code, applicationCode, name, newDescription, externalId, status,
                source, serviceAccountId, clientId, clientIdentifier, createdAt, updatedAt);
    }

    /// `null` clears (spec §3: update is a full replace).
    public Connection withExternalId(String newExternalId) {
        return new Connection(id, code, applicationCode, name, description, newExternalId, status,
                source, serviceAccountId, clientId, clientIdentifier, createdAt, updatedAt);
    }

    public Connection withClientIdentifier(String newClientIdentifier) {
        return new Connection(id, code, applicationCode, name, description, externalId, status,
                source, serviceAccountId, clientId, newClientIdentifier, createdAt, updatedAt);
    }

    public Connection withClientId(String newClientId) {
        return new Connection(id, code, applicationCode, name, description, externalId, status,
                source, serviceAccountId, newClientId, clientIdentifier, createdAt, updatedAt);
    }

    /// Full replace (hand-off "Connection sync (new)": the synced service
    /// account is always the OWNING APPLICATION's, re-stamped on every
    /// update too — never the caller's).
    public Connection withServiceAccountId(String newServiceAccountId) {
        return new Connection(id, code, applicationCode, name, description, externalId, status,
                source, newServiceAccountId, clientId, clientIdentifier, createdAt, updatedAt);
    }

    /// Full replace — who authored this row (`code-first-connections.md`).
    public Connection withSource(ConnectionSource newSource) {
        return new Connection(id, code, applicationCode, name, description, externalId, status,
                newSource, serviceAccountId, clientId, clientIdentifier, createdAt, updatedAt);
    }

    /// Set-if-provided, never cleared (spec §3: create/update `applicationCode`
    /// — a `null` argument leaves the current value alone, unlike the other
    /// `with*` copies here which are full replaces).
    public Connection withApplicationCode(String newApplicationCode) {
        if (newApplicationCode == null) return this;
        return new Connection(id, code, newApplicationCode, name, description, externalId, status,
                source, serviceAccountId, clientId, clientIdentifier, createdAt, updatedAt);
    }

    private Connection withStatus(ConnectionStatus newStatus) {
        return new Connection(id, code, applicationCode, name, description, externalId, newStatus,
                source, serviceAccountId, clientId, clientIdentifier, createdAt, Instant.now());
    }
}
