-- Adopted from flowcatalyst-go internal/migrate/sql/171_oauth_resource_permissions.sql (Go
-- 5069d316), its Up statement for statement (the goose annotations dropped), mirrored as Go
-- docs/mcp-auth-spec.md section 7 asks. Idempotent, the same statement as Go's 171, so either
-- platform may run it first.
--
-- This port does not serve the resources sync (Go docs/mcp-auth-spec.md section 2), and its
-- catalogue of the application-service role's permissions does not list this one: the anchor-only
-- platform-roles sync here would remove it again (docs/go-mirror/2026-12-04-mcp-auth.md).
--
-- An application declares its own protected resources (docs/mcp-auth-spec.md section 2) with its
-- own service account; the handler confines an application-scoped caller to its own applications.
-- The seeder only inserts a built-in role when it is missing (it never rewrites an existing
-- role's permissions), so existing deployments pick the grant up here, once.
INSERT INTO iam_role_permissions (role_id, permission)
SELECT r.id, 'platform:application-service:resources:sync'
  FROM iam_roles r
 WHERE r.name = 'platform:application-service'
ON CONFLICT DO NOTHING;

