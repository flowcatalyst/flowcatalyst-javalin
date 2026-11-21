-- The Up statements of the Go migrations that create and change the ing_* tables,
-- copied verbatim from flowcatalyst-go internal/migrate/sql (Go 088, 089, 090,
-- 093, 094, 097, and the three ing_* statements of 114), with goose's
-- annotations removed. IngestionSchemaAdoptionTest runs them on the Go fixture
-- (goose 57) to stand for a database Go has migrated past 114, then checks that
-- the Java migrations V41..V47 change nothing in it and that it equals the
-- schema the Java migrations make. Not a migration; never run by Flyway.

-- ==== Go 088_ingestion_tables.sql
-- Ingestion in the platform (docs/ingestion-design.md section 3).
--
-- An ingestion is (application, client, code) plus a source, a split and a
-- target. The row holds the LIVE definition; ing_versions keeps every saved
-- version, and ing_ingestions.version is the pointer to the live one
-- (latest_version is the highest number saved). No table holds a secret
-- value: a definition names secrets only.
--
-- All tables are new and empty, so plain CREATE statements are safe on a
-- production database (docs/large-table-schema-changes.md). The two that grow
-- with traffic, ing_exchange_metrics and ing_failures, carry no foreign key
-- (the function tables' convention, migration 059): a deleted ingestion's rows
-- are left for retention to sweep, and an insert pays for no parent lookup.

-- A set owns the ingestions it applied until released (WP 4 fills the logic).
CREATE TABLE IF NOT EXISTS ing_sets (
    id         VARCHAR(17)  PRIMARY KEY,
    name       VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ  NOT NULL,
    updated_at TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_ing_sets_name UNIQUE (name)
);

CREATE TABLE IF NOT EXISTS ing_ingestions (
    id                   VARCHAR(17)  PRIMARY KEY,
    application_id       VARCHAR(17)  NOT NULL REFERENCES app_applications(id),
    client_id            VARCHAR(17)  NOT NULL REFERENCES tnt_clients(id),
    code                 VARCHAR(64)  NOT NULL,
    name                 VARCHAR(200) NOT NULL,
    active               BOOLEAN      NOT NULL DEFAULT TRUE,
    -- The live version (0 = none live yet), and the highest version saved.
    -- Update is guarded on the live one (expectedVersion); latest_version only
    -- ever grows. The definition columns below always hold the live version's
    -- definition, or the latest saved one while nothing is live.
    version              INTEGER      NOT NULL,
    latest_version       INTEGER      NOT NULL,
    source               JSONB        NOT NULL,
    split                JSONB        NOT NULL,
    target               JSONB        NOT NULL,
    keep_failed_payloads BOOLEAN      NOT NULL DEFAULT FALSE,
    managed_by           VARCHAR(17)  REFERENCES ing_sets(id) ON DELETE SET NULL,
    created_at           TIMESTAMPTZ  NOT NULL,
    updated_at           TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_ing_ingestions_code UNIQUE (application_id, client_id, code),
    CONSTRAINT chk_ing_ingestions_version CHECK (version >= 0 AND version <= latest_version)
);

-- What a runtime's poll reads: the live, running ingestions.
CREATE INDEX IF NOT EXISTS idx_ing_ingestions_active
    ON ing_ingestions (application_id, client_id) WHERE active AND version > 0;
-- Reach filter and the per-client list.
CREATE INDEX IF NOT EXISTS idx_ing_ingestions_client
    ON ing_ingestions (client_id, code);
CREATE INDEX IF NOT EXISTS idx_ing_ingestions_managed_by
    ON ing_ingestions (managed_by) WHERE managed_by IS NOT NULL;

-- One row per saved version. The definition is the editable part of the
-- ingestion (name, keepFailedPayloads, source, split, target).
CREATE TABLE IF NOT EXISTS ing_versions (
    id           VARCHAR(17) PRIMARY KEY,
    ingestion_id VARCHAR(17) NOT NULL REFERENCES ing_ingestions(id) ON DELETE CASCADE,
    version      INTEGER     NOT NULL,
    definition   JSONB       NOT NULL,
    note         TEXT,
    -- The set apply that produced it, when one did.
    applied_from VARCHAR(17),
    created_by   VARCHAR(17),
    created_at   TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_ing_versions_version UNIQUE (ingestion_id, version)
);

CREATE TABLE IF NOT EXISTS ing_runtimes (
    runtime_id       VARCHAR(200) PRIMARY KEY,
    kinds            JSONB        NOT NULL DEFAULT '[]'::jsonb,
    contract_version INTEGER      NOT NULL,
    -- Informational only: the platform never calls it.
    url              TEXT,
    first_seen_at    TIMESTAMPTZ  NOT NULL,
    last_seen_at     TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ing_runtimes_last_seen ON ing_runtimes (last_seen_at);

-- Polled sources run on one runtime at a time.
CREATE TABLE IF NOT EXISTS ing_leases (
    ingestion_id VARCHAR(17)  PRIMARY KEY REFERENCES ing_ingestions(id) ON DELETE CASCADE,
    runtime_id   VARCHAR(200) NOT NULL,
    acquired_at  TIMESTAMPTZ  NOT NULL,
    expires_at   TIMESTAMPTZ  NOT NULL,
    released     BOOLEAN      NOT NULL DEFAULT FALSE
);

-- Small values a polled source keeps (watermark, cursor); only the lease
-- holder writes.
CREATE TABLE IF NOT EXISTS ing_state (
    ingestion_id VARCHAR(17)  NOT NULL REFERENCES ing_ingestions(id) ON DELETE CASCADE,
    key          VARCHAR(100) NOT NULL,
    value        TEXT         NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (ingestion_id, key)
);

-- Per runtime: which version it runs and how it is doing.
CREATE TABLE IF NOT EXISTS ing_route_states (
    ingestion_id VARCHAR(17)  NOT NULL REFERENCES ing_ingestions(id) ON DELETE CASCADE,
    runtime_id   VARCHAR(200) NOT NULL,
    version      INTEGER      NOT NULL,
    status       VARCHAR(20)  NOT NULL,
    error        TEXT,
    updated_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (ingestion_id, runtime_id)
);

-- High volume: one row per runtime window. The key makes a report idempotent
-- per window. Pruned after 30 days (the pruning job is WP 3).
CREATE TABLE IF NOT EXISTS ing_exchange_metrics (
    ingestion_id VARCHAR(17)  NOT NULL,
    runtime_id   VARCHAR(200) NOT NULL,
    window_start TIMESTAMPTZ  NOT NULL,
    window_secs  INTEGER      NOT NULL,
    completed    BIGINT       NOT NULL DEFAULT 0,
    failed       BIGINT       NOT NULL DEFAULT 0,
    records      BIGINT       NOT NULL DEFAULT 0,
    jobs         BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (ingestion_id, runtime_id, window_start)
);
-- Retention sweeps by window_start.
CREATE INDEX IF NOT EXISTS idx_ing_exchange_metrics_window
    ON ing_exchange_metrics (window_start);

-- High volume on a bad day. excerpt is the start of a payload and is only ever
-- set for an ingestion with keepFailedPayloads.
CREATE TABLE IF NOT EXISTS ing_failures (
    id            VARCHAR(17)  PRIMARY KEY,
    ingestion_id  VARCHAR(17)  NOT NULL,
    runtime_id    VARCHAR(200),
    version       INTEGER,
    kind          VARCHAR(50)  NOT NULL,
    message       TEXT         NOT NULL,
    after_records BIGINT       NOT NULL DEFAULT 0,
    excerpt       TEXT,
    occurred_at   TIMESTAMPTZ  NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL
);
-- The failures tab pages by id, newest first (TSIDs sort by time).
CREATE INDEX IF NOT EXISTS idx_ing_failures_ingestion
    ON ing_failures (ingestion_id, id DESC);
CREATE INDEX IF NOT EXISTS idx_ing_failures_occurred
    ON ing_failures (occurred_at);

-- What each apply of a set did, with the archive of the files it was given
-- (archive_uri is file:// or s3://, as for function artifacts).
CREATE TABLE IF NOT EXISTS ing_set_applies (
    id          VARCHAR(17)  PRIMARY KEY,
    set_id      VARCHAR(17)  NOT NULL REFERENCES ing_sets(id) ON DELETE CASCADE,
    archive_uri TEXT,
    summary     JSONB        NOT NULL DEFAULT '{}'::jsonb,
    applied_by  VARCHAR(17),
    applied_at  TIMESTAMPTZ  NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_ing_set_applies_set
    ON ing_set_applies (set_id, applied_at DESC);

-- Pending "test connection" requests, pulled by a runtime that carries the
-- kind. definition is the unsaved or saved definition to try.
CREATE TABLE IF NOT EXISTS ing_test_requests (
    id           VARCHAR(17)  PRIMARY KEY,
    ingestion_id   VARCHAR(17),
    application_id VARCHAR(17)  NOT NULL,
    client_id      VARCHAR(17)  NOT NULL,
    kind         VARCHAR(50)  NOT NULL,
    definition   JSONB        NOT NULL,
    status       VARCHAR(20)  NOT NULL,
    claimed_by   VARCHAR(200),
    result       JSONB,
    requested_by VARCHAR(17),
    created_at   TIMESTAMPTZ  NOT NULL,
    expires_at   TIMESTAMPTZ  NOT NULL,
    completed_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_ing_test_requests_pending
    ON ing_test_requests (kind, created_at) WHERE status = 'PENDING';

-- ==== Go 089_ingestion_job_keys.sql
-- The idempotency keys of the jobs a runtime creates for an ingestion
-- (docs/ingestion-design.md section 7). A record carries an external id; the
-- first time one is seen for an ingestion its row is written in the same
-- transaction as the job, and a later request with the same key answers the
-- job it made, whatever its created_at. msg_dispatch_jobs cannot hold this
-- constraint (it is partitioned by created_at and carries no unique index on
-- external_id), and an index added to it for this would be paid for by every
-- other writer.
--
-- New and empty, so a plain CREATE is safe on a production database
-- (docs/large-table-schema-changes.md). High volume, so no foreign key (the
-- convention of ing_failures): a deleted ingestion's rows are left for
-- retention, which sweeps by created_at.
CREATE TABLE IF NOT EXISTS ing_job_keys (
    ingestion_id VARCHAR(17)  NOT NULL,
    external_id  VARCHAR(100) NOT NULL,
    job_id       VARCHAR(17)  NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (ingestion_id, external_id)
);
CREATE INDEX IF NOT EXISTS idx_ing_job_keys_created
    ON ing_job_keys (created_at);


-- ==== Go 090_ingestion_runtime_hardening.sql
-- Ingestion runtime hardening (docs/ingestion-design.md sections 3 and 7):
--
--   * ing_runtimes.builtin_kinds: the built-in source kinds a runtime declares
--     it carries (contract field builtinKinds); NULL is the v2 baseline set.
--   * ing_failures.category, dismissed_at, dismissed_by: a failure is a
--     "payload" failure (a record or payload the runtime could not take) or a
--     "rejected" notice (the platform refused the runtime's jobs request
--     permanently); every failure can be dismissed, and an undismissed
--     notice shows on the ingestion until someone does.
--   * ing_exchange_metrics.created_at: retention prunes by the time the
--     platform wrote a row, never by a timestamp the runtime supplied.
--   * ing_kind_requirements: the permission each runtime-reported kind last
--     declared, so it is enforced while no runtime that reports it is live.
--
-- Cost. Every table touched here was created by 088/089 and stays empty
-- unless FC_INGESTION_ENABLED was turned on; no installation runs ingestion
-- at volume yet. Even so each statement is the online form
-- (docs/large-table-schema-changes.md): the added columns are nullable or
-- have a constant default (no rewrite), the CHECK is added NOT VALID and then
-- validated, and the one backfill (metrics created_at from window_start)
-- touches only the rows the 30-day retention keeps. The plain CREATE INDEX
-- statements block writes to their table while they build: on an empty or
-- small table that is milliseconds. An installation that has run ingestion at
-- volume should build the two created_at indexes CONCURRENTLY by hand before
-- the deploy (the statements are IF NOT EXISTS, so this migration then skips
-- them).


ALTER TABLE ing_runtimes ADD COLUMN IF NOT EXISTS builtin_kinds JSONB;

ALTER TABLE ing_failures ADD COLUMN IF NOT EXISTS category VARCHAR(20) NOT NULL DEFAULT 'payload';
ALTER TABLE ing_failures ADD COLUMN IF NOT EXISTS dismissed_at TIMESTAMPTZ;
ALTER TABLE ing_failures ADD COLUMN IF NOT EXISTS dismissed_by VARCHAR(17);
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_ing_failures_category') THEN
        ALTER TABLE ing_failures
            ADD CONSTRAINT chk_ing_failures_category CHECK (category IN ('payload', 'rejected')) NOT VALID;
    END IF;
END $$;
ALTER TABLE ing_failures VALIDATE CONSTRAINT chk_ing_failures_category;
-- Retention sweeps by created_at (server-written) instead of occurred_at
-- (the runtime's clock), so the occurred_at index has no reader left.
CREATE INDEX IF NOT EXISTS idx_ing_failures_created ON ing_failures (created_at);
DROP INDEX IF EXISTS idx_ing_failures_occurred;
-- The notices the list and the drawer show: undismissed "rejected" failures.
CREATE INDEX IF NOT EXISTS idx_ing_failures_notices
    ON ing_failures (ingestion_id, id DESC) WHERE category = 'rejected' AND dismissed_at IS NULL;

ALTER TABLE ing_exchange_metrics ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ;
UPDATE ing_exchange_metrics SET created_at = window_start WHERE created_at IS NULL;
-- A row written by a platform that predates this column (a rolling deploy)
-- still gets a server time. Setting a default on an existing column does not
-- rewrite the table.
ALTER TABLE ing_exchange_metrics ALTER COLUMN created_at SET DEFAULT now();
CREATE INDEX IF NOT EXISTS idx_ing_exchange_metrics_created ON ing_exchange_metrics (created_at);
DROP INDEX IF EXISTS idx_ing_exchange_metrics_window;

-- Route states of runtimes that are gone are pruned by runtime.
CREATE INDEX IF NOT EXISTS idx_ing_route_states_runtime ON ing_route_states (runtime_id);

-- The permission a runtime-reported kind declared in the last poll that
-- reported it ('' for none). Small: one row per kind ever reported.
CREATE TABLE IF NOT EXISTS ing_kind_requirements (
    kind                VARCHAR(50)  PRIMARY KEY,
    required_permission VARCHAR(200) NOT NULL DEFAULT '',
    runtime_id          VARCHAR(200) NOT NULL,
    updated_at          TIMESTAMPTZ  NOT NULL
);


-- ==== Go 093_ingestion_drafts_and_secret_fetches.sql
-- Ingestion drafts and secret fetches (owner rulings 2026-10-25,
-- docs/ingestion-design.md sections 3, 4 and 7):
--
--   * ing_versions.definition_digest: the sha256 (hex) of the version's
--     definition in its canonical form, so a save that says what an existing
--     version says reuses that version instead of making a duplicate (an
--     update without promote saves a draft, deduplicated by digest). The
--     canonical form is Postgres's own jsonb text (keys sorted, duplicates
--     dropped, no insignificant whitespace, numbers normalised): the digest
--     is computed by the database, at insert and at lookup, with the same
--     expression as the backfill below, so there is one canonicalisation.
--   * ing_secret_fetches: when each runtime last fetched each secret an
--     ingestion binds, and how often. A runtime fetching its ingestion's
--     bound secrets is security telemetry (a log line and a counter), not an
--     audited config reveal; this row is what the pages and the API show of
--     it. Upserted on every fetch; a runtime's rows are pruned once it is
--     gone (unseen for 7 days), with its route states.
--
-- Cost. ing_versions was created by 088 and grows by one row per saved
-- version (a few per ingestion; no installation runs ingestion at volume
-- yet). The added column is nullable (no rewrite); the backfill touches
-- every version row once, which is small; the index is built plainly, which
-- blocks writes to ing_versions for the milliseconds a small table takes. An
-- installation with an unusually large ing_versions should build
-- idx_ing_versions_digest CONCURRENTLY by hand before the deploy (the
-- statement is IF NOT EXISTS). ing_secret_fetches is new and empty.


ALTER TABLE ing_versions ADD COLUMN IF NOT EXISTS definition_digest VARCHAR(64);
UPDATE ing_versions
SET definition_digest = encode(sha256(convert_to(definition::text, 'UTF8')), 'hex')
WHERE definition_digest IS NULL;
CREATE INDEX IF NOT EXISTS idx_ing_versions_digest ON ing_versions (ingestion_id, definition_digest);

CREATE TABLE IF NOT EXISTS ing_secret_fetches (
    ingestion_id    VARCHAR(17)  NOT NULL REFERENCES ing_ingestions(id) ON DELETE CASCADE,
    secret_name     VARCHAR(201) NOT NULL,
    runtime_id      VARCHAR(200) NOT NULL,
    -- The live version the fetch was made under, and who made it.
    version         INTEGER      NOT NULL,
    principal_id    VARCHAR(17),
    last_fetched_at TIMESTAMPTZ  NOT NULL,
    fetch_count     BIGINT       NOT NULL DEFAULT 1,
    CONSTRAINT pk_ing_secret_fetches PRIMARY KEY (ingestion_id, secret_name, runtime_id)
);
-- The secret fetches of runtimes that are gone are pruned by runtime.
CREATE INDEX IF NOT EXISTS idx_ing_secret_fetches_runtime ON ing_secret_fetches (runtime_id);


-- ==== Go 094_ingestion_trace.sql
-- Ingestion traces (docs/ingestion-trace-design.md section 5): opt-in,
-- time-boxed capture per ingestion. Re-runnable: every statement is
-- IF [NOT] EXISTS or idempotent.
--
-- ing_trace_windows - one row per ingestion ever switched on; the window is
--                     live iff hard_stop > now(), compared when read, so
--                     expiry needs no job.
-- ing_trace_log     - append-only records shipped by the runtimes.
-- ing_exchange_metrics gains polls and last_poll_at, which every runtime
--                     reports whether or not tracing is on.
--
-- Cost (docs/large-table-schema-changes.md). The two new tables are empty, so
-- plain CREATE statements are safe, and neither has a foreign key (the
-- ingestion tables' convention, migration 088): the delete use case removes an
-- ingestion's window and records itself. ing_exchange_metrics is the large
-- one: polls has a constant default, so the ADD COLUMN is metadata only in
-- Postgres 11 and later (no rewrite, no backfill), and last_poll_at is
-- nullable. The ALTER takes a brief ACCESS EXCLUSIVE lock, so it fails fast
-- instead of queueing behind a long query and blocking every report.


CREATE TABLE IF NOT EXISTS ing_trace_windows (
    ingestion_id      TEXT        PRIMARY KEY,
    window_id         TEXT        NOT NULL,
    window_secs       INTEGER     NOT NULL,
    sample_every_secs INTEGER     NOT NULL,
    hard_stop         TIMESTAMPTZ NOT NULL,
    enabled_by        TEXT,
    enabled_at        TIMESTAMPTZ NOT NULL,
    updated_at        TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS ing_trace_log (
    id           TEXT           PRIMARY KEY,
    ingestion_id TEXT           NOT NULL,
    version      INTEGER        NOT NULL,
    window_id    TEXT           NOT NULL,
    capture_id   TEXT           NOT NULL,
    runtime_id   TEXT           NOT NULL,
    kind         TEXT           NOT NULL,
    level        TEXT           NOT NULL,
    message      TEXT           NOT NULL,
    data         JSONB,
    at           TIMESTAMPTZ(6) NOT NULL,
    created_at   TIMESTAMPTZ    NOT NULL
);

-- The page and the API read newest first by (at, id), one capture's records
-- by capture_id, and retention sweeps by the platform's own created_at.
CREATE INDEX IF NOT EXISTS idx_ing_trace_log_ingestion_at
    ON ing_trace_log (ingestion_id, at DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_ing_trace_log_ingestion_capture
    ON ing_trace_log (ingestion_id, capture_id);
CREATE INDEX IF NOT EXISTS idx_ing_trace_log_created_at
    ON ing_trace_log (created_at);

ALTER TABLE ing_exchange_metrics ADD COLUMN IF NOT EXISTS polls INTEGER NOT NULL DEFAULT 0;
ALTER TABLE ing_exchange_metrics ADD COLUMN IF NOT EXISTS last_poll_at TIMESTAMPTZ;

-- New permissions go to the roles that hold the matching ingestion
-- permissions, once (the seeder never rewrites an existing role):
--   platform:ingestion:trace:manage       <- every role holding ingestion:delete
--   platform:ingestion:trace:view-bodies  <- every role holding ingestion:delete
--   platform:ingestion:trace:view         <- every role holding ingestion:delete
--                                            or ingestion:update
-- delete is what the administrator holds and the operator does not, the
-- distinction the route author's permissions already lean on. update is what
-- the operator holds (it includes pause and resume). Neither the viewer nor
-- the pipeline's route author (platform:ingestion-route-author, which holds
-- update) gets any: a pipeline has no business reading captured bodies, and a
-- viewer reads none of them.
-- Tokens carry permissions from mint time: sign in again to pick them up.
INSERT INTO iam_role_permissions (role_id, permission)
SELECT rp.role_id, p.permission
  FROM iam_role_permissions rp
  JOIN iam_roles r ON r.id = rp.role_id
 CROSS JOIN (VALUES
        ('platform:ingestion:trace:manage'),
        ('platform:ingestion:trace:view'),
        ('platform:ingestion:trace:view-bodies')
      ) AS p(permission)
 WHERE rp.permission = 'platform:ingestion:ingestion:delete'
   AND r.name <> 'platform:ingestion-route-author'
ON CONFLICT DO NOTHING;

INSERT INTO iam_role_permissions (role_id, permission)
SELECT rp.role_id, 'platform:ingestion:trace:view'
  FROM iam_role_permissions rp
  JOIN iam_roles r ON r.id = rp.role_id
 WHERE rp.permission = 'platform:ingestion:ingestion:update'
   AND r.name <> 'platform:ingestion-route-author'
ON CONFLICT DO NOTHING;


-- ==== Go 097_ingestion_runtime_instance.sql
-- Ingestion runtime robustness (docs/ingestion-design.md section 7):
--
--   * ing_runtimes.instance_id: the process a runtime id was last polled by
--     (the poll's optional instanceId, a random id per process start). A poll
--     from another instance while that one is live is refused
--     (409 RUNTIME_ID_IN_USE), so two processes configured with one runtime
--     id cannot both hold its leases. NULL: the last poll sent none.
--   * ing_runtimes.left_at: when the runtime said goodbye
--     (POST /api/ingestion-runtime/v1/leases/release with goodbye). A runtime
--     is live while it polled within one lease and has not left since its
--     last poll (left_at IS NULL OR left_at < last_seen_at).
--
-- Cost (docs/large-table-schema-changes.md): ing_runtimes holds one row per
-- runtime seen in the last week. Both columns are nullable with no default,
-- so neither ALTER rewrites the table; each takes a brief ACCESS EXCLUSIVE
-- lock, so it fails fast instead of queueing behind a poll.


ALTER TABLE ing_runtimes ADD COLUMN IF NOT EXISTS instance_id VARCHAR(64);
ALTER TABLE ing_runtimes ADD COLUMN IF NOT EXISTS left_at TIMESTAMPTZ;


-- ==== Go 114_drop_transactional_foreign_keys.sql (the ing_* statements)
ALTER TABLE ing_leases
    DROP CONSTRAINT IF EXISTS ing_leases_ingestion_id_fkey;
ALTER TABLE ing_route_states
    DROP CONSTRAINT IF EXISTS ing_route_states_ingestion_id_fkey;
ALTER TABLE ing_secret_fetches
    DROP CONSTRAINT IF EXISTS ing_secret_fetches_ingestion_id_fkey;
