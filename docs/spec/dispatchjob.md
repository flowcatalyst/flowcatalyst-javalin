# Dispatch job — behavioural spec

The contract for `io.flowcatalyst.platform.dispatchjob`. Derived from the
lockfile (`/api/dispatch-jobs*` — nine read operations and one operator
write) plus the filter, scoping, state and persistence rules the aggregate
embodies. The Java is written *from* this; tests assert it. Questions marked
**load-bearing or accident?** need an owner ruling — until ruled on, the
behaviour is kept.

## 0. Boundaries — what this unit is and is not

A dispatch job is one delivery of one message (an event or a task) to one
target URL. Jobs are **infrastructure-written**: they are created by SDK
ingest (`POST /api/dispatch-jobs/batch` — a later unit) and by the stream
fan-out, moved through their lifecycle by the **scheduler** (poller / stale
recovery) and the **processing endpoint** (`POST /api/dispatch/process`, the
router callback — later unit `dispatchprocessing`), and mirrored into a
denormalised read projection by the **stream projector**. None of those
writers emit domain events or audit rows.

This unit owns:

- the aggregate, its enums and the read projection record (§1);
- the repository: detail reads on the write table, list/facet reads on the
  projection, attempt history, and `Persist` (upsert by `(id, created_at)`)
  (§9);
- the **human-initiated** operator action behind `POST /api/dispatch-jobs/requeue`,
  ported as an envelope operation (event + audit) — the only write (§6);
- the `/api/dispatch-jobs` read surface (§3).

It does **not** own (documented here so the later units implement against
the same row contract — §10): ingest/insert, the scheduler's
`PENDING → QUEUED → PENDING` flips, the processing endpoint's
`PROCESSING / COMPLETED / FAILED / retry` flips and attempt recording, the
projector, the `/bff/**` mirrors and `/bff/debug/dispatch-jobs`.

## 1. Aggregate

### 1.1 `DispatchJob` — the write-table row (`msg_dispatch_jobs`)

Table is `PARTITION BY RANGE (created_at)`, monthly partitions
`msg_dispatch_jobs_YYYY_MM`, **primary key `(id, created_at)`**. Every
by-key write must carry `created_at` alongside `id` so the planner prunes
to one partition.

| Field | Type | Column | Notes |
|---|---|---|---|
| `id` | 13-char **untyped** TSID (no prefix — column is `varchar(13)`) | `id` | ingest generates it (`Tsid.generate()`), or the SDK supplies one |
| `externalId` | string, optional | `external_id` | |
| `kind` | `EVENT` \| `TASK` | `kind` | lenient read: unknown → `EVENT` |
| `code` | string, required | `code` | `app:subdomain:aggregate:event` by convention, **not validated** — any string |
| `source` | string, optional | `source` | |
| `subject` | string, optional | `subject` | |
| `targetUrl` | string, required | `target_url` | |
| `protocol` | `HTTP_WEBHOOK` | `protocol` | the only protocol; the column is ignored on read (always `HTTP_WEBHOOK`) — **accident?** (a stored other value is masked) |
| `payload` | string, optional | `payload` (text) | the body bytes as text; not on the projection |
| `payloadContentType` | string | `payload_content_type` | `NULL` reads as `application/json` (default) |
| `dataOnly` | boolean | `data_only` | |
| `eventId` | string, optional | `event_id` | the event this job was fanned out from |
| `correlationId` | string, optional | `correlation_id` | |
| `clientId` | string, optional | `client_id` | tenant; `NULL` = platform-scoped |
| `subscriptionId` | string, optional | `subscription_id` | |
| `serviceAccountId` | string, optional | `service_account_id` | |
| `dispatchPoolId` | string, optional | `dispatch_pool_id` | |
| `messageGroup` | string, optional | `message_group` | FIFO key for ordered modes |
| `mode` | `IMMEDIATE` \| `NEXT_ON_ERROR` \| `BLOCK_ON_ERROR` | `mode` | `io.flowcatalyst.platform.subscription.DispatchMode` (the router's enum, destined for a shared `messaging` package); lenient read: unknown → `IMMEDIATE` |
| `sequence` | int | `sequence` | order within the group, default 99 |
| `timeoutSeconds` | int ≥ 0 | `timeout_seconds` | default 30 |
| `schemaId` | string, optional | `schema_id` | not on the projection |
| `maxRetries` | int ≥ 0 | `max_retries` | default 3 |
| `retryStrategy` | `immediate` \| `fixed` \| `exponential` | `retry_strategy` | **stored and wire strings are lowercase**; lenient read: `IMMEDIATE`→`immediate`, `FIXED_DELAY`→`fixed`, unknown/`NULL` → `exponential`. The Java enum is `RetryStrategy.IMMEDIATE/FIXED/EXPONENTIAL` with a `wire()` accessor because the constant cannot be lowercase — a documented deviation from "constant name = stored string" |
| `status` | see §2 | `status` | lenient read with aliases `IN_PROGRESS`→`PROCESSING`, `ERROR`→`FAILED`, unknown → `PENDING` (**accident?** masks bad rows) |
| `attemptCount` | int | `attempt_count` | |
| `lastError` | string, optional | `last_error` | |
| `attempts` | list of [Attempt](#12-attempt) | — | **never hydrated on the job** (Go never loads them into the entity; the detail response therefore never carries `attempts`); read via the attempts route |
| `metadata` | list of `{key, value}` | `metadata` (JSONB array) | SDK wire shape is an **array of pairs**, not an object; `NULL`/`[]`/absent → empty list; written back as `[]` when empty |
| `idempotencyKey` | string, optional | `idempotency_key` | |
| `queue` | `DEFAULT` \| `HIGH_PRIORITY` \| legacy text, optional | `queue` | the job's OWN dispatch priority claim (`docs/spec/dispatch-job-priority.md` R1); `NULL` is the legacy state, not an error. Set at ingest (validated, `QueuePriority.parse`) or copied verbatim from the raising subscription by fan-out (R2); never mutated afterward. Wins over the subscription's own priority at publish time when it names a recognised value (R4, `QueuePriority#forJob`) |
| `createdAt`, `updatedAt` | timestamps | | `created_at` is the partition key and half the primary key — immutable |
| `scheduledFor` | timestamp, optional | `scheduled_for` | the poller only claims `PENDING` rows whose `scheduled_for` is `NULL` or due |
| `expiresAt` | timestamp, optional | `expires_at` | |
| `lastAttemptAt`, `completedAt` | timestamps, optional | | |
| `durationMillis` | long, optional | `duration_millis` | end-to-end |
| — | | `queued_at`, `projected_at` | scheduler / projector bookkeeping; **not on the aggregate**, never written by this unit (the upsert does not list them, so they survive a persist) |

### 1.2 `Attempt` — `msg_dispatch_job_attempts`

Partitioned by `created_at`, PK `(id, created_at)`, unique
`(dispatch_job_id, attempt_number, created_at)`. Read-only in this unit
(recorded by the processing endpoint).

| Field | Column | Notes |
|---|---|---|
| `attemptNumber` | `attempt_number` | 1-based; `NULL` reads as 0 |
| `attemptedAt` | `attempted_at` | `NULL` reads as the epoch (**accident** — the column is nullable but the wire field is required) |
| `completedAt` | `completed_at` | optional |
| `durationMillis` | `duration_millis` | optional |
| `responseCode` | `response_code` | optional |
| `responseBody` | `response_body` | optional |
| `success` | `status` | **derived**: `status = 'SUCCESS'` → true, anything else (incl. `NULL`) → false; the wire never shows the string |
| `errorMessage` | `error_message` | optional |
| `errorType` | `error_type` | `CONNECTION` \| `TIMEOUT` \| `HTTP_ERROR` \| `VALIDATION` \| `UNKNOWN`; optional; lenient read: unknown non-null → `UNKNOWN` |
| — | `error_stack_trace`, `id`, `created_at` | not exposed |

Ordered `attempt_number ASC` on read.

### 1.3 `DispatchJobProjection` — `msg_dispatch_jobs_read`

The slim, indexed copy the list / by-event / facet reads use (the write
table carries only transactional indexes). Maintained by the stream
projector from `msg_dispatch_job_projection_feed` — **not by this unit**.
Same columns as the job minus `payload`, `payload_content_type`,
`data_only`, `schema_id`, `metadata`, `queued_at`; plus `is_completed`,
`is_terminal`, `application`, `subdomain`, `aggregate` (split parts of
`code`), `projected_at`. The projection record carries what the
`DispatchJobRead` wire shape needs:

`id, externalId, source, kind, code, subject, eventId, correlationId,
targetUrl, protocol, serviceAccountId, clientId, subscriptionId,
dispatchPoolId, mode, messageGroup, sequence, timeoutSeconds, status,
maxRetries, retryStrategy, scheduledFor, expiresAt, attemptCount,
lastAttemptAt, completedAt, durationMillis, lastError, idempotencyKey,
createdAt, updatedAt`.

`application / subdomain / aggregate` on the **wire** are derived from
`code` (`CodeFacets.of(code)`: segments 1–3 split on `:`, an empty or
missing segment is absent), while the **filters** `applications /
subdomains / aggregates` match the projection's real columns. The two
agree whenever the projector wrote `split_part(code, ':', n)`; the
derivation is what the SPA sees. **load-bearing or accident?** (Go derives
on the wire and filters on the columns.)

`CodeFacets` table (pinned by test):

| `code` | application | subdomain | aggregate |
|---|---|---|---|
| `orders:fulfillment:shipment:shipped` | `orders` | `fulfillment` | `shipment` |
| `orders:fulfillment` | `orders` | `fulfillment` | — |
| `orders` | `orders` | — | — |
| `:fulfillment:shipment` | — | `fulfillment` | `shipment` |
| `` (empty) | — | — | — |

## 2. State machine

| Status | Meaning | Terminal |
|---|---|---|
| `PENDING` | eligible for the poller once `scheduled_for` is `NULL` or due | no |
| `QUEUED` | claimed by the poller and published to the broker | no |
| `PROCESSING` | the processing endpoint is delivering it | no |
| `COMPLETED` | delivered (2xx) | yes |
| `FAILED` | retries exhausted (or `ERROR` legacy alias) | yes |
| `CANCELLED` | operator-cancelled (`CancelDispatchJob`, §2.1) | yes |
| `EXPIRED` | past `expires_at` (no writer today) | yes |

Transitions and their **owners**:

| Transition | Owner | Effect on the row |
|---|---|---|
| create → `PENDING` | ingest / fan-out (later unit) | insert `ON CONFLICT (id, created_at) DO NOTHING` |
| `PENDING` → `QUEUED` | scheduler poller | `status='QUEUED'`, `updated_at=now()` (+`queued_at`) |
| `QUEUED` → `PENDING` (stale / publish failed) | scheduler stale-recovery / dispatcher | `status='PENDING'`, `updated_at=now()` |
| `PROCESSING` → `PENDING` (stale, `STALE_PROCESSING`) | scheduler stale-recovery (`recoverStaleProcessing`, §2.4; owner ruling 2026-11-22) | `status='PENDING'`, `last_error` = `stale recovery: PROCESSING with no outcome recorded; returned to PENDING`, `updated_at=now()`, only when `updated_at` is more than 75 minutes old; `attempt_count`, `scheduled_for`, `last_attempt_at` left |
| `QUEUED` → `PROCESSING` | processing endpoint (`markInProgress`) | `status='PROCESSING'`, `last_attempt_at=updated_at=now()` |
| `PROCESSING` → `PROCESSING` (stale-claim takeover, `RECLAIM_STALE_DELIVERY`) | processing (`reclaimStaleDelivery`, §2.4) | `last_attempt_at=updated_at=now()`, only when `COALESCE(last_attempt_at, updated_at) < claimedBefore`; nothing else written |
| `PROCESSING` → `COMPLETED` | processing (`markCompleted`) | `completed_at`, `duration_millis`, `updated_at` |
| `PROCESSING` → `FAILED` | processing (`markFailed`, `attempt ≥ max_retries`) | `completed_at`, `duration_millis`, `last_error`, `updated_at` |
| live → `FAILED`, nothing sent (`FAIL_UNDELIVERED`) | processing (`failUndelivered`, the job's payload is gone, §2.3) | `completed_at`, `last_error` (`PAYLOAD_MISSING: …`), `updated_at`; `attempt_count`, `last_attempt_at`, `scheduled_for`, `duration_millis` left |
| `PROCESSING` → `PENDING` (retry) | processing (`scheduleRetry`) | `attempt_count+1`, `scheduled_for=now+backoff`, `last_error`, `last_attempt_at=now()` |
| `PROCESSING`/`QUEUED` → `PENDING` (defer, no budget) | processing (`reschedule`) | `scheduled_for`, `updated_at` only |
| **any → `PENDING` (requeue)** | **this unit — [RequeueDispatchJobs](#6-operations)** | `status='PENDING'`, `scheduled_for=NULL`, `attempt_count=0`, `completed_at=NULL`, `duration_millis=NULL`, `last_error=NULL`, `updated_at=now()` |
| **`FAILED` → `CANCELLED`** | **this unit — `CancelDispatchJob` (§2.1, §6)** | `status='CANCELLED'`, `completed_at=updated_at=now()`; `last_error`/`attempt_count`/`scheduled_for` left as the failure left them |
| **`FAILED` → `COMPLETED`** | **this unit — `CompleteDispatchJob` (§2.1, §6)** | same shape as Cancel, `status='COMPLETED'` |
| `QUEUED`/`PROCESSING` → `PENDING` (router-settled) | this unit — `settled.SettledApi` (public route, §2.2) | `status='PENDING'`, `scheduled_for=NULL`, `last_error=reason`; guarded `status IN ('QUEUED','PROCESSING')` |
| `QUEUED`/`PROCESSING` → `PENDING` (reaper backstop) | this unit — `DispatchJobReaper` (§2.2) | same shape as the settled reset; positional over `(sequence, created_at, id)` behind a `FAILED`/`ERROR` head |

`requeue()` has **no precondition**: a `COMPLETED`, `PROCESSING` or even
`QUEUED` job is reset the same way (Go's `UPDATE … WHERE id = ANY($1)`).
**load-bearing or accident?** (Requeueing a `PROCESSING` job races the
in-flight delivery; requeueing `COMPLETED` re-delivers.) Kept; the
transition is intent-named and total.

`isTerminal()` = `COMPLETED | FAILED | CANCELLED | EXPIRED`.

### 2.1 Review → resolve → re-queue (router spec §13 Q1 ruling)

The router ruling says a failed head-of-group is **reviewed by a human**,
who resolves it as *ignore*, *completed* or *resend*, after which the
> **Go drift 2026-08-27 (`5762aa1`), for whoever ports the scheduler:**
> `BLOCK_ON_ERROR` stopped a group for a `FAILED` sibling **and nothing else**.
> A job that failed transiently and is sitting out a retry backoff is
> `PENDING` with a future `scheduled_for` — excluded from the claim query by
> its own `scheduled_for`, and not `FAILED` — so nothing treated it as holding
> anything. Its successors were claimed and delivered while it waited, then it
> rejoined afterwards: precisely the reordering the mode exists to prevent,
> in the exact circumstances it exists for. A job is now held while an
> **earlier** job in its group is holding it up, where holding means
> `FAILED`/`ERROR` **or backed-off**, and the comparison had to become
> **positional** rather than set membership ("this group contains a held job"
> would catch the held job itself). The Java scheduler is unported, so this is
> a note to implement rather than a defect to fix.

**group goes back onto the queue** (the scheduler's blocked-group hold-back
releases once no `FAILED`/`ERROR` sibling remains in the group; the
processing endpoint's delivery-time check uses the same predicate —
`GroupBlocked`). How today's surface maps onto those three verbs,
**without inventing routes**:

| Reviewer verb | Endpoint today | Effect on the failed job | Group released? |
|---|---|---|---|
| **resend** | `POST /api/dispatch-jobs/requeue` `{ids:[failedId]}` | `FAILED → PENDING`, full retry budget, delivered again in order before its siblings (same `message_group`, its `sequence`) | yes — no `FAILED` sibling remains |
| **ignore** | *no route* — the closest is `requeue` of the **siblings only** (the failed job stays `FAILED` and keeps blocking) → not expressible today | would need `FAILED → CANCELLED` | would release |
| **completed** | *no route* | would need `FAILED → COMPLETED` (manual completion) | would release |

**Shipped (Unit 6a, dispatch-seam spec §8):** *ignore* and *completed* are
now `POST /api/dispatch-jobs/{id}/cancel` (`CancelDispatchJob`) and
`POST /api/dispatch-jobs/{id}/complete` (`CompleteDispatchJob`), gated on
the same `dispatch-job:view` permission as requeue when shipped, and since V38
each on its own permission (`dispatch-job:cancel`, `dispatch-job:complete`, §3);
only valid from `FAILED` (409 `NOT_FAILED` otherwise). Flipping the head off `FAILED`
unblocks the rest of its `BLOCK_ON_ERROR` group the moment
`GroupHoldingStatusSQL` (§2.2 below) stops matching — the scheduler's next
poll (when it exists) re-admits the siblings in order.

**Every id-addressed route on this aggregate — `{id}`, `{id}/raw`,
`{id}/attempts`, `{id}/cancel`, `{id}/complete`, `{id}/payload` — answers 404
`DispatchJob_NOT_FOUND` for an out-of-scope job, byte-identical to a truly
missing id, never 403 `SCOPE_FORBIDDEN`.** This is ledger PR-3's ruling
(`flowcatalyst-rust/docs/owner-questions.md`, ruled 2026-09-01): after the
coarse permission gate, an out-of-scope target must not let a caller
distinguish "exists but not mine" from "does not exist" by status code —
either shape is an existence oracle for permissioned callers otherwise.
**Wire change (audit finding, closes the divergence this section used to
document):** before this ruling only cancel/complete answered 404 here;
the three GET routes answered 403 `SCOPE_FORBIDDEN`. All five now share one
helper, `operations.Access#loadOwn` (renamed from the write-only
`StatusFlip.loadOwn` this section originally described — see §6).

### 2.2 The dispatch seam's platform-side infrastructure (Unit 6a)

Shipped alongside Cancel/Complete, per `docs/spec/dispatch-seam.md`
(the behavioural spec for all of §2.2 — this section only summarises what
landed and where):

- **`GroupHolding`** — one shared SQL predicate in `DispatchJobRepository`
  (`groupHolding`, private): `status IN ('FAILED','ERROR')` OR (`PENDING`
  with a **future** `scheduled_for`). `groupHeldBefore(DispatchJob)` is its
  public, positional (`(sequence, created_at, id)`) consuming method — the
  delivery-time gate a future processing endpoint will call; not yet wired
  to any caller (§9's "infra writes" have no in-unit caller today, same as
  before this unit, only now they exist).
- **`POST /api/dispatch/settled`** (`settled.SettledApi`) — public route
  (outside the platform JWT, registered via `Platform.isPublicPath`),
  self-verified per item with `settled.HmacTokenVerifier` (HKDF-derived
  from `FLOWCATALYST_APP_KEY`, byte-identical to Go's
  `scheduler.DispatchAuthService`). Not in the lockfile (excluded by
  `/api/dispatch/` in `LockfileCoverageTest`), matching Go.
- **`DispatchJobReaper`** — a 2-minute, non-leader-gated sweep of
  `DispatchJobRepository#sweepStrandedSiblings`, wired unconditionally from
  `Platform.register` (not `Server.java`, which has no background-subsystem
  wiring yet for any subsystem).
- **`DispatchJobStatus.parse`** is now **strict** (X-06): an unrecognised
  stored value throws `DispatchJobStatus.UnrecognisedStatusException`,
  wrapped by the repository as `CorruptDispatchJobException(rowId, cause)`
  so a corrupt read fails loudly with the offending row's id, and a list
  read containing one corrupt row fails the whole list. This is a change
  from the "unknown → `PENDING`" behaviour §1.1/§15 of the dispatch-seam
  spec flagged as a direct X-06 violation.
- **`io.flowcatalyst.platform.subscription.DispatchMode.parse`**'s default
  moved from `IMMEDIATE` to `NEXT_ON_ERROR` for absent/unrecognised values
  (X-01/A-09) — an unrecognised (non-blank) value is now logged at WARN.
  The **router's own** `io.flowcatalyst.router.wire.DispatchMode` is a
  separate class, untouched here (owned by a concurrent unit).

### 2.3 The payload in the payload table (payload-store spec, slice 2)

From V37 a job row may carry a `payload_id`; its payload is then the `msg_payloads`
row `(payload_id, the job's own created_at)` (the producer's bytes, or a reference
into the payload store) and its own `payload` column is not used. Several jobs of
one event share the event's row. A row without one reads exactly as before. The
writers produce the new shape with `FC_PAYLOAD_TABLE_WRITES` on (slice 3):

- **Fan-out** gives each job of an event with a `payload_id` that `payload_id`, a NULL
  payload and the event's `created_at`; a legacy event's jobs copy its data as before
  (`docs/spec/stream.md` §3). Decided by the event row, never the switch.
- **A function's jobs** (`POST /control/functions/dispatch-jobs`, `function-context.md` §3a): the
  same as a singular direct job — `DispatchJobIngestMapper`, `prepare`, `insertKeyed` with no key — with
  kind `TASK`, `source` `function:<address>`, `connection_id` and the declared pool set by the route,
  never by the call.
- **Direct jobs** (`POST /api/dispatch-jobs`, `/batch`): `DispatchJobLifecycle.prepare`
  prepares each payload (switch on: a payload row of the job's own under its
  `created_at` and client, or a `Refusal`; switch off, or no payload: the legacy
  column) before any transaction, and `insertKeyed` inserts each job of the new shape
  with its payload row in one statement (`WITH j AS (INSERT … ON CONFLICT (id,
  created_at) DO NOTHING RETURNING created_at) INSERT INTO msg_payloads … FROM j`).
  A job whose `idempotencyKey` is held is not inserted and leaves no payload row; a
  segment written for it is referenced by no row. A refused job answers in its batch
  slot (`BAD_REQUEST` / `INTERNAL_ERROR`) or as the single route's 400 / 503, and its
  supplied id takes no part in the `DUPLICATE_ID` check.

- **Loading never reads the payload store.** `findById`, `findByIds` and
  `findRecentRaw` share one hydration path that joins each selected row to its
  payload row by primary key (`PayloadJoin`). A job of the new shape carries that
  row (`DispatchJob.PayloadSource.Row`), with its payload in `payload()` when the
  row holds it in the database and `null` when it is offloaded. The claim, the
  status transitions and the operator actions use these loads.
- **`ResolvedJob` is the only thing a delivery or a plan is built from**
  (`SubscriberDelivery.deliver` / `plan`, `DeliveryPayload.build` take it), and
  `ResolvedJob.resolve(job, payloadService)` is the only way to make one; it reads
  an offloaded payload. A path that loaded a job without resolving it cannot
  deliver or sign it: it does not compile.
- **Reads of one job** (`{id}`, `{id}/raw`, the reload after `{id}/cancel` and
  `{id}/complete`) resolve the payload (`DispatchJobRepository.viewPayload`); when it
  cannot be produced the job is still returned, `payload` absent and
  `payloadUnavailable: true`, logged at error, never a 500. `payload` is the payload
  row's text byte for byte. `{id}/attempts` and the lists resolve nothing.
- **`{id}/sign`** resolves the payload and builds the plan over it: missing → 409
  `PAYLOAD_MISSING` ("the job's payload is missing from the payload store; it cannot
  be delivered"); store failed or not configured → 500 `PAYLOAD_UNAVAILABLE` ("the
  job's payload could not be read from the payload store; try again").
- **The debug list** (`GET /bff/debug/dispatch-jobs`): `payloadLength` is the payload
  row's `size` for the new shape (no store read), the payload column's UTF-8 length
  for a legacy job.
- **Delivery** (`POST /api/dispatch/process`), after the terminal and group checks
  and **before the claim**: the payload is resolved. The body of a `dataOnly` job is
  exactly the payload row's bytes and the signature is computed over exactly them;
  the envelope's `data` is parsed from them as before.
  - Store failed: `503 {"ack":false,"message":"payload store unavailable"}`; not
    configured: `503 {"ack":false,"message":"payload store not configured"}`. No
    attempt recorded, no retry budget spent, the job not moved; the queue
    redelivers. Logged at error, throttled to one line a minute.
  - Missing (row or object gone, or not matching its reference): `failUndelivered`
    (`FAIL_UNDELIVERED`, from a live status only) → `FAILED`, `completed_at` set,
    `last_error` = `PAYLOAD_MISSING: the payload could not be read from the payload
    store (<cause>); not retried`, no attempt counted, nothing sent; answered
    `200 {"ack":true,"message":"payload missing"}`. Like any `FAILED` job it holds a
    `BLOCK_ON_ERROR` group (the holding statuses are `FAILED`/`ERROR` whatever the
    transition) until an operator requeues or cancels it. If the status update
    itself fails: `500 {"ack":false,"message":"status update failed"}`, nothing sent.
  - **After a stale-claim takeover** (§2.4) the job is the one reloaded, so its
    payload is resolved again, with the same outcomes: store failed or not
    configured answers the same 503, and the job stays `PROCESSING` under the claim
    just taken over, which lapses (the next copy past the lease takes it over);
    missing fails the job (`PROCESSING` is live) as above. On that path an offloaded
    payload is read from the store twice, unless the payload cache serves the second.
- `ProcessingTransitions.failUndelivered` has a default that refuses (so a seam
  written before the payload table compiles); the lifecycle overrides it, and a
  refusal is answered as a failed status update.

### 2.4 The stale-claim takeover (mirrors Go `2a8cd71e`)

A delivery claim (`claimForDelivery`, `PENDING`/`QUEUED` → `PROCESSING`) has a
**lease**: the job's delivery bound (`timeout_seconds` when positive, else 30 s,
at most the delivery client's 2 minutes; `SubscriberDelivery.attemptTimeout`)
plus a 30 s margin (`ProcessingApi.claimLease`). So 60 s by default, 150 s at
most. The claim time is `last_attempt_at`, or `updated_at` when it is `NULL`.

A copy of a job's message that loses the claim reloads the job and answers:

| The job reloaded | Answer | Effect |
|---|---|---|
| gone | `200 {"ack":true,"message":"job not found"}` | none |
| not `PROCESSING` (finished, or `PENDING` waiting for a retry the poller owns) | `200 {"ack":true,"message":"already claimed"}` | none, as before |
| `PROCESSING`, claimed within the lease (up to and including its last instant) | `200 {"ack":false,"message":"delivery in progress","delaySeconds":n}`, `n` the rest of the lease in whole seconds, rounded up, at least 1 | none; the router returns the message to the broker with that delay |
| `PROCESSING`, claimed before the lease | takes the claim over (below) and delivers the reloaded job, its payload resolved again (§2.3) | a fresh claim time |
| `PROCESSING`, past the lease, but another copy took it over first | `200 {"ack":false,"message":"delivery in progress","delaySeconds":1}` | none |
| the reload, or the takeover, fails | `503 {"ack":false}`, `"load failed"` / `"claim failed"` (the 503 of every other internal error, below) | none; the router returns the message to the broker |

**The takeover** is the lifecycle's `RECLAIM_STALE_DELIVERY` (`PROCESSING` →
`PROCESSING`, `DispatchJobLifecycle.reclaimStaleDelivery(id, createdAt,
claimedBefore)`), one statement:

```sql
UPDATE msg_dispatch_jobs j SET status = 'PROCESSING', updated_at = ?, last_attempt_at = ?
 WHERE j.id = ? AND j.created_at = ? AND COALESCE(j.last_attempt_at, j.updated_at) < ?
   AND j.status || '' = 'PROCESSING'
RETURNING ...
```

with both stamps the caller's now and `claimedBefore` = now minus the lease. It
reports whether this call won. It is a compare-and-set on the claim time: of two
callers past the lease, the second waits on the first's row lock and re-evaluates
the `WHERE` on the row the first wrote, whose claim time is now later than its
cutoff, so exactly one wins (while the callers' clocks agree to within the lease).
Refused (counted like every refusal) from every status but `PROCESSING`, including
the legacy alias `IN_PROGRESS`, and inside the cutoff. The comparison is strict.

**A delivery whose outcome cannot be written** (`markCompleted`, `reschedule`,
`scheduleRetry` or `markFailed` throws) answers `503 {"ack":false,"message":"status
update failed"}` instead of the `200` ack it had: the job is still `PROCESSING` and
the router returns a 503 to the broker, so a copy comes back and takes the claim over
once the lease has run out. The attempt row is recorded either way. At-least-once:
the subscriber then sees the job a second time; a second attempt row with the same
attempt number may be recorded.

**A router that hangs up** mid-call does not cut the attempt short: nothing in the
handler follows the connection (`ProcessingApiTest#theRouterHangingUpDoesNotCutTheAttemptShort`).
The listener's own request deadline (130 s for the `DISPATCH` group) still
interrupts a request that outlives it.

**Every internal error answers 503, never 500** (Go `2a8cd71e`,
`TestProcess_InternalErrorAnswers503`; owner ruling 2026-11-22, "yes to 503"): a
load, group-hold check, hold revert, claim, reload or takeover that fails, a failed
write of a missing payload's failure, and any exception the handler did not catch
(`ProcessingApi.serve`'s guard, Go's `recover`: `503 {"ack":false,"message":"internal
error"}`). The router takes a 500 as the target's permanent answer (R-57) and acks the
message away to the review flow; a 503 is `ErrorProcess` (`RETURN_TO_BROKER`), so the
message goes back to the broker and is delivered again once the database is back
(`ProcessingRouterConsequenceTest`). `/api/dispatch/settled` answers 503 for the same
reasons (§2.2).

**The stale-`PROCESSING` sweep** (Go `TStaleProcessing`, `RecoverStaleProcessing`,
`StaleProcessingAfter`; owner ruling 2026-11-22, "75 minute sweep"): a job no copy of
whose message ever comes back (the message dead-lettered, or acked away by an older
router) used to stay `PROCESSING` for good. The scheduler's leader now returns every job
still `PROCESSING` whose `updated_at` is more than 75 minutes old to `PENDING`, recording
`last_error` = `stale recovery: PROCESSING with no outcome recorded; returned to PENDING`
and nothing else (`QueueMaintenance`, every 60 s, after the stale-`QUEUED` sweep; no
setting, as in Go; unbounded; the legacy `IN_PROGRESS` is not swept). The poller then
dispatches it again. It cannot meet the takeover on one job: a claim and a takeover stamp
`updated_at`, so a job they touch is not stale, and the takeover's guard is `PROCESSING`,
which a swept job no longer is. Two instances sweeping at once take each job once (the
statement's status guard; only the leader runs it). A late outcome of the dead attempt
is still written (`COMPLETE`, `FAIL` and the retries move a job from any live status,
`PENDING` included, as Go's), so a swept job whose original delivery then finishes is
`COMPLETED` and the next copy is acked without a delivery. At-least-once: the dead
attempt may have reached the subscriber, and if the next copy has already claimed the
job when the late outcome arrives, both deliveries went out. See
`docs/go-mirror/2026-11-22-owner-rulings.md`.

### 2.5 The payload edit (mirrors Go `29e8cb11`, in the payload-table shape of `9d31e4b7`)

`PUT /api/dispatch-jobs/{id}/payload` and `PUT /bff/dispatch-jobs/{id}/payload`
(`EditDispatchJobPayload`, command `EditPayloadCommand(id, payload,
payloadContentType)`, body `EditPayloadRequest {payload, payloadContentType?}`)
let an operator correct the payload of a job that has not been delivered
(`PENDING`) or has failed (`FAILED`, legacy `ERROR`) before requeueing it. Gate:
`platform:messaging:dispatch-job:edit-payload`. Answer: 200 with the job reloaded,
its payload resolved (the same `DispatchJobResponse` as `GET {id}`). It changes
the payload and, optionally, the content type: never the status, the attempts,
the schedule or `last_error`. It is not a status transition, so it is not in the
table of §2.

| Step | Rule | Error |
|---|---|---|
| validate | `id` not blank | 400 `ID_REQUIRED` |
| validate | `payload` present and not empty (the lockfile's `minLength 1` refuses it first on `/api` with 400 `VALIDATION`; `/bff` is not schema-validated) | 400 `PAYLOAD_REQUIRED` |
| validate | at most `PayloadService.maxPayloadBytes()` UTF-8 bytes, switch on or off (the inline maximum, 1 MiB by default; up to `FC_PAYLOAD_MAX_BYTES`, 5 MB, while offloading) | 400 `PAYLOAD_TOO_LARGE` |
| validate | text the payload table can hold: no unpaired surrogate (a JSON body can carry `\ud800`), no NUL | 400 `PAYLOAD_NOT_UTF8` |
| validate | `payloadContentType`, when given, trimmed: not empty, at most 100 bytes, contains `/` | 400 `CONTENT_TYPE_INVALID` |
| execute | `Access.loadOwn`: missing **or** out of scope | 404 `DispatchJob_NOT_FOUND`, byte-identical (PR-3; Go answers 403 `SCOPE_FORBIDDEN`) |
| execute | `DispatchJob.editPayload`: status `PENDING` or `FAILED` (`DispatchJobStatus.payloadEditable`) | 409 `NOT_EDITABLE` "dispatch job is <STATUS>; a payload can be edited only while the job is PENDING or FAILED" |
| execute | effective content type (the given one, else the job's) is JSON (`application/json` or `+json`, parameters and case ignored): exactly one valid JSON value | 400 `PAYLOAD_NOT_JSON` "the payload is not valid JSON for content type <ct>" |
| execute | the previous payload resolved (an offloaded one read from the store) for the audit digest | store unavailable: 500 `PAYLOAD_STORE_UNAVAILABLE`; missing, or no store configured: the edit goes on (how a `PAYLOAD_MISSING` job is repaired), `previousSize` = the payload row's `size`, `previousSha256` empty |
| execute | the new payload prepared, before the transaction (`DispatchJobLifecycle.prepareEdit`) | switch on: 400 `PAYLOAD_TOO_LARGE` / `PAYLOAD_NOT_UTF8`, 500 `PAYLOAD_STORE_UNAVAILABLE` (too large for the database and the store cannot be written) |
| write | the guarded statement below matched no row (the job left the editable statuses since it was read: the scheduler marked it `QUEUED`) | 409 `STATUS_CHANGED` "the job changed status while the action ran; reload it and try again" (Go `transitionConflict`); the transaction rolls back, no event, no audit row, no payload row |

The body cap is `PayloadService.payloadRequestMaxBytes()` (twice the largest
payload plus 64 KiB), 413 `BODY_TOO_LARGE` over it.

**The write** is the lifecycle's (`DispatchJobLifecycle.editPayloadWriter`), in the
unit of work's transaction with the event and the audit row. The status guard is in
the statement (`j.status || '' IN ('PENDING', 'FAILED', 'ERROR')`, the stored form
of `payloadEditable`), and `updated_at` moves past its stored value
(`GREATEST(now, updated_at + 1 µs)`).

- **`FC_PAYLOAD_TABLE_WRITES` on**: the new payload is prepared before the
  transaction (a payload row of the job's own, under its `created_at` and client;
  offloaded to the store when over the threshold), then one statement points the job
  at it and inserts it, only when the guarded update matched:

  ```sql
  WITH edited AS (UPDATE msg_dispatch_jobs j SET payload = NULL, payload_id = ?, payload_content_type = ?,
                         updated_at = GREATEST(?, j.updated_at + interval '1 microsecond')
                   WHERE j.id = ? AND j.created_at = ? AND j.status || '' IN ('PENDING', 'FAILED', 'ERROR')
                   RETURNING j.created_at),
       p AS (INSERT INTO msg_payloads (id, created_at, data, ref, size)
             SELECT ?::varchar, edited.created_at, ?::text, ?::text, ?::integer FROM edited)
  SELECT count(*)::int FROM edited
  ```

  The event and the other jobs that shared the job's previous payload row keep it,
  and that row stays. A refused edit inserts no row; an object it already wrote to
  the store is referenced by no row (as for a refused direct job, §2.3).
- **Switch off**: the payload column is written and `payload_id` cleared, so an
  edit of a job of the new shape is not lost (a reader prefers `payload_id`):

  ```sql
  UPDATE msg_dispatch_jobs j SET payload = ?, payload_id = NULL, payload_content_type = ?,
         updated_at = GREATEST(?, j.updated_at + interval '1 microsecond')
   WHERE j.id = ? AND j.created_at = ? AND j.status || '' IN ('PENDING', 'FAILED', 'ERROR')
  ```

**A claim that read the old payload.** As in Go: the scheduler's mark-`QUEUED` is
optimistic on the `updated_at` its claim read, and the edit moves it, so a claim
that read the job before the edit (and published its message) is refused, the job
stays `PENDING`, and the delivery of that message reads the job, and so the new
payload, afresh. A `QUEUED` or `PROCESSING` job cannot be edited, so a stale-claim
takeover (§2.4) never meets an edit. **One window is left, as in Go**: a delivery
that read a `PENDING` job (its message published before mark-`QUEUED` ran) and
resolved its payload, then claims it after an edit committed in between, delivers
the payload it read (`ResolvedJob` is resolved before the claim, and the claim is
guarded on the status only). The edit answered 200; the delivery and its attempt
show the old payload. Not closed here (it needs the delivery claim to be optimistic
on the version it read).

**The audit event** `platform:messaging:dispatch-job:payload-edited`
(`DispatchJobPayloadEdited`, source `platform:messaging`, subject
`platform.dispatchjob.{id}`, group `platform:dispatchjob:{id}`) carries
`dispatchJobId`, `status` (the status when edited; a legacy `ERROR` reads as
`FAILED`), `previousSize`, `previousSha256`, `size`, `sha256` (UTF-8 bytes and
lower-case hex SHA-256 of the old and new payload; an old payload that is gone has
an empty digest), `previousContentType`, `contentType`, and two optional ids:
`previousPayloadId` (the payload row the job pointed at; absent when its payload was
the legacy column) and `payloadId` (the row the edit made; absent with the switch
off). **Never the payload.** The command's `payload` is masked in the audit row
(`EditPayloadCommand` is `AuditMasked`, `***`). The schema is closed
(`additionalProperties: false`); V39 (Go 123) gives a database a Go seed wrote
before 123 the schema with the two ids.

## 3. HTTP surface (lockfile)

All routes require a bearer; every error is the `ErrorModel` envelope.
Unauthenticated → 403 `UNAUTHENTICATED`; missing permission → 403
`PERMISSION_REQUIRED`. Gates: **view** = `platform:messaging:dispatch-job:view`,
**view-raw** = `platform:messaging:dispatch-job:view-raw`, and since V38 (Go
`ad37de21`, migration 085) one permission per write: **requeue**, **cancel**,
**complete**, **edit-payload** = `platform:messaging:dispatch-job:<action>`
(anchors always pass). `view` only reads. A fifth,
`platform:messaging:dispatch-job:redrive-completed`, is in the catalogue only (Go's
redrive of `COMPLETED` jobs, PENDING K3, is not built here): no route checks it and
no built-in role holds it by name. The literal segments (`list-raw`, `raw`, `filter-options`, `event/…`,
`by-event/…`, `requeue`) are registered before `{id}`.

| Method / path | Gate | Inputs | Success (200) | Notes |
|---|---|---|---|---|
| `GET /api/dispatch-jobs` | view | §4 list query | **bare JSON array** of `DispatchJobRead` | the SPA binds the array directly — no `{items}` envelope, no pagination metadata |
| `GET /api/dispatch-jobs/list-raw` | view-raw | same | same | same rows, raw gate — **accident?** ("raw" returns the projection shape, not the raw row) |
| `GET /api/dispatch-jobs/raw` | view-raw | same | same | SDK alias of `list-raw` |
| `GET /api/dispatch-jobs/filter-options` | view | — | `DispatchJobFilterOptionsResponse` | six facets, ≤ 200 distinct values each, ascending, scoped as the list is — platform jobs plus the caller's tenants (bug 18, 2026-10-10; they were unscoped) |
| `GET /api/dispatch-jobs/event/{eventId}` | view | path | bare array of `DispatchJobRead` | newest first; rows filtered by `canAccessScope` (platform-scoped jobs visible to anchor / super-admin only) |
| `GET /api/dispatch-jobs/by-event/{eventId}` | view | path | same | SDK alias |
| `GET /api/dispatch-jobs/{id}` | view | path | `DispatchJobResponse` | 404 `DispatchJob_NOT_FOUND` for missing **and** out-of-scope, byte-identical (PR-3, §2.1; platform-scoped → anchor / super-admin, else 404) |
| `GET /api/dispatch-jobs/{id}/raw` | view-raw | path | `DispatchJobResponse` | identical body to `{id}` — **accident?**; same 404 rule (PR-3, §2.1) |
| `GET /api/dispatch-jobs/{id}/attempts` | view | path | bare array of `AttemptDTO` | the job is loaded first via `Access.loadOwn` (404 for missing **and** out-of-scope, PR-3, §2.1); attempts oldest first |
| `POST /api/dispatch-jobs/requeue` | requeue | `RequeueRequest` `{ids[]}` | `RequeueResponse` `{requeued}` | gated on **view** until V38 (open question 3, answered by Go's split) |
| `POST /api/dispatch-jobs/{id}/cancel` | cancel | path `id` | `DispatchJobResponse` (reloaded) | 404 `DispatchJob_NOT_FOUND` for missing **and** out-of-scope, byte-identical (PR-3, §2.1); 409 `NOT_FAILED` unless `status == FAILED` |
| `POST /api/dispatch-jobs/{id}/complete` | complete | path `id` | `DispatchJobResponse` (reloaded) | same shape as cancel |
| `PUT /api/dispatch-jobs/{id}/payload` | edit-payload | path `id`, `EditPayloadRequest` | `DispatchJobResponse` (reloaded) | §2.5; also `/bff`; body cap `payloadRequestMaxBytes`, 413 `BODY_TOO_LARGE` |

The permissions in the built-in roles: `platform:messaging-admin` holds view,
view-raw and the four writes; `platform:viewer` holds view only (read-only by
intent); `platform:super-admin` holds them all through `platform:*:*:*`; no other
built-in role holds any of them. A database that existed before V38 gets the four
writes on every role that held view, except `platform:viewer` (V38 = Go 085); a
token minted before then does not carry them, so a user signs in again and a
service account mints a new token.

Wire shapes (field order as listed; optional fields omitted when absent;
timestamps RFC 3339, 6 fractional digits, `Z`):

| Schema | Fields | Notes |
|---|---|---|
| `DispatchJobRead` | `id, eventId?, subscriptionId?, clientId?, application?, subdomain?, aggregate?, code, source?, subject?, status, kind, targetUrl, mode, dispatchMode, correlationId?, scheduledFor?, createdAt, updatedAt, completedAt?, lastAttemptAt?, attemptCount` | `dispatchMode` always equals `mode` (legacy duplicate); `clientIdentifier` and `priority` exist in the schema but are **never emitted** |
| `DispatchJobResponse` | `id, externalId?, kind, code, source?, subject?, targetUrl, protocol, payload?, payloadUnavailable?, payloadContentType, dataOnly, eventId?, correlationId?, clientId?, subscriptionId?, serviceAccountId?, dispatchPoolId?, messageGroup?, mode, sequence, timeoutSeconds, schemaId?, maxRetries, retryStrategy, status, attemptCount, lastError?, attempts?, metadata?, idempotencyKey?, createdAt, updatedAt, scheduledFor?, expiresAt?, lastAttemptAt?, completedAt?, durationMillis?` | `attempts` and `metadata` are **omitted when empty** (never `[]`); `attempts` is therefore never present today (§1.1) |
| `AttemptDTO` | `attemptNumber, attemptedAt, completedAt?, durationMillis?, responseCode?, responseBody?, success, errorMessage?, errorType?` | |
| `MetadataDTO` | `key, value` | |
| `RequeueRequest` | `ids[]` | required |
| `EditPayloadRequest` | `payload` (`minLength 1`), `payloadContentType?` | §2.5 |
| `RequeueResponse` | `requeued` (int64) | rows actually reset |
| `DispatchJobFilterOptionsResponse` | `statuses[], codes[], clientIds[], dispatchPoolIds[], subscriptionIds[], kinds[]` | always present, possibly empty |

## 4. List query → filter (the three list routes)

| Query | Filter | Notes |
|---|---|---|
| `status` | `status =` | |
| `statuses` (CSV) | `status IN` | CSV = split on `,`, trimmed, blanks dropped |
| `clientId` | `client_id =` | |
| `clientIds` (CSV) | `client_id IN` | |
| `dispatchPoolId` | `dispatch_pool_id =` | |
| `subscriptionId` | `subscription_id =` | |
| `code` | `code =` | |
| `codes` (CSV) | `code IN` | |
| `source` | `source =` | documented as "free-text" but is an equality — **accident?** |
| `applications` / `subdomains` / `aggregates` (CSV) | `application IN` / `subdomain IN` / `aggregate IN` | projection columns |
| `since` / `until` | `created_at >=` / `<=` | RFC 3339; an **unparseable value is ignored** (no filter, no error) — **accident?** |
| `sort` | `createdAt.asc` → ascending; anything else → `created_at DESC` | |
| `limit`, `size` | row cap; `size` wins when > 0 | `<= 0` → **100**, `> 1000` → **1000** (bug 21, 2026-10-10); non-integer → 400 `VALIDATION` |
| `offset` | `OFFSET` when > 0 | non-integer → 400 `VALIDATION` |

A non-integer `limit` / `offset` / `size` is the shared `QueryParams`
400 `VALIDATION` `validation failed` envelope with one
`details.errors[] = {message: "invalid integer", location: "query.<name>", value}`
entry per bad parameter, in `limit, offset, size` order (the events list's
shape).

Absent or empty query parameters filter nothing. Ordering is by
`created_at` only (ties unordered — **accident?**; the audit list orders by
`(performed_at, id)`).

**Tenant scoping is SQL-side** (spec'd by the Go repository test): for a
non-anchor caller the filter additionally requires
`client_id IS NULL OR client_id IN (<caller's clients>)`, so the caller's
own `clientId`/`clientIds` can only narrow within its tenants. Anchors are
unscoped. A non-anchor with no clients sees platform-scoped rows only.
The scope is the platform's one `Visibility` value (`shared/auth`, sealed:
`Everything | Tenants(ids)`), built by `AuthContext.visibility()` and rendered
by the one SQL predicate `VisibilitySql.toCondition` (`shared/database`) —
never a nullable list; the repository's `ListFilter` requires it (the same
type scopes the events list, `event.md` §8).

## 5. Authorization placement

| Where | What |
|---|---|
| Handler | coarse gate (§3) |
| Lists | SQL-side `Visibility` from the caller (`AuthContext.visibility()`, §4); by-event: in-memory `Checks.canAccessScope` per row |
| Detail / raw / attempts | handler: `operations.Access#loadOwn` — 404 for missing **and** out-of-scope, byte-identical (PR-3, §2.1); no longer `Checks.checkScopeAccess`, which answered 403 |
| Cancel / complete / payload edit: execute phase | `publicAccess` in `authorize`; `operations.Access#loadOwn` (404 for missing **and** out-of-scope) |
| Requeue — execute phase | `publicAccess` in `authorize`; per row, jobs the caller cannot access (`!Checks.canAccessScope`) are **silently skipped and not counted** (§6). Deviation from Go in one corner: Go scopes with `client_id = ANY(caller.clients)` which also drops platform-scoped (`NULL`) jobs for a **non-anchor super-admin**; `canAccessScope` lets a super-admin requeue them. **Owner: keep the platform's one scope predicate (this), or Go's?** |

No `Checks.require*` inside `operations/`.

## 6. Operations

Five operations (the fifth, **`EditDispatchJobPayload`**, is §2.5): **`RequeueDispatchJobs`** (command `RequeueCommand(ids)`;
Go has no use case here — the handler ran the SQL directly and wrote no
event or audit; this port lifts the action into the envelope, as the Go
package doc already intended for "human-initiated actions"), and — new in
Unit 6a — **`CancelDispatchJob`** / **`CompleteDispatchJob`** (commands
`CancelCommand(id)` / `CompleteCommand(id)`), whose load-or-404-with-
scope-as-404 opening is `operations.Access#loadOwn` (public — audit
finding, promoted out of the package-private `StatusFlip` this section
originally described, since PR-3 (§2.1) made the read routes need the
identical rule; `StatusFlip` now holds only the `FAILED`-precondition
check, `requireFailed`). Mirrors Go's `operations/shared.go` `statusFlip`.

| Phase | `CancelDispatchJob` / `CompleteDispatchJob` | Error |
|---|---|---|
| validate | `id` non-blank | 400 `ID_REQUIRED` |
| authorize | `publicAccess` — resource check is in `Access.loadOwn` | |
| execute | `Access.loadOwn` (404 for missing **or** out-of-scope, §2.1 — shared with the three GET routes) → `StatusFlip.requireFailed` (409 `NOT_FAILED`) → `job.cancel()`/`job.complete()` → `Plan.save` | |

| Phase | Rule | Error |
|---|---|---|
| validate | `ids` present (may be empty) | 400 `IDS_REQUIRED` `ids is required` |
| authorize | `publicAccess` — per-row scope in execute | |
| execute | ids de-duplicated in order; load from the write table; for each row the caller can access (§5): `job.requeue()`; `Plan.sync(saves, no deletes, rollup)`; unknown ids and inaccessible rows are skipped silently; the rollup's `requeued` = rows written | |

Empty `ids` → no row touched, `requeued = 0`; the rollup event + audit row
are still written (Go short-circuited before the DB — **deviation**, a
no-op request is still an audited operator action).

### 6.1 Events (`operations/DispatchJobEvents`)

Source `platform:admin`, spec version `1.0`, `data` omits null fields.

| Type | Subject | `data` |
|---|---|---|
| `platform:admin:dispatchjob:requeued` (per row) | `platform.dispatchjob.{id}` | `dispatchJobId, code, previousStatus, messageGroup?, clientId?` |
| `platform:admin:dispatchjobs:requeued` (rollup) | `platform.dispatchjobs.{batchId}` — a 13-char TSID minted per request, since the batch has no natural key and `aud_logs.entity_id` is `varchar(17)` (**owner: or a constant `requeue` segment so one audit entity lists every batch?**) | `batchId, dispatchJobIds[], requeued` |

Each per-row event writes one `msg_events` row and one `aud_logs` row
(`entity_type = Dispatchjob`, `entity_id = {id}`, `operation = RequeueCommand`);
the rollup writes one of each (`entity_type = Dispatchjobs`,
`entity_id = {batchId}`), all in the transaction that resets the rows.

**Cancel / Complete use a DIFFERENT source** — `platform:messaging`, not
`platform:admin` — per dispatch-seam spec §8's table verbatim (Go's
`operations/events.go` `Source` constant). This is deliberate: those two
verbs are new in this port and follow the seam spec exactly, while
Requeue's `platform:admin` is the already-shipped (and separately
flagged, DJ-5) Java behaviour this unit does not touch.

| Type | Subject | Message group | `data` |
|---|---|---|---|
| `platform:messaging:dispatch-job:cancelled` | `platform.dispatchjob.{id}` | `platform:dispatchjob:{id}` | `dispatchJobId` |
| `platform:messaging:dispatch-job:completed` | `platform.dispatchjob.{id}` | `platform:dispatchjob:{id}` | `dispatchJobId` |
| `platform:messaging:dispatch-job:payload-edited` | `platform.dispatchjob.{id}` | `platform:dispatchjob:{id}` | `dispatchJobId, status, previousSize, previousSha256, size, sha256, previousContentType, contentType, previousPayloadId?, payloadId?` (§2.5) |

Each writes one `msg_events` row and one `aud_logs` row
(`entity_type = Dispatchjob`, `entity_id = {id}`,
`operation = CancelCommand` / `CompleteCommand` / `EditPayloadCommand`, the last
with its `payload` masked).

## 7. Conflicts and not-found

| Where | Condition | Code | Status |
|---|---|---|---|
| `GET {id}`, `{id}/raw`, `{id}/attempts` | no job with that id **or** job not in caller's scope | `DispatchJob_NOT_FOUND` (both — byte-identical, PR-3 §2.1) | 404 |
| requeue | unknown / inaccessible id | — (skipped) | 200 |
| cancel / complete | no job with that id **or** job not in caller's scope | `DispatchJob_NOT_FOUND` (both — byte-identical, §2.1) | 404 |
| cancel / complete | job exists, in scope, `status != FAILED` | `NOT_FAILED` | 409 |
| payload edit | no job with that id **or** job not in caller's scope | `DispatchJob_NOT_FOUND` (both, byte-identical) | 404 |
| payload edit | job exists, in scope, not `PENDING` / `FAILED` / `ERROR` | `NOT_EDITABLE` | 409 |
| payload edit | the job left the editable statuses between the read and the guarded write | `STATUS_CHANGED` | 409 |
| any read/write on this aggregate | a row's stored `status` is unrecognised | — (repository throws `CorruptDispatchJobException` before a `UseCaseError` is even built) | 500 (X-06, §2.2) |

## 8. Constants

| Constant | Value | Where | Load-bearing or accident? |
|---|---|---|---|
| list row cap fallback | 100 (when `<= 0`; `> 1000` clamps to 1000 — bug 21) | `findWithFilters` | guard family shared with events — keep |
| list row cap max | 1000 | same | keep |
| facet limit | 200 per facet (repo fallback 200 when `<= 0`, clamp 1000) | `filter-options` | keep |
| `payload_content_type` default | `application/json` | read | keep |
| `retry_strategy` default | `exponential` | read | keep |
| `sequence` default | 99 | DB default | scheduler's; not applied here |

## 9. Persistence (this unit)

- **Detail read** (`findById`): write table, `WHERE id = ?` — probes every
  partition (no `created_at` known); acceptable for a by-id GET. Does not
  hydrate attempts (§1.1).
- **Bulk load for requeue** (`findByIds`): write table, `WHERE id IN (…)`.
- **List / by-event / facets**: projection only.
- **Attempts** (`attemptsByJob`): `WHERE dispatch_job_id = ? ORDER BY attempt_number`.
- **`persist`**: upsert `INSERT … ON CONFLICT (id, created_at) DO UPDATE`
  listing every aggregate column once; `id`, `created_at` insert-only;
  `updated_at` stamped `now()` at persist time; `metadata` written as a JSON
  array (`[]` when empty); `queued_at` / `projected_at` untouched. Stamping
  `updated_at` marks the row dirty for the projector (`idx_msg_dispatch_jobs_dirty`:
  `projected_at IS NULL OR updated_at > projected_at`), so a requeue reaches
  the projection without this unit touching `msg_dispatch_jobs_read`.
- **`delete`**: `WHERE id = ? AND created_at = ?` (partition-pruned); no
  operation uses it today.
- **Row shape for tests (no writer exists yet):** a write row needs
  `id` (13 chars), `code`, `target_url`, `created_at` (inside an existing
  monthly partition — the baseline creates `now()-1 … now()+3` months) and
  `updated_at`; every other column has a default or is nullable. A projection
  row additionally needs `kind`, `protocol`, `mode`, `status`, `max_retries`,
  `updated_at` (fewer defaults). An attempt row needs `id`, `dispatch_job_id`,
  `created_at`. The test fixture inserts all three directly with jOOQ.
- **JSONB is a foreign shape**: the repository test pins `metadata` read
  from `NULL`, `[]`, a pair array, an object-keyed legacy shape (reads as
  empty rather than failing — **accident?**) and a pair missing its `value`
  (the pair is dropped; the SDK contract makes both strings required).

## 10. Repository methods owned by other units (do NOT implement here)

**Update (Unit 6a):** the write primitives below marked "**implemented
(6a)**" now exist on `DispatchJobRepository`, matching the contracts
already documented here — but **no caller exists yet** (the scheduler and
the processing endpoint that would call them are still future units, per
`docs/spec/dispatch-seam.md` §15's "what Java has"). `groupHeldBefore` and
`sweepStrandedSiblings`/`settleAcked` are consumed today only by
`DispatchJobReaper` and `settled.SettledApi` respectively (§2.2); the rest
remain unwired plumbing until the scheduler/processing endpoint land.

| Go method | Owner | Contract the later unit must honour |
|---|---|---|
| `Insert` / `InsertBatch` | ingest (`POST /api/dispatch-jobs/batch`, `dispatch_job_create`), stream fan-out | `ON CONFLICT (id, created_at) DO NOTHING`; `metadata` `[]` when empty; `created_at` defaults to now |
| `MarkInProgress(id, createdAt)` | **implemented (6a)** — future caller: processing | `status='PROCESSING'`, `last_attempt_at = updated_at = now()` |
| `MarkCompleted(id, createdAt, completedAt, durationMillis)` | **implemented (6a)** — future caller: processing | `status='COMPLETED'`, `completed_at`, `duration_millis`, `updated_at=now()` |
| `MarkFailed(id, createdAt, lastError)` | **implemented (6a)** — future caller: processing | `status='FAILED'`, `last_error`, `updated_at=now()` (§2) |
| `ScheduleRetry(id, createdAt, scheduledFor, attemptCount, lastError)` | **implemented (6a)** — future caller: processing | `status='PENDING'`, `scheduled_for`, `attempt_count`, `last_error`, `updated_at=now()` |
| `Reschedule(id, createdAt, scheduledFor)` | **implemented (6a)** — future caller: processing (ack=false / 429 / blocked group) | `status='PENDING'`, `scheduled_for`, `updated_at`, **no** attempt bump (§2) |
| `GroupHeldBefore(job)` (Go: `GroupBlocked`) | **implemented (6a)**, wired to no caller yet — future caller: processing | positional (`sequence, created_at, id`) over the shared `GroupHolding` predicate (§2.2); `false` when `messageGroup == null` |
| `SettleAcked(ids, reason)` | **implemented (6a)**, wired to `settled.SettledApi` | `status IN ('QUEUED','PROCESSING')` guard, returns the ids actually changed (§2.2) |
| `SweepStrandedSiblings(processingLiveBefore, reason)` | **implemented (6a)**, wired to `DispatchJobReaper` | positional `BLOCK_ON_ERROR` sweep behind a `FAILED`/`ERROR` head (§2.2) |
| `RecordAttempt(jobId, attempt)` | processing | untyped TSID id; `status` `SUCCESS`/`FAILURE` from the boolean |
| `FindRecentRaw(limit)` | `/bff/debug/dispatch-jobs` | write table, newest first, clamped to 1000 (bug 21) |
| poller claim `PENDING → QUEUED` (`FOR UPDATE SKIP LOCKED`), stale `QUEUED → PENDING` | scheduler | plain-SQL text blocks are allowed for the claim |

All status flips carry `created_at` with `id` for partition pruning.

What this table deliberately leaves to the data-plane spec (it is a column
contract, not a behaviour spec): whether each flip is guarded by the current
status (`… WHERE status = 'QUEUED'`) or unconditional; the poller's claim
query (batch size, `ORDER BY`, the `scheduled_for IS NULL OR <= now()`
predicate, the blocked-group hold-back, `LIMIT`); the stale-`QUEUED`
threshold; `RecordAttempt`'s column list (incl. `error_stack_trace`); and
whether `MarkCompleted` / `MarkFailed` are idempotent on a re-delivered
callback. Each is a timing/guard constant the data-plane spec must table
with "load-bearing or accident?".

## 11. Open questions for the owner (summary)

1. **Ignore / completed verbs (§2.1):** add `CancelDispatchJob`
   (`FAILED → CANCELLED`) and `CompleteDispatchJob` (`FAILED → COMPLETED`)
   with new lockfile routes? This unit ships resend (= requeue) only.
2. `requeue()` is total — also resets `PROCESSING` / `QUEUED` / `COMPLETED`
   jobs. Add a precondition (terminal or `PENDING` only)?
3. Requeue is gated by the **view** permission and silently skips
   inaccessible / unknown ids (reports a count). Keep, or 403 / 404?
   **The gate is answered** by Go's split (V38): requeue has its own permission.
   The silent skip stands.
4. Requeue scope predicate: platform `canAccessScope` (super-admin may
   requeue platform-scoped jobs) vs Go's `client_id = ANY(clients)`.
5. Rollup subject segment: a minted `{batchId}` vs a constant.
6. Empty `ids` still writes the rollup event + audit.
7. ~~`filter-options` facets are not tenant-scoped.~~ Scoped since bug 18 (2026-10-10).
8. `since`/`until` parse failures are ignored; `source` is equality not
   free-text; list order has no tie-breaker.
9. `list-raw` / `{id}/raw` return the same shapes as their non-raw twins
   (only the gate differs).
10. `attempts` is never present on `DispatchJobResponse` (not hydrated);
    `clientIdentifier` / `priority` never emitted on `DispatchJobRead`.
11. Lenient enum reads (`status` → `PENDING`, `protocol` ignored, legacy
    object-shaped `metadata` → empty) mask bad rows.
12. `DispatchMode` is imported from `platform.subscription` until the
    shared `messaging` package exists.
