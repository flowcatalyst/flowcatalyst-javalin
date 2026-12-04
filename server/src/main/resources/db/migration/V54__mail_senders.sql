-- Adopted from flowcatalyst-go internal/migrate/sql/153_mail_senders.sql (Go branch platform/mail), its Up
-- statement for statement, mirrored on the owner's word of 2026-12-04 (the Java platform is in use
-- beside Go). Idempotent, the same statements as Go's 153, so either platform may run it first on a
-- shared database. This port does not ingest, send or receive callbacks for applications' mail
-- (Go docs/mail-spec.md section 16); it keeps the schema identical so Go can run against a database
-- this port migrated.
--
-- Sender identities (docs/mail-spec.md section 7): the domains mail is sent from, a client's own or
-- the platform's, and the senders an application names by code. An application never writes a From
-- address. Small configuration data, edited by operators: no foreign key (docs/foreign-keys.md),
-- no partitioning.
--
-- mail_domains: client_id NULL is a domain of the platform's own. A domain is VERIFIED when the
-- ownership TXT record (_flowcatalyst.{domain}, ownership_token) is found and at least one
-- configured provider has it verified.
--   dns_records      the records to publish: [{type, name, value, purpose, provider}].
--   provider_status  provider name to PENDING, VERIFIED or FAILED.
CREATE TABLE IF NOT EXISTS mail_domains (
    id                    VARCHAR(17)  NOT NULL PRIMARY KEY,
    domain                VARCHAR(253) NOT NULL,
    client_id             VARCHAR(17),
    ownership_token       VARCHAR(64)  NOT NULL,
    ownership_verified_at TIMESTAMPTZ,
    status                VARCHAR(16)  NOT NULL
        CONSTRAINT chk_mail_domains_status CHECK (status IN ('PENDING', 'VERIFIED')),
    dns_records           JSONB        NOT NULL DEFAULT '[]'::jsonb,
    provider_status       JSONB        NOT NULL DEFAULT '{}'::jsonb,
    checked_at            TIMESTAMPTZ,
    verified_at           TIMESTAMPTZ,
    created_at            TIMESTAMPTZ  NOT NULL,
    updated_at            TIMESTAMPTZ  NOT NULL,
    created_by            VARCHAR(17)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mail_domains_domain ON mail_domains (domain);
CREATE INDEX IF NOT EXISTS idx_mail_domains_client ON mail_domains (client_id);

-- mail_senders: client_id NULL is a sender on a platform domain (the fallback for a client with no
-- verified domain of its own). code `default` is the sender of an item that names none.
CREATE TABLE IF NOT EXISTS mail_senders (
    id             VARCHAR(17)  NOT NULL PRIMARY KEY,
    application_id VARCHAR(17)  NOT NULL,
    client_id      VARCHAR(17),
    code           VARCHAR(64)  NOT NULL,
    local_part     VARCHAR(64)  NOT NULL,
    display_name   VARCHAR(100),
    domain_id      VARCHAR(17)  NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,
    updated_at     TIMESTAMPTZ  NOT NULL,
    updated_by     VARCHAR(17)
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_mail_senders_code
    ON mail_senders (application_id, COALESCE(client_id, ''), code);
CREATE INDEX IF NOT EXISTS idx_mail_senders_domain ON mail_senders (domain_id);
