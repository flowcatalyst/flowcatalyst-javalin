package io.flowcatalyst.platform.shared.openapi;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@SuppressWarnings("deprecation")
class LockfileTest {

    @Test
    void loadsTheEmbeddedContract() {
        var lock = Lockfile.load(new ObjectMapper());
        // +4 paths / +6 operations since the 2fe6bf0 re-vendor (spec `portal-apps.md`):
        // grantPortalUserApp/revokePortalUserApp, listPortalApps, createPortalApp,
        // updatePortalApp, deletePortalApp — ensurePortalUser/listPortalUsers extended
        // in place, no new path. +1 path / +1 operation at the 13e80c9 re-vendor:
        // assignUnassignedPortalUsers (`POST /api/portal-apps/{id}/assign-unassigned`).
        // +1 path / +1 operation at the f81fd5a re-vendor: `GET /api/dispatch/router-config`
        // (`router-config-auth.md` R3′, until then a Java-first route outside the lockfile);
        // the same re-vendor added the CreatePrincipalResponse schema (`app-managed-invitations.md`).
        // +1 path / +1 operation at the 07184da re-vendor (spec `code-first-connections.md`):
        // `POST /api/applications/{appCode}/connections/sync` (syncConnections) — not yet
        // routed by Java (K1); see LockfileCoverageTest#KNOWN_MISSING, owed to K2.
        // +1 path / +1 operation at the b60d75c re-vendor (catch-up-2026-09-22.md slice C1/C2):
        // `POST /api/dispatch-jobs/{id}/sign` (signDispatchJob) — not yet routed by Java,
        // owed to C3; see LockfileCoverageTest#KNOWN_MISSING.
        // -2 paths / -3 operations at the config-permissions.md §A.3 edit: the access-grant
        // routes (listPlatformConfigAccess, grantPlatformConfigAccess, revokePlatformConfigAccess)
        // and their AccessListResponse/AccessResponse/GrantAccessRequest schemas are withdrawn.
        // +1 path / +1 operation for the payload edit (Go 29e8cb11, ledger 2026-11-21-payload-edit.md):
        // `PUT /api/dispatch-jobs/{id}/payload` (editDispatchJobPayload), copied from Go's lock.
        // +1 path / +1 operation for the platform-config secrets (Go 4d4c6c8c, ledger
        // 2026-11-21-platform-config-secrets.md): `GET /api/config/{app}/{section}/{property}/secret`
        // (revealPlatformConfigSecret) and its SecretResponse schema, copied from Go's lock.
        // +10 paths / +14 operations for the ingestion routes (ledger 2026-11-21-ingestion.md,
        // slice 2): /api/ingestions and its by-id, pause, resume, versions, live, history,
        // failures and dismiss routes, and /api/ingestion-source-kinds, with their schemas,
        // copied from Go's lock without x-sdk; UpdateApplicationRequest gains Go's `type`.
        // +7 paths / +7 operations for slice 3 (the definition file and the six set routes).
        // +2 paths / +4 operations for slice 4: /api/ingestions/{id}/config (get, put, delete) and
        // /api/ingestions/{id}/secrets, with their eight schemas, copied from Go's lock without x-sdk.
        // +4 paths / +5 operations for slice 5a, the runtime API's poll, lease release, report and
        // state (get, put), with their fourteen schemas, copied from Go's lock.
        // +4 paths / +4 operations for slice 5b: the runtime API's jobs and secret calls and
        // /api/ingestion-tests (post) and /api/ingestion-tests/{id} (get), with their eight
        // schemas (IngestionDefinition among them), copied from Go's lock without x-sdk.
        assertThat(lock.pathCount()).isEqualTo(220);
        var ops = lock.operations();
        assertThat(ops).hasSize(295);
        assertThat(ops).anyMatch(o -> o.method().equals("GET") && o.path().equals("/api/event-types"));
        assertThat(ops).anyMatch(o -> o.path().contains("{id}"));
        assertThat(lock.json().path("openapi").asText()).startsWith("3.");
        assertThat(lock.bytes()).isNotEmpty();
    }
}
