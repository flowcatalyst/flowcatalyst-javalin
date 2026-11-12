-- Adopted from flowcatalyst-go internal/migrate/sql/114_drop_transactional_foreign_keys.sql,
-- the three statements that apply to this schema (the other five, on ing_*,
-- field_sign_in_codes and push_ingest_ids, name tables the Java port does not have).
--
-- Drop the foreign keys whose child table is transactional (owner ruling
-- 2026-11-10, Go docs/foreign-keys.md): foreign keys stay between master and
-- configuration tables only. A table written per request, or one that expiry
-- sweeps prune, carries none, so it can be partitioned or pruned freely and an
-- insert pays for no parent lookup.
--
--   iam_mfa_email_pins        one row per sign-in challenge, expires in minutes
--   iam_mfa_trusted_devices   one row per remembered sign-in, expires
--   iam_reset_approval_requests  one row per reset request, expires
--
-- Each was ON DELETE CASCADE from iam_principals. PrincipalRepository.delete now
-- removes those rows itself, in the same transaction as the principal.
--
-- Columns and indexes stay; only the constraints go. Cost: catalogue only (no
-- scan, no rewrite). Dropping a foreign key takes a brief ACCESS EXCLUSIVE lock
-- on the child table and a SHARE ROW EXCLUSIVE lock on iam_principals;
-- lock_timeout makes the migration fail fast rather than queue behind a long
-- query (rerun it at a quiet moment). Re-runnable: every statement is IF EXISTS.
SET LOCAL lock_timeout = '5s';

ALTER TABLE iam_mfa_email_pins
    DROP CONSTRAINT IF EXISTS iam_mfa_email_pins_principal_id_fkey;
ALTER TABLE iam_mfa_trusted_devices
    DROP CONSTRAINT IF EXISTS iam_mfa_trusted_devices_principal_id_fkey;
ALTER TABLE iam_reset_approval_requests
    DROP CONSTRAINT IF EXISTS iam_reset_approval_requests_principal_id_fkey;
