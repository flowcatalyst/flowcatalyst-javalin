# Platform config — behavioural spec

The contract for `io.flowcatalyst.platform.platformconfig`. Derived from the
lockfile (`/api/platform-config/*`, `/api/config/{app}/{section}/{property}`
and its `/secret`) plus the validation rules, authorization placement, error
codes and domain events the aggregate embodies. The Java is written *from*
this; tests assert it. Questions marked **load-bearing or accident?** need an
owner ruling — until ruled on, the behaviour is kept.

**2026-11-21: secrets, gates and confinement mirrored from Go** (Go
`4d4c6c8c`, `446306f1`, `991a50c8`, `44824486`, `ebdf116c`, `cf92869f`; ledger
`docs/go-mirror/2026-11-21-platform-config-secrets.md`). A `SECRET` is
encrypted at rest and bound to its row (§1.2), `***` in every answer for every
caller, and its plaintext leaves only through the audited reveal (§4); the
routes are gated by view / manage (or the application-service counterparts)
and confined by application and by client (§3); a client is named by id or
identifier and stored as the id; the delete is an audited use case (§9).
`config-permissions.md` (2026-09-23) still holds — permissions from roles, no
access-grant table, `manage` not `update` — except its secret-masking
sentence, which this supersedes (§4). The access-grant aggregate the original
version of this spec described was withdrawn by `config-permissions.md` §A.3;
its sections are gone from here.

**2026-11-21: external secret references** (Go `98ade61c`, `56c43d68`; ledger
`docs/go-mirror/2026-11-21-external-secret-references.md`; the resolver is
`secret-references.md`). A `SECRET` whose value is `aws-sm://…` or `aws-ps://…`
is checked at the write (§5), sealed like any secret (§1.2), shown as the
reference where a secret is masked (§4), and revealed as the secret it points
at, resolved after decryption (§3.4, §4).

**2026-11-21: the reserved section `ingest`** (Go `9bda81fd` and the ingestion config writes; ledger
`docs/go-mirror/2026-11-21-ingestion.md`, slice 4). The generic writes refuse section `ingest`, and
its values are shown only to a caller who can update ingestions (§1.3).

## 1. Aggregate

**Platform config** (`app_platform_configs`) — one system-wide setting per
*coordinate* `(applicationCode, section, property, scope, clientId)`. The
sibling table `app_platform_config_access` is no longer read or written
(`config-permissions.md` §A.3; its drop waits for cutover).

### 1.1 Platform config

| Field | Type | Notes |
|---|---|---|
| `id` | `pcf_` + 13-char TSID | generated on first set |
| `applicationCode` | string, required | the application the setting belongs to (a code, not an id, no foreign key); a **set** must name an existing application (404 `Application_NOT_FOUND`) |
| `section` | string, required | |
| `property` | string, required | |
| `scope` | `GLOBAL` \| `CLIENT` | **derived from `clientId`**: present ⇒ `CLIENT`, absent ⇒ `GLOBAL`. Never set independently. |
| `clientId` | string, optional | the **id** of the client a `CLIENT`-scoped value belongs to; a request may name the client by id or identifier, and the identifier is resolved to the id before anything is read or written (§3.2) |
| `valueType` | `PLAIN` \| `SECRET` | default `PLAIN`; a `SECRET` is stored encrypted (§1.2) and answered `***` (§4) |
| `value` | string, required (may be empty; a `SECRET` may not) | a `PLAIN` value as written; a `SECRET`'s stored form (§1.2) |
| `description` | string, optional | |
| `createdAt`, `updatedAt` | timestamps | `updatedAt` is stamped `now()` on every persist; it is the reveal's version of a secret |

The **coordinate** `(applicationCode, section, property, scope, clientId)` is
unique (`uq_app_platform_config_key`). The lookup key used everywhere is
`(applicationCode, section, property, clientId?)` with scope derived; a
`GLOBAL` lookup matches `client_id IS NULL`.

**Caveat (load-bearing or accident?):** the unique index treats `NULL`s as
distinct, so for `GLOBAL` rows (`client_id IS NULL`) the database does *not*
enforce the coordinate's uniqueness — only the set operation's
find-by-coordinate-then-upsert does. Owner question 10.

Strict enum reads (X-06): an unrecognised stored `scope` or `valueType` fails
the read (`CorruptPlatformConfigException` with the row id, a list containing
the row fails too); an unrecognised `valueType` on a set command is 400
`INVALID_VALUE_TYPE` (owner ruling 2026-09-06 #19).

`PlatformConfig#toString` masks a `SECRET`'s value: between a set and its
write the record holds the plaintext.

### 1.2 A `SECRET` at rest (Go `4d4c6c8c`, `ebdf116c`) **[C]** shared with Go

| Item | Rule |
|---|---|
| Stored form | `encrypted:` + base64(`0x02` ‖ nonce(12) ‖ AES-256-GCM ciphertext ‖ tag(16)), the v2 envelope of `encryption.md` §2a, sealed under the current `FLOWCATALYST_APP_KEY` |
| Binding (AAD) | `"fc:platform-config:v1" NUL app NUL section NUL property NUL clientId` (UTF-8; `clientId` empty for the global value) — Go `secretAAD` byte for byte. A ciphertext copied to another row (another application, client, section or property) does not open there |
| Legacy forms | a row without the `encrypted:` marker is legacy plaintext; an `encrypted:` row in the v1/v0 layout is sealed but unbound. Both are read (when a key is configured) and are due to be re-sealed |
| Start-up | `PlatformConfigRepository#encryptLegacySecrets` (wired in `Platform`, over `pools.api()`): every `SECRET` row in a legacy form is re-sealed bound; each row by a compare-and-set on the value read (`UPDATE … WHERE id = ? AND value_type = 'SECRET' AND value = <read>`), so a conversion at one replica's start cannot undo a value set meanwhile; no `updated_at` bump (the value did not change). Idempotent. A row no key opens is counted, logged at WARN and left alone |
| Read repair | a reveal of a legacy-form secret re-seals it the same way; a failed repair is logged, never the reveal's failure |
| No key | the platform starts; the conversion logs the number of `SECRET` rows it cannot touch (ERROR); every `SECRET` write is refused (400 `ENCRYPTION_NOT_CONFIGURED`, and the repository's `persist` refuses again as the last line), every reveal is refused (500 `REVEAL`), legacy plaintext included. A `SECRET` is never stored in plaintext |
| `PLAIN` rows | untouched by all of the above |
| Rotation | a bound value sealed under a key in `FLOWCATALYST_APP_KEY_PREVIOUS` still opens. Java has no re-encryption job (Go's `fc-server reencrypt` re-keys these rows; Java does not) |

Interop was checked against Go's own code: vectors sealed by a verbatim copy of
Go's `encryption` package open in Java (`EncryptionTest`,
`PlatformConfigSecretStorageTest#aSecretGoStoredReadsBack…`), and a fixed-nonce
seal matches Go's bytes.

### 1.3 The reserved section `ingest` (Go `ReservedSection`)

Section `ingest` holds the per-environment settings of ingestions (`ingestion.md` §11): each entry is
written only through the ingestion that names it (`PUT /api/ingestions/{id}/config`), which checks it
against every ingestion that does. So:

- `SetProperty` and `DeleteProperty` refuse it in their validate phase, after the required fields:
  400 `CONFIG_SECTION_RESERVED` "section 'ingest' holds ingestion settings, which are changed on the
  ingestion (PUT /api/ingestions/{id}/config), not here". The section is compared as Go's
  `strings.EqualFold` compares it, surrounding white space ignored (`INGEST`, ` Ingest `, `ingeſt`
  are reserved; `İngest` and `ıngest` are not). The DELETE route does not treat it as done.
- A read is as for any section, except that the value of an entry in the list and the get is `***` to
  a caller who does not hold `platform:ingestion:ingestion:update` (owner ruling 2026-10-27): the
  settings name accounts and endpoints, and who merely views is told the entry exists.
- An ingestion writes its entry (`PLAIN`) and the secrets it binds (`SECRET`, section `secrets`, the
  ingestion's application, `CLIENT` at its client) through `PlatformConfigRepository` in its own unit
  of work; every secret value passes `SetProperty.validSecretValue` for its row and is sealed as §1.2
  says, with a `property-set` event per row.

## 2. State machine

No lifecycle states. The transitions:

| Transition | Effect |
|---|---|
| `set(value, valueType?, description)` | `value` replaced; `description` replaced (absent ⇒ cleared); `valueType` replaced only when given, otherwise kept (`PLAIN` on first set) |
| delete | the row goes ([DeleteProperty], §9) |

## 3. Authorization model

Permissions always come from roles (`permissions-from-roles.md`); anchor scope
is reach, never authority. The rules live in `PlatformConfigRules`; the routes
and both use cases run them.

### 3.1 The application half (before any client lookup)

| Call | Admin permission | Application-service permission |
|---|---|---|
| list, get | `platform:admin:config:view` | `platform:application-service:config:view` |
| set, delete | `platform:admin:config:manage` | `platform:application-service:config:manage` |
| reveal | `platform:admin:config:reveal`, at anchor tier | `platform:application-service:config:reveal` |

1. An anchor-tier caller restricted to some applications (not
   all-applications; an application's service account) touches only those:
   an application code it is not bound to, or that names no application, is
   one 403 `FORBIDDEN` "Not authorised for application '<code>'" (codes cannot
   be probed). Go `ConfineApp`.
2. The caller holds the admin permission, or the application-service
   permission while application-scoped (an all-applications account is not
   "its own application" and needs the admin one). Otherwise 403
   `PERMISSION_REQUIRED` "permission required: <admin code>"; unauthenticated
   403 `UNAUTHENTICATED`.
3. A caller admitted by the application-service permission alone is bound to
   the application at any tier (rule 1's check).
4. Below anchor tier a holder of the admin permission keeps
   `config-permissions.md` §A.2's "no per-application restriction"; its
   client reach is §3.3's. (Go: below anchor tier the per-role access grants
   decide; Java has none.)

### 3.2 The client reference

A request's `clientId` (query, or the PUT body when the query is absent) is a
client's `clt_` id or its identifier in any case. It is resolved to the id —
by id, then by lower-cased identifier — **only after the application half has
passed**, so a caller without access gets the same 403 for a real and an
unknown client; an authorised caller gets 404 `Client_NOT_FOUND`. Blank means
the application-wide value.

### 3.3 The client reach (Go `ReachFor`)

| Caller | Reaches |
|---|---|
| below anchor tier | its own clients (the `clients` claim; `id:identifier` counts as the id); the global value readable, never writable |
| anchor, all applications; or a person confined only to some applications | every client and the global value |
| an application's service account (anchor, application-scoped, a principal fronting a service account) | the clients it is linked to — its explicit `client_ids` when it has any, otherwise the clients its application is enabled for (`app_client_configs.enabled`) — plus its application's global value, read and write |

The list shows only reachable rows; a get, set, delete or reveal of an
unreachable value is 403 `FORBIDDEN` "Not authorised for client '<id>'"; a set
or delete of the global value by a caller that may not write it is 403
`FORBIDDEN` ("…pass clientId").

### 3.4 The reveal

Reveal is always a permission, never implied by view, manage or being an
application's service account. In no seeded role but
`platform:config-secrets-admin` (view + manage + reveal); super-admin's
wildcard covers it; `platform:admin` cannot reveal. After §3.1 (with the reveal
row of the table): the client reference is resolved; a client-scoped value
needs `AuthContext#canAccessClient`; below anchor tier only a client-scoped
value may be revealed (the application-wide value is 403); then §3.3.
Refusal codes: non-anchor without either permission 403 `ANCHOR_REQUIRED`,
anchor without either 403 `PERMISSION_REQUIRED`, an all-applications holder of
the application-service permission 403 `FORBIDDEN`.

A `SECRET` whose plaintext is an external secret reference is resolved after
decryption, for the row's owner (its application code and client id), before
the audit row (`PlatformConfigRules.handedOut`). One that does not resolve
revealed nothing: no audit row, and 409 with the reference's code
(`SECRET_REFERENCE_NOT_FOUND`, `_DENIED`, `_KEY_MISSING`, `_NOT_ALLOWED`) or
503 `SECRET_REFERENCE_UNAVAILABLE` (retryable; logged at WARN with the
reference). Java has one reveal (the API's); it resolves. Go also has an
administrator's reveal for its console that answers the stored reference;
Java has no console page for config secrets.

### 3.5 Seeded roles

| Role | config view | manage | reveal | application-service config view / manage / reveal |
|---|---|---|---|---|
| `platform:super-admin` | wildcard | wildcard | wildcard | wildcard |
| `platform:admin` | yes | yes | **no** | no |
| `platform:admin-readonly`, `platform:viewer` | yes | no | no | no |
| `platform:config-secrets-admin` (new, appended) | yes | yes | yes | no |
| `platform:application-service` | no | no | no | yes / yes / yes (V40 on an existing database) |

## 4. HTTP surface (lockfile)

All routes require a bearer (or the session); every error is the `ErrorModel`
envelope. The SPA passes `clientId` as a **query** parameter.

| Method / path | Gate | Success | Notes |
|---|---|---|---|
| `GET /api/platform-config/{app}` | §3.1 view | 200 `ConfigListResponse` `{items}` | reachable rows (§3.3) by `section, property`; a client row carries `clientIdentifier` beside `clientId` |
| `GET /api/config/{app}/{section}/{property}?clientId=` | §3.1 view, §3.3 | 200 `ConfigResponse` | 404 `Config_NOT_FOUND` (`Config not found: app/section/property`) |
| `GET /api/config/{app}/{section}/{property}/secret?clientId=` | §3.4 | 200 `SecretResponse`, `Cache-Control: no-store` | 404 `Config_NOT_FOUND`; 400 `NOT_A_SECRET` for a `PLAIN` value; a reference that does not resolve 409 with its code or 503 `SECRET_REFERENCE_UNAVAILABLE`; one audit row per reveal, or a refusal |
| `PUT /api/config/{app}/{section}/{property}?clientId=` | §3.1 manage (before the client is resolved), then the use case's §3.1 + §3.3 | 200 `ConfigResponse` (re-read after the write) | `X-On-Behalf-Of` |
| `DELETE /api/config/{app}/{section}/{property}?clientId=` | as PUT | 204 | **idempotent**: absent ⇒ 204; `X-On-Behalf-Of` |

**Masking.** A `SECRET`'s `value` is the literal `***` in every list, get and
PUT answer, **for every caller** (Go `4d4c6c8c`). This supersedes
`config-permissions.md` §A.2's "unmasked only to a holder of `manage`" and §4
open question 5 (the PUT answered the value as written): the plaintext now
leaves only through the reveal. **Except a reference:** a `SECRET` whose
plaintext is an `aws-sm://` / `aws-ps://` reference shows the reference (a
reference is not a secret; `PlatformConfigRules.shownValue`). The read
decrypts each `SECRET` to know; one that cannot be opened (no key, no key opens
it) stays `***`.

**The reveal's audit row** (`aud_logs`): `entity_type` `PLATFORM_CONFIG`,
`entity_id` the config id, `operation` `SECRET_REVEALED`, `operation_json`
`{applicationCode, section, property, onBehalfOf?}` (never the value),
`principal_id` the caller, `client_id` the value's client. Written before the
answer, in its own statement; if it cannot be written the reveal is refused
(500 `AUDIT`), and with no audit log wired every reveal is refused. The route
is `API_READ` (its one write is outside a use case).

**`X-On-Behalf-Of`** (set, delete, reveal): who a calling service account acts
for, recorded in the audit row (`onBehalfOf`). Honoured only from a principal
of type `SERVICE`, ignored from anyone else; trimmed; more than 256 characters
or a control character is 400 `INVALID_ON_BEHALF_OF`.

Wire shapes:

| Schema | Fields | Notes |
|---|---|---|
| `SetPropertyRequest` | `value`*, `valueType` (`PLAIN`\|`SECRET`), `description`, `clientId` | `clientId` id or identifier |
| `ConfigResponse` | `id, applicationCode, section, property, scope, clientId?, clientIdentifier?, valueType, value, description?, createdAt, updatedAt` | optional fields omitted when null; `clientIdentifier` on list answers only; timestamps RFC 3339 with 6 fractional digits, `Z` |
| `SecretResponse` | `applicationCode, section, property, clientId?, value, updatedAt` | `updatedAt` is the secret's version: it changes when it is set |
| `ConfigListResponse` | `items[]` | no pagination |

## 5. Validation (command shape, before authorization)

| Rule | Code (400) | Message |
|---|---|---|
| `applicationCode`, `section`, `property` non-blank (in that order) | `FIELD_REQUIRED` | `<field> is required` |
| `value` present (empty allowed for `PLAIN`) | `FIELD_REQUIRED` | `value is required` |
| `valueType` `PLAIN` or `SECRET` when given | `INVALID_VALUE_TYPE` | `valueType must be PLAIN or SECRET` |
| a `SECRET`'s value is not `***` (trimmed) — checked here when the type is named, in the execute phase when it is kept | `SECRET_VALUE_MASKED` | the mask written back would replace the secret |
| a `SECRET`'s value is not empty (same two places) | `SECRET_VALUE_REQUIRED` | `a secret's value is required` |
| a `SECRET`'s value (trimmed) does not start `gcp-sm://`, `vault://` or `env://` (same two places) | `SECRET_REFERENCE_UNSUPPORTED` | names the scheme and the two that work |
| a `SECRET`'s `aws-sm://` / `aws-ps://` value is admitted by `FC_SECRET_REFERENCE_ALLOW` for the row's application code and client id (same two places) | `SECRET_REFERENCE_NOT_ALLOWED` | names the allowed entries, or says the platform allows none |

`SetProperty.validSecretValue(value, owner, references)` is the one place a
secret's new value is checked (`secret-references.md` §2). A `PLAIN` value is
never checked. After
authorization, in execute: 404 `Application_NOT_FOUND`, then 400
`ENCRYPTION_NOT_CONFIGURED` for a `SECRET` with no key. Malformed JSON body →
400 `INVALID_JSON` (transport).

## 6. Authorization placement

| Where | What |
|---|---|
| Handler (list, get, reveal) | the whole rule through `PlatformConfigRules` |
| Handler (set, delete) | §3.1 manage before the client is resolved; delete also §3.3 before the use case runs |
| `SetProperty`, `DeleteProperty` — authorize phase | `PlatformConfigRules#authorizeSet`: §3.1 manage + §3.3 write, whoever runs them |

## 7. Not-found (execute phase)

| Operation | Condition | Code | Status |
|---|---|---|---|
| `SetProperty` | the application code names no application | `Application_NOT_FOUND` | 404 |
| `DeleteProperty` | no value at the coordinate | `Config_NOT_FOUND` | 404 (the route answers 204) |
| get, reveal | no value at the coordinate | `Config_NOT_FOUND` | 404 |
| any | the client reference names no client (authorised caller) | `Client_NOT_FOUND` | 404 |

## 8. Domain events

Source `platform:admin`; spec version `1.0`; subject
`platform.platformconfig.{id}` (so `aud_logs.entity_type` is `Platformconfig`
for the use cases' rows; the reveal's own row says `PLATFORM_CONFIG`, as Go's
does); message group `platform:platformconfig:{id}`. `data` omits null fields
and never carries the value.

| Type | `data` fields |
|---|---|
| `platform:admin:platform-config:property-set` | `configId, applicationCode, section, property` |
| `platform:admin:platform-config:property-deleted` | `configId, applicationCode, section, property, clientId?` (new, catalogued; the seeder adds the type and schema to an existing database) |

Every event writes one `msg_events` row and one `aud_logs` row (`operation` =
`SetPropertyCommand` / `DeletePropertyCommand`, `operation_json` the command;
a `SET`'s `value` is masked unless the command says `PLAIN`,
`audit-redaction.md`; the commands carry `onBehalfOf`) in the same transaction
as the row change.

## 9. Persistence

- Upsert `ON CONFLICT (id)` updating only `value_type, value, description,
  updated_at`; coordinate columns and `created_at` are insert-only;
  `updated_at` is stamped `now()` at persist time. A `SECRET`'s value is
  sealed in `persist` (§1.2).
- **Delete is the `DeleteProperty` use case** (Go `ebdf116c`; owner question 3
  answered by Go): authorize phase §6, an audit row and `property-deleted`.
- The storage repairs of §1.2 are the only writes outside the unit of work.
- **An application's delete removes its configuration** (Go `ebdf116c`; owner
  ruling 2026-11-22): every value of its code (secrets included) and every
  config access grant, in the delete's transaction (`ApplicationRepository.delete`,
  `docs/spec/application.md` §3), so a later application with the same code
  inherits nothing. V48 (Go 091) removed the orphans of earlier deletions, keeping
  the platform's own code and any code that matches an application only when case
  and surrounding spaces are ignored. Ledger: `docs/go-mirror/2026-11-22-owner-rulings.md`.

## 10. Reads needed by other subsystems

`publicapi` and `branding` read one `PLAIN` coordinate through
`PlatformConfigRepository#findByCoordinate`, over a repository without a key
(they never read a `SECRET`).

## 11. Open questions for the owner (summary)

1. ~~`canRead` always true~~ — withdrawn with the access table.
2. ~~applicationCode not validated~~ — a set now needs an existing application (Go `ebdf116c`).
3. ~~Delete without event or audit~~ — answered: `DeleteProperty` (Go `ebdf116c`).
4. ~~A `SECRET` value in clear in the audit row~~ — masked (`audit-redaction.md`).
5. ~~`PUT` answers the unmasked value~~ — now `***` for everyone (Go `4d4c6c8c`; supersedes `config-permissions.md` §A.2's masking sentence; **confirm**).
6. ~~Unknown valueType stored as PLAIN~~ — ruled 2026-09-06 #19: 400.
7. `value` missing from the body: Java → 400 `FIELD_REQUIRED` (Go → huma 422). Keep?
8. Body `clientId: ""` → treated as absent.
9. `PUT` with a body-only `clientId` answers 200 with the client value.
10. `uq_app_platform_config_key` does not enforce uniqueness for `GLOBAL` rows.
11. **New:** the application-service write permission is named
    `platform:application-service:config:manage` (Java's `manage` ruling)
    where Go names it `…:config:update`. A database shared with Go carries
    both only after each platform's own grant runs. Keep `manage`?
12. **New:** `ENCRYPTION_NOT_CONFIGURED` for a `SECRET` write without a key is
    400 (Java's existing code for that refusal, `encryption.md` §5); Go
    answers 500. Keep?
