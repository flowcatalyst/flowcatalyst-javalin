# SDK ingest — events, dispatch jobs, audit logs (batch + singular)

Extracted 2026-09-05 against Go HEAD (`9f7be62`) from
`internal/platform/event/api/api.go` (`create`, `batchIngest`),
`internal/platform/shared/sdk/{dispatch_jobs_batch,dispatch_job_create,audit_batch}.go`,
the repositories' `InsertBatch`, `internal/platform/shared/auth/auth.go`
(`requirePermission`), and the Go tests `create_event_pg_test.go`,
`dispatch_job_create_pg_test.go`. These are the write paths a consumer
application's SDK outbox processor POSTs to. Go's own comment: infrastructure
processing paths — **no unit of work, no domain event, no audit row**; direct
batch inserts. `[C]` contract, `[I]` implementation detail, `[D]` Go defect.

## 1. Purpose and boundaries

Six routes, one Java unit (`io.flowcatalyst.platform.ingest`):

| Route | Lockfile | Go home | Permission |
|---|---|---|---|
| `POST /api/events` | yes (`createEvent`, 201 `CreateEventResponse`) | event/api | `platform:messaging:batch:events-write` |
| `POST /api/events/batch` | yes (`batchIngestEvents`, 201 `BatchResponse`) | event/api | same |
| `POST /api/dispatch-jobs` | **no** | shared/sdk | see §5 D1 |
| `POST /api/dispatch-jobs/batch` | **no** | shared/sdk | see §5 D1 |
| `POST /api/audit-logs/batch` | **no** | shared/sdk | `platform:admin:batch:audit-logs-write` (owner ruling 2026-10-09; unauthenticated → 401) |

`GET /api/events*`, `GET /api/dispatch-jobs*`, `GET /api/audit-logs*` are
the read surfaces already ported in their own units; this unit adds only
the writes. Routes marked **no** are outside the lockfile: the contract for
those is this document plus the Java SDK (`sdk/` module) that calls them —
the port must check what the SDK sends and keep both sides agreeing.
Anchor scope is reach, not authority: `Checks.require` matches the caller's
held permissions like any other principal (`docs/spec/permissions-from-roles.md`,
ruling 2026-09-13 — the Go anchor bypass in `requirePermission` is withdrawn
on the Java side).

## 2. Common batch shape [C]

Request `{ "items": [ … ] }`. Response `{ "results": [ {id, status, error?} ] }`,
**one result per input item, in input order**; `status` is one of
`SUCCESS` | `SKIPPED` (audit only, §4.3) | `BAD_REQUEST` (events and
audit, per item, with `error` naming the reason) | `INTERNAL_ERROR` (a payload
the store could not take, §2.1). Empty `items` → 200 (events:
201 — Go's huma default) with `{"results": []}` and nothing touched.
Malformed JSON → 400 `INVALID_JSON`. Over the limit → 400 `BATCH_TOO_LARGE`
("max 1000 items per batch" for events and dispatch jobs, "Maximum 100
items per batch" for audit). **Owner ruling 2026-09-06 #10a (Go `ece54fe`,
Java the same night): partial success with honest per-item results** — an
event item missing `type` or `data` (or a `source` with no default, §3.5) reports
`{"id": <its id or "">, "status": "BAD_REQUEST", "error": "<field> is required"}`
in its own slot and the valid items are still written (one insert, all of
them or none); an audit item without `principalId` reports
`{"id": "", "status": "BAD_REQUEST", "error": "principalId is required"}`
(#10b: never defaulted to the caller). A tenant failure on any event item
still rejects the whole batch (403) before anything is written; dispatch
jobs keep whole-batch rejection on validation too (Go unchanged there).
Senders (the outbox dispatcher, the SDK pollers) must read `results[]`
per item: a batch is no longer one outcome.

### 2.1 Payloads the payload table refuses (`FC_PAYLOAD_TABLE_WRITES` on)

With the writers' switch on (`payload-store.md`, "Writers") an event's data and a
dispatch job's payload are stored as `msg_payloads` rows, and the payload service
may refuse one. On `POST /api/events/batch`, `/bff/events/batch`,
`POST /api/dispatch-jobs/batch` (and a function's `POST /control/functions/events`)
the item answers in its own slot and the others are stored:

| Refusal | `status` | `error` starts with |
|---|---|---|
| larger than the largest payload | `BAD_REQUEST` | `PAYLOAD_TOO_LARGE: ` |
| not UTF-8, or a NUL byte | `BAD_REQUEST` | `PAYLOAD_NOT_TEXT: ` |
| the store could not be written and the payload is over the inline maximum | `INTERNAL_ERROR` | `PAYLOAD_STORE_UNAVAILABLE: ` |

`INTERNAL_ERROR` is a new slot status on these routes (the lock types `status` as a
plain string, so no lock change); the outbox processor retries it and treats
`BAD_REQUEST` as terminal. The single routes answer `400 PAYLOAD_TOO_LARGE`,
`400 PAYLOAD_NOT_TEXT` or `503 PAYLOAD_STORE_UNAVAILABLE` in the error envelope.
With the switch off only the largest payload applies (§2.2).

### 2.2 Request caps and the largest payload (whatever the switch says)

Since payload-store slice 4 (Go hand-off sections 5 and 11, `wire-contract.md` "Request body
caps and the largest payload"). The largest payload is the payload service's
(`PayloadService.maxPayloadBytes`, `payload-store.md` "Request caps"): `FC_PAYLOAD_MAX_BYTES`
(5 MB) while payloads are offloaded, `FC_PAYLOAD_INLINE_MAX_BYTES` (1 MiB) otherwise, the
switch off included.

| Route | Request body cap |
|---|---|
| `POST /api/events/batch`, `POST /bff/events/batch`, `POST /api/dispatch-jobs/batch` | `FC_INGEST_BATCH_MAX_BYTES` (16 MiB) |
| `POST /api/events`, `POST /api/dispatch-jobs` | twice the largest payload plus 64 KiB: 2 162 688 bytes, 10 065 536 while offloading |
| `POST /api/audit-logs/batch` and every other route | 1 000 000 bytes, as before |

- **A body over its route's cap** is `413 {"error":"BODY_TOO_LARGE","message":"request body
  is too large limit=<n> bytes"}` (before: `413` with `error: INTERNAL`, a 1 000 000 byte cap
  on every route).
- **An item larger than the largest payload**, measured as the payload table would store it
  (an event's `data` as sent, unwrapped as §3.3 says on the batch route; a job's `payload`
  string as UTF-8), is refused before anything is written, the switch on or off: on a batch
  route `BAD_REQUEST` `PAYLOAD_TOO_LARGE: <n> bytes, the largest accepted is <limit>` in its
  own slot, the other items stored; on a single route `400 PAYLOAD_TOO_LARGE`. Checked after
  the whole-batch refusals (client, application, signing) and before the payload service
  prepares the rest.
- A function's `POST /control/functions/events` and the platform sink are not changed: with
  the switch off they enforce nothing new.

## 3. Events [C]

### 3.1 `POST /api/events/batch` — `BatchEventItem`
`{id?, type, source, subject?, specVersion?, data, deduplicationId?, correlationId?, causationId?, messageGroup?, clientId?, clientCode?, contextData?:[{key,value}]}`
(all optional on the wire; `type` and `data` are required per item — a
missing one is that item's `BAD_REQUEST` slot, §2; a missing `source` is
defaulted from the type, §3.5, and is refused "source is required" only
when the type has no application segment).
- `id` absent → server mints an event TSID. Supplied id is stored as given
  (SDK-side idempotency).
- `clientId` wins; else `clientCode` is resolved through
  `client.FindByIdentifier` **once per distinct code per batch** (memoised).
  The client rule, its refusals and the blank-means-absent rule are §3.4:
  a refusal on any item is a 403 for the whole batch, before anything is
  written; an anchor's unknown code leaves the row unscoped (§5 D2).
- Non-anchor caller with no `clientId`/`clientCode` and ≥1 accessible
  client (singular route only): defaults to the caller's first client.
  Batch items do not default (§5 D3), except through §3.4's single-client
  rule.
- Insert: `INSERT … ON CONFLICT DO NOTHING` — the conflict target is the
  unique index `(deduplication_id, created_at)`, so a repeated
  `deduplicationId` is silently dropped **and still reported `SUCCESS`
  with the id the caller sent or the freshly minted one** (§5 D4).
- Every persisted item → `{id, "SUCCESS"}`; 201.

### 3.2 `POST /api/events` — `CreateEventRequest`
`{eventType, data (required), source?, subject?, specVersion?, deduplicationId?, correlationId?, causationId?, messageGroup?, clientId?, contextData?}`
(`source` optional in the lockfile since F14, defaulted as in §3.5).
Same insert path as a batch of one (pinned in Go by
`TestCreateEvent_PersistsAndMatchesBatchOfOne`, `…ContextDataPersisted`,
`…ClientDefaultingAndTenantGuard`, `…BadPayloadEnvelopeMatchesBatch`).
Response 201 `CreateEventResponse{event: CreatedEvent, dispatchJobCount: 0, isDuplicate: false}`
— **both scalar fields are hard-coded in Go** (§5 D4): no fan-out is done
here (the stream processor creates dispatch jobs later) and duplicate
detection is not surfaced.

### 3.3 Encoded `data` and `operationData` at batch ingest
Owner ruling 2026-10-12 (Go `8bf67d1`, Go `docs/wire-contract.md` "Encoded
`data` and `operationData` at batch ingest"; Java ledger
`docs/go-mirror/2026-10-13-platform-bug-fixes-4.md`). The SDK outbox writers
(Java, TypeScript, Laravel, Rust, the framework) put an event's `data` and an
audit entry's `operationData` into the batch item as a JSON **string**
holding the serialised value (`"data":"{\"a\":1}"`); the Go SDK sends the
value itself. `POST /api/events/batch` (`data`; also the SPA's
`/bff/events/batch`, the same handler) and `POST /api/audit-logs/batch`
(`operationData`) unwrap it at ingest (`io.flowcatalyst.platform.ingest.EncodedJson`),
so the stored event, the dispatch jobs fanned out from it, the delivery
envelope's `data`, a `dataOnly` body and the audit view all carry the object.

The rule, applied once per member:
- A member that is not a JSON string (object, array, number, boolean, null,
  or absent) is stored as sent.
- A string whose text, less surrounding JSON whitespace (space, tab, LF, CR
  only), starts with `{` or `[` and is exactly one valid JSON value is
  replaced by that value.
- Every other string is stored as sent: `"hello"`, `""`, `"42"`, `"true"`,
  `"null"` (Java's encoding of a null map; unwrapping it would make the event
  `data is required`), an encoded string, and text that only looks like JSON
  (`"{not json"`, `"[1,"`, `"{} trailing"`, `"{}{}"`).
- At most one level is removed; the result is never a string, so nothing is
  unwrapped twice, and a value encoded twice is kept as sent.
- The audit redaction backstop (`AuditRedaction`) runs after the unwrap, so
  it sees inside the value.

**Accepted cost** (Go's, the same): a direct API caller that means a string
whose text is a JSON object or array gets the object; nothing tells it apart
from an SDK's encoding (none of the platform's writers sends one). To send
such text as text, wrap it in an object.

**Not changed**: the singular `POST /api/events` (it receives the value
itself; a string `data` stays a string), dispatch-job `payload` (a string by
contract, with `payloadContentType`), function-emitted events, and rows
stored before the fix (`jsonb_typeof(data) = 'string'` in `msg_events`,
`jsonb_typeof(operation_json) = 'string'` in `aud_logs`; no migration, the
owner decides, as in Go).

**Where Java's parse differs from Go's.** Both refuse what JSON refuses
(trailing tokens, comments, single quotes, `NaN`, leading zeros, raw control
characters). Go stores the inner text byte for byte (JSONB then normalises
it); Java parses it with the platform mapper, the same parse a value sent as
itself gets:
- A fractional number is read as a `double`, so digits beyond double
  precision are lost (Go/JSONB keep them). The same holds for `data` sent as
  itself to Java.
- Jackson's read limits apply: a value nested deeper than 500 levels (or
  past another of its `StreamReadConstraints`) is not parsed and the string
  is stored as sent (Go unwraps it; the same value sent as itself is refused
  by Java's body parse).

### 3.4 Client
Owner rulings 2026-10-12 (Go F14, `internal/platform/shared/sdk/client_code.go`,
Go `docs/wire-contract.md` "SDK ingest: client and source"; Java
`io.flowcatalyst.platform.ingest.api.IngestClients`, ledger
`docs/go-mirror/2026-10-13-platform-bug-fixes-5.md`). A `clientId` or
`clientCode` that is absent, `null`, empty or only whitespace counts as not
given (before, Java treated only `null` as absent: a blank `clientId` was
refused for a non-anchor and stored as sent for an anchor).

- A `clientId` the caller cannot reach:
  `403 {"error":"FORBIDDEN","message":"No access to client: <clientId>"}`.
- Batch only, no `clientId`: a `clientCode` naming a client the caller
  reaches resolves to it; one naming another client, or no client, from a
  non-anchor: `403 FORBIDDEN "No access to client: <clientCode>"` (one
  refusal for both, naming the code: it neither confirms that a code exists
  nor reveals another tenant's client id; before, Java named the id the code
  resolved to); an anchor's unknown code leaves the event platform-scoped.
- No client at all (singular: a non-anchor first defaults to its first
  client, §5 D3): an anchor writes a platform-scoped event; a caller whose
  `clients` is exactly one id writes under it; anyone else:
  `403 FORBIDDEN "clientId is required: a client-scoped caller cannot write platform-scoped rows"`
  (security-fixes S3.2).
- In the batch these refusals reject the whole request (nothing written);
  type/source/data problems and application confinement stay per item
  (`BAD_REQUEST` in that item's `results[]` slot) and are checked first.

### 3.5 Event source
Owner ruling 2026-10-12 (Go F14 `4c3654a`, `eventSource`; Java
`EventIngestMapper.eventSource`). The Java, TypeScript and Laravel SDKs omit
an unset source and the Rust SDK's `event-minimal.json` has none; the batch
refused such an item `BAD_REQUEST` "source is required" (terminal for the
outbox row), the singular route's schema refused an absent one, and the
singular route stored a `null` or blank one as `""`.

Both event routes (and the SPA's `/bff/events/batch`, the same handler)
store an absent, `null` or blank `source` as the trimmed type's
`{application}:{subdomain}`, its first two `:` segments
(`orders:sales:order:created` → `orders:sales`), or the first alone when
there is no non-blank second (`orders` → `orders`, `orders: :x` → `orders`).
That is the source every platform and SDK domain event carries
(`platform:admin` for `platform:admin:client:created`), and it depends on
the event alone, so Go, Java and Rust compute it identically. A type whose
first segment is blank (`:sales:order:created`) still answers "source is
required": batch item `BAD_REQUEST`; singular `400 VALIDATION`. A given
source is stored as sent (not trimmed). Function-emitted events always
carry `function:<address>` and are unaffected.

## 4. Dispatch jobs and audit logs

### 4.1 `POST /api/dispatch-jobs/batch` — `BatchItem`
`{id?, externalId?, kind?, code, source?, subject?, targetUrl, payload?, payloadContentType?, dataOnly, eventId?, correlationId?, clientId?, clientCode?, subscriptionId?, serviceAccountId?, dispatchPoolId?, messageGroup?, mode?, sequence?, timeoutSeconds?, maxRetries?, metadata?:[{key,value}], descriptor?, queue?, connectionId?, idempotencyKey?}`.
- Defaults applied in the domain: `kind` absent → `EVENT`; a non-empty
  unrecognised `kind` → 400 `INVALID_KIND` "unknown dispatch job kind %q;
  must be EVENT or TASK" (X-06 at the write boundary); `mode` via the
  shared `DispatchMode` parse (unspecified → `NEXT_ON_ERROR`, ledger X-01);
  `payloadContentType` empty → `application/json`; `sequence` 0 → 99;
  `timeoutSeconds` 0 → 30; `maxRetries` 0 → 3; `protocol` =
  `HTTP_WEBHOOK`; `retryStrategy` = `EXPONENTIAL_BACKOFF`; `status` =
  `PENDING`. `id` absent → **13-char untyped TSID** (`msg_dispatch_jobs.id`
  is `VARCHAR(13)`); supplied → stored as given.
- Client, per item (owner rulings 2026-10-12, Go F14 `ResolveJobClient`;
  Java `IngestClients.resolveJobClient`), blank meaning absent as in §3.4.
  `clientCode` (the client's identifier slug, memoised per request) is
  never stored itself.
  1. A `clientId` wins (any `clientCode` is then ignored, even one naming
     another client) and must be reachable: 403 `FORBIDDEN`
     `No access to client: <clientId>`.
  2. Else a `clientCode` naming a client the caller reaches resolves to it.
  3. A code naming another client, or no client, from a non-anchor: 403
     `FORBIDDEN` `No access to client: <clientCode>` (one refusal for both,
     naming the code).
  4. A code naming no client, from an anchor: **400 `CLIENT_NOT_FOUND`
     `Client not found: <clientCode>`**. A job is never written unscoped
     because of an unknown code (unscoped, it would be delivered with no
     client header; events differ, §3.4: the event is a fact, kept).
  5. Neither: §3.4's no-client rule (anchor: platform-scoped; one client:
     that client; anyone else 403 `clientId is required: …`). **Java only**:
     Go writes a non-anchor's job platform-scoped here with no refusal; the
     owner left that divergence as is (2026-10-12).

  Any refusal rejects the whole batch before anything is written (no
  `items[i]` prefix, unlike application confinement).
- Insert: one `INSERT … ON CONFLICT (id, created_at) DO NOTHING` per job in
  a single pgx batch (the table is partitioned on `created_at`). A repeated
  SDK-supplied id is dropped silently and still reported `SUCCESS` (§5 D4).
- 201 with one `{id, "SUCCESS"}` per item.

- **`connectionId`** (2026-11-05, Go `sdk.JobConnections`; Java
  `IngestJobConnections`). Optional; absent, `null` or blank is none. Stored on
  the job (`connection_id`, V34): pausing the connection holds the job
  `PENDING` (the claim excludes jobs of paused connections), and for a job with
  no subscription the connection's service account signs the delivery
  (`DeliveryCredentials` step 2b). Checked after the client and application
  rules, so the connection is one the caller reaches: unknown → 400
  `CONNECTION_NOT_FOUND` `Connection not found: <id>`; scoped to another client
  (or to a client when the job has none), or owned by another application than
  the code's first segment → 400 `CONNECTION_SCOPE_MISMATCH` (the rule a
  subscription sync applies, `Connection#scopeProblem`); with a `subscriptionId`
  whose connection is not this one → 400 `CONNECTION_MISMATCH`. Status is not
  checked: a `PAUSED` connection's job is created and waits. The delivery-signing
  guard (security-fixes S3.2) runs after, on the connection's account like any
  other signing identity (**Java only**). Any refusal rejects the whole batch.
- **`idempotencyKey`** (2026-11-05, Go migration 099; Java V35,
  `DispatchJobLifecycle#insertNewKeyed`). Optional; trimmed; blank is none; over
  100 characters → 400 `INVALID_IDEMPOTENCY_KEY`. Unique within the job's
  application (the first segment of its `code`) and client (none is its own
  scope). The first job to name a key creates the job and holds the key
  (`msg_dispatch_job_keys`, written in the job's transaction); a later item with
  the same key in the same scope creates nothing and answers the holding job's
  id (its `results[]` slot, `SUCCESS`; `{id}` with 201 on the singular route).
  Within one batch the earlier item wins. Keys are pruned after 7 days (the
  purger's `dispatch-job-keys` step). A supplied `id` is not an idempotency key;
  a job that is not created (its key is held) takes no part in the S3.3
  supplied-id check (**Java only**), so a retry sending both answers the first job.
- `metadata` is a list of `{key, value}`; an object fails the decode (400). The
  outbox forwarder rewrites an object `metadata` of a `DISPATCH_JOB` row into
  the key-sorted list (`HttpDispatcher#dispatchJobPayload`).

### 4.2 `POST /api/dispatch-jobs` (singular)
Same mapping as a batch of one (Go `TestCreateDispatchJob_PersistsAndMatchesBatchOfOne`),
plus singular-only fields the tests name (`TestCreateDispatchJob_SingularOnlyFields`,
`…InvalidRetryStrategyRejected`): the port reads `dispatch_job_create.go` for
the exact extra fields (`retryStrategy` is validated there and rejected
when unrecognised) and pins them the same way. `clientId` / `clientCode`
follow §4.1's client rule exactly.

### 4.3 `POST /api/audit-logs/batch` — `AuditBatchItem`
`{entityType, entityId, operation, operationData?, principalId?, performedAt?, applicationCode?, clientCode?}`; limit **100**.
Authentication only (any principal). Per item, **`SKIPPED` instead of
rejection**: unknown `applicationCode` → `{id:"", status:"SKIPPED"}`;
unknown `clientCode` → SKIPPED; resolved client not accessible to the
caller → SKIPPED. Codes are memoised per batch. `performedAt` parsed as
RFC 3339, **any parse failure silently falls back to now** (§5 D5);
absent → now. An `operationData` sent as an encoded string is unwrapped
before redaction (§3.3). `principalId` absent → the caller's principal. Rows go into
`aud_logs` via `InsertBatch`; each written item → `{id, "SUCCESS"}`; 200.

## 5. Defects and questions for the owner

- **D1 [D] Dispatch-job ingest is unusable by non-anchors in Go.** Both
  dispatch routes check `CanWritePermission(ac, "WRITE_DISPATCH_JOBS")`, a
  permission string that no role in the seeded catalogue grants (the seeded
  one is `platform:messaging:batch:dispatch-jobs-write`); `requirePermission`
  has no alias table. Every non-anchor SDK service account gets 403
  `PERMISSION_REQUIRED`. Java checks the seeded
  `platform:messaging:batch:dispatch-jobs-write` (`Permission.BATCH_DISPATCH_JOBS_WRITE`) —
  **deliberate deviation**; Go needs the one-line fix.
- **D2** An event item with an unknown `clientCode` is written unscoped
  (`client_id` null) and reported `SUCCESS`. Audit does the opposite
  (SKIPPED). Which rule?
- **D3** Singular event create defaults a non-anchor's client; batch items
  do not. Intended?
- **D4** Duplicates (`deduplicationId` for events, supplied `id` for
  dispatch jobs) are dropped by `ON CONFLICT DO NOTHING` but reported
  `SUCCESS`, and `CreateEventResponse.isDuplicate` is hard-coded `false`
  while the lockfile promises it. The SDK outbox therefore cannot tell a
  replayed item from a new one. Java keeps the wire values (the lockfile
  pins them) but pins the *persistence* fact: a repeated key writes no
  second row. Report the truth on the wire?
- **D5** A malformed `performedAt` is silently replaced by now.
  Reject with 400 instead?
- **D6 [D] Event deduplication never fires across requests.** The unique
  index behind `ON CONFLICT DO NOTHING` is `(deduplication_id, created_at)`
  (it must include the partition key), and `created_at` is stamped at
  insert, so a replayed item with the same `deduplicationId` and a fresh
  `created_at` inserts a second row. The "idempotent via deduplication_id"
  promise in Go's repository comment holds only within one `created_at`
  microsecond. Java matches Go (the test pins one row only when the two
  inserts share a `created_at`). Real fix: dedupe on `(deduplication_id)`
  within a bounded window, or carry the original `created_at` on replay.
- **Q1** `dispatchJobCount` is always 0 on the singular create. Remove
  from the lockfile, or compute?

## 6. Deliberate deviations

- D1: the seeded dispatch-jobs-write permission instead of the unknown string.

## 7. Tests the port must have (load-bearing → mutation-checked)

`IngestApiTest` via `TestHttp` with test headers — for each of the five
routes: happy path writes the rows and returns one result per item in
order; the size limit (1000 / 1000 / 100) answers `BATCH_TOO_LARGE` and
writes nothing; empty `items` writes nothing; a tenant violation on item
*k* of *n* writes **none of the n** (count the rows); the permission gate
(`events-write`, `dispatch-jobs-write`; audit: `audit-logs-write`; unauthenticated → 401,
authenticated without it → 403 before the body is read); the defaults table of §4.1 asserted on the
stored row; `INVALID_KIND`; a repeated `deduplicationId` / supplied job id
writes exactly one row (count) and still answers `SUCCESS`; audit's three
`SKIPPED` cases with `id:""` in the right positions; `clientCode`
memoisation (a fake/spy repository counts lookups: two items with one
code → one lookup); the singular event and dispatch-job creates persisting
identically to a batch of one (compare the stored rows column by column);
the Java SDK's outbox request/response records deserialising this exact
shape (`sdk/` module). §2.2: `IngestRequestCapsTest` (several largest payloads in one batch
stored and one byte more refused in its slot, the switch off and on; the single routes at
the largest and one byte over; each cap the configured one; the default cap on the audit
route).
