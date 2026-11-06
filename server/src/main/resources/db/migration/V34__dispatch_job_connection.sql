-- Adopted from flowcatalyst-go internal/migrate/sql/082_dispatch_job_connection.sql,
-- statement for statement.
--
-- A dispatch job may carry the connection it is delivered through. Until now a
-- job reached a connection only through its subscription
-- (msg_subscriptions.connection_id). An SDK-created job (connectionId on
-- POST /api/dispatch-jobs(/batch)) has no subscription: the connection it names
-- is its own, its service account signs the delivery, and pausing the
-- connection holds the job. The scheduler's claim therefore also excludes jobs
-- whose connection_id is a PAUSED connection; the paused set is cached, so the
-- claim stays a single-table scan (no join).
--
-- Nullable, no default: every existing job, and every job created by the event
-- fan-out, has none. No index: the claim reads it as a filter on rows the status
-- index already yields. Added on the partitioned parent, so every partition gets
-- it. msg_dispatch_jobs_read is not changed: the grid does not show it.
ALTER TABLE msg_dispatch_jobs
    ADD COLUMN IF NOT EXISTS connection_id VARCHAR(17);
