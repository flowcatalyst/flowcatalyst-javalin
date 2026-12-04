-- Adopted from flowcatalyst-go internal/migrate/sql/152_mail_permissions.sql (Go branch platform/mail), its Up
-- statement for statement, mirrored on the owner's word of 2026-12-04 (the Java platform is in use
-- beside Go). Idempotent, the same statements as Go's 152, so either platform may run it first on a
-- shared database. This port does not ingest, send or receive callbacks for applications' mail
-- (Go docs/mail-spec.md section 16); it keeps the schema identical so Go can run against a database
-- this port migrated.
--
-- Mail grants for applications (docs/mail-spec.md section 10): each application delivers its own
-- MAIL rows and syncs its own mail types with its own service account. The handlers confine an
-- application-scoped caller to its own applications' types and to the clients those applications
-- serve. The seeder only inserts a built-in role when it is missing (it never rewrites an existing
-- role's permissions), so existing deployments pick the grants up here, once.
INSERT INTO iam_role_permissions (role_id, permission)
SELECT r.id, p.permission
  FROM iam_roles r
 CROSS JOIN (VALUES
        ('platform:messaging:batch:mail-write'),
        ('platform:application-service:mail-types:sync')
      ) AS p(permission)
 WHERE r.name = 'platform:application-service'
ON CONFLICT DO NOTHING;
