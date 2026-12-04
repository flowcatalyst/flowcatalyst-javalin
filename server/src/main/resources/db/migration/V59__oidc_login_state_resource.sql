-- Adopted from flowcatalyst-go internal/migrate/sql/172_oidc_login_state_resource.sql (Go
-- 91c007e3), its Up statement for statement (the goose annotations dropped), mirrored as Go
-- docs/mcp-auth-spec.md section 7 asks. Idempotent, the same statement as Go's 172, so either
-- platform may run it first.
--
-- This port's /oauth/authorize neither reads nor writes the column (Go docs/mcp-auth-spec.md
-- section 3.4); a row it writes leaves it NULL, as for the platform itself.
--
-- The resource parameter (RFC 8707) of an /oauth/authorize request that an SSO sign-in
-- interrupts (docs/mcp-auth-spec.md section 3.4): kept with the other oauth_* parameters so the
-- resumed request still asks for a token for that resource. As given by the client; checked
-- when /oauth/authorize runs again. Nullable: absent for the platform itself.
ALTER TABLE oauth_oidc_login_states ADD COLUMN IF NOT EXISTS oauth_resource VARCHAR(1000);

