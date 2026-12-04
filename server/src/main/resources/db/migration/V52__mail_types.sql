-- Adopted from flowcatalyst-go internal/migrate/sql/151_mail_types.sql (Go branch platform/mail), its Up
-- statement for statement, mirrored on the owner's word of 2026-12-04 (the Java platform is in use
-- beside Go). Idempotent, the same statements as Go's 151, so either platform may run it first on a
-- shared database. This port does not ingest, send or receive callbacks for applications' mail
-- (Go docs/mail-spec.md section 16); it keeps the schema identical so Go can run against a database
-- this port migrated.
--
-- Mail types (docs/mail-spec.md section 2): the messages an application sends, declared in its code
-- and synced (POST /api/applications/{appCode}/mail-types/sync). One row per type; never deleted,
-- because deliveries, limits and the record name it (a sync keeps an unlisted type).
--   code                           {application}:{subdomain}:{aggregate}:{message}, the grammar of an
--                                  event type code; application_code, subdomain, aggregate and
--                                  message_name are its segments.
--   declared_repeat_window_seconds the repeat window the code declares (0 to 86400, 0 = off).
--   repeat_window_seconds          the operator's value, which a sync never touches; NULL means the
--                                  declared one.
--   essential                      set only by an operator: the type skips the per-recipient cap and
--                                  the limits (the framework contract's ruling 11).
--   meter_id                       the type's platform meter in usage_meters (section 5.6): the
--                                  counters its limits read.
-- Small configuration data: no foreign key (docs/foreign-keys.md), no partitioning.
CREATE TABLE IF NOT EXISTS mail_types (
    id                             VARCHAR(17)   NOT NULL PRIMARY KEY,
    code                           VARCHAR(255)  NOT NULL,
    application_id                 VARCHAR(17)   NOT NULL,
    application_code               VARCHAR(100)  NOT NULL,
    subdomain                      VARCHAR(100)  NOT NULL,
    aggregate                      VARCHAR(100)  NOT NULL,
    message_name                   VARCHAR(100)  NOT NULL,
    name                           VARCHAR(100)  NOT NULL,
    description                    VARCHAR(1000),
    declared_repeat_window_seconds INTEGER       NOT NULL,
    repeat_window_seconds          INTEGER,
    essential                      BOOLEAN       NOT NULL DEFAULT FALSE,
    meter_id                       VARCHAR(17)   NOT NULL,
    created_at                     TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at                     TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_mail_types_declared_window CHECK (declared_repeat_window_seconds BETWEEN 0 AND 86400),
    CONSTRAINT chk_mail_types_window CHECK (repeat_window_seconds IS NULL OR repeat_window_seconds BETWEEN 0 AND 86400)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mail_types_code ON mail_types (code);
CREATE INDEX IF NOT EXISTS idx_mail_types_application ON mail_types (application_id);
