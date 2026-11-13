# Pending Java mirror: the Go security-scan fixes of 2026-11-12

**Status: nothing here is implemented in Java.** This file lists what the Java port needs so that
it behaves like Go after the security scan of 2026-11-12. It is a requirements list, not a ledger;
when a batch is mirrored, write its own dated ledger in this directory as usual.

## Where the Go side is

- Go repository `../flowcatalyst-go`. The work was done on branch `sec-combine` (24 commits on top of
  Go main `51c02d90`) and **merged to Go `main` on 2026-11-12** as merge commit `6e119aed`, so the
  commit ids below resolve on `main`. Two follow-ups sit on top of the merge: `752b90d6` (MCP, see
  L21 below) and the client-address change (see "Follow-ups after the merge"). Go `main` was not
  pushed when this was written.
- The findings, with the reasoning and the exact code locations, are in
  `docs/security-scan-2026-11-12.md` on Go `main`. Its "Remediation status" section lists where a
  fix differs from the remediation text. Read the finding before porting its fix.
- For every item the Go commit and its tests are the authority. Each fix has at least one test that
  fails when the fix is removed; port those tests, and prove each one red against the unfixed Java
  code first.
- **First question for every item: is the defect present in Java?** Several findings come from code
  paths Java wrote independently. Record the answer per item in the ledger, as the earlier ledgers do.

## Schema

One migration, Go `internal/migrate/sql/116_principal_sessions_valid_after.sql`:

```sql
ALTER TABLE iam_principals ADD COLUMN IF NOT EXISTS sessions_valid_after TIMESTAMPTZ;
```

Nullable, no default, no index (read with its row by primary key). NULL means "never bumped": every
session counts, as before. Go sets `lock_timeout = '5s'` for the statement. Both ports share one
database schema, so the column must exist under the same name; use the next free Java migration
number and keep the statement idempotent.

## New settings (same names and defaults in Java)

| Variable | Default | Meaning |
|---|---|---|
| `FC_OIDC_ROLE_SYNC_REQUIRE_ALLOWLIST` | `false` | `true` refuses role sync from an identity provider with no allow-list (`ROLE_ALLOWLIST_REQUIRED`); `false` logs a warning |
| `FC_AUTH_STEPUP_MAX_AGE_SECS` | `900` | how recent the sign-in must be to change sign-in methods (`REAUTH_REQUIRED`) |
| `FC_DEVELOPER_CREDENTIAL_SSO_MAX_AGE_DAYS` | `0` (off) | developer credentials of SSO users stop working this long after the last SSO sign-in |
| `FC_RL_PASSWORD_RESET_FACTOR_PER_HOUR` | `10` | second-factor proofs per user on password reset |
| `FC_RL_CHECK_DOMAIN_IP_PER_MIN` | `600` | per-address limit on the email-domain check |
| `FC_RL_OAUTH_INTROSPECT_IP_PER_MIN`, `FC_RL_OAUTH_REVOKE_IP_PER_MIN` | `0` (not enforced) | opt-in per-address limits |
| `FC_FIELD_UNENROLLED_CLIENT_FAILURES_PER_HOUR` | `300` | field sign-in failures with an unenrolled key, counted per client |
| `FC_LOGIN_RATE_PER_MIN`, `FC_LOGIN_BURST` | `120`, `60` | per-address limit on `/auth/login` and `/auth/2fa/*` |
| `FC_MCP_AUTH_TOKEN` | unset | bearer token the MCP HTTP endpoint requires; mandatory when the MCP listener is bound beyond loopback (startup fails without it) |
| `FC_HTTP_TRUSTED_PROXY_HOPS` | `1` | number of proxies in front; decides the caller's address (see "Follow-ups after the merge"). Replaces `FC_HTTP_REAL_IP_MIDDLEWARE` |
| `FC_API_BIND` (fcdev) | loopback | address fcdev listens on |
| `FC_SECRET_REFERENCE_ALLOW` | unchanged | entries may now contain `{app}` and `{client}` placeholders |

## Platform: High findings

| Finding | Go commit | Rule Java must enforce |
|---|---|---|
| H1 | `b6ff2122` | Provider-direct SSO (`/oauth/authorize?provider=` and the provider callback): the email domain of the returned identity must be mapped to **that same** identity provider, and the mapping's tenant pin is applied. A provider with no email-domain mapping cannot sign anyone in (`IDP_NO_EMAIL_DOMAINS`); a tenant that does not match is `TENANT_MISMATCH`. Same commit: role-sync allow-list rule (M4) and OIDC discovery fetched outside the lock (M7). |
| H2, M2, M19 | `e4403ec7` | Each token class works only on its own transport. The session cookie's JWT (no `aud`, no `token_use`) is accepted only as the cookie; an API token (`token_use=api`) only as a bearer. A bearer cannot switch client, cannot reach `/oauth/authorize` (cookie only, and the principal must be active), and cannot register a passkey or change 2FA (`SESSION_REQUIRED`). Changing sign-in methods needs a recent sign-in (`REAUTH_REQUIRED`). SSO-managed users cannot add passkeys (`SSO_MANAGED`). Password change, password reset, 2FA reset and deactivation set `sessions_valid_after = now`; the cookie path refuses a session whose `iat` (one-second resolution) is earlier. Go predicates: `sessiontoken.IsSessionToken` / `IsAPIBearer`. |
| H3 | `f7e2fc36` | Scheduled-job sync is confined to the caller's application. A job owned by another application is not adopted or changed. |
| H4 | `9f6a768c` | Whoever sets the URL, connection or service account of signed work (subscriptions, scheduled jobs, connections) must be allowed to use that signer: Go `MayWieldServiceAccount` / `MayWieldApplicationIdentity` in `serviceaccount/operations/wield.go`. Any change to URL, connection or account re-checks the effective signer, including clearing the account (falls back to the application identity). An inactive account is still scope-checked. The sign endpoint needs anchor. |
| H5 | `edc1953f` | Portal administration and application enable/disable/provision need their permissions, not anchor tier alone. Role `platform:portal-administrator` carries the portal ones. The owner granted it to the portal backend service account on 2026-11-12. |
| H6 | `3a2114b8` | Every function operation, read and list checks reach on both axes: client and application (`function/operations/reach.go`: `CheckReach`, `CheckApplicationReach`; refusal `APPLICATION_ACCESS_REQUIRED`). An anchor context is not automatically all-applications. |
| H9 | `e9cc7fd1` | fcdev listens on loopback by default (`--bind` / `FC_API_BIND` widens it), and the dev test headers are honoured from loopback peers only. Applies to Java fcdev. |

H7 and H8 are SDK findings; see "SDKs" below.

## Platform: Medium findings

| Finding | Go commit | Rule Java must enforce |
|---|---|---|
| M1, M10 | `ee08c988` | User routes refuse service principals (`NOT_A_USER`). Resetting another principal's password, 2FA or developer credential needs the caller's roles to cover the target's (role ceiling). |
| M3 | `0e1d7929` | Password-reset requests are throttled per address and per email; second-factor proofs are counted per user; the reset mail (platform and portal) is sent off the request path so timing does not reveal whether the account exists. Per-address limit on the email-domain check. Introspect and revoke limits are opt-in. |
| M5 | `2c7e5736` | The outbound URL guard gives customer-supplied URLs no exemption for the platform's own endpoints. Function-linked deliveries use a separate internal policy (Go `netguard.Internal`). |
| M6, M18 | `56c43d68` | Secret-reference allow entries can be scoped with `{app}` / `{client}`; a reference is checked against the owner of the property it is stored under. A value that is already a stored ciphertext (`encrypted:` prefix) is refused as secret input (`SECRET_VALUE_INVALID`). |
| M8, M9 | `51e734ef` | Audit logs, raw debug lists, scheduled-job firings, service accounts and platform events are confined to the caller's tenants. The email-domain lookup is gated. |
| M11, M12 | `cbe17ca8` | Field sign-in failures with an unenrolled key are counted in their own per-client bucket. Marking a real worker as a test worker needs the impersonate rule. |
| M13, M14, M20 (console) | `bf304943` | SPA: the docs Markdown sanitiser allows no forms or styles (`frontend/src/utils/markdown-sanitize.ts`), the CSP gains `form-action`, Swagger UI is pinned with integrity hashes, dependencies refreshed. Mirror with `tools/frontend-drift.sh`. |
| M20 (server deps) | `42622f69` | Go dependency bumps are Go-only. Check the Java server's own dependency advisories separately; the Java SDK went to jackson 3.1.7 in the Go repository. |

## Platform: Low findings

| Finding | Go commit | Rule Java must enforce |
|---|---|---|
| L1 | `51f9bac3` | `/oauth/authorize` and `/oauth/token` charge the per-client throttle only after `client_id` resolves to an existing client. An unknown id gets the same error as before and only the per-address limit. |
| L2 | `51f9bac3` | Per-address limiter on `/auth/login` and `/auth/2fa/*` (429 with `Retry-After`). Concurrent Argon2 derivations are bounded process-wide (Go: `max(4, GOMAXPROCS)`), and a waiter gives up with its request. |
| L3 | `51f9bac3` | Emailed enrolment PINs use the sign-in resend interval (429 `CODE_RECENTLY_SENT`); this also applies to the signed-in "add email method" route. A wrong enrolment code (PIN or TOTP) counts towards the sign-in backoff, and the backoff is checked before verifying. |
| L4 | `51f9bac3` | The passkey decoy credential id for an unknown email is an HMAC-SHA256 of the lower-cased, trimmed email under a key derived from the app key (purpose `fc-passkey-decoy`; random per process when no app key). Both ports must derive the same value if they serve the same users. |
| L6 | `1adbb31c` | `POST /api/principals` with an ANCHOR or PARTNER scope applies the same rules as `POST /api/principals/users`: `user:manage-access`, the email domain must back the scope, and the identity-provider type and home client come from the domain setup, not the body. |
| L7 | `1adbb31c` | Field admin routes authenticate before resolving the client. A caller without reach gets the same refusal for an unknown client as for one it cannot reach; a caller with reach still gets 404 for an unknown client. |
| L12 | `1adbb31c` | Go `/ui` console only (wrong method answers 405). Not applicable unless Java serves a server-rendered console. |
| L13 | `1adbb31c`, `02866357` | `GET /api/config/{app}/{section}/{property}/secret`: a cookie-authenticated request must carry `Sec-Fetch-Site: same-origin`, otherwise 403 `CROSS_ORIGIN_REQUEST` before any audit row or resolution. Bearer callers are unaffected. The header must not appear in the published spec. |
| L9 | `a68ff88e` | The scheduled-job dispatcher does not follow redirects; a 3xx is a failed firing. |
| L10 | `a68ff88e` | Every caller-influenced string in a notification mail body is HTML-escaped (device label, method, link, brand name). |
| L11 | `a68ff88e` | A stored service-account credential that cannot be decrypted is absent for delivery: no bearer, no signature, an error logged naming the account, and the delivery records "delivered unsigned" with the reason. Admin reads still report that a credential exists. |
| L23 | `a68ff88e` | Go function runner only. The JVM host already masks declared secret values in trace records. |
| L18 to L21, L25 | `07aff7af` | fcdev: explicit localhost listen and opt-in password for the embedded database; auto-discovered ingestor jar only from paths owned by the user and not group- or world-writable; no dev admin seeded on an external database unless asked (`--seed-dev-admin` / `FC_DEV_SEED_ADMIN`); MCP HTTP bearer token; with a non-loopback bind and no token the server refuses to start and `fcdev mcp --http` refuses to run (owner ruling 2026-11-12, Go commit `752b90d6`, test `TestRunRefusesUnauthenticatedWideMCPBind`); installers and `upgrade` fail without a checksum sidecar. Relevant to Java fcdev where it has the same feature. |

Not fixed in Go, so nothing to mirror: L5 (session cookie rename to a `__Host-` name) and L22
(opt-in client-reach field on a function's description). Both wait on an owner decision. L8 was
covered by the M3 work. L24 was a stray file in the Go repository.

## Follow-ups after the merge

| Go commit | Rule |
|---|---|
| `752b90d6` | MCP: with the MCP listener enabled, bound beyond loopback and no `FC_MCP_AUTH_TOKEN`, the server refuses to start (owner ruling 2026-11-12). Go test `TestRunRefusesUnauthenticatedWideMCPBind`. |
| `561b4306` | Client address: one rule for per-address rate limits, login backoff and the address recorded on sign-in attempts, set by `FC_HTTP_TRUSTED_PROXY_HOPS` (owner approved 2026-11-12). |

The client-address rule, as Go implements it in `internal/platform/shared/clientaddr`:

- `0`: the address is the connection's peer; `X-Forwarded-For` is ignored.
- `N >= 1`: take every `X-Forwarded-For` value (all header lines, split on commas, trimmed, empty
  entries kept so positions do not shift). The address is the Nth entry from the right; the leftmost
  when there are fewer than N; the peer when the header is absent.
- The chosen entry must be an IP address (a port and IPv6 brackets are accepted and stripped,
  IPv4-mapped IPv6 is unmapped, a zone is dropped). If it is not, the address is the peer.
- `True-Client-IP` and `X-Real-IP` are never read. The remote address is never rewritten.
- A value that is not a non-negative integer stops startup. `FC_HTTP_REAL_IP_MIDDLEWARE`, if set, is
  ignored with a startup warning; `false` is deliberately not mapped to `0`.
- The address is resolved once at the edge and carried with the request, including into the `/ui`
  pages' in-process calls to the platform's own endpoints.

Java today: `server/.../platform/auth/login/ClientIp.java` takes the rightmost `X-Forwarded-For`
entry, else the remote address. That equals the Go rule at the default of 1, except that it does not
validate the entry, has no setting, and does not normalise IPv6. Port the setting and the validation;
check whether anything in Java reads `X-Real-IP` or `True-Client-IP` (Go no longer does). The
function host's own `TrustedProxies` rule is separate and unchanged on both sides. Port the Go table
test `clientaddr_test.go` `TestResolve` case for case.

Test fixtures that will break: any test that sends a non-IP string as `X-Forwarded-For` to get a
distinct rate-limit key now falls back to the peer, so distinct keys collapse into one. Go switched
those fixtures to documentation-range IPv6 addresses.

## SDKs

The SDK sources of record are in the Go repository (`clients/`), so these are not Java-port work.

- **`clients/java-sdk`** received only the jackson bump (3.1.7), and needs nothing else from this
  scan. Checked 2026-11-12 by reading the source:
  - H8 (signed scheduled-job firings): the SDK has no firing runner. An application verifies a
    delivery itself with `WebhookSignature.check`, which already refuses an empty secret
    (`MISSING_SECRET`).
  - M15 (ID tokens refused as bearers): the SDK has no user-bearer or OIDC session validator. Its
    only token verifier, `FieldTokenVerifier`, requires `token_use: "field"`.
  - L14 (bounded JWKS refetch): `FieldTokenVerifier.candidateKeys` already refetches at most once
    a minute for an unknown `kid`.
- Any SDK copies kept in this repository follow `tools/sdk-drift.sh`, as before.

## Suggested batches (one agent each, in this order)

1. Migration + H2/M2/M19 (token classes, step-up, session invalidation). Everything else assumes it.
2. H1/M4/M7 (SSO domain ownership and tenant pin).
3. H3, H4, H5, H6 (application and signer confinement).
4. M1/M10, M3, L1 to L4 (accounts, throttles, sign-in).
5. M5, M6/M18, M8/M9, M11/M12, L6, L7, L9 to L11, L13 (guards and read confinement).
6. Console drift (M13, M14) and Java fcdev (H9, L18 to L21, L25).

## Test fixtures that will break

Three things broke existing Go tests when the fixes met each other; expect the same in Java:

- A helper that mints a session-shaped token and sends it as a bearer now gets 401. Mint an API
  token (`token_use: "api"`).
- An "anchor with every permission" context is not all-applications. Tests of the application axis
  need an explicit all-applications operator.
- A caller that resets another user's credentials needs roles covering the target's (role ceiling).
