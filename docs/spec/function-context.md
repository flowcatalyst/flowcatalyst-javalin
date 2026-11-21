# Spec — what a function is given: config, secrets, logger, database, HTTP, events, dispatch jobs (package D, slice D4)

Design: `docs/function-runner-plan.md` §5 (`FunctionContext`), §7 (data access), §10 items 2, 10.
API: `function-api` `FunctionContext` (D1/I3). Builds on B (`function-api.md`), I2 (`function-invocation.md`),
D2/D3 (host). Owner rulings 2026-09-20:

- **R12** config values and secrets are **stored on the platform, per function**, and reach hosts in
  desired state.
- **R13** a function emits events **through the host, on its behalf** — no application credential is
  distributed — and **may emit only event types its own application owns**.

## 1. Platform: config and secrets (slice D4a)

Per **function**, not per version: a value outlives a deploy; what a *version* brings is the list of
keys it needs (`manifest.config`, `manifest.secrets`, `manifest.db[].secretRef`).

Schema (V13, unreleased, edit in place; Java-only; named per the registry spec's rule):
`fn_config(function_id → fn_functions ON DELETE CASCADE, key VARCHAR(100), value TEXT NOT NULL,
updated_by, updated_at, pk (function_id, key))`; `fn_secrets(… same …, value_ref TEXT NOT NULL)` —
`value_ref` is `Encryption`'s `encrypted:` form under `FLOWCATALYST_APP_KEY`, exactly as service-account
secrets are stored. Keys: `^[A-Za-z][A-Za-z0-9_./-]{0,99}$` (`SETTING_KEY_INVALID`) — the manifest's
`config`/`secrets`/`secretRef` entries are held to the same rule (package A `Manifest`: add it).

Routes (`FunctionApi`; reach as every by-address route; outside the lockfile; `parity/surface.json`):

| Route | Permission | Behaviour |
|---|---|---|
| `GET /api/functions/{address}/config` | `FUNCTION_VIEW` | `{values: {k: v}, declared, missing, declaredBy}` — see "declared over the candidate" below |
| `PUT /api/functions/{address}/config` | `FUNCTION_MANAGE` | full replacement `{values: {k: v}}`; ≤ 100 keys, value ≤ 8 KiB (`SETTING_TOO_LARGE`); 200 with the GET shape (same `?version=` handling). `SetFunctionConfig`; event `platform:function:config:updated` with **keys only** |
| `GET /api/functions/{address}/secrets` | `FUNCTION_VIEW` | `{keys: [{key, updatedAt, updatedBy, reference?}], declared, missing, declaredBy}` — **never a value, in any response, log, event, audit row or `toString`**; `reference` is the stored `aws-sm://` / `aws-ps://` reference of a secret that is one (a reference is not a secret, 2026-11-21), omitted otherwise |
| `PUT /api/functions/{address}/secrets/{key}` | `FUNCTION_SECRET_MANAGE` (`platform:function:secret:manage`, new; to `messaging-admin` and `function-publisher`) | `{value}`; value ≤ 8 KiB, non-empty; 204. `SetFunctionSecret`; event `…:secret:set` (key only). The audit command's `toString`/JSON masks `value` — check how `aud_logs` serialises the command and prove the value is not in the row. An external secret reference is checked (`secret-references.md` §2): 400 `SECRET_REFERENCE_UNSUPPORTED` for `gcp-sm://`, `vault://`, `env://`; 400 `SECRET_REFERENCE_NOT_ALLOWED` outside `FC_SECRET_REFERENCE_ALLOW` (in validate for what no owner could be admitted for, in execute for the function's own application code and client id); an allowed `aws-sm://` / `aws-ps://` reference is stored verbatim, not sealed |
| `DELETE …/secrets/{key}` | same | 204; `…:secret:deleted`. 404 when absent |

`FLOWCATALYST_APP_KEY` unconfigured ⇒ the secret routes are `503 ENCRYPTION_UNCONFIGURED` and
desired state carries no secrets (and says so: see `missingSecrets` below) — never plaintext at rest.

**`declared` over the candidate, not only live** (2026-09-22, backlog unit S1 — the settings routes
used to compute `declared`/`missing` from the LIVE manifest alone, so before the first promote they
said nothing was declared while `PromoteVersion.requireSettingsPresent` refused with
`SETTINGS_MISSING`). Both `GET` routes, and `PUT config`'s response, accept an optional `?version=<n>`
query parameter (`400 VERSION_INVALID` when not a positive integer):

- **Absent**: `declared` is the ordered union of the live manifest's keys and the keys of the
  **newest non-retired version** — the highest `version` whose state is `PUBLISHED` or `READY`
  (`FunctionVersionRepository#findNewestNonRetired`); live's keys first, then the candidate's not
  already listed. Since the live version can never be retired (`RetireVersion`'s own guard), this
  is always at least the live version itself once nothing newer is `PUBLISHED`/`READY`.
- **Present**: `declared` is live's keys ∪ that EXACT version's keys; a version that does not exist
  for this function ⇒ `404 FunctionVersion_NOT_FOUND` (the same error `getVersion` gives). A
  `RETIRED` version named explicitly is still honoured — its keys are historical, but the caller
  asked for them by number.
- `missing` is `declared` minus the present keys, unchanged.
- The response carries `declaredBy: [{version, keys}]` — one entry per manifest that contributed
  (live first, then the candidate if it is a different version), each with that manifest's OWN full
  key list (not just the keys it added beyond another entry), so a caller can say which version(s)
  want a given key.

**Promote** gains a check: every key the version's manifest declares (`config`, `secrets`, each
`db[].secretRef`) must have a value ⇒ else conflict `SETTINGS_MISSING` naming the keys. Failing at
promote is kinder than a function that loads and throws on its first `require`. Publish does not
check (values are often set between publish and promote).

**Desired state**: an entry carries `config: {k: v}` and `secrets: {k: v}` **restricted to the keys
that entry's own manifest declares** — a host never receives a secret the version did not ask for —
plus `missingSettings: [keys]` when any declared key is unset (a candidate may be missing some). Same
masking discipline as `webhookSigningSecret`; they are in the hashed bytes, so a change moves the ETag.

**A secret that is an external reference** (2026-11-21, `secret-references.md` §3): the stored value is
tested with `SecretReferences.isReference` **before** decryption and, when it is one, resolved for the
function's owner (its address's application label, which is its application's code, and its client id)
through the resolver's cache, so the document's bytes (and ETag) are steady across polls and a failed
refresh serves the last value rather than flipping it. One that does not resolve is **left out** of
`secrets` (so it is in `missingSettings` and the guest's `secret(...)` answers not-set), the function
stays in the document, and `DesiredState` logs ERROR once per (function, key, code) per resolver TTL
with the address, key, reference and code — never a value, never the reference in place of the value.
A legacy row under a scheme nothing resolves (`gcp-sm://…`) is dropped as before. Without an app key
nothing is read, references included (this section's rule).

## 2. Host: the context (slice D4b)

`HostFunctionContext` is built when a version is loaded and passed to `init` and every `handle`.

- **`config()` / `secrets()`**: the entry's maps. `get` ⇒ `Optional`; `require` on an undeclared or
  unset key ⇒ `IllegalStateException` naming the key (never the value). `Secrets.toString` prints keys.
- **A settings change reloads the function**: the reconciler compares each loaded version's settings
  fingerprint (sha256 over the sorted config+secret maps) with the new document's; different ⇒ load a
  fresh `LoadedFunction` with a new context (`init` runs again), swap, close the old after it drains —
  the same "new before old" path as a promote. A function never observes a half-updated context.
- **`logger()`**: a `System.Logger` backed by SLF4J logger `fn.<address>`. **The MDC keys are set on the
  worker thread that runs the function** (D3 set them on the request thread; Logback's MDC is not
  inherited by child threads, so a function's own log lines carried none) and cleared in its `finally`.
  Parameterised messages are formatted with `MessageFormat` as `System.Logger` specifies; a throwable
  goes to `setCause`. Level mapping: `TRACE/DEBUG/INFO/WARNING/ERROR` ⇒ the SLF4J level; `ALL`/`OFF` as
  the JDK defines.
- **`dataSource(name)`**: `name` must be a `manifest.db[].name` ⇒ else `IllegalArgumentException`.
  The DSN is the secret named by that entry's `secretRef` (a JDBC URL with credentials, or
  `postgres://user:pass@host/db` — accept both, normalise to JDBC; **PostgreSQL only**, the one driver
  on the host's class path; anything else is a load failure `DB_UNSUPPORTED`). `DbPools`: one
  HikariCP pool per distinct (normalised DSN), shared by every function declaring it, `maximumPoolSize`
  = the **largest** `poolSize` among its current users (raised on demand, never above the client
  ceiling the platform already enforced), wrapped in the server's `GatedDataSource`; reference-counted
  by loaded version; closed when the last user unloads; at most `FC_FN_MAX_DB_POOLS` (default 16)
  distinct pools — one more is a load failure `DB_POOL_LIMIT`, not an eviction of a pool in use.
  The function receives a `DataSource` whose `close`/`unwrap` do nothing/refuse — it cannot close the
  shared pool or reach Hikari. The DSN appears in no log line or exception message (mask the URL's
  userinfo and password parameters in anything that prints it).
- **`http()`**: `HttpCaller.send(HttpCall)` over one shared `java.net.http.HttpClient`. The target
  host must match `manifest.httpAllow` — an entry is an exact host name or `*.suffix` (matches
  subdomains, not the apex); schemes `https` only unless the host is `localhost`/`127.0.0.1`;
  redirects are **not** followed (the function sees the 3xx — following one would step outside the
  allowlist); timeout = `min(HttpCall.timeout, time left before the invocation deadline)`; refusal ⇒
  `HttpCallRefusedException` (API-jar type) naming the host. Design §5 is explicit that for JVM
  functions this is a convention, not containment — say so in the API doc.
- **`events()`**: §3.
- **`clock()`**, **`address()`**, **`version()`**: as D1.

### 2.1 Wasm functions: the same context, reached through host functions (W2)

A Wasm version gets the same `HostFunctionContext`; its guest reaches it only through what the module
imports (`docs/spec/function-wasm-runtime.md` §4 — the loader refuses any other import, so
everything not in this table is denied by never being linkable). Every failure is a value the guest
reads, never a trap:

| Guest call | Namespace / name | Backed by | Notes |
|---|---|---|---|
| log | Extism `log_*` (built in) | `logger()` (`fn.<address>`) | the guest's WASI stdout/stderr go there too, at INFO/WARN, line by line; the runtime's own diagnostics as well — nothing reaches the host's streams |
| config | Extism `config_get` (built in) | `config()` | only keys `manifest.config` declares; any other ⇒ absent |
| secret | `extism:host/user` `fc_secret_get(key) → value \| empty` | `secrets()` | only keys `manifest.secrets` declares; undeclared or unset ⇒ empty; never logged |
| HTTP | Extism `http_request` / `http_status_code` / `http_headers` (built in) | `http()` — `AllowlistHttpCaller` | allowlist, `https` except loopback, no redirects and the deadline cap are **enforced** here (for a JVM function they are a convention). A refusal or transport failure answers status `0` with body `{"error": "<why>"}`; response headers reach the guest (repeated values joined with `", "`) |
| events | `extism:host/user` `fc_emit_event(json) → json` | `events()` | `OutboundEvent`'s shape (`type`, `dedupId` required; `data` any JSON value); answers `{"ok":true}` or `{"ok":false,"error":"<platform code>"}` (`DEDUP_ID_REQUIRED`, `EVENT_TYPE_NOT_OWNED`, `UNAVAILABLE`, …) |
| time | WASI `clock_time_get` | `clock()` | WASI has no preopened directories, no environment, no arguments; `random_get` is a `SecureRandom` |
| database | `extism:host/user` `fc_db_query` / `fc_db_execute` / `fc_db_begin` / `fc_db_commit` / `fc_db_rollback` (JSON in, JSON out) | `dataSource(name)` — the same `DbPools` pools and caps | W4, `docs/spec/function-wasm-db.md`: only `manifest.db[]` names (else `DB_NOT_DECLARED`); positional parameters, never interpolated; connections and transactions scoped to the call (a transaction still open when it ends is rolled back); each statement's timeout is the time left before the deadline; 10 000 rows / 8 MiB of row JSON per query; errors `{"error":{code,message}}` by SQLSTATE class; SQL and parameters never logged |

## 3. Emitting events (slice D4c)

`POST /control/functions/events` (`requireAnchor` + `FUNCTION_HOST_CONTROL`; 401 without a credential):

```json
{ "hostId": "…", "address": "billing.invoices.create", "version": 12,
  "events": [ { "type": "billing:invoices:invoice:created", "subject": "…", "dedupId": "…",
                "data": { … }, "correlationId": "…", "causationId": "…", "messageGroup": "…" } ] }
```

Checks, in order — each its own code; **nothing is written unless every event passes**:

1. `hostId` is a host whose last heartbeat is inside `LIVE_WINDOW` (`HOST_UNKNOWN`, 409);
2. the function exists and is `ACTIVE`, and `version` is its live version or its newest published
   candidate **in that host's pool** (`FUNCTION_NOT_SERVED_BY_HOST`, 409) — a host can speak only for
   what it runs;
3. 1–100 events; each `dedupId` non-blank and unique in the batch (`DEDUP_ID_REQUIRED`,
   `DEDUP_ID_DUPLICATE`); `data` an object ≤ 256 KiB;
4. **ownership (R13)**: each `type` is an existing, non-archived event type whose `application`
   equals the function's application code ⇒ else `403 EVENT_TYPE_NOT_OWNED` naming the type and both
   applications. An unknown type is the same 403 (not a 404 that maps the catalogue).

Then the events are written through **the same mapper and repository `POST /api/events/batch` uses**
(`EventIngestMapper`; same dedup behaviour — a repeated `dedupId` is the ingest path's idempotent
no-op, reported per event as the ingest routes report it), with `source = function:<address>`,
`clientId` = the function's owner (absent for a platform function), the correlation fields as given.
Response `{results: [...]}` in the ingest routes' shape.

Host: `Events.emit(OutboundEvent)` ⇒ one POST (batch of one) with the host's own token;
`dedupId` is required by the API type; `correlationId` defaults to the inbound event's own `correlationId` when the request was a
webhook delivery that carries one (the emitted event belongs to that flow), else `X-Correlation-Id`,
else the invocation id; `causationId` defaults to the inbound event's id; a 2xx ⇒ `EmitResult.Emitted` carrying `results[0].id`; non-2xx ⇒ `EmitResult.Refused` (API-jar type) carrying the platform's error code and status, a transport failure `UNAVAILABLE`/503 — returned, never thrown (owner ruling 2026-09-25, backlog item 11) — so a
function can `Result.retry` on a 5xx and fail loudly on `EVENT_TYPE_NOT_OWNED`.

### 3.1 The same gap on the ordinary ingest path — not fixed here, written down

`POST /api/events` and `/api/events/batch` check one coarse permission (`BATCH_EVENTS_WRITE`) and
nothing about **whose** event type is being emitted: any principal with that permission can emit any
application's events. The owner's ruling (R13's second sentence) is that this should hold on the
outbox/ingest path too. It is a change to a Go-parity route that every SDK and outbox producer uses —
its own unit on `main`, with its own spec (what "owns" means for an application-scoped service
account vs a user; rollout: warn-then-enforce?). `docs/backlog.md` gets the entry; this slice does
not touch the ingest routes.

## 3a. Creating dispatch jobs (`dispatch.create`, mirrored from Go 2026-11-21)

A function creates a **dispatch job** for a webhook endpoint of a function of **its own application**,
through the host, on its behalf, holding no platform credential — as it emits events (§3). Go
`internal/platform/function/control/dispatch.go` with F23 and F24 of Go's `docs/platform-bug-fixes.md`
is the reference; the Go hand-off of 2026-10-15 is out of date where they differ
(`docs/go-mirror/2026-11-21-function-dispatch.md` lists where). JVM functions only: the WebAssembly and
JavaScript guests have no `dispatch.create`.

**The declaration.** A version's manifest declares every destination (`Manifest.DispatchSpec`):

```json
"dispatches": [ { "target": "billing.invoices.logger", "path": "/deliver",
                  "connection": "billing-conn", "pool": "billing-slow" } ]
```

`target` an address (`app.service.name`); `path` a literal absolute path (no `{ } * ? #`, backslash,
whitespace, `%`, `//`, no `.`/`..` segment); `connection` **required**, a connection code
(`^[a-z][a-z0-9-]{0,99}$`); `pool` optional, a dispatch pool code (`^[a-z][a-z0-9_-]{0,99}$`); one entry
per `(target, path)`. A shape problem is `DISPATCH_INVALID` (every one reported, with its pointer), a
repeated `(target, path)` `DISPATCH_DUPLICATE`. **Publish** (and `manifest/check`, so `fcdev fn validate`)
refuses each target whose application label is not the function's own: `DISPATCH_NOT_OWNED` (400,
`dispatches "<target><path>" is not a function of application "<app>"`). Whether the target exists and
takes a signed POST, and whether the connection and pool exist, are checked per call (a function may be
deployed before its target). The stored reader drops an entry it cannot read (no connection, a bad
address or path) and logs it, so a call naming it is `DISPATCH_NOT_DECLARED`.

**The route.** `POST /control/functions/dispatch-jobs` (`requireAnchor` + `FUNCTION_HOST_CONTROL`; 401
without a credential), Java's control wire (Go names the function by `functionId`):

```json
{ "hostId": "…", "address": "billing.invoices.create", "version": 12, "invocationId": "…",
  "requestCorrelationId": "…",
  "dispatch": { "target": "billing.invoices.logger", "path": "/deliver", "code": "…", "subject": "…",
                "messageGroup": "…", "mode": "IMMEDIATE", "correlationId": "…", "causationId": "…",
                "contentType": "application/json", "descriptor": "…", "maxRetries": 3, "timeoutSeconds": 30,
                "dataOnly": true, "metadata": [ { "key": "tenant", "value": "acme" } ] },
  "payload": "<base64>" }
```

→ `201 {"jobId": "…"}`. The checks, in order, each its own code (Go's codes and messages); a refusal
writes nothing:

1. `dispatch.target` and `dispatch.path` non-blank (`DISPATCH_TARGET_REQUIRED`, 400);
2. the host is live and serves `address`@`version` — §3's checks 1 and 2 (`HOST_UNKNOWN`,
   `FUNCTION_NOT_SERVED_BY_HOST`, 409);
3. `(target, path)` is an entry of **that version's** `dispatches` (`DISPATCH_NOT_DECLARED`, 403);
4. the target's application label is the function's application code, checked **before** the lookup so
   the answer does not say whether another application has a function by that name; the target exists
   (`DISPATCH_TARGET_NOT_FOUND`, 404); its `applicationId` is the function's (`DISPATCH_TARGET_NOT_OWNED`,
   403, both); its owner is the function's, platform equal to platform only
   (`DISPATCH_TARGET_CLIENT_MISMATCH`, 403);
5. the target is `ACTIVE` (this port: no host serves a disabled function) and has a live version whose
   endpoint at the path — the most specific match, as the host routes it — is a `webhook` one
   (`DISPATCH_TARGET_UNAVAILABLE`, 409, saying which);
6. the declaration's pool, if any: the function's client's pool with the code, else the client-less one
   (a platform function sees client-less pools only); none visible `DISPATCH_POOL_NOT_FOUND` (404, so
   codes are not enumerable across tenants); the first match decides — not `ACTIVE`, or owned by another
   application, `DISPATCH_POOL_NOT_ALLOWED` (403);
7. the declaration's connection: the function's application's connection of its client, then of no
   client, then the shared (application-less) one of the client, then the shared client-less one; the
   first match decides; none `CONNECTION_NOT_FOUND` (404). **Its status is not checked**: a `PAUSED`
   connection holds the job (owner's intent, Go F24), it does not refuse the call;
8. the fields (400): payload ≤ 256 KiB (`DISPATCH_PAYLOAD_TOO_LARGE`), UTF-8 (`DISPATCH_PAYLOAD_NOT_TEXT`),
   valid JSON when the content type (default `application/json`) is JSON or `+json`
   (`DISPATCH_PAYLOAD_NOT_JSON`); `code` (default `<app>:function:<name>:dispatch`) starts with
   `<app>:`, has no whitespace, ≤ 255 bytes (`DISPATCH_CODE_NOT_OWNED`); `mode` empty or exactly
   `IMMEDIATE`/`NEXT_ON_ERROR`/`BLOCK_ON_ERROR` (`DISPATCH_MODE_INVALID`); `maxRetries ≥ 0`,
   `timeoutSeconds > 0`; metadata ≤ 50 entries (`DISPATCH_METADATA_TOO_MANY`), each key trimmed,
   non-empty, ≤ 100 bytes, value ≤ 1000 bytes, unique (`DISPATCH_METADATA_INVALID`), none starting
   `fn.` in any case (`DISPATCH_METADATA_RESERVED`); the correlation id ≤ 100 bytes
   (`DISPATCH_CORRELATION_TOO_LONG`).

The job is built through `DispatchJobIngestMapper` (the ingest routes' mapping): kind `TASK`, `source`
`function:<address>`, `targetUrl` = `FC_FN_POOL_URL` with the **target's live** pool +
`/functions/<target><path>` (promote wiring's builder), `clientId` the function's owner, `dataOnly`
default **true**, `correlationId` the function's else `requestCorrelationId`, `connection_id` the
resolved connection, `dispatchPoolId` the resolved pool (else none: the client's default pool),
no `serviceAccountId`; metadata the function's entries, then `fn.address`, `fn.version`,
`fn.invocation` (when given), then `causationId` when given (a job has no causation column). An explicit
`maxRetries: 0` is kept (the mapping reads 0 as the default). The payload is prepared through the payload
service (`FC_PAYLOAD_TABLE_WRITES`: a payload row of the job's own, offloaded when long; a refusal is the
ingest routes' `PAYLOAD_TOO_LARGE` / `PAYLOAD_NOT_TEXT` 400 or `PAYLOAD_STORE_UNAVAILABLE` 503) and the job
inserted with the keyed insert and **no key**: a function's job is not deduplicated, as in Go.

**Delivery.** The job has no subscription and names a connection, so the delivery-credentials resolver's
step 2b (`dispatch-delivery-credentials.md`) signs it with the connection's service account (a connection
that is gone declines, never falls back). The target's `webhook` endpoint verifies with its
application's signing secret, so the connection a declaration names should sign with that application's
account. The scheduler's claim skips a paused connection's jobs, which wait `PENDING` and are released when
it is active again.

**Host.** `FunctionContext.dispatcher()` is `ControlPlaneDispatcher` over `ControlPlane.dispatch` (one
POST per call, the host's own token, a 401 refreshes once). `Dispatcher.dispatch(DispatchJob)` answers
`DispatchResult.Dispatched(jobId)` or `DispatchResult.Refused(code, status, message)` — returned, never
thrown, as `EmitResult` (owner ruling 2026-09-25, backlog item 11); `retryable()` is a 5xx (a transport
failure is `UNAVAILABLE`/503). Before calling, the host refuses a `(target, path)` its loaded version does
not declare (`DISPATCH_NOT_DECLARED`, 403) and a payload over 256 KiB (`DISPATCH_PAYLOAD_TOO_LARGE`, 400)
— the platform's own codes, so a function branches on one vocabulary. `requestCorrelationId` is the
invocation's correlation default (§3: the inbound event's, else `X-Correlation-Id`, else the invocation
id); `invocationId` is the invocation's. The API type has no pool, connection or URL, so a function
cannot name one.

## 4. Load-bearing behaviours (one mutant per condition; absence as well as presence)

| # | Behaviour | Mutant |
|---|---|---|
| X1 | a secret value is in **no** HTTP response, `msg_events` row, `aud_logs` row, log line or `toString` (search every captured artefact for the literal) — set, replace and delete; the stored `value_ref` is not the plaintext and decrypts to it | store plaintext; echo the value in the event; unmask the command |
| X2 | desired state carries only declared keys: an undeclared stored secret is absent; `missingSettings` lists declared-unset keys; a settings change moves the ETag | send everything; omit `missingSettings` |
| X3 | promote refuses with `SETTINGS_MISSING` naming exactly the missing keys — config, secret, and `db` secretRef each in isolation — and succeeds once set | skip each of the three sources |
| X4 | no app key ⇒ secret routes 503, nothing stored | fall back to plaintext |
| X5 | host: `require` of an unset key throws naming the key; a settings change reloads — `init` runs again with the new values, the old instance is closed after draining, and an in-flight call on the old instance sees the **old** values throughout | mutate the context in place |
| X6 | function log lines carry `function`, `version`, `invocation_id`, `correlation_id` (capture the SLF4J output of a fixture function that logs); a line logged by the host after the invocation does not | set MDC on the request thread only |
| X7 | `dataSource`: undeclared name throws; two functions with one DSN share one pool (assert one Hikari pool, size = the larger `poolSize`); the pool closes when the last user unloads and not before; limit ⇒ `DB_POOL_LIMIT`; `close()` on the handed-out `DataSource` does not close the pool; the DSN's password is in no log line or exception (real queries against `TestPg`) | one pool per function; close on first unload; pass Hikari through |
| X8 | `http`: exact host allowed; `*.suffix` allows `a.suffix` and not `suffix` nor `evilsuffix`; `http://` refused except loopback; a 302 is returned, not followed; the timeout is cut to the remaining deadline | `endsWith` without the dot; follow redirects |
| X9 | emit: each of the four checks in §3 in isolation, **and nothing is written when one event of a batch fails ownership** (assert no `msg_events` row for the good ones); a repeated `dedupId` is idempotent; `source`/`clientId` as specified | skip ownership; write the passing ones; unknown type ⇒ 404 |
| X11 | dispatch: each check of §3a in isolation writes no job; the declaration is the served version's and the matching entry's; the job carries the connection, the pool, `fn.*` provenance and `dataOnly` true; a paused connection holds it; delivered, it is the bytes sent signed by the connection's account (`FunctionDispatchTest`, `FunctionDispatchPoolTest`, `FunctionDispatchDeliveryTest`, `FunctionDispatchPausedConnectionTest`) | first declaration; skip ownership, owner, webhook, pool status/owner; drop the connection; refuse paused |
| X10 | emit end to end in process (extends D3's H15): the function handles a webhook, emits an owned event ⇒ the event row exists with correlation = the inbound delivery's; emits a not-owned type ⇒ `EmitResult.Refused` with `EVENT_TYPE_NOT_OWNED` and no row | — (integration pin) |
