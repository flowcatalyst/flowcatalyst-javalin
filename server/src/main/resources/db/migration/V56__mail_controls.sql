-- Adopted from flowcatalyst-go internal/migrate/sql/155_mail_controls.sql (Go branch platform/mail), its Up
-- statement for statement, mirrored on the owner's word of 2026-12-04 (the Java platform is in use
-- beside Go). Idempotent, the same statements as Go's 155, so either platform may run it first on a
-- shared database. This port does not ingest, send or receive callbacks for applications' mail
-- (Go docs/mail-spec.md section 16); it keeps the schema identical so Go can run against a database
-- this port migrated.
--
-- The operator's controls of applications' mail (docs/mail-spec.md section 5). Small data, edited
-- by operators (the suppression list also by bounces and complaints): no foreign key
-- (docs/foreign-keys.md), no partitioning.
--
-- mail_app_settings: per application; no row means the defaults. ingest_paused answers 429 at
-- ingest; the rate and burst bound ingest; the recipient caps bound deliveries to one address.
CREATE TABLE IF NOT EXISTS mail_app_settings (
    application_id     VARCHAR(17) NOT NULL PRIMARY KEY,
    ingest_paused      BOOLEAN     NOT NULL DEFAULT FALSE,
    ingest_rate        INTEGER,
    ingest_burst       INTEGER,
    recipient_per_hour INTEGER,
    recipient_per_day  INTEGER,
    updated_at         TIMESTAMPTZ NOT NULL,
    updated_by         VARCHAR(17)
);

-- mail_limits: per hour, day and month at four levels, counted per client on metering's counters.
-- client_id NULL applies to every client, each counted on its own; a client's own row wins.
CREATE TABLE IF NOT EXISTS mail_limits (
    id             VARCHAR(17)  NOT NULL PRIMARY KEY,
    level          VARCHAR(16)  NOT NULL
        CONSTRAINT chk_mail_limits_level CHECK (level IN ('CLIENT', 'APPLICATION', 'SUBDOMAIN', 'TYPE')),
    client_id      VARCHAR(17),
    application_id VARCHAR(17),
    subdomain      VARCHAR(100),
    type_id        VARCHAR(17),
    per_hour       BIGINT,
    per_day        BIGINT,
    per_month      BIGINT,
    action         VARCHAR(8)   NOT NULL DEFAULT 'DROP'
        CONSTRAINT chk_mail_limits_action CHECK (action IN ('DROP', 'HOLD')),
    created_at     TIMESTAMPTZ  NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL,
    updated_by     VARCHAR(17),
    CONSTRAINT chk_mail_limits_window CHECK (per_hour IS NOT NULL OR per_day IS NOT NULL OR per_month IS NOT NULL)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mail_limits_scope ON mail_limits
    (level, COALESCE(client_id, ''), COALESCE(application_id, ''), COALESCE(subdomain, ''), COALESCE(type_id, ''));

-- mail_pauses: one row per paused scope (an application; an application and client; a type; a type
-- and client). reason SURGE is the platform's own pause of a type for a client.
CREATE TABLE IF NOT EXISTS mail_pauses (
    id             VARCHAR(17) NOT NULL PRIMARY KEY,
    application_id VARCHAR(17) NOT NULL,
    client_id      VARCHAR(17),
    type_id        VARCHAR(17),
    reason         VARCHAR(16) NOT NULL
        CONSTRAINT chk_mail_pauses_reason CHECK (reason IN ('OPERATOR', 'SURGE')),
    created_at     TIMESTAMPTZ NOT NULL,
    created_by     VARCHAR(17)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mail_pauses_scope ON mail_pauses
    (application_id, COALESCE(client_id, ''), COALESCE(type_id, ''));

-- mail_suppressions: addresses that hard-bounced or complained, per client (client_key the client
-- id, '' for mail with no client). A set, not a history: an operator's removal is its only delete.
CREATE TABLE IF NOT EXISTS mail_suppressions (
    id            VARCHAR(17)  NOT NULL PRIMARY KEY,
    client_key    VARCHAR(17)  NOT NULL,
    address_lower VARCHAR(254) NOT NULL,
    reason        VARCHAR(16)  NOT NULL
        CONSTRAINT chk_mail_suppressions_reason CHECK (reason IN ('BOUNCE', 'COMPLAINT')),
    provider      VARCHAR(16),
    delivery_id   VARCHAR(17),
    created_at    TIMESTAMPTZ  NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mail_suppressions_address ON mail_suppressions (client_key, address_lower);
