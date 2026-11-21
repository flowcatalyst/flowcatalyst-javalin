-- Adopted from flowcatalyst-go internal/migrate/sql/114_drop_transactional_foreign_keys.sql,
-- the three statements on ing_* tables (V36 adopted the three on iam_* tables;
-- the two on field_sign_in_codes and push_ingest_ids name tables this port does
-- not have). docs/spec/ingestion.md §5.
--
-- Drop the foreign keys whose child table is transactional (owner ruling
-- 2026-11-10, Go docs/foreign-keys.md): foreign keys stay between master and
-- configuration tables only. A table written per request or per message, or
-- one that retention prunes, carries none, so it can be partitioned or pruned
-- freely and an insert pays for no parent lookup.
--
--   ing_leases          written by every runtime poll
--   ing_route_states    written by every runtime report
--   ing_secret_fetches  written by every runtime secret fetch
--
-- Each was ON DELETE CASCADE from ing_ingestions (V41). IngestionRepository.delete
-- removes those rows itself, in the same transaction as the ingestion.
--
-- Columns and indexes stay; only the constraints go. Cost: catalogue only (no
-- scan, no rewrite). Dropping a foreign key takes a brief ACCESS EXCLUSIVE lock
-- on the child table and a SHARE ROW EXCLUSIVE lock on ing_ingestions;
-- lock_timeout makes the migration fail fast rather than queue behind a long
-- query (rerun it at a quiet moment). Re-runnable: every statement is IF EXISTS.
SET LOCAL lock_timeout = '5s';

ALTER TABLE ing_leases
    DROP CONSTRAINT IF EXISTS ing_leases_ingestion_id_fkey;
ALTER TABLE ing_route_states
    DROP CONSTRAINT IF EXISTS ing_route_states_ingestion_id_fkey;
ALTER TABLE ing_secret_fetches
    DROP CONSTRAINT IF EXISTS ing_secret_fetches_ingestion_id_fkey;
