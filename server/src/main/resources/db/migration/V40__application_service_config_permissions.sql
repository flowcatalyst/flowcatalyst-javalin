-- Java-first (no Go migration): the platform-config permissions of an application's
-- service account (docs/spec/platformconfig.md §3, Go 991a50c8 and 44824486).
--
-- The built-in platform:application-service role now carries
--
--   platform:application-service:config:view     list and read its own application's config
--   platform:application-service:config:manage   set and delete it (Go names this one
--                                                ':config:update'; Java's config write is
--                                                'manage', docs/spec/config-permissions.md §A.2)
--   platform:application-service:config:reveal   read a SECRET of its own application in
--                                                plaintext (audited)
--
-- each confined to the applications the account is bound to and the clients it is linked to.
-- A fresh database gets them from the seed; the seeder never rewrites an existing role, so an
-- existing database gets them here. Go reaches the same state through its role sync.
--
-- The new role platform:config-secrets-admin needs no migration: the seeder creates a built-in
-- role that does not exist yet, with its permissions.
--
-- Tokens carry their permissions from mint time: an application's service account must mint a
-- new token to hold these.
--
-- Idempotent. Flyway has no Down.
INSERT INTO iam_role_permissions (role_id, permission)
SELECT r.id, p.permission
  FROM iam_roles r
 CROSS JOIN (VALUES
        ('platform:application-service:config:view'),
        ('platform:application-service:config:manage'),
        ('platform:application-service:config:reveal')
      ) AS p(permission)
 WHERE r.name = 'platform:application-service'
ON CONFLICT DO NOTHING;
