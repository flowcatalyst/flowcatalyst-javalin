-- Adopted from flowcatalyst-go internal/migrate/sql/170_oauth_resources.sql (Go 5069d316), its Up
-- statement for statement (the goose annotations dropped), mirrored as Go docs/mcp-auth-spec.md
-- section 7 asks (the Java platform runs beside Go on a shared database). Idempotent, the same
-- statements as Go's 170, so either platform may run it first.
--
-- This port does not serve the routes that use the table (Go's
-- POST /api/applications/{appCode}/resources/sync and GET /api/oauth/resources, and the resource
-- parameter on /oauth/authorize and /oauth/token; Go docs/mcp-auth-spec.md); it keeps the schema
-- identical so Go can run against a database this port migrated.
--
-- Protected resources (docs/mcp-auth-spec.md section 2): the URIs an application serves as an
-- OAuth resource server, such as its MCP endpoint, declared in its code and synced
-- (POST /api/applications/{appCode}/resources/sync). The platform issues a token bound to a
-- resource (RFC 8707: aud is the resource) only for a URI in this table, and narrows it to the
-- roles of the application that owns the URI. One row per resource; a URI belongs to one
-- application.
--   uri   the canonical form: lower-case scheme and host, no default port, no query, no fragment.
--   name  shown on the consent page a person approves an agent on.
CREATE TABLE IF NOT EXISTS oauth_resources (
    id               VARCHAR(17)   NOT NULL PRIMARY KEY,
    uri              VARCHAR(500)  NOT NULL,
    application_id   VARCHAR(17)   NOT NULL,
    application_code VARCHAR(100)  NOT NULL,
    name             VARCHAR(100)  NOT NULL,
    created_at       TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_oauth_resources_uri ON oauth_resources (uri);
CREATE INDEX IF NOT EXISTS idx_oauth_resources_application ON oauth_resources (application_id);

