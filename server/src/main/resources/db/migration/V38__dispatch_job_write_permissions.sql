-- Adopted from flowcatalyst-go internal/migrate/sql/085_dispatch_job_write_permissions.sql,
-- its Up statement for statement.
--
-- The single platform:messaging:dispatch-job:view permission used to gate both
-- reading dispatch jobs and every write on them (requeue, cancel, complete).
-- Each write action now has its own permission, and so does the payload edit;
-- view keeps the reads. So that nobody loses an ability on upgrade, every role
-- that holds view is granted the four ordinary write permissions here, once:
--
--   platform:messaging:dispatch-job:requeue
--   platform:messaging:dispatch-job:cancel
--   platform:messaging:dispatch-job:complete
--   platform:messaging:dispatch-job:edit-payload
--
-- Not granted to anyone: platform:messaging:dispatch-job:redrive-completed,
-- which re-delivers jobs that already succeeded. Only platform:super-admin (the
-- platform:*:*:* wildcard) holds it until a role is given it deliberately.
--
-- Not granted to platform:viewer, the built-in read-only role: it holds view
-- only to read, and writing was never its intent. Everything else holding view
-- (platform:messaging-admin, custom roles, application roles) is granted. The
-- seeder never rewrites an existing role, so the built-in
-- platform:messaging-admin gets its grants here too; a fresh database gets them
-- from the seed.
--
-- Tokens carry their permissions from mint time: a user must sign in again (or
-- a service account mint a new token) to hold the new permissions, and until
-- then a token minted before this migration is refused the writes.
--
-- Idempotent, and the same statement as Go's 085: a database Go already took to
-- 085 changes nothing. Flyway has no Down; Go's Down deletes all five codes.
INSERT INTO iam_role_permissions (role_id, permission)
SELECT rp.role_id, p.permission
  FROM iam_role_permissions rp
  JOIN iam_roles r ON r.id = rp.role_id
 CROSS JOIN (VALUES
        ('platform:messaging:dispatch-job:requeue'),
        ('platform:messaging:dispatch-job:cancel'),
        ('platform:messaging:dispatch-job:complete'),
        ('platform:messaging:dispatch-job:edit-payload')
      ) AS p(permission)
 WHERE rp.permission = 'platform:messaging:dispatch-job:view'
   AND r.name <> 'platform:viewer'
ON CONFLICT DO NOTHING;
