-- Adopted from flowcatalyst-go internal/migrate/sql/154_mail_record.sql (Go branch platform/mail), its Up
-- statement for statement, mirrored on the owner's word of 2026-12-04 (the Java platform is in use
-- beside Go). Idempotent, the same statements as Go's 154, so either platform may run it first on a
-- shared database. This port does not ingest, send or receive callbacks for applications' mail
-- (Go docs/mail-spec.md section 16); it keeps the schema identical so Go can run against a database
-- this port migrated.
--
-- The record of applications' mail (docs/mail-spec.md sections 4 and 12).
--
-- mail_messages: one row per accepted MAIL item. id is the framework's id; created_at the ingest
-- instant and the partition key. The bodies and the header lists (text_body, html_body, headers)
-- are set to NULL after FC_MAIL_BODY_RETENTION_DAYS once every delivery of the message is final
-- (bodies_removed_at); the rest is kept for the record's retention (FC_MAIL_RETENTION_DAYS).
--
-- mail_deliveries: one row per recipient of a message, partitioned on its message's created_at.
-- The sender loop decides each (the controls of section 5) and the provider callbacks move it on:
-- PENDING and HELD are due at next_attempt_at; SENDING is leased; SENT, DELIVERED, BOUNCED,
-- COMPLAINED and DROPPED (with reason) record the outcome. counted_at is when the decision to send
-- was taken (repeat protection and the per-recipient cap count from it). last_error never holds an
-- address or a body.
--
-- Partitions: monthly, <parent>_YYYY_MM, kept by the partition manager (stream.PartitionedTables)
-- three months ahead and dropped whole after FC_MAIL_RETENTION_DAYS. Created here for the previous
-- month to the third month ahead. Transactional: no foreign key (docs/foreign-keys.md).
CREATE TABLE IF NOT EXISTS mail_messages (
    id                VARCHAR(64)   NOT NULL,
    created_at        TIMESTAMPTZ   NOT NULL,
    application_id    VARCHAR(17)   NOT NULL,
    application_code  VARCHAR(100)  NOT NULL,
    client_id         VARCHAR(17),
    type_id           VARCHAR(17)   NOT NULL,
    type_code         VARCHAR(255)  NOT NULL,
    sender_code       VARCHAR(64),
    reply_to          VARCHAR(254),
    subject           VARCHAR(255)  NOT NULL,
    text_body         TEXT,
    html_body         TEXT,
    headers           JSONB,
    reference         VARCHAR(255),
    correlation_id    VARCHAR(100)  NOT NULL,
    idempotency_key   VARCHAR(100),
    expires_at        TIMESTAMPTZ   NOT NULL,
    bodies_removed_at TIMESTAMPTZ,
    received_by       VARCHAR(17)   NOT NULL,
    PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX IF NOT EXISTS idx_mail_messages_application ON mail_messages (application_id, client_id, created_at);
CREATE INDEX IF NOT EXISTS idx_mail_messages_reference ON mail_messages (reference, created_at);
-- The body sweep's candidates: messages that still hold their bodies.
CREATE INDEX IF NOT EXISTS idx_mail_messages_bodies ON mail_messages (created_at) WHERE bodies_removed_at IS NULL;

CREATE TABLE IF NOT EXISTS mail_deliveries (
    id                  VARCHAR(17)  NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL,
    message_id          VARCHAR(64)  NOT NULL,
    application_id      VARCHAR(17)  NOT NULL,
    client_id           VARCHAR(17),
    type_id             VARCHAR(17)  NOT NULL,
    subdomain           VARCHAR(100) NOT NULL,
    recipient           VARCHAR(254) NOT NULL,
    recipient_lower     VARCHAR(254) NOT NULL,
    role                VARCHAR(3)   NOT NULL
        CONSTRAINT chk_mail_deliveries_role CHECK (role IN ('TO', 'CC', 'BCC')),
    fingerprint         BYTEA        NOT NULL,
    status              VARCHAR(16)  NOT NULL
        CONSTRAINT chk_mail_deliveries_status CHECK (status IN
            ('PENDING', 'HELD', 'SENDING', 'SENT', 'DELIVERED', 'BOUNCED', 'COMPLAINED', 'DROPPED')),
    reason              VARCHAR(32),
    next_attempt_at     TIMESTAMPTZ,
    attempts            INTEGER      NOT NULL DEFAULT 0,
    lease_until         TIMESTAMPTZ,
    expires_at          TIMESTAMPTZ  NOT NULL,
    counted_at          TIMESTAMPTZ,
    provider            VARCHAR(16),
    provider_message_id VARCHAR(255),
    sent_at             TIMESTAMPTZ,
    delivered_at        TIMESTAMPTZ,
    bounced_at          TIMESTAMPTZ,
    bounce_permanent    BOOLEAN,
    complained_at       TIMESTAMPTZ,
    dropped_at          TIMESTAMPTZ,
    last_error          VARCHAR(255),
    updated_at          TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);

-- The sender's claim: what is due.
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_due ON mail_deliveries (next_attempt_at)
    WHERE status IN ('PENDING', 'HELD');
-- Expired leases.
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_leased ON mail_deliveries (lease_until)
    WHERE status = 'SENDING';
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_message ON mail_deliveries (message_id);
-- Repeat protection (section 5.3) and the per-recipient cap (section 5.1 item 5).
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_fingerprint ON mail_deliveries (fingerprint, counted_at);
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_recipient
    ON mail_deliveries (application_id, client_id, recipient_lower, counted_at);
-- A callback that names only the provider's id.
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_provider_message ON mail_deliveries (provider_message_id)
    WHERE provider_message_id IS NOT NULL;
-- The surge rule: a type's counted deliveries for a client.
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_type_counted ON mail_deliveries (type_id, client_id, counted_at);
-- The operator's search, newest first.
CREATE INDEX IF NOT EXISTS idx_mail_deliveries_created ON mail_deliveries (application_id, created_at DESC);

DO $$
DECLARE
    m DATE;
    parent TEXT;
BEGIN
    FOREACH parent IN ARRAY ARRAY['mail_messages', 'mail_deliveries'] LOOP
        FOR i IN -1..3 LOOP
            m := (date_trunc('month', now() AT TIME ZONE 'UTC') + make_interval(months => i))::date;
            EXECUTE format('CREATE TABLE IF NOT EXISTS %I PARTITION OF %I FOR VALUES FROM (%L) TO (%L)',
                           parent || '_' || to_char(m, 'YYYY_MM'), parent,
                           m::text, (m + interval '1 month')::date::text);
        END LOOP;
    END LOOP;
END
$$;

-- mail_ingest_keys: the duplicate check of ingest (section 4.3). kind ID holds every message id
-- (client_key ''), kind KEY every idempotency key under its client (client_key the client id, ''
-- for none). Kept 7 days, pruned by the sender's maintenance pass in batches on created_at. Not
-- partitioned: it is correct only because of its key, which holds no time.
CREATE TABLE IF NOT EXISTS mail_ingest_keys (
    application_id VARCHAR(17)  NOT NULL,
    kind           VARCHAR(3)   NOT NULL
        CONSTRAINT chk_mail_ingest_keys_kind CHECK (kind IN ('ID', 'KEY')),
    client_key     VARCHAR(17)  NOT NULL,
    key            VARCHAR(100) NOT NULL,
    message_id     VARCHAR(64)  NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (application_id, kind, client_key, key)
);

CREATE INDEX IF NOT EXISTS idx_mail_ingest_keys_created ON mail_ingest_keys (created_at);
