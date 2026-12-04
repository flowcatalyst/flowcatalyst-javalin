-- Adopted from flowcatalyst-go internal/migrate/sql/137_client_lifecycle_revisions.sql
-- (Go e0177fca), its Up statement for statement, mirrored on the owner's word of
-- 2026-12-04 (the Java platform is in use beside Go). Idempotent, the same
-- statements as Go's 137, so either platform may run it first on a shared database.
--
-- This port does not serve the client-state read that uses the table and the
-- permission (Go's GET /api/applications/{appCode}/client-states); it keeps the
-- schema identical so Go can run against a database this port migrated.
--
-- Client lifecycle, the answer (Go docs/client-lifecycle-spec.md section 3): what the platform says
-- about one client to one application carries a revision that rises with every change to it. The
-- revision is a value of one sequence, kept per (application, client) in a table of its own so that
-- it outlives the entitlement row: an entitlement removed and made again continues from the higher
-- number. A pair with no row answers 0. Bounded by applications times clients; not partitioned.
CREATE SEQUENCE IF NOT EXISTS app_client_lifecycle_revision_seq;

CREATE TABLE IF NOT EXISTS app_client_lifecycle_revisions (
    application_id VARCHAR(17) NOT NULL,
    client_id VARCHAR(17) NOT NULL,
    revision BIGINT NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (application_id, client_id)
);

-- The read is for the application's own service account. The seeder only inserts a built-in role
-- when it is missing, so existing deployments pick the grant up here, once. The routes confine the
-- caller to the applications it reaches.
INSERT INTO iam_role_permissions (role_id, permission)
SELECT r.id, 'platform:application-service:client-state:view'
  FROM iam_roles r
 WHERE r.name = 'platform:application-service'
ON CONFLICT DO NOTHING;

