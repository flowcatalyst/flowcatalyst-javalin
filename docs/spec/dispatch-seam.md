# Dispatch seam — behavioural specification

Semantic extraction (CONVENTIONS.md §8 step 1) of the Go reference
implementation's **dispatch seam**: everything between the platform's
dispatch-job store and the message router, as router-specification.md
§3.4 and §9 define it. This is a specification, not a design — it states
what the Go code does and cites `file:line` for every fact. No Java is
proposed here.

Router-specification citations use the file
`/Users/andrewgraaff/Developer/flowcatalyst-rust/docs/router-specification.md`
(hereafter "router-spec") and the ledger
`/Users/andrewgraaff/Developer/flowcatalyst-rust/docs/owner-questions.md`
(hereafter "ledger"). Go citations are relative to
`/Users/andrewgraaff/Developer/flowcatalyst-go` unless stated otherwise.
Contract facts (part of a wire shape a caller depends on) are marked
**[C]**; internal mechanics (an implementation choice a caller cannot
observe) are marked **[I]**.

---

## 1. Purpose & boundaries

The dispatch seam is the platform's private implementation of "deliver an
event/task to a webhook subscriber," built entirely on top of the
general-purpose router rather than by having the router talk to
subscribers directly. Router-spec §3.4 states the reason: *"For dispatch
jobs specifically, the router never observes delivery failure directly —
its mediation target for a dispatch job is the platform's own processing
endpoint, which records the real outcome and answers `200 {ack:true}`
regardless."* Concretely:

- **`msg_dispatch_jobs`** (`internal/platform/dispatchjob/entity.go:175-217`)
  is the system of record — one row per delivery of one message to one
  target URL. The queue copy is a delivery attempt, never the data
  (`docs/router-architecture.md:127-129`).
- **The scheduler** (`internal/platform/scheduler/**`) polls `PENDING`
  rows, applies pause/hold-back filters, and publishes a queue message
  per claimed row whose `mediationTarget` is the platform's own
  **processing endpoint**, not the subscriber (`dispatcher.go:76-80`).
- **The router** treats that message like any other: it delivers a
  signed `POST {"messageId":"<id>"}` to the processing endpoint
  (router-spec §2.5) and interprets *that* endpoint's `{ack:true}`
  response — never the real subscriber's response, which the router
  never sees.
- **The processing endpoint** (`POST /api/dispatch/process`,
  `internal/platform/dispatchjob/processing/processing.go`) is the
  actual webhook client: it loads the job, delivers to `target_url`,
  records the attempt, and advances `msg_dispatch_jobs.status`. It always
  ACKs the router regardless of the real outcome — retries are entirely
  platform-owned via `scheduled_for`, never via the queue's own
  redelivery (`processing.go:15-18`).
- **The settled endpoint** (`POST /api/dispatch/settled`,
  `internal/platform/dispatchjob/settled/settled.go`) and **the reaper**
  (`internal/platform/dispatchjob/reaper.go`) are the two mechanisms — a
  fast hook and a slow backstop — that recover dispatch-job rows the
  router ACKed off the broker as untried `BLOCK_ON_ERROR` siblings
  (router-spec §3.2, §5.4; ledger A-01).
- **Cancel / Complete / Resend** (`internal/platform/dispatchjob/operations/*.go`)
  are the human-operator recovery verbs the router-spec's review flow
  (§3.2) names: *ignore*, *completed*, *resend*.

Because the router never sees real delivery failure for a dispatch job,
**mode semantics (`NEXT_ON_ERROR`/`BLOCK_ON_ERROR`) are enforced entirely
platform-side**, at two points that must agree with each other: the
scheduler's claim query (§3 below) and the processing endpoint's
delivery-time re-check (§5 below). This is the seam's central invariant
and the reason `GroupHoldingStatusSQL` (§9) exists as a single shared
predicate rather than two independently-written checks.

---

## 2. The published queue message **[C]**

The scheduler publishes `common.Message` (`internal/common/message.go:76-86`),
JSON-tagged camelCase. Every field, as populated for a dispatch job by
`MessageGroupDispatcher.buildMessage` (`internal/platform/scheduler/dispatcher.go:81-105`):

| Field | JSON name | Type | Optional? | Dispatch-job value |
|---|---|---|---|---|
| `ID` | `id` | string | required | the dispatch-job id (`dispatcher.go:84`) |
| `PoolCode` | `poolCode` | string | `omitempty` | resolved client-namespaced pool code — see below (`dispatcher.go:92`, `message.go:78`) |
| `AuthToken` | `authToken` | `*string` | `omitempty` | HMAC-SHA256(jobID) signed with the scheduler's dispatch-auth secret (`dispatcher.go:82,87`; `auth.go:20-25`) |
| `SigningSecret` | `signingSecret` | `*string` | `omitempty` | never set for a dispatch job — always nil (`dispatcher.go:81-99` sets no such field) |
| `MediationType` | `mediationType` | string | required | always `"HTTP"` (`dispatcher.go:85`) |
| `MediationTarget` | `mediationTarget` | string | required | the platform's `/api/dispatch/process` URL (`cfg.ProcessingEndpoint`), **never** `target_url` (`dispatcher.go:86`, `scheduler.go:48-53`) |
| `MessageGroupID` | `messageGroupId` | `*string` | `omitempty` | the job's `message_group`, only when non-empty (`dispatcher.go:100-103`) |
| `HighPriority` | `highPriority` | bool | `omitempty` | never set for a dispatch job (defaults `false`) |
| `DispatchMode` | `dispatchMode` | string | `omitempty` | `common.ParseDispatchMode(tok.Mode)` — see resolution below (`dispatcher.go:98`) |

**`AuthToken`'s double duty.** The same per-job HMAC token that
authenticates the router's `/api/dispatch/process` callback
(router-spec §9, "Per-job signing") is *also* the credential the router
forwards to `/api/dispatch/settled` for each ACKed sibling
(`internal/router/settled.go:43-53`; `dispatchJobFromMessage`,
`settled.go:196-211`, keys off `m.AuthToken != nil`). A message with no
`AuthToken` did not come from the scheduler (an operator submission or a
direct-to-subscriber producer) and is skipped by the settled reporter,
never sent as an unverifiable id.

### `poolCode` composition — router-spec §9 / ledger R-16

Resolved by `PoolCodeResolver.Resolve` at **publish time**
(`poolcode.go:86-110`), never at routing time — router-spec §9: *"the
platform scheduler resolves these from the owning subscription's
configuration at publish time, so the router never needs to know
anything about clients or subscriptions."*

**Superseded in part by ruling R7 (owner, 2026-09-12)** —
`docs/go-mirror/2026-09-12-dispatch-rulings.md`. The two platform-level rows
below gain a `platform-` prefix, so that the platform's served router-config
document can namespace its pools the way Integral namespaces its tenants'
(`deployed-dispatch.md` §3, settled item 5). Without it, an unprefixed
platform pool silently inherits the settings of an identically-named Integral
tenant pool, because the router merges pools by `code` first-wins. Java
changes first; Go mirrors, and the two disagree on the wire until it does.

| Job's dispatch pool | Job's client | Published `poolCode` | Evidence |
|---|---|---|---|
| set, pool has an owning client identifier | — | `{clientIdentifier}-{poolCode}` | `poolcode.go:96-101` |
| set, pool is platform-level (no client) | — | ~~`{poolCode}`, no prefix~~ → **`platform-{poolCode}`** (R7) | `poolcode.go:96-101` |
| unset (or unresolvable — deleted pool) | resolves | `{clientIdentifier}-DEFAULT-POOL` | `poolcode.go:104-107` |
| unset | unresolvable | ~~`DEFAULT-POOL`~~ → **`platform-DEFAULT-POOL`** (R7) | `poolcode.go:109`, `DefaultPoolCode` at `poolcode.go:16` |

Both new forms still route: `RouterManager.poolFor` synthesises any code
ending in `-DEFAULT-POOL` on demand, so `platform-DEFAULT-POOL` needs no
config entry.

Namespacing exists because `msg_dispatch_pools` is unique on
`(code, client_id)` while the router keys pools by code alone and treats
one code with differing settings as a conflict, not two pools
(`poolcode.go:73-77`; router-architecture.md:177-194). **The composed
code is opaque** — both halves may contain hyphens, so nothing may split
it back apart; the only permitted structural read is the `-DEFAULT-POOL`
suffix test, `IsDefaultPoolCode` (`poolcode.go:174-179`).

A resolution failure is never fatal: an unknown pool id falls through to
the client's default pool, an unknown client to the global default —
"a job always publishes a routable code rather than being dropped"
(`poolcode.go:83-85`). A cache-refresh failure serves the previous
resolution rather than blocking the claim (`poolcode.go:87-91`).

**Historical note (R-16, resolved in current Go).** The ledger's R-16
entry (`owner-questions.md:106-107`) describes an *earlier* state where
the scheduler published with `messageGroupId` but no `dispatchMode` and
no `poolCode`, making every platform job `IMMEDIATE` in `DEFAULT-POOL`.
Commits `7414bc5` ("carry dispatch pool and mode onto the published
message") and `18f1460` ("propagate the client-namespaced dispatch pool
code") fixed this; the code read above is the fixed state, confirmed by
`git log -- internal/platform/scheduler/dispatcher.go`. **The owner's
R-16 ruling** — *"a message arriving with no `poolCode` or no
`dispatchMode` is malformed — ACK it and raise a notice"* — is a
**router-side** rule (what the router does on receipt), separate from
this already-fixed **scheduler-side** publish behaviour; both must hold
independently.

### `dispatchMode` resolution

`DispatchJobToken.Mode` carries the job's *raw* stored `mode` string
through from the claim query's `dispatchClaim.mode` field
(`poller.go:319-321`) onto the token at claim time (`poller.go:270-276`,
`Mode: c.mode`). `buildMessage` then applies
`common.ParseDispatchMode(tok.Mode)` (`dispatcher.go:98`):

| Stored `mode` | Published `dispatchMode` | Evidence |
|---|---|---|
| `"IMMEDIATE"` | `IMMEDIATE` | `message.go:54-55` |
| `"NEXT_ON_ERROR"` | `NEXT_ON_ERROR` | `message.go:56-57` |
| `"BLOCK_ON_ERROR"` | `BLOCK_ON_ERROR` | `message.go:58-59` |
| `""` (empty/unset) | `NEXT_ON_ERROR` (`DefaultDispatchMode`) | `message.go:60-61,41` |
| anything else (producer bug) | `NEXT_ON_ERROR`, with a `slog.Warn` | `message.go:62-66` |

`DefaultDispatchMode = DispatchNextOnError` deliberately, and the
doc comment explains why (`message.go:32-41`): the old default was
`IMMEDIATE`, "the only mode with no ordering at all," so an omitting
producer silently lost ordering with no observable symptom until load
made concurrent dispatch actually interleave. This is the platform-layer
half of ledger entries **A-09** / **X-01**: *"Unspecified/unknown
`dispatchMode` ⇒ `NEXT_ON_ERROR` at the router layer... The subscription
layer is still open."* — confirmed live in Go's scheduler-publish path.

**A stale/misleading comment worth flagging.**
`scheduler/poller.go:396-398`'s doc comment on `filterByDispatchMode`
says *"Unknown modes parse leniently to IMMEDIATE and therefore
dispatch"* — this is **wrong** against the current
`common.ParseDispatchMode` (which defaults unknown/empty to
`NEXT_ON_ERROR`, not `IMMEDIATE`). The code's actual behaviour is
correct (verified by `TestUnknownModePublishesAsTheDefault`,
`poller_poolcode_pg_test.go:140-149`, which asserts
`common.DefaultDispatchMode` and `RequiresOrdering()==true`); only the
comment is stale, left over from before `DefaultDispatchMode` moved from
`IMMEDIATE` to `NEXT_ON_ERROR`. *Load-bearing or accident?* — accident;
harmless for the Java port beyond not copying the wrong comment.
Similarly `dispatcher_routing_test.go:9-42` (`TestBuildMessageCarriesMode`)
carries a comment claiming "PoolCode is NOT carried yet," which is also
stale now that `poolcode.go` exists — the test still passes only because
its input token happens to carry no pool code either.

---

## 3. Scheduler poll / claim behaviour

`PendingJobPoller.pollOnce` (`poller.go:147-309`) runs once per tick
inside one transaction:

1. **Refresh the paused-connection cache** (`poller.go:148`) — see §11
   timing table.
2. **Claim** — `SELECT ... FOR UPDATE SKIP LOCKED` (`poller.go:178-187`):

   ```sql
   SELECT id, subscription_id, message_group, mode, dispatch_pool_id, client_id,
          attempt_count, target_url, created_at, sequence
     FROM msg_dispatch_jobs
    WHERE status = 'PENDING'
      AND (scheduled_for IS NULL OR scheduled_for <= NOW())
    ORDER BY message_group ASC NULLS LAST, sequence ASC, created_at ASC, id ASC
    LIMIT $1
    FOR UPDATE SKIP LOCKED
   ```

   - **Batch size** `$1` = `Config.BatchSize`, default 100 (§11).
   - **`FOR UPDATE SKIP LOCKED`** lets multiple scheduler instances run
     against the same DB without contending on the same rows
     (`poller.go:158-159`) — but see §12 HA: only the leader is actually
     allowed to tick.
   - **Ordering columns**, in order: `message_group`, `sequence`,
     `created_at`, `id`. The **id is a time-ordered TSID**, appended
     specifically to make the order **total** — ties on
     `(message_group, sequence, created_at)` are common (a subscription's
     `sequence` is per-subscription, shared by every job of a group bound
     for that subscriber) and an ordering with ties is left to the query
     plan, which can interleave arbitrarily across a partitioned table
     (`poller.go:170-177`). **The positional hold-back below depends on
     this total order existing.**
   - A `NULL scheduled_for` (every freshly-created job) is always
     eligible; retry timing is owned entirely by `scheduled_for`, not by
     a separate backoff-loop mechanism (`poller.go:160-169`).

3. **Filter, in order** (`poller.go:230-233`): paused-subscription filter
   → group by `message_group` (`""`/NULL bucketed as `"default"`,
   `messageGroupKey`, `poller.go:352-359`) → blocked-group hold-back →
   per-mode filter. **Skipped claims are simply left `PENDING`** — their
   row locks release at commit and the next poll retries them
   (`poller.go:233`).
4. **Mark the survivors `QUEUED`** in one `UPDATE ... WHERE id = ANY($1)`
   bounded by `created_at >= $2 AND created_at <= $3` so the
   `created_at`-partitioned table prunes to the spanned partitions
   (`poller.go:280-289`).
5. **Commit**, then **publish** — dispatch is deliberately deferred until
   after commit (`poller.go:222-229`): publishing inside the still-open
   transaction meant a commit failure re-claimed an already-published job
   (duplicate dispatch), and a publish failure's `QUEUED→PENDING` revert
   would no-op because the guard status hadn't committed yet.
6. **On publish failure**, revert the whole batch `QUEUED→PENDING` in one
   `UPDATE ... WHERE id = ANY($1) AND status = 'QUEUED'`
   (`dispatcher.go:62-73`) — the status guard leaves alone any row the
   processing endpoint has already advanced past `QUEUED`.

**Java 2026-09-28 to 2026-10-04: publish inside the claim transaction, steps 4-6
reordered — SUPERSEDED by the decoupled poller and lanes below (kept for the
reasoning, which still holds: `QUEUED` means the broker accepted it).** Go's order has a window: a process death between the commit
(step 5) and the publish leaves rows `QUEUED` that never reached the broker,
and since the stale-`QUEUED` sweep was removed (owner ruling 2026-09-22, "a
broker-held job is the broker's") nothing ever recovers them. Java instead
runs, in the one transaction: claim → filter → **publish** → mark `QUEUED`
exactly the jobs the publisher reports accepted (ruling O2's unpublished ids
simply stay `PENDING`; no revert statement exists any more) → commit.

- `QUEUED` now means "the broker accepted it", which is what the ruling
  assumes. No row is ever `QUEUED` without a message, so there is still no
  sweep, and a broker-held job is still never re-sent because of its status.
- Go's first objection — a commit failure (or death) after the publish
  re-claims an already-published job — is accepted: the rows roll back to
  `PENDING` and the next tick publishes a second copy. The copy is harmless
  because `/process` delivers only after winning `claimForDelivery`, a
  status-guarded `PENDING`/`QUEUED` → `PROCESSING` update (§5); whichever copy
  arrives second finds the job `PROCESSING` or terminal and is acked without
  a subscriber call. `claimForDelivery` also refuses a row whose
  `scheduled_for` is still in the future (review 2026-09-28), so if the first
  copy's attempt failed retryably the second copy cannot make the retry
  early: it is acked like any lost claim, and the job, still `PENDING`, is
  published again by the tick after it falls due. The legitimate copy is
  never refused: only `markQueued` writes `QUEUED`, for rows the claim query
  found due against the same database clock the claim compares with.
- Go's second objection — a revert that no-ops against an uncommitted
  `QUEUED` — no longer applies: nothing is reverted.
- A copy can reach `/process` before the claim commits. Its guarded
  `UPDATE` waits on the claim's row lock and, at commit, re-reads the row
  (`QUEUED`), so it wins as usual.
- The claim's row locks are now held across the broker round-trips (SQS: up
  to ten `SendMessageBatch` calls per full batch). Only the leader claims,
  and every other writer of these rows is short and status-guarded.

Pinned by `PendingJobPollerTest` (`whenThePublisherRunsTheJobIsNotYetCommittedQueued`,
`aDeathBetweenPublishAndCommitLeavesTheJobPendingAndTheNextTickPublishesItAgain`,
`theDuplicateCopyAPublishThenDeathLeavesIsDiscardedByTheDeliveryClaim`,
`aJobRefusedAsNotYetDueIsPublishedAndClaimableOnceDue`; `ProcessingApiTest.aStaleCopyDoesNotMakeAScheduledRetryEarly`).

**Java since 2026-10-05 (dispatch step 4): the scheduler claims from `msg_dispatch_jobs`
again; the queue table is retired.** This restores the claim shape of the 2026-10-04
section below and keeps what the week of queue-table work proved. Owner rulings: no
partial indexes, no triggers, no transaction or row lock held across a publish,
queries that work with bind parameters, a double publish is acceptable but a lost or
out-of-order job is not.

**Why the queue table went.** `msg_dispatch_queue` (V21; one row per `PENDING` job)
was built so the claim would read a small table. A small table that swings between
empty and very full is the planner's worst case: when the statistics say "empty", every
statement that joins it is planned as a scan. In the scenario it was built for — a burst
into a drained, analysed queue — Go fell to 1.7-9k jobs/s (from ~48k) and Java and Rust
stopped publishing (459 messages then nothing for 240 s; mark statements over 10 s). The
big partitioned job table never has that failure: Postgres never believes it is free to
scan it. V23 (Go 068) drops the table.

- **Kept** (V22, step 3): the plain index `idx_dispatch_jobs_status_group (status,
  message_group, sequence, created_at, id)` and the removal of the three partial indexes
  (the one partial index left on `msg_dispatch_jobs` is the projector's
  `idx_msg_dispatch_jobs_dirty`); the scheduler pool's `plan_cache_mode =
  force_custom_plan` and `enable_sort = off` (below); the held-group memory; the bounded
  hold-back probe; the 15-minute stale-`QUEUED` recovery; the optimistic `updated_at`
  version check on mark-`QUEUED`; "a lane settles only its own in-flight entry".
- **The claim** (`DispatchJobRepository#claimPending`): ONE plain SELECT, no lock, no
  transaction, no write:
  `SELECT id, created_at, message_group, sequence, scheduled_for, subscription_id,
  dispatch_pool_id, client_id, mode, queue, updated_at FROM msg_dispatch_jobs WHERE
  status = 'PENDING' AND (scheduled_for IS NULL OR scheduled_for <= NOW()) AND
  (subscription_id IS NULL OR subscription_id <> ALL($paused)) AND (message_group IS NULL
  OR message_group <> ALL($held)) AND id <> ALL($inflight) ORDER BY message_group NULLS
  LAST, sequence, created_at, id LIMIT $n`. It walks the plain index in order (the status
  equality prefix, then the index's own order; a Merge Append across the partitions) with
  no Sort. `status = 'PENDING'` is a literal; under `force_custom_plan` a bind gives the
  same plan. Arrays are never NULL. The result is sorted in memory by the claim's key.
- **No claim marking, no restore, no reconcile.** A claimed job stays `PENDING` and is
  kept out of the next claim only by the in-memory in-flight set (passed as `$inflight`,
  bounded by the buffer capacity). "Release" is removing the id from the in-flight set —
  in a lane, before the poison generation is read, own entry only. A process that dies
  leaves its unpublished jobs `PENDING`: crash recovery needs nothing. A row the claim
  returns that is already in flight (it cannot happen: the claim excludes them) is dropped
  and counted (`fc_scheduler_claims_already_in_flight_total`).
- **The lifecycle is single-table again.** No statement references `msg_dispatch_queue`
  (`DispatchJobLifecycleEnforcementTest` fails the build if production code names it).
  create = plain INSERT; enterPending/leavePending = one guarded `UPDATE ... RETURNING`.
  mark-`QUEUED` reads each claimed `(id, created_at)` pair by PRIMARY KEY — a LATERAL
  sub-select per pair, fenced with `OFFSET 0`, looking up by `(id, created_at)` alone — and
  checks the claimed version and `status = 'PENDING'` on what it returns; the UPDATE joins
  the few matches back by the same key.
- **The opaque status guard.** In every statement that already pins its rows by primary
  key (mark-`QUEUED`, the by-key transitions, the by-id sweeps) the guard is written
  `status || '' = 'PENDING'` (and `status || '' IN (...)`) so it cannot be an index
  condition: a sargable guard let the planner walk the status index instead when the
  active partition had been analysed while no job was `PENDING` (the statistics said
  `PENDING` was absent, so it estimated one row and read every `PENDING` job: mark-`QUEUED`
  took 6.1 s at 200,000 `PENDING`, found by Go's plan tests). Statements that SELECT BY
  status (the claim, the stale sweep, the reaper, hold-back) keep the plain sargable form.
  The callback's transitions run on the dispatch pool WITHOUT the planner settings, so they
  are plan-tested as generic plans on a pool without them.
- **Hold-back reads the job table only.** `FAILED`/`ERROR` holders by `status = ANY($statuses)
  AND message_group = ANY($groups)`; `PENDING`-with-a-future-`scheduled_for` holders as one
  ordered index probe per candidate group on the plain index (`status = 'PENDING' AND
  message_group = g AND scheduled_for > NOW() AND (sequence, created_at, id) < the group's
  last candidate ORDER BY ... LIMIT 1`) — bounded by the position of the group's last
  candidate, because only a holder before a candidate matters and an unbounded probe walks
  every due row of a deep group. The delivery-time `groupHeldBefore` is the same two reads.
  A group found held is remembered for 5 seconds (an in-memory map capped at 10,000 groups,
  the oldest dropped; `HeldGroups`) and passed to the claim as `$held`, so a batch-full of
  held rows at the head of the order does not starve everything behind it
  (`fc_scheduler_held_groups`).
- **Planner settings on the scheduler's pool only** (`Pools.SCHEDULER_SERVER_SETTINGS`):
  `plan_cache_mode = force_custom_plan` (pgjdbc moves to a server-prepared statement after
  `prepareThreshold` executions, which is where a cached generic plan comes from; the
  threshold is unchanged) and `enable_sort = off`. Carried as pgjdbc's `options` connection
  property (libpq startup `-c name=value`), not Hikari's `connectionInitSql`: part of
  connection startup, no extra round trip, the same mechanism as Go (pgx runtime params)
  and Rust (`PgConnectOptions::options`). The api, bff, dispatch and background pools do
  not get them (`PoolsTest`).
- **Stale-`QUEUED` recovery restored, at 15 minutes** (owner ruling 2026-10-04, reversing
  2026-09-22): the leader returns jobs still `QUEUED` 15 minutes after their last update to
  `PENDING` through the lifecycle's `enterPending` (every 60 s,
  `fc_scheduler_stale_queued_recovered_total`, WARN when > 0). A message the broker lost
  or expired after `QUEUED` would otherwise leave the job `QUEUED` for ever; the duplicate
  for a message the router merely holds is dropped by the router (`ExternalRequeue`) or
  skipped by the delivery callback.
- **Stale-`PROCESSING` recovery, at 75 minutes** (owner ruling 2026-11-22, Go `2a8cd71e`
  `RecoverStaleProcessing`): on the same tick, after the `QUEUED` sweep, the leader returns
  jobs still `PROCESSING` 75 minutes after their last update to `PENDING` with `last_error`
  = `stale recovery: PROCESSING with no outcome recorded; returned to PENDING`
  (`fc_scheduler_stale_processing_recovered_total`, WARN when > 0; Go counts both in
  `fc_scheduler_stale_jobs_recovered_total{status}`). For a job no copy of its message will
  ever come back for; a dead attempt whose message does come back is taken over by the
  delivery callback after the claim's lease (`dispatchjob.md` §2.4).
- **Backlog gauge** (leader, every 30 s): `fc_dispatch_queue_backlog_jobs` =
  `SELECT count(*) FROM (SELECT 1 FROM msg_dispatch_jobs WHERE status = 'PENDING' LIMIT
  100001) s` (an index range of at most 100,001 entries, so the gauge saturates at
  "100,000+" instead of scanning a huge backlog) and `fc_dispatch_queue_oldest_waiting_seconds`
  = the `created_at` age of the first due job in claim order. JFR: `QueueSweep` (one per
  stale-`QUEUED` sweep).
- **Tests.** `DispatchJobPlanTest`: the claim, mark-`QUEUED`, hold-back, the sweeps, the
  backlog sample and the callback's transitions, at about 5,000 and 200,000 `PENDING` jobs
  in a mostly-`COMPLETED` job table over four partitions, in eight statistics states
  (freshly analysed; never analysed; the ACTIVE partition analysed while it held no
  pending job, then a burst; the empty forward partitions VACUUMed and ANALYZEd; all pending
  rows tied on `created_at` and `sequence`; a plan cached on one connection while there were
  no pending jobs, then the burst; an in-flight array of 1,000 and of 5,000 ids that are the
  first rows of the walk). Asserted: SHAPE — the claim has no Sort and no Seq Scan and uses
  the plain index; mark-`QUEUED` and every by-key transition read by primary key and never
  seq-scan a populated partition or walk the status index (a sargable guard fails it); the
  negative control repeats the cached-plan, burst and VACUUMed-partition cases without the
  settings. `SchedulerConcurrencyTest`: 10 lanes marking batches while the poller claims 500
  at a time and two callback-like workers move jobs `PENDING` -> `PROCESSING` -> `COMPLETED`
  on a second pool without the settings, on a real database with a burst of 200,000 in the
  active-partition-analysed-while-empty state: no statement over 250 ms on either pool,
  throughput floor, nothing lost, nothing published twice or out of order.
  `DispatchLanesStressTest` (200 iterations by default) and `DispatchJobLifecycleRandomTest`
  (60) run hundreds of iterations in the normal build; the test data source is pooled.

**Java since 2026-10-04: a decoupled poller and dispatcher lanes (owner
decision).** (The claim statement and the in-flight exclusion are those of this section again — see the 2026-10-05 section above.) The poller never waits for a publish, and nothing holds a
transaction or a row lock across one.

```
poller (leader only) --claim--> lanes[hash(group) % N] --SendMessageBatch--> broker
   ^  permits (BufferCapacity)        |  bulk UPDATE status='QUEUED' ... AND status='PENDING'
   +----------- released -------------+
```

*Poller* (`PendingJobPoller`, one daemon thread): not the leader -> wait the
poll interval. Acquire one permit (blocking — the poller blocks only when the
buffer is full), then up to `BatchSize` in all without blocking; `wanted` =
permits held. `gen = ++claimGeneration`, THEN snapshot the in-flight id set,
THEN claim: the same `SELECT` (same `WHERE`, same `ORDER BY`) with `LIMIT
wanted` and `AND id <> ALL($inflight)`, **no `FOR UPDATE SKIP LOCKED`, no
transaction** (one statement, status literals in the text, on a pooled
connection). Apply the `BLOCK_ON_ERROR` hold-back (one `heldBeforeIds` query,
unchanged); the Java paused-subscription re-check is gone (the claim's SQL
filter made it dead — it could never fire). Add the submitted ids to the
in-flight set, stamp them with `gen`, send each to its lane (grouped:
`hash(message_group) % N`; ungrouped: round-robin), release the unused
permits. Sleep the poll interval only when the claim came back short, nothing
was submitted (all held), the claim errored, or a lane reported a failure since
the previous claim; otherwise claim again at once.

*Lanes* (`DispatchLanes`, N virtual threads, each with its own channel): take
one job, drain up to `LaneBatch` more; drop jobs of a poisoned group; publish
the rest through the existing publisher (`SqsDispatchPublisher` /
`PostgresQueuePublisher`, unchanged: chunks of 10, one job per group per chunk,
failed group skips its later jobs); one bulk `UPDATE ... SET status='QUEUED'
WHERE id = ANY($1) AND status = 'PENDING' AND updated_at = <the claim's>`
for the published ids, joined to the claimed `(id, updated_at)` pairs
(optimistic on the row version the claim read: the router can deliver and the
callback can move the job on — and even reschedule it back to `PENDING` — before
the update runs, and a job whose message is gone must never be marked `QUEUED`:
nothing recovers `QUEUED`. Every callback transition writes `updated_at`;
`settleAcked` does not, but only follows one that did); poison the groups of unpublished jobs;
then remove the batch from the in-flight set, record the poison, release the
permits, in that order.

*Ordering under failure.* A group lives in one lane and a lane publishes in
claim order. When job `j` of group `g` is not published, later jobs of `g`
already claimed must not be published ahead of it. Each lane keeps
`poison[g] = generation`: after removing the batch from the in-flight set it
reads the current `claimGeneration` `P` and sets `poison[g] = P`; a job of `g`
with `gen <= poison[g]` is dropped on arrival (in-flight id removed, permit
released, not published); a claim with `gen > P` incremented the counter after
`P` was read, so its snapshot is after `j` left the set, so it returns `j`
again in order — its jobs pass and the first clears the entry. Ungrouped jobs
are never poisoned; entries unseen for 10 minutes are evicted. **Extension
to the rule as first specified — the claim must not skip a doomed job:** a job
of `g` waiting in a lane when `g` is poisoned is *doomed* (its generation is
`<=` the poison; a lane will drop it), yet it is in the in-flight set, so a
claim taken right after the failure excludes it and returns the jobs behind it
(newer than the poison), which would be published ahead of it. The poller
therefore checks each claim against the in-flight snapshot taken for that claim
(in-flight entries carry `(group, generation)`; the poison map is shared state
under one lock): if the snapshot held a doomed job of `g`, the claim's jobs of
`g` are not submitted — they stay `PENDING` and are claimed again once the
doomed job has gone (`fc_scheduler_jobs_skipped_doomed_total`; no poll-interval
sleep for it). **A drop does not renew the poison:** making a drop re-poison the
group also closes the hole but livelocks whenever the poller claims faster than
a lane drains (every claim made while a batch is dropped is older than the
renewed poison and is dropped in turn). Whether "generation before snapshot"
and "poison read after removal" are still needed given the poller-side check is
unproven; both are kept.

*Accepted:* a double publish. A job published and then left `PENDING` by a
failed status update is claimed and published again; the router drops a second
broker copy of a message it already owns (`InFlightTracker`
`ExternalRequeue`) and `/process` owns a delivery only by winning the
status-guarded `claimForDelivery` — which also accepts a `PENDING` row, so a
copy that arrives before the lane's update wins, after which the lane's update
matches no row of the version it claimed and changes nothing (counted in
`fc_scheduler_mark_queued_not_updated_total`). *Shutdown:* the poller stops
claiming; each lane finishes the batch it is sending and its update, then
exits; whatever is still buffered stays `PENDING` and is claimed again. A crash
leaves nothing to recover: unpublished jobs are still `PENDING` (2026-10-05 section above).

Sizes (`SchedulerConfig`): `BufferCapacity` 1000, `Dispatchers` 10,
`BatchSize` 500, `LaneBatch` 100, `PollInterval` 1s; the first three are
overridable by `FC_SCHEDULER_BUFFER_CAPACITY`, `FC_SCHEDULER_DISPATCHERS`,
`FC_SCHEDULER_BATCH_SIZE` (§11). Metrics (`fc_scheduler_*`): jobs
claimed/submitted/published/unpublished/skipped-held/dropped-poisoned, QUEUED
updates that matched no `PENDING` row, buffer in use, in-flight set size, claim
time, per-lane publish time. JFR: `ClaimedBatch` (one per claim) and
`LanePublish` (one per lane batch).

Pinned by `DispatchLanesTest` (order across claims and lanes; failure midway;
the generation rule driven deterministically, including both race windows —
generation taken after the snapshot, poison read before the ids leave the
in-flight set — through test hooks; a drop does not renew the poison; a claim
that saw a doomed in-flight job submits nothing behind it; permits/in-flight
on every path; eviction; shutdown), `DispatchLanesStressTest` (adversarial, multi-threaded: 3,000 jobs, 30 groups,
buffer 24, random publish and status-update failures, first-delivery order
per group; `-Dstress.iterations=N`),
`PendingJobPollerConcurrencyTest` (back-pressure; no duplicate submission; the
snapshot-before-failure race through the real poller), `PendingJobPollerTest`
(`aDeliveryThatBeatsTheQueuedUpdateIsNotRegressedToQueued`),
`PendingJobPollerBacklogTest` (back-off rules), `DispatchSchedulerTest`
(no hot loop, shutdown), `DispatchJobRepositoryTest` (claim exclusion,
guarded update).

### The claim-time `GroupHolding` hold-back — `filterByDispatchMode`

`poller.go:415-426`, keyed by the shared `GroupHoldingStatusSQL`
predicate (§9). Only `BLOCK_ON_ERROR` jobs are ever held back:

```go
func filterByDispatchMode(claims []dispatchClaim, holders map[string]jobKey) []dispatchClaim {
    kept := make([]dispatchClaim, 0, len(claims))
    for _, c := range claims {
        if common.ParseDispatchMode(c.mode) == common.DispatchBlockOnError {
            if holder, ok := holders[messageGroupKey(c.group)]; ok && holder.before(c.key()) {
                continue
            }
        }
        kept = append(kept, c)
    }
    return kept
}
```

- **`IMMEDIATE` and `NEXT_ON_ERROR` are never held** — neither mode
  promises to stop for a failed/backed-off sibling (`poller.go:413-414`).
- **The comparison is positional**, via `jobKey.before`
  (`poller.go:341-350`), over the *same* `(sequence, created_at, id)`
  triple the claim query orders by — **not set membership**. Set
  membership would include the holder itself the instant its own
  backoff expired, and the group would never move again
  (`poller.go:409-411`).
- `holders` is populated by `blockedGroups` (`poller.go:434-464`): one
  `DISTINCT ON (message_group) ... WHERE message_group = ANY($1) AND (`
  + `GroupHoldingStatusSQL` + `) ORDER BY message_group, sequence,
  created_at, id` query per poll — the **earliest** holder per group,
  because "anything behind it is held by it too" (`poller.go:439-440`).
  `= ANY($1)` **never matches `NULL`**, so a failed *ungrouped* job never
  blocks other ungrouped jobs — only a row whose `message_group` is the
  literal string `'default'` blocks the ungrouped bucket
  (`poller.go:428-433`).

### Timing / sizing constants

| Constant | Value | File:line | Load-bearing or accident? |
|---|---|---|---|
| `Config.PollInterval` | 1s | `scheduler.go:62` | Load-bearing — sets claim latency; "fast, conventional... over the slower legacy values" (`scheduler.go:56-59`) |
| `Config.BatchSize` | 100 (Go); **500 (Java since 2026-10-04: max rows per claim; `FC_SCHEDULER_BATCH_SIZE`)** | `scheduler.go:63` | Load-bearing — bounds the rows one claim returns; SQS chunks to 10/`SendMessageBatch` regardless (`dispatcher.go:14-16`). Java adds `BufferCapacity` 1000 (`FC_SCHEDULER_BUFFER_CAPACITY`), `Dispatchers` 10 (`FC_SCHEDULER_DISPATCHERS`), `LaneBatch` 100 — see the 2026-10-04 section above |
| `Config.PausedCacheTTL` | 60s | `scheduler.go:64` | Load-bearing but soft — bounds staleness of the paused-connection *and* pool-code caches (shared TTL, `poller.go:113-114`); a stale read costs at most one TTL of misrouting |
| `Config.StaleAfter` | ~~5 minutes~~ ~~removed~~ **15 minutes for `QUEUED`** | `scheduler.go:65` | **Owner ruling 2026-09-22** removed the sweep ("a broker-held job is the broker's"; it re-published every message the router deferred for a full pool, every 5 minutes); **owner ruling 2026-10-04 restores it at 15 minutes in all three implementations** — a message the broker lost leaves the job `QUEUED` for ever otherwise, and the duplicate is ACK-dropped by the router or skipped by the callback. Java: leader-only `QueueMaintenance` loop through the lifecycle's `enterPending`. **`PROCESSING`: 75 minutes** (Go `StaleProcessingAfter`, `2a8cd71e`; owner ruling 2026-11-22), the same loop, `STALE_PROCESSING` |
| `Config.StaleScanInterval` | 60s | `scheduler.go:66` | Java: `QueueMaintenance` sweep interval (stale `QUEUED`, then stale `PROCESSING`); the backlog gauge samples every 30 s |
| `DefaultReaperInterval` | 2 minutes | `reaper.go:38` | Load-bearing but deliberately loose — "a backstop for a rare failure... not a hot path"; chosen as double the purger's 1-minute cadence since this sweep self-joins across partitions (`reaper.go:32-38`) |
| `DefaultProcessingLiveAfter` | ~~45~~ **15 minutes** | `reaper.go:62` | **Owner ruling 2026-09-22**: the old system's value; the reaper's redrive of the `PROCESSING` siblings it sweeps (stale `QUEUED` is the scheduler's, 15 min; every other stale `PROCESSING` job is the scheduler's too, 75 min, since the owner's ruling of 2026-11-22). Was sized above the mediator's 15-min-per-attempt × 3; the owner accepts redriving a second attempt still hanging (a duplicate to a target already broken) |
| Retry backoff ladder (processing endpoint) | 5s, 15s, 30s, 60s, 120s (attempt 1‑5, clamped) | `processing.go:66-72,284-293` | Load-bearing — the platform's own retry curve for a genuinely-failed delivery, independent of the router-spec's own retry-policy table (§9's endpoint answers the router `ack:true` regardless, so router-spec §4.3's curve never applies to a dispatch job) |
| `defaultTimeout` (no `timeout_seconds` on job) | 30s | `processing.go:61` | Load-bearing default |
| Outer HTTP client ceiling | 2 minutes | `processing.go:99-104` | Load-bearing — bounds a single delivery attempt regardless of the job's own `timeout_seconds` |
| `maxResponseBody` | 64 KiB | `processing.go:58` | Load-bearing — caps how much of a subscriber response is recorded |
| Deferral default delay (`ack:false`, no `delaySeconds`) | 30s | `processing.go:463` | Load-bearing default, matches router-spec §4.3's own 429/deferral floor family loosely (not identical curve — see §5 below) |
| 429 default `Retry-After` | 30s | `processing.go:476` | Load-bearing default when the header is absent/unparseable |
| `maxJobsPerRequest` (settled) | 10,000 | `settled/settled.go:39` | Stated as "a generous ceiling against a pathological request, not a real-traffic limit" — accident-adjacent (arbitrary round number) but harmless |
| `maxBodyBytes` (settled) | 1 MiB | `settled/settled.go:42` | Load-bearing request-size cap |
| `settledChunkSize` (router side) | 1,000 | `router/settled.go:104` | Load-bearing — chosen so 1,000 × (~13-char TSID + 64-hex HMAC) stays comfortably inside both the endpoint's 1 MiB body cap and its 10,000-item cap, which a full 10,000-item request would otherwise blow through (`router/settled.go:94-104`) |
| `defaultSettledTimeout` | 5s | `router/settled.go:108` | Load-bearing — bounds one settled-report chunk call; independent of delivery pipeline timeouts per router-spec §5.4 |
| `dispatcher` publish chunk | 10/`SendMessageBatch` | `dispatcher.go:14` | SQS API limit, not a platform choice — accident of the backend, not tunable |

**Note on `DefaultConfig`'s doc comment.** `scheduler.go:56-59` claims
*"poll 1s / batch 100 / in-flight 1000 / stale 5m... All are
env-overridable."* No `in-flight` field exists on `Config`
(`scheduler.go:27-54`), and grepping `internal/server/subsystems.go`
shows only `ProcessingEndpoint` is ever overridden from `EnvCfg`
(`subsystems.go:78`) — `PollInterval`/`BatchSize`/`PausedCacheTTL`/
`StaleAfter`/`StaleScanInterval` are **not** wired to any env var today.
*Load-bearing or accident?* — flagged for the owner in §14; either the
comment is stale (an `in-flight` knob that no longer exists, and
env-overridability that was never built) or the env wiring is a real gap.

---

## 4. Dispatch-job state machine

Statuses: `common.DispatchStatus` (`internal/common/dispatch_status.go:5-15`)
— `PENDING`, `QUEUED`, `PROCESSING`, `COMPLETED`, `FAILED`, `CANCELLED`,
`EXPIRED`, plus the **legacy** value `ERROR` (accepted only by the parser,
never written by current code — `dispatch_status.go:49`, "an accepted
legacy alias of FAILED... real values `msg_dispatch_jobs.status` has
held"). `IsTerminal()` = `COMPLETED, FAILED, CANCELLED, EXPIRED`
(`dispatch_status.go:18-24`); `IsSuccessful()` = `COMPLETED` only
(`dispatch_status.go:27`). No code path in this seam writes `EXPIRED` —
it exists in the enum and is treated as terminal, but its writer is
outside this seam's files.

| From | To | Trigger | Who | Evidence | Notes |
|---|---|---|---|---|---|
| `PENDING` | `QUEUED` | claimed by the poller | scheduler (`pollOnce`) | `poller.go:283-289` | Reverted to `PENDING` on publish failure (`dispatcher.go:68-72`) or staleness (`stale_recovery.go:58-65`) |
| `QUEUED` | `PENDING` | publish failed | scheduler (`SubmitBatch`) | `dispatcher.go:54-73` | Guarded `WHERE status='QUEUED'` — leaves alone a row the processing endpoint already advanced |
| `QUEUED` | `PENDING` | stuck >`StaleAfter` | `StaleQueuedJobPoller` | `stale_recovery.go:56-66` | Recovers a crash between mark-QUEUED and successful publish, or a broker drop |
| `QUEUED` | `PENDING` | `GroupHeldBefore` re-check fails at delivery | processing endpoint | `processing.go:196-217` | No retry-budget spend (§5) |
| `QUEUED` | `PENDING` | router ACKed as untried `BLOCK_ON_ERROR` sibling | settled hook / reaper | `settled.go:508-520`; `reaper.go:69-88` | See §6, §7 |
| `QUEUED` | `PROCESSING` | first delivery attempt begins | processing endpoint | `processing.go:219`, `repository.go:377-382` | Stamps `last_attempt_at` |
| `PROCESSING` | `COMPLETED` | delivery succeeded | processing endpoint | `processing.go:251-256`, `repository.go:386-391` | Stamps `completed_at`, `duration_millis` |
| `PROCESSING` | `PENDING` | cooperative deferral (`ack:false` or 429) | processing endpoint | `processing.go:258-264`, `repository.go:412-423` (`Reschedule`) | **No** `attempt_count` bump — back-pressure, not a failure |
| `PROCESSING` | `PENDING` | retryable failure, budget remains | processing endpoint | `processing.go:274-280`, `repository.go:403-410` (`ScheduleRetry`) | **Does** bump `attempt_count`; `scheduled_for = now + backoffFor(attemptNumber)` |
| `PROCESSING` | `FAILED` | retries exhausted (`attemptNumber >= job.MaxRetries`) | processing endpoint | `processing.go:266-272`, `repository.go:393-401` (`MarkFailed`) | Terminal for the router-spec's REJECTED review flow (§3.2) — this is the platform-side equivalent |
| `PROCESSING` | `PENDING` | `QUEUED`/`PROCESSING` sibling stranded behind a `FAILED`/`ERROR` `BLOCK_ON_ERROR` head, PROCESSING row stale >45m | reaper | `reaper.go:69-88` | Backstop only — see §7 |
| `FAILED` | `CANCELLED` | operator override, ignore | `CancelDispatchJob` | `operations/cancel.go:16-25`, `entity.go:239-244` | Only valid from `FAILED` (409 otherwise) |
| `FAILED` | `COMPLETED` | operator override, mark handled out-of-band | `CompleteDispatchJob` | `operations/complete.go:15-24`, `entity.go:246-254` | Only valid from `FAILED` (409 otherwise) |
| any status | `PENDING` | operator resend/requeue, **no precondition** | `ResendDispatchJobs` | `operations/resend.go:39-73`, `entity.go:256-272` (`ResetToPending`) | Total — DJ-2 (open, §14): should this be restricted to terminal/`PENDING`? |

`ResetToPending` (`entity.go:256-272`) is the one shared mutator behind
Resend, the settled hook, and the reaper — all three "reason" strings
land in `last_error` so an operator can tell which mechanism reset a row
(`reapReason`, `reaper.go:67`; `defaultReason`, `settled.go:45`; nil for
the operator Resend path, mirroring the pre-envelope behaviour).

---

## 5. The processing endpoint — `POST /api/dispatch/process` **[C]** (internal wire; not registered in either OpenAPI lockfile — see §10)

`internal/platform/dispatchjob/processing/processing.go`. Mounted
**outside** the platform's bearer-JWT middleware — it self-verifies the
scheduler's HMAC token instead (`wire_public.go:113-133`).

### Request / response shapes

| | Shape | Evidence |
|---|---|---|
| Request | `{"messageId": "<dispatch-job id>"}` | `processing.go:126-128` |
| Response | `{"ack": bool, "message"?: string}` | `processing.go:134-137` |
| Auth | `Authorization: Bearer <HMAC-SHA256(jobID)>` verified via `DispatchAuthService.Verify` (constant-time compare) | `processing.go:158-165`, `auth.go:27-31` |

**Java today (2026-11-21).** The endpoint answers `ack:true` except where the platform
itself could not act on the job: bad or missing auth, a database error, a payload store
that cannot be read, a delivery still in progress elsewhere, and an outcome that could not
be written. The table below is Java's (`ProcessingApi`'s class Javadoc holds the same
table); the Go evidence is the code this section was first read from, before the payload
table and the stale-claim takeover (`docs/spec/dispatchjob.md` §2.3 and §2.4 describe
both):

| Condition | HTTP status | `ack` | Evidence |
|---|---|---|---|
| request body over 4 KiB | 400 | `true` | Go's own guard, `ProcessingApi.MAX_REQUEST_BODY_BYTES` |
| malformed/empty `messageId` | 400 | `true` | `processing.go:149-152` |
| bad/missing bearer token | 401 | `false` | `processing.go:158-165` — **the one deliberate NACK path**, so a forged callback cannot trigger a delivery |
| DB error loading the job | 503 | `false`, `"load failed"` | `processing.go:167-173`: NACK so the queue redelivers (503 since Go `2a8cd71e`; Java since the owner's ruling of 2026-11-22, `dispatchjob.md` §2.4) |
| job row gone (deleted) | 200 | `true` | `processing.go:174-178` |
| job already terminal (`IsTerminal()`) | 200 | `true`, no delivery attempted | `processing.go:179-184` |
| `GroupHeldBefore` DB error | 503 | `false`, `"blocked check failed"` | `processing.go:196-203` |
| group held (see below) | 200 | `true`, `"message":"group blocked"` | `processing.go:204-217` |
| `Reschedule` (revert-to-PENDING) fails while held | 503 | `false`, `"revert failed"` | `processing.go:205-211` — **NACK, not ack**, or the job would sit `QUEUED` with no queue message until stale recovery |
| payload store unavailable / not configured (an offloaded payload, read before the claim) | 503 | `false`, `"payload store unavailable"` / `"payload store not configured"`; no attempt, job not moved | `dispatchjob.md` §2.3 |
| payload missing | 200 | `true`, `"payload missing"`; job `FAILED` (`PAYLOAD_MISSING`), no attempt, nothing sent | `dispatchjob.md` §2.3 |
| failing the job with a missing payload fails | 503 | `false`, `"status update failed"` | `dispatchjob.md` §2.3 |
| claim DB error | 503 | `false`, `"claim failed"` | `ProcessingApi.deliver`, see caveat below |
| claim lost; the job reloaded is gone | 200 | `true`, `"job not found"` | `dispatchjob.md` §2.4 |
| claim lost; the job is not `PROCESSING` (finished, or `PENDING` waiting for a retry the poller owns) | 200 | `true`, `"already claimed"`, no delivery | `ProcessingApi.lostClaim`, see caveat below |
| claim lost; `PROCESSING` inside its lease | 200 | `false`, `"delivery in progress"`, `delaySeconds` = the rest of the lease (at least 1); no delivery | `dispatchjob.md` §2.4 |
| claim lost; `PROCESSING` past its lease, and another copy took it over first | 200 | `false`, `"delivery in progress"`, `delaySeconds` 1; no delivery | `dispatchjob.md` §2.4 |
| claim lost; `PROCESSING` past its lease, taken over | as a delivery, below, after the payload is resolved again | | `dispatchjob.md` §2.4 |
| after a takeover: payload store unavailable / not configured | 503 | `false`; the job stays `PROCESSING` and the claim just taken over lapses | `dispatchjob.md` §2.3 |
| reload or takeover DB error after a lost claim | 503 | `false`, `"load failed"` / `"claim failed"` | `dispatchjob.md` §2.4 |
| any delivery attempt (delivered/deferred/failed) whose outcome was written | 200 | `true` | `processing.go:240` |
| any delivery attempt whose outcome could not be written | 503 | `false`, `"status update failed"`; the job stays `PROCESSING`, a copy takes the claim over once the lease has run out | `dispatchjob.md` §2.4 |
| any exception (or error) the handler did not catch | 503 | `false`, `"internal error"` | Go `serve`'s deferred `recover`; `ProcessingApi.serve`'s guard |

No path answers 500 (owner ruling 2026-11-22): the router takes a 500 as the target's
permanent answer (R-57) and acks the message away; a 503 returns it to the broker.

**Router-spec §9's two invariants**, checked against this code:

- *"A job MUST NOT be left in an in-progress state with no queue message
  behind it."* Held — every path that can strand a job (the blocked-group
  revert) NACKs on failure rather than ACKing (`processing.go:205-211`).
  **Caveat**: this held in Go only by accident of scope, and Java
  (`ProcessingApi.deliver`, fixed 2026-09-08) no longer matches it exactly.
  Go's `MarkInProgress` (`processing.go:219-221`) is an unconditional
  `UPDATE` with no status guard, logged-but-swallowed on error, and
  `RecordAttempt` (`processing.go:234-236`) is swallowed the same way — a
  `MarkInProgress` failure does not abort the request; the handler proceeds
  to `deliver()` and always ACKs afterward regardless. Two overlapping
  deliveries of the same job (a redelivered queue message racing the
  original, or two scheduler instances) both pass Go's unlocked
  `IsTerminal()` read and both flip the row, so the subscriber's webhook can
  be called twice for one job. Java replaces the unconditional flip with
  `DispatchJobRepository.claimForDelivery`: a single conditional `UPDATE`
  guarded on `status IN ('PENDING','QUEUED')`, whose row count is the
  claim's answer. A concurrent delivery that finds the row already
  `PROCESSING` (or terminal) updates no row and does not call
  `deliver()`/the subscriber: it ACKs with `"already claimed"` when the job
  is no longer `PROCESSING`, asks the router to come back
  (`ack:false`, `delaySeconds`) while the claim is inside its lease, and
  takes the claim over and delivers once the lease has run out (the
  stale-claim takeover, `docs/spec/dispatchjob.md` §2.4). No retry budget
  is spent, and there is no duplicate call while an attempt may be live. A DB error during the claim NACKs
  (`ack:false`) instead of proceeding, because a failed claim leaves
  ownership unknown and delivering anyway is exactly the duplicate the
  guard exists to prevent — no longer best-effort.
- *"A hold-back MUST cost no retry budget."* Held: the blocked-group
  branch calls `Reschedule` (`repository.go:412-423`), which sets
  `status='PENDING', scheduled_for=$2` **without** touching
  `attempt_count` — confirmed by
  `TestProcess_HeldByABackedOffSiblingInFront` and
  `TestProcess_BlockedGroupAcksAndRevertsToPending` (§13), both of which
  assert `attempts == 0` after a hold-back.

### The delivery-time `GroupHeldBefore` gate

`processing.go:186-217`, guarded by `Repository.GroupHeldBefore`
(`repository.go:425-446`) — runs **only** for `BLOCK_ON_ERROR` jobs with
a non-empty `message_group` (`processing.go:196`); `IMMEDIATE` and
`NEXT_ON_ERROR` skip the query entirely, matching the poller's own
`filterByDispatchMode` filter. This exists because *"messages already on
the queue when the sibling ahead of them stalled would otherwise arrive
and deliver past it"* (`processing.go:190-192`; router-spec §3.4). On a
hit: `Reschedule(jobID, createdAt, time.Now())` — status back to
`PENDING`, `scheduled_for = NOW()` (i.e. immediately re-eligible once the
group unblocks) — and the router is told `ack:true` so the queue message
is dropped (`processing.go:204-216`).

### Attempt recording

One `msg_dispatch_job_attempts` row per delivery attempt
(`repository.go:522-555`, `RecordAttempt`), keyed by an untyped TSID.
`Attempt.Success` derives the stored `status` column (`SUCCESS`/`FAILURE`)
(`repository.go:527-530`). `CompleteFailure`'s `errType` parameter is
**only** persisted when non-empty (`entity.go:162-173`) — the two
cooperative-deferral paths (`ack:false`, HTTP 429) call it with the zero
value on purpose, because a deferral is not an error; a fixed bug
(pinned by `TestCompleteFailure_EmptyErrorTypeLeavesItNil`, §13) used to
persist the empty string instead of `NULL`, which migration 052's CHECK
constraint on `error_type` now rejects outright.

### Delivery request construction

- Method `POST`, `Content-Type: application/json`; extra headers
  `X-Dispatch-Job-Id`, `X-Event-Type` (`processing.go:330-332`).
- Body: `buildPayload` (`processing.go:405-448`) — raw `payload` bytes
  when `data_only`, else a CloudEvents-ish envelope
  `{id, type, attemptNumber, source?, subject?, correlationId?,
  messageGroup?, clientId?, clientCode?, data?}`. A non-JSON `payload`
  string passes through as the literal string value of `data` rather
  than being dropped (`processing.go:433-441`).
- **`clientCode`** (`docs/spec/webhook-client-code.md`, owner ruling
  2026-09-18): the resolved client's `identifier` slug, alongside the
  existing `clientId` — omitted (key absent, not `null`) when the job
  has no `clientId` or the client cannot be resolved. Resolution is
  cached in memory (a hit for the process's life; a miss is never
  cached, so a client created after an earlier miss resolves on the
  next delivery) rather than paid as a database round trip per job.
- **`X-FlowCatalyst-Client: {clientId}:{clientCode}`** header — sent
  whenever the client resolves, **including `data_only` deliveries**
  (the one case the envelope body cannot cover). Never a half pair: a
  platform-scoped job or an unresolved client omits the header
  entirely, never sends the code alone or an empty half.
- Credentials (`DeliveryCredsResolver`, optional): `Authorization: Bearer
  <SA bearer>` and `X-FlowCatalyst-Signature`/`X-FlowCatalyst-Timestamp`
  (HMAC-SHA256 over `timestamp + body`, millisecond ISO8601 UTC,
  identical byte format to the router's own outbound signing per
  router-spec §4.1) when the resolved credentials carry a signing secret
  (`processing.go:333-353`). Resolver failure or empty creds degrades to
  bare delivery with a warning, not a hard failure (`processing.go:334-337`).
  **The signature covers the body only** — adding `X-FlowCatalyst-Client`
  does not change what a subscriber verifies.
- **No redirects followed**: `CheckRedirect` returns
  `http.ErrUseLastResponse` (`processing.go:101-103`) — matches
  router-spec §4.4's "3xx (any; redirects are never followed)."
- Per-attempt timeout: `job.TimeoutSeconds` if set, else 30s
  (`processing.go:318-321`), bounded by the outer 2-minute client
  ceiling.

### Response classification — **diverges from router-spec §4.2/§4.4**

This is the seam's most important divergence to note: the processing
endpoint's own delivery classification (`processing.go:365-400`) is
**simpler** than the router's outcome table and does **not** implement
the R-57 502/503/504-vs-other-5xx split, nor separate `ErrorConfig` /
`ErrorProcess` / `ErrorConnection` / `RateLimited` / `CircuitOpen` —
because the platform, not the router, owns retry/backoff/terminal-failure
decisions for a dispatch job (per router-spec §3.4). What it does:

| Real subscriber response | Classified as | Then | Evidence |
|---|---|---|---|
| 2xx, body `{"ack":false[,"delaySeconds":N]}` | deferral | `Reschedule` to `now + N` (default 30s), **no budget spent** | `processing.go:366-379`, `parseDeferral` `processing.go:452-468` |
| 2xx, no such body | success | `MarkCompleted` | `processing.go:380` |
| 429 | deferral | `Reschedule` to `now + Retry-After` (parsed as integer seconds, default 30s) | `processing.go:382-390`, `retryAfterOrDefault` `processing.go:470-477` |
| 3xx / 4xx / 5xx (anything else) | failure, `ErrorHTTPError` | `ScheduleRetry` (budget spent) unless `attemptNumber >= MaxRetries`, then `MarkFailed` | `processing.go:392-399`, `advance` `processing.go:266-280` |
| transport error, timeout classified | failure, `ErrorTimeout`/`ErrorConnection` | same retry/exhaust logic | `processing.go:355-358`, `classifyTransportErr` `processing.go:479-487` |

Notably: **every non-2xx, non-429 status — including every 5xx —
consumes retry budget identically** and is retried on the same fixed
backoff ladder (§3's timing table) until `MaxRetries` is hit, at which
point it becomes `FAILED` (the platform-side equivalent of router-spec
§3.2's "terminal failure, handed to review"). There is **no** platform-side
analogue of router-spec §4.4's "502/503/504 releases the whole group with
no warning vs. other 5xx rejects into review" distinction — a 503 from
the real subscriber and a 500 are both retried, then both fail
identically once the budget is spent. **Flagged as an open question for
the owner in §14**: should the processing endpoint's classification track
router-spec §4.2/§4.4's split (unavailable vs. rejected), given that it
stands in for the router's own mediator for this seam?

---

## 6. The settled endpoint — `POST /api/dispatch/settled` **[C]** (internal wire; not registered in either OpenAPI lockfile — see §10)

`internal/platform/dispatchjob/settled/settled.go`. Router-spec §5.4's
"fast path" half of the A-01 recovery: when a `BLOCK_ON_ERROR` group's
head fails terminally, the router's own `Pool.ackBuffered`
(`flowcatalyst-go/internal/router/pool.go:949-980`, outside this seam's
file list but referenced by `settled.go`'s package doc,
`settled.go:1-20`) ACKs the untried buffered siblings off the broker
immediately, then fire-and-forgets a report here so the platform can mark
those rows recoverable instead of leaving them stranded at
`QUEUED`/`PROCESSING` forever.

### Request / response

| | Shape | Evidence |
|---|---|---|
| Request | `{"reason": string, "jobs": [{"id": string, "token": string}]}` | `settled.go:78-90` |
| Response | `{"settled": int, "ids"?: [string]}` | `settled.go:97-100` |

- `reason` defaults to a fixed string when blank
  (`defaultReason`, `settled.go:45,119-122`).
- Each `(id, token)` pair is verified **independently** with the same
  `Verifier` as the processing endpoint — one bad token in a batch drops
  only that item, never the whole batch (`settled.go:124-139`,
  confirmed by `TestServe_PartialBatch`, §13).
- **Limits**: body ≤ 1 MiB (`maxBodyBytes`, `settled.go:42`), batch ≤
  10,000 jobs (`maxJobsPerRequest`, `settled.go:39`) — a 400 with no body
  detail on either violation (`settled.go:106-117`).
- Empty `jobs` is a legal no-op, `200 {"settled":0}`
  (`settled.go:110-112`).
- All verified ids that fail to verify at all (or empty batch after
  trimming) → `401 {"settled":0}` (`settled.go:140-146`) — distinct from
  the 400 malformed-body case.
- A database error while settling, and any exception the handler did not
  catch, → `503 {"settled":0}`, never 500 (Go `2a8cd71e` for the database
  error; Java's guard for the rest; owner ruling 2026-11-22). The rows are
  untouched; the router's reporter logs any non-200 at WARN and does not
  retry, so the reaper and the stale sweeps remain the backstop.

### Idempotency guard

`Repository.SettleAcked` (`repository.go:508-520`) is a single
`UPDATE ... SET status='PENDING', scheduled_for=NULL, last_error=$reason
WHERE id = ANY($ids) AND status IN ('QUEUED','PROCESSING')`. The `status
IN (...)` guard is the whole idempotency contract: a row a concurrent
path (the reaper, a duplicate hook call, or the job somehow completing)
already advanced past `QUEUED`/`PROCESSING` is left untouched, and the
response's `settled` count / `ids` list reflects only what this call
actually changed (`TestServe_TerminalStatusIgnored`, §13). Note this
guard is **exactly** the same one the reaper's sweep uses
(`dispatchjob.sql:186-187`, both status lists identical) — "the hook and
the reaper share the same guard, so running both back to back must never
double-act on a row" (`reaper.go:15-18`).

### Router-side wire contract (`internal/router/settled.go`)

- Chunked at 1,000 jobs/request (`settledChunkSize`, `settled.go:104`),
  sequential, best-effort — `ReportSettled` joins per-chunk errors but
  keeps trying the rest (`settled.go:153-165`).
- Own dedicated `http.Client` with a 5s default timeout
  (`defaultSettledTimeout`, `settled.go:108`), **independent of the
  delivery pipeline's own timeouts** per router-spec §5.4 — "fire-and-
  forget with its own bounded timeout... never blocking `ackBuffered` or
  holding a pool worker/semaphore slot."
- Wiring is conditional on `RouterPlatformURL` being configured
  (`server/run.go:325-341`); a standalone router with nothing to report
  to is the correct degraded state, backstopped entirely by the reaper
  (§7). Confirmed **wired end-to-end** in current Go
  (`Manager.SetSettledReporter` is called from every pool the manager
  creates — `router/manager.go:793,1198` — despite `settled.go`'s own
  header comment at `router/settled.go:32-41` describing this as
  "Deferred wiring (another lane's files, not this one)," which reads as
  stale relative to the code that now exists).

---

## 7. The reaper — `dispatchjob.RunReaper` / `SweepStrandedGroupSiblings`

`internal/platform/dispatchjob/reaper.go`. The **backstop** half of A-01
— catches what the settled hook misses: a dropped `/api/dispatch/settled`
call, or a router that crashes between ACKing the siblings and reporting
them (`reaper.go:1-22`).

### Predicate

`SweepStrandedGroupSiblings` (`reaper.go:82-88`) drives the SQL query
`DispatchJobSweepStrandedSiblings` (`dispatchjob.sql:164-193`):

```sql
WITH stranded AS (
    SELECT s.id, s.created_at
      FROM msg_dispatch_jobs s
      JOIN msg_dispatch_jobs h
        ON h.message_group = s.message_group
       AND h.status IN ('FAILED', 'ERROR')
       AND (h.sequence, h.created_at, h.id) < (s.sequence, s.created_at, s.id)
     WHERE s.mode = 'BLOCK_ON_ERROR'
       AND s.message_group IS NOT NULL
       AND s.status IN ('QUEUED', 'PROCESSING')
       AND (s.status <> 'PROCESSING' OR s.updated_at < $live_before)
)
UPDATE msg_dispatch_jobs j
   SET status = 'PENDING', scheduled_for = NULL, last_error = $reason, updated_at = NOW()
  FROM stranded st WHERE j.id = st.id AND j.created_at = st.created_at
RETURNING j.id;
```

- Matches **both** terminal-failure statuses (`FAILED` **and** the
  legacy `ERROR`) — exactly `GroupHoldingStatusSQL` (§9) — "the two gates
  must agree on what holds a group" (`reaper.go:22-24`); a sweep that
  recognised only `FAILED` would permanently strand siblings behind a
  legacy `ERROR` head, since that head still blocks at claim time
  (pinned by `TestSweepStrandedGroupSiblings_LegacyErrorHead`, §13).
- `QUEUED` siblings are reset **regardless of age**; `PROCESSING`
  siblings only once `updated_at` is older than the liveness cutoff — a
  fresh `PROCESSING` row is presumed a genuine in-flight delivery
  (pinned by `TestSweepStrandedGroupSiblings_BlockOnError`, §13).
- Positional, matching `(sequence, created_at, id)` — a sibling
  positioned **before** the head is never touched regardless of status
  (same test).
- `NEXT_ON_ERROR` and `IMMEDIATE` jobs are never swept — the join only
  fires for `s.mode = 'BLOCK_ON_ERROR'` (same test, "NEXT_ON_ERROR never
  blocks on a failed sibling").
- Idempotent: a row already reset no longer matches `status IN
  ('QUEUED','PROCESSING')` and is skipped on the next sweep
  (`TestSweepStrandedGroupSiblings_Idempotent`, §13).
- `last_error` records `reapReason` (`reaper.go:67`, contains the literal
  substring `"reaper"`) so an operator can distinguish reaper resets from
  hook resets or human Resend.

### Cadence and leadership

Cadence `DefaultReaperInterval` = 2 minutes (§3 timing table); liveness
cutoff `DefaultProcessingLiveAfter` = 15 minutes (Java; owner ruling 2026-09-22). **Not leader-gated** —
wired unconditionally under `cfg.PlatformEnabled`, alongside the purger,
not the scheduler (`server/run.go:113-131`). The doc comment
(`reaper.go:90-98`) states why: "each sweep is a plain conditional UPDATE
guarded by `status IN (QUEUED, PROCESSING)` with no risk of
double-publishing or duplicate delivery if more than one platform
instance runs it concurrently, so no leadership plumbing is required" —
unlike the scheduler's claim/dispatch loops, which **are** leader-gated
because the per-group FIFO dispatcher is in-process (§12).

---

## 8. Review verbs — Cancel / Complete / Resend **[C]** (routes; internal mechanics for events)

Router-spec §3.2's three review-flow verbs, mapped:

| Router-spec verb | Go operation | Route | Precondition | Error on violation | Evidence |
|---|---|---|---|---|---|
| *ignore* | `CancelDispatchJob` | `POST /api/dispatch-jobs/{id}/cancel` | `status == FAILED` | 409 `NOT_FAILED` | `operations/cancel.go`, `operations/shared.go:60-63`, `api/api.go:361-376` |
| *completed* | `CompleteDispatchJob` | `POST /api/dispatch-jobs/{id}/complete` | `status == FAILED` | 409 `NOT_FAILED` | `operations/complete.go`, `api/api.go:378-390` |
| *resend* | `ResendDispatchJobs` | `POST /api/dispatch-jobs/requeue` | none (total) | — | `operations/resend.go`, `api/api.go:333-359` |

### Cancel / Complete — shared shape (`operations/shared.go:31-67`)

- Command: `{id string}` (`StatusFlipCommand`, aliased `CancelCommand`/
  `CompleteCommand`).
- Validation: `id` non-blank → `VALIDATION IS_REQUIRED`
  (`shared.go:39-44`).
- Authorization: `usecaseop.Public` at the operation layer — the API
  controller enforces the coarse `dispatch-job:view` permission
  (`api/api.go:368,382`; since Go `ad37de21` and Java V38, `dispatch-job:cancel` and
  `dispatch-job:complete`, `docs/spec/dispatchjob.md` §3); `statusFlip` enforces **per-resource** client
  scope post-load via `auth.CheckScopeAccess` (`shared.go:57-59`) — 403
  `SCOPE_FORBIDDEN` for a job outside the caller's tenant, **including**
  a platform-scoped (`clientId == nil`) job for a non-anchor caller
  (`TestCancelDispatchJob_ResourceScope`, §13).
- Not-found: 404 `httperror.NotFound("DispatchJob", id)`
  (`shared.go:54-56`).
- Precondition: only `status == common.DispatchFailed` may flip; every
  other status (including the other terminal ones) is 409 `NOT_FAILED`
  with the current status interpolated into the message
  (`shared.go:60-63`) — deliberately narrower than
  `DispatchStatus.IsTerminal()`, "without this guard an operator could
  'cancel' an already-COMPLETED job" (`shared.go:27-29`).
- On success: `Cancel()`/`Complete()` stamps `completed_at` and flips
  status (`entity.go:239-254`); **flipping the head off `FAILED` is what
  unblocks the rest of its `BLOCK_ON_ERROR` group** — `GroupHoldingStatusSQL`
  stops matching the instant the status changes, and the scheduler's
  next poll re-admits the siblings in claim order (`cancel.go:12-15`,
  `complete.go:13-14`).
- The API handler reloads and returns the updated `DispatchJobResponse`
  (`api/api.go:392-403`) so the SPA can refresh the row without a second
  GET.

### Events emitted (Cancel / Complete)

Both are single-resource operator overrides; each emits exactly one
event via the shared `commonEvent` shape (`operations/events.go:33-55`):

| | `EventType` | `Source` | `Subject` | `MessageGroup` | `data` | Audit `operation` |
|---|---|---|---|---|---|---|
| Cancel | `platform:messaging:dispatch-job:cancelled` | `platform:messaging` | `platform.dispatchjob.{id}` | `platform:dispatchjob:{id}` | `{"dispatchJobId": id}` | `CancelDispatchJob` |
| Complete | `platform:messaging:dispatch-job:completed` | `platform:messaging` | `platform.dispatchjob.{id}` | `platform:dispatchjob:{id}` | `{"dispatchJobId": id}` | `CompleteDispatchJob` |

(`events.go:23-31,57-67` for Cancel/Complete constants and shapes.)

### Resend — bulk, deliberately different security contract

- Command: `{ids: []string}` (`ResendCommand`, `resend.go:16-18`).
  Validation: non-empty → `VALIDATION IDS_REQUIRED`
  (`resend.go:42-47`).
- Authorization: `usecaseop.Public` at the operation layer; the API
  controller gates on the same `dispatch-job:view` permission as list
  (`api/api.go:346-349`; since Go `ad37de21` and Java V38, `dispatch-job:requeue`,
  `docs/spec/dispatchjob.md` §3). **Per-tenant scoping happens inside `Execute`,
  not as a fail-the-batch check**: ids outside the caller's scope, and
  unknown ids, are both **silently dropped** from the batch rather than
  causing a 403/404 for the whole request — "a view grant can't be used
  to requeue another tenant's jobs," preserved unchanged from the
  pre-envelope `Requeue` handler (`resend.go:28-38`, confirmed by
  `TestResendDispatchJobs_ScopeFiltering`, §13).
- No status precondition — **any** status may be reset
  (`ResetToPending`, `entity.go:256-272`; `resend.go:64`) — this is
  ledger open question **DJ-2** (§14).
- On success: one `SaveAll` transaction writes every accessible job's
  reset **plus** one rollup event (`resend.go:49-73`).

### Events emitted (Resend)

| Per-row event | Rollup event |
|---|---|
| *(none — only the rollup is emitted)* | `DispatchJobsResent` |

- `DispatchJobsResentType = "platform:messaging:dispatch-jobs:resent"`,
  `Source = "platform:messaging"` (`events.go:26-27`).
- `Subject()` is the **constant** `"platform.dispatchjobs.resent"`
  (`events.go:82`) — **not** a per-batch id. This is ledger open question
  **DJ-5** (§14), and matters because Java's already-built equivalent
  (§15) does the opposite.
- `MessageGroup()` is the constant `"platform:dispatchjobs:resent"`
  (`events.go:88`).
- `data()` = `{"ids": [...affected job ids...]}` (`events.go:89-93`) —
  **no count field**; the wire response's `requeued` count is derived by
  the API handler from `len(event.IDs)` (`api/api.go:354-358`), not
  carried on the event itself.
- Audit `operation` = `ResendDispatchJobs` (the `usecaseop.Operation.Name`
  string, `resend.go:41`).
- **DJ-6** (ledger, open): an **empty** accessible-ids result (every
  requested id unknown or out-of-scope) still writes the rollup event +
  audit row, since `Execute` always returns a `Plan` even when `saves` is
  empty (`resend.go:72`, `ids` may be `[]`).

---

## 9. `GroupHolding` — the exact predicate

Stated once, shared by both enforcement points (`group_hold.go:1-26`):

```go
const GroupHoldingStatusSQL = `status IN ('FAILED', 'ERROR') ` +
    `OR (status = 'PENDING' AND scheduled_for IS NOT NULL AND scheduled_for > NOW())`
```

- **Holding statuses**: `FAILED` or the legacy `ERROR` (matched
  identically, "so old rows keep blocking as they always did") — OR a
  row `PENDING` with a **future** `scheduled_for` (a job mid-retry-
  backoff). The second disjunct is the one the doc comment calls "easy
  to miss": such a row is excluded from the normal claim query by its
  own future `scheduled_for` and is *not* `FAILED`, so a naive check
  that only looks at terminal statuses misses it — and its successors
  would be delivered while it is still waiting out its own backoff.
- **Deliberately excludes `QUEUED` and `PROCESSING`** — that is the
  ordinary flow, where a group's whole eligible run is claimed in one
  batch and the router's own per-group FIFO sequences it; treating those
  as holding would collapse every ordered group to one job per poll
  cycle.
- **The comparison consuming this predicate is always positional**
  (`(sequence, created_at, id)` — never plain membership): both
  `blockedGroups`/`filterByDispatchMode` (scheduler, `poller.go:415-464`)
  and `GroupHeldBefore` (processing endpoint, `repository.go:425-446`)
  compare "does the earliest holder in this group come *before* me,"
  because "this group contains a held job" would include the held job
  itself the moment its own backoff expired, and the group would never
  move again.
- **Java since 2026-10-05 (dispatch step 4): one table, two reads.** Both kinds of
  holder are rows of `msg_dispatch_jobs`, read through `idx_dispatch_jobs_status_group`: a
  `FAILED`/`ERROR` holder by `status = ANY($statuses) AND message_group = ANY($groups)`; a
  backed-off `PENDING` holder as one ordered probe per group (`status = 'PENDING' AND
  message_group = g AND scheduled_for > NOW()`, bounded by the group's last candidate).
  Both consuming sites (`heldBeforeIds`, `groupHeldBefore`) read both, `UNION ALL`.
- **Both consuming sites must agree** — the scheduler's claim-time filter
  and the processing endpoint's delivery-time gate are two independent
  call sites reading the *same* SQL fragment; a job held at one and waved
  through at the other would loop (`group_hold.go:22-24`).

---

## 10. Wire contracts in the lockfile

### Go's `api/openapi.lock.json` — every operation under `/api/dispatch-jobs*` and `/api/dispatch/*`

| Method | Path | operationId |
|---|---|---|
| GET | `/api/dispatch-jobs` | `listDispatchJobs` |
| GET | `/api/dispatch-jobs/by-event/{eventId}` | `dispatchJobsByEventAlias` |
| GET | `/api/dispatch-jobs/event/{eventId}` | `dispatchJobsByEvent` |
| GET | `/api/dispatch-jobs/filter-options` | `dispatchJobFilterOptions` |
| GET | `/api/dispatch-jobs/list-raw` | `listDispatchJobsRaw` |
| GET | `/api/dispatch-jobs/raw` | `listDispatchJobsRawAlias` |
| POST | `/api/dispatch-jobs/requeue` | `requeueDispatchJobs` |
| GET | `/api/dispatch-jobs/{id}` | `getDispatchJob` |
| GET | `/api/dispatch-jobs/{id}/attempts` | `listDispatchJobAttempts` |
| **POST** | **`/api/dispatch-jobs/{id}/cancel`** | **`cancelDispatchJob`** |
| **POST** | **`/api/dispatch-jobs/{id}/complete`** | **`completeDispatchJob`** |
| GET | `/api/dispatch-jobs/{id}/raw` | `getDispatchJobRaw` |

(12 operations total; `/bff/dispatch-jobs*` and `/bff/debug/dispatch-jobs`
mirrors exist in Go source (`api/api.go:59-68`) but are BFF-tier routes,
not part of the SDK-facing lockfile surface this task scopes to.)

**`/api/dispatch/process` and `/api/dispatch/settled` are absent from
Go's OpenAPI lockfile by design** — both are mounted directly on the raw
chi router (`dispatchprocessing.New(...).Mount(r)`,
`dispatchsettled.New(...).Mount(r)`, `wire_public.go:120-133`), never
registered through huma, because they are router-to-platform internal
callbacks authenticated by a per-job HMAC token, not SDK-facing
operations. This spec treats them as **[C]** contracts (a caller — the
router — depends on the exact shape) but they are correctly **not**
lockfile entries.

### Delta against Java's lockfile (`server/src/main/resources/openapi/openapi.lock.json`)

| Go operation | Present in Java lockfile? |
|---|---|
| `listDispatchJobs` | yes |
| `dispatchJobsByEventAlias` | yes |
| `dispatchJobsByEvent` | yes |
| `dispatchJobFilterOptions` | yes |
| `listDispatchJobsRaw` | yes |
| `listDispatchJobsRawAlias` | yes |
| `requeueDispatchJobs` | yes |
| `getDispatchJob` | yes |
| `listDispatchJobAttempts` | yes |
| **`cancelDispatchJob`** | **ABSENT** |
| **`completeDispatchJob`** | **ABSENT** |
| `getDispatchJobRaw` | yes |

**Lockfile delta: 2 of 12 Go operations are absent from Java** —
`cancelDispatchJob` (`POST /api/dispatch-jobs/{id}/cancel`) and
`completeDispatchJob` (`POST /api/dispatch-jobs/{id}/complete}`), the two
review verbs router-spec §3.2 names *ignore* and *completed*. Confirmed
independently by source inspection (§15): no cancel/complete handler,
route, or operation exists anywhere under
`server/src/main/java/io/flowcatalyst/platform/dispatchjob/**`.

Neither `/api/dispatch/process` nor `/api/dispatch/settled` appears in
Java's lockfile either — consistent with their absence from Go's (they
are not SDK-facing), but also because **neither endpoint exists in Java
at all** (§15) — there being no scheduler to publish a
`mediationTarget` pointing at them, this is expected at the current
stage of the port rather than a lockfile gap per se.

---

## 11. Environment variables and defaults

| Variable | Aliases | Default | Effect | Evidence |
|---|---|---|---|---|
| `FC_SCHEDULER_ENABLED` | `DISPATCH_SCHEDULER_ENABLED` | `false` | Starts `StartScheduler` (poller + stale-recovery loops) | `envcfg.go:176`, `run.go:132-136` |
| `FC_DISPATCH_PROCESSING_ENDPOINT` | — | `http://localhost:{APIPort}/api/dispatch/process` | The `mediationTarget` every published dispatch message carries | `envcfg.go:249,253-254` |
| `FLOWCATALYST_APP_KEY` | — | *(required)* | Source key for the HKDF-SHA256-derived dispatch-auth HMAC secret (`info="fc-dispatch-auth"`); **fail-closed** — both the scheduler (`StartScheduler`) and the `/api/dispatch/process`+`/api/dispatch/settled` mount refuse to start without it | `subsystems.go:119-131`, `wire_public.go:113-133` |
| `FC_ROUTER_PLATFORM_URL` | `FC_API_BASE_URL`, `FLOWCATALYST_URL` | `""` | When set, wires `HTTPSettledReporter` onto every router pool (§6); when unset, the router behaves as if the feature never existed and the reaper is the sole recovery path | `envcfg.go:228`, `run.go:325-341` |
| `FC_ROUTER_STRICT_ROUTING` | — | `false` | Router-spec §2.3's strict gate: absent `poolCode`/`dispatchMode` becomes a drop-and-notice instead of the lenient default-fallback (unrelated to the scheduler's own always-set publish behaviour, §2) | `envcfg.go:107-111,226` |
| `FC_SCHEDULER_BUFFER_CAPACITY` | — | `1000` (`0`/unset = default) | Java: the most dispatch jobs claimed and not yet settled by a lane (the permit pool bounding how far the poller runs ahead) | `Env.schedulerBufferCapacity`, `SchedulerConfig` |
| `FC_SCHEDULER_DISPATCHERS` | — | `10` (`0`/unset = default) | Java: the number of dispatcher lanes (each publishes its groups' jobs in order and marks them `QUEUED`) | `Env.schedulerDispatchers`, `SchedulerConfig` |
| `FC_SCHEDULER_BATCH_SIZE` | — | `500` (`0`/unset = default) | Java: the most rows one claim returns | `Env.schedulerBatchSize`, `SchedulerConfig` |
| `FC_DB_POOL_SIZE_SCHEDULER` | — | `dispatchers + 2` ordinary connections + the gate's probe reservation (13 at 10 dispatchers); floor 2 | Java: the scheduler's OWN connection pool (poller, lanes, publisher, caches), opened only when the scheduler is enabled — `docs/spec/admission.md` §11.7 | `Pools.open`, `Pools#schedulerPoolSizeFor` |
| *(none)* | — | — | `PollInterval` (1s) / `LaneBatch` (100) / `PausedCacheTTL` / `StaleAfter` / `StaleProcessingAfter` (75 min, Java `QueueMaintenance.Timing`, owner ruling 2026-11-22) / `StaleScanInterval` are **not** env-driven — see §3's timing-table note (the Go `DefaultConfig` doc comment claiming otherwise is stale) | `subsystems.go:63-82` (only `ProcessingEndpoint` is overridden in Go) |
| *(none)* | — | `DefaultReaperInterval`=2m, `DefaultProcessingLiveAfter`=45m | Reaper cadence/cutoff — hardcoded at the call site, not env-driven | `run.go:129-130` |

`schedulerPublisher` (`subsystems.go:87-116`) additionally falls back to
a **NOOP publisher with a loud warning** when no broker can be resolved
(`cfg.DefaultBroker != "postgres"` or no `DatabaseURL`) — claimed jobs
are then never delivered and recovered only by stale recovery; explicitly
called out as unsafe for production (`subsystems.go:114-115`).

---

## 12. HA / leadership

| Loop | Leader-gated? | Evidence |
|---|---|---|
| `PendingJobPoller` (claim) | **yes** | `poller.go:105-111,136-138`; `scheduler.go:126` |
| `StaleQueuedJobPoller` (stale recovery) | **yes** | `stale_recovery.go:20-23,43-45`; `scheduler.go:127` |
| Reaper (`RunReaper`) | **no** | `reaper.go:90-98`, `run.go:127-128` — safe because every sweep is one conditional `UPDATE` on a status guard, not a claim |
| Processing endpoint (`/api/dispatch/process`) | n/a — stateless HTTP handler, one row at a time; safe under concurrent instances ONLY once the PROCESSING flip is a status-guarded conditional UPDATE whose row count decides whether to deliver — true in Java since 2026-09-08 (`claimForDelivery`), NOT yet true in Go (go-mirror G14), where the unguarded flip lets a duplicate delivery call the subscriber twice | `processing.go` throughout |
| Settled endpoint (`/api/dispatch/settled`) | n/a — same reasoning, guarded by `SettleAcked`'s `status IN (...)` | `settled.go` |

The scheduler's rationale for leader-gating both its loops: *"the
per-message-group FIFO dispatcher is in-process only, so within-group
ordering requires a single active scheduler. Concurrent SKIP-LOCKED
claims across replicas would let two nodes dispatch the same group's
jobs out of order"* (`subsystems.go:48-52`). `Scheduler.Run` wires
`IsLeader` onto both loops identically (`scheduler.go:125-127`); `nil`
(standby disabled) means always-run.

The reaper and the two HTTP endpoints are deliberately **not**
leader-gated because none of them performs an ordering-sensitive claim —
each write is a single idempotent, status-guarded `UPDATE`/`INSERT` safe
under concurrent execution from multiple platform instances.

---

## 13. Edge cases mined from tests

| Test | File:line | Behaviour pinned |
|---|---|---|
| `TestPollOnce_BackedOffJobHoldsItsGroup` | `scheduler/poller_backoff_holdback_pg_test.go:39-55` | A `PENDING` job with future `scheduled_for` holds everything behind it in its group; nothing publishes past it |
| `TestPollOnce_HeldJobDispatchesOnceItsBackoffExpires` | `poller_backoff_holdback_pg_test.go:61-77` | Once backoff expires, the previously-held job dispatches first — the hold-back can't self-block |
| `TestPollOnce_JobsAheadOfABackedOffSiblingStillDispatch` | `poller_backoff_holdback_pg_test.go:81-95` | A job *before* a backed-off sibling is unaffected — proves the check is positional, not set-membership |
| `TestPollOnce_BatchPublishFailureRevertsToPending` | `scheduler/poller_pg_test.go:62-79` | Whole claimed batch reverts `QUEUED→PENDING` on a `PublishBatch` error |
| `TestPollOnce_BlockedGroupHoldback` | `poller_pg_test.go:135-163` | `BLOCK_ON_ERROR` sibling of a `FAILED` job stays `PENDING`; `IMMEDIATE` sibling in the same group still flows; resolving the failure (any status change) releases the held sibling on the next poll |
| `TestPollOnce_NullGroupFailureDoesNotBlock` | `poller_pg_test.go:173-190` | A `FAILED` ungrouped (`NULL message_group`) job never blocks other ungrouped jobs — `= ANY` never matches `NULL` |
| `TestPollOnce_PausedConnectionHoldsJob` | `poller_pg_test.go:193-230` | A job behind a `PAUSED` connection's subscription stays `PENDING`; reactivating releases it (with a fresh, unstaled cache) |
| `TestPublishedMessageCarriesResolvedPoolCode` | `scheduler/poller_poolcode_pg_test.go:79-94` | End-to-end: claim → resolve → publish carries the client-namespaced pool code **and** the mode together |
| `TestPublishedPoolCodeFallsBackToClientDefault` | `poller_poolcode_pg_test.go:98-108` | No pool, resolvable client → `{identifier}-DEFAULT-POOL` |
| `TestPublishedPoolCodeIsGlobalDefaultWithNeither` | `poller_poolcode_pg_test.go:112-121` | No pool, no client → bare `DEFAULT-POOL` |
| `TestPublishedPoolCodeForPlatformPoolHasNoPrefix` | `poller_poolcode_pg_test.go:125-135` | A platform-level pool (no owning client) publishes unprefixed |
| `TestUnknownModePublishesAsTheDefault` | `poller_poolcode_pg_test.go:140-150` | An unrecognised stored `mode` string publishes as `NEXT_ON_ERROR` (the ordering default), not `IMMEDIATE` |
| `TestSweepStrandedGroupSiblings_BlockOnError` | `dispatchjob/reaper_pg_test.go:82-145` | `QUEUED` siblings swept regardless of age; fresh `PROCESSING` left alone; stale `PROCESSING` swept; positioned-before sibling untouched; `NEXT_ON_ERROR` never swept |
| `TestSweepStrandedGroupSiblings_Idempotent` | `reaper_pg_test.go:147-169` | Second sweep is a no-op on an already-reset row |
| `TestSweepStrandedGroupSiblings_LegacyErrorHead` | `reaper_pg_test.go:196-219` | A legacy `ERROR` head holds its group for reaper purposes exactly as `FAILED` does |
| `TestProcess_HeldByABackedOffSiblingInFront` | `processing/processing_holdback_pg_test.go:42-85` | Delivery-time hold-back: ACK-and-revert-to-`PENDING`, zero budget spent, no HTTP call made; once the front job clears, the held one delivers |
| `TestProcess_NotHeldByABackedOffSiblingBehind` | `processing_holdback_pg_test.go:91-115` | A backed-off sibling *behind* the current job never holds it — proves positional, not set-membership, at the delivery-time gate too |
| `TestProcess_Success` | `processing/processing_pg_test.go:94-122` | Successful delivery → `COMPLETED`, one attempt row, CloudEvents envelope body (not the raw `{messageId}`) |
| `TestProcess_RetryableFailureSchedulesBackoff` | `processing_pg_test.go:125-146` | 500 with budget remaining → `PENDING`, `attempt_count` bumped, `scheduled_for` in the future, still `ack:true` |
| `TestProcess_ExhaustedRetriesFails` | `processing_pg_test.go:148-164` | `attemptNumber == MaxRetries` → `FAILED` |
| `TestProcess_Deferral429DoesNotSpendBudget` | `processing_pg_test.go:166-183` | 429 → `PENDING`, `attempt_count` stays 0, `scheduled_for` set |
| `TestProcess_BadTokenUnauthorized` | `processing_pg_test.go:185-197` | Bad bearer → 401, `ack:false`, job left `QUEUED` (never `MarkInProgress`d) |
| `TestProcess_AlreadyTerminalAcksWithoutRedelivery` | `processing_pg_test.go:199-223` | A job already `COMPLETED` acks with **zero** HTTP calls to the subscriber — no re-delivery |
| `TestProcess_SignsSubscriberDelivery` | `processing_pg_test.go:225-286` | Subscriber delivery carries the SA bearer + `X-FlowCatalyst-Signature`/`-Timestamp`, verifiable HMAC-SHA256(timestamp+body) |
| `TestProcess_BlockedGroupAcksAndRevertsToPending` | `processing_pg_test.go:288-329` | Full round-trip: blocked → ack/revert/no-budget-spend → operator resolves head → re-delivered → `COMPLETED` |
| `TestServe_HappyPath` | `settled/settled_pg_test.go:85-100` | A `QUEUED` job + valid token resets to `PENDING`, `last_error` = the given reason |
| `TestServe_BadToken` | `settled_pg_test.go:107-124` | Forged token → 401, job untouched |
| `TestServe_PartialBatch` | `settled_pg_test.go:126-151` | One bad token doesn't sink the rest of the batch |
| `TestServe_TerminalStatusIgnored` | `settled_pg_test.go:154-171` | A `COMPLETED` job is never resurrected to `PENDING` by a late settled call |
| `TestServe_EmptyBatch` | `settled_pg_test.go:173-181` | Empty `jobs` array is accepted as a no-op, not malformed |
| `TestCancelDispatchJob_NonFailedSource_Conflict` | `operations/ops_pg_test.go:117-135` | Every non-`FAILED` status (including every terminal one) is rejected 409, parameterised over all six alternatives |
| `TestCancelDispatchJob_ResourceScope` | `ops_pg_test.go:137-165` | Another tenant's job and a platform-scoped job are both denied to a non-anchor; the caller's own tenant's job succeeds |
| `TestResendDispatchJobs_HappyPath` | `ops_pg_test.go:211-242` | Reset clears `attempt_count`, `scheduled_for`, `last_error`, `completed_at`; unknown id silently dropped from the result |
| `TestResendDispatchJobs_ScopeFiltering` | `ops_pg_test.go:244-273` | Out-of-scope and platform-scoped ids are silently dropped, not error the whole batch; the whole request still succeeds |
| `TestFindWithFilters_TenantScoping` | `dispatchjob/repository_pg_test.go:24-77` | `AccessibleClientIDs` narrows to own-tenant + platform-scoped rows; an explicit cross-tenant filter yields nothing (not an error) |
| `TestFindByID_CorruptStatusFailsLoudly` (+ Kind, RetryStrategy variants) | `repository_pg_test.go:92-165` | A row with an unrecognised `status`/`kind`/`retry_strategy` fails the read loudly (X-06) rather than silently defaulting |
| `TestFindByID_LegacyErrorStatusReadable` | `repository_pg_test.go:167-190` | The legacy `ERROR` status round-trips as `FAILED`, not a corrupt-read error |
| `TestFindWithFilters_CorruptStatusFailsTheWholeList` | `repository_pg_test.go:192-231` | One corrupt row fails the **entire** list read, not just that row (X-06: "a list containing the row fails too") |
| `TestParseKindStrict` / `TestParseRetryStrategyStrict` / `TestParseErrorTypeStrict` | `dispatchjob/entity_test.go:17-76` | All three parsers reject empty string as well as unrecognised values (`ok=false`), never silently defaulting |
| `TestCompleteFailure_EmptyErrorTypeLeavesItNil` | `entity_test.go:78-100` | A deferral's zero-value error type persists as `NULL`, never the literal empty string (regression pin for a real migration-052 constraint violation) |
| `TestParseDeferral` | `processing/processing_test.go:62-79` | `{"ack":false}` with no `delaySeconds` defaults to 30s; `{"ack":true}` and `{}` are not deferrals |
| `TestBackoffFor` | `processing_test.go:81-86` | Backoff clamps to the last ladder rung for any attempt number beyond it; non-positive attempt numbers guard to rung 0 |
| `TestBuildMessageOrderedModesReachTheFIFOPath` | `scheduler/dispatcher_routing_test.go:44-73` | An **absent** mode still takes `DefaultDispatchMode` and therefore orders — the regression this guards is a job whose mode silently fell through to `IMMEDIATE` |

---

## 14. Open questions for the owner (yes/no decisions)

1. **Processing-endpoint 5xx classification (§5).** Should
   `/api/dispatch/process`'s delivery classifier track router-spec
   §4.2/§4.4's unavailable-vs-rejected split (502/503/504 vs. other 5xx)
   instead of treating every non-2xx/429 status identically against the
   fixed 5-rung backoff ladder? *Yes: adopt the split (a struggling
   real-503 target gets the "outage" treatment distinct from a genuine
   `500` bug) / No: current uniform retry-then-fail behaviour is
   intentional and should be preserved as spec.*
2. **`RecordAttempt` failures are swallowed, not NACKed (§5).** A DB error
   at exactly `RecordAttempt` logs and proceeds rather than triggering
   router-spec §9's "every failure path NACKs" invariant. *Load-bearing gap,
   or accepted best-effort scope?*
   The `MarkInProgress` half of this question is **answered** (2026-09-08): it
   was load-bearing, and worse than the swallowed error — the flip had no
   status guard at all, so a duplicate delivery called the subscriber twice.
   Java replaced it with the guarded `claimForDelivery` and NACKs on a claim
   error; Go still has the original and must follow (go-mirror G14).
3. **Scheduler `Config` env-overridability (§3, §11) — PARTLY RESOLVED
   2026-10-04.** The owner asked for three knobs for the benchmark and
   operators: `FC_SCHEDULER_BUFFER_CAPACITY`, `FC_SCHEDULER_DISPATCHERS`,
   `FC_SCHEDULER_BATCH_SIZE` — wired in Java (§11). Still open and still
   hardcoded: `PollInterval`, `LaneBatch`, `PausedCacheTTL`. (`StaleAfter` and
   `StaleScanInterval` no longer exist: the sweep was removed 2026-09-22.)
4. **DJ-2 (ledger, still open).** `ResendDispatchJobs`/`requeue` is total
   — it resets `PROCESSING`/`QUEUED`/`COMPLETED` jobs too, not just
   `FAILED`/terminal ones. *Add a precondition, or keep it total?*
5. **DJ-3 (ledger, still open).** Requeue is gated by the coarse `view`
   permission and silently skips inaccessible/unknown ids, reporting only
   a count. *Keep silent-skip, or make it 403/404 per bad id?*
6. **DJ-4 (ledger, still open).** Requeue's per-row scope predicate is
   `auth.CanAccessScope` (an anchor/super-admin may requeue platform-
   scoped jobs). *Confirm this is the intended platform-scope model going
   forward (vs. Go's historical `client_id = ANY(clients)` reading, which
   this already differs from).*
7. **DJ-5 (ledger, still open — and Java already conflicts, §15).**
   Go's `DispatchJobsResent` rollup subject is the **constant**
   `"platform.dispatchjobs.resent"`. *Keep the constant subject (per the
   ledger's "current Go behaviour stands" default), or mint a per-batch
   id as Java's already-built `DispatchJobsRequeued` does?* This decision
   should also settle whether the Java port's already-diverged behaviour
   needs to be corrected.
8. **DJ-6 (ledger, still open).** An empty accessible-ids result (every
   requested id unknown/out-of-scope) still writes the rollup event +
   audit row. *Intended (uniform audit trail for every request) or should
   a fully-empty result skip the write?*
9. **DJ-10 (ledger, still open — confirmed still true, §5/§10).**
   `attempts` is never populated on `DispatchJobResponse` (the repo read
   path that backs it never hydrates `Attempts`), and `clientIdentifier`/
   `priority` are declared but never emitted on `DispatchJobRead`.
   *Fix these gaps in the Java port, or they're deliberately deferred
   (the wire fields stay declared-but-unpopulated placeholders)?*
10. **Reaper reason string as a machine-checkable marker (§7).**
    `last_error` currently carries a free-text reason distinguishing
    reaper/hook/human resets by prose substring match (`"reaper: ..."`).
    *Should the Java port promote this to a structured field/enum instead
    of a string convention an operator (or test) must grep?*
11. **Env var naming for the settled-reporter platform URL (§11).**
    Three aliases exist (`FC_ROUTER_PLATFORM_URL`, `FC_API_BASE_URL`,
    `FLOWCATALYST_URL`) for what is semantically the router's own
    outbound base URL. *Should the Java port collapse to one canonical
    name, or is alias compatibility itself part of the contract (e.g. for
    shared deployment tooling)?*

---

## 15. What Java already has

Read from `server/src/main/java/io/flowcatalyst/platform/dispatchjob/**`
and `server/src/main/java/io/flowcatalyst/platform/subscription/DispatchMode.java`.

**Entity / transitions.** `DispatchJob` (record, `dispatchjob/DispatchJob.java`)
mirrors the Go entity's field set closely, but implements only **one**
transition: `requeue()` (`DispatchJob.java:132-138`) — the Resend
equivalent, total/unconditional exactly like Go's `ResetToPending`. There
is **no** `cancel()`/`complete()` transition anywhere in the Java source.

**Status enum.** `DispatchJobStatus` (`DispatchJobStatus.java`) has the
same seven-member set as Go plus the legacy `ERROR` alias in its parser
— but **`parse` defaults *any* unrecognised value (including truly
unknown strings, not just empty) to `PENDING`**
(`DispatchJobStatus.java:12-22`), which is **more lenient** than Go's
strict `(T, bool)` `ParseDispatchStatus` (`dispatch_status.go:39-58`,
X-06: unrecognised → loud read failure, never silent default). This is a
direct divergence from the X-06 convention (`CONVENTIONS.md` "no silent
default on an unrecognised stored value") that the Go side enforces
specifically because "a corrupted terminal status silently reappearing
as PENDING could resurrect a job that already completed or failed"
(`dispatch_status.go:35-37`).

**`DispatchMode` default — directly conflicts with the X-01/A-09 ruling.**
`platform/subscription/DispatchMode.java:14-19` defaults **unknown and
`null`** to `IMMEDIATE`:

```java
public static DispatchMode parse(String s) {
    return switch (s == null ? "" : s) {
        case "NEXT_ON_ERROR" -> NEXT_ON_ERROR;
        case "BLOCK_ON_ERROR" -> BLOCK_ON_ERROR;
        default -> IMMEDIATE;
    };
}
```

Go's `common.ParseDispatchMode` (§2 above) defaults both unknown *and*
empty to `NEXT_ON_ERROR`, precisely because `IMMEDIATE` is "the only mode
with no ordering at all" and a default that quietly weakens the ordering
guarantee is the wrong way round (`message.go:32-41`). This is exactly
the state ledger entries **A-09**/**X-01** describe as still-open at the
*subscription* layer ("The subscription layer is still open — see X-01")
— confirmed here as the Java code's **current, live** behaviour, not a
hypothetical. Any dispatch-seam Java implementation that reuses this
`DispatchMode.parse` inherits the wrong default until X-01 is ruled and
applied here.

**Repository.** `DispatchJobRepository` (`DispatchJobRepository.java`)
has read methods (`findById`, `findByIds`, `findWithFilters`,
`findByEventId`, `distinctValues`, `attemptsByJob`) and `persist`/`delete`
for the use-case envelope's `Persist<DispatchJob>` contract — but **no**
equivalent of Go's `MarkInProgress`, `MarkCompleted`, `MarkFailed`,
`ScheduleRetry`, `Reschedule`, `GroupHeldBefore`, `SettleAcked`,
`SweepStrandedGroupSiblings`, or `Insert`/`InsertBatch`. None of the
scheduler-driven or processing-endpoint-driven infrastructure writes
exist.

**Operations.** Only `RequeueDispatchJobs` exists
(`operations/RequeueDispatchJobs.java`), matching Go's `ResendDispatchJobs`
shape closely: `Operation.Authorize.publicAccess()` with per-row
`Checks.canAccessScope` filtering in `execute`, unknown/out-of-scope ids
silently dropped, one rollup event per batch. **`CancelDispatchJob` and
`CompleteDispatchJob` do not exist** — confirmed by both the lockfile
delta (§10) and a direct directory listing (no `cancel`/`complete` files
under `operations/`).

**`DispatchJobsRequeued` rollup subject diverges from the DJ-5 ledger
default.** Java's rollup (`operations/DispatchJobEvents.java:70-97`)
mints a fresh TSID **per batch** and builds a per-batch subject
`platform.dispatchjobs.{batchId}` (`DispatchJobEvents.java:36-42`,
`batchSubjectFor`) — the *opposite* of Go's constant subject
`"platform.dispatchjobs.resent"` (`events.go:82`). Ledger entry **DJ-5**
is explicitly still open with "current (Go) behaviour stands" as the
standing default (`owner-questions.md:426-427`), which means **Java's
already-shipped behaviour currently conflicts with the standing
convention** pending an explicit ruling — flagged as open question 7
above; this is not this spec proposing a fix, only naming the conflict.

**Routes.** `DispatchJobApi.register` (`api/DispatchJobApi.java:69-83`)
wires exactly the 9 read/list routes plus `requeue` — no `/cancel`,
`/complete`, `/api/dispatch/process`, or `/api/dispatch/settled` routes
exist anywhere in the Java server module.

**Missing entirely (no Java files under any of these names):**
- The scheduler subsystem: poller, `MessageGroupDispatcher`,
  `PoolCodeResolver`, `PausedConnectionCache`, `DispatchAuthService`,
  `StaleQueuedJobPoller` — no equivalent of Go's
  `internal/platform/scheduler/**` package exists.
- The processing endpoint (`/api/dispatch/process`) and its delivery
  client, payload builder, retry/backoff ladder, and
  `DeliveryCredsResolver`.
- The settled endpoint (`/api/dispatch/settled`) and its idempotent
  batch-verify-and-reset logic.
- The reaper (`SweepStrandedGroupSiblings`/`RunReaper`) and the shared
  `GroupHoldingStatusSQL`/`GroupHeldBefore` predicate in any form.
- `Cancel`/`Complete` operations, routes, and events.
- Any leadership-gating hook analogous to `Scheduler.IsLeader`.
- Any `common.Message`/queue-publish equivalent carrying `poolCode`,
  `dispatchMode`, `messageGroupId`, or the per-job HMAC `authToken` for a
  dispatch job — the Java port has no router or queue-publish layer yet
  at all (per `docs/spec/router.md`'s own stated scope, referenced by
  this task's brief as "data plane unported").

In short: **Java currently has the read/list surface and the Resend/
requeue operation only.** Everything else this specification describes —
the scheduler, the processing endpoint, the settled endpoint, the reaper,
Cancel/Complete, and the shared `GroupHolding` predicate that ties claim-
time and delivery-time enforcement together — is unbuilt.

**Update 2026-09-19 (`docs/spec/dispatch-delivery-credentials.md`):** this
section is a snapshot from when it was written and was not kept in sync as
later units landed (the processing/settled endpoints and the reaper above
all exist now) — noted here only for the one item that specifically
motivated the newer spec: **`DeliveryCredsResolver`'s Java equivalent now
exists.** `DeliveryCredentials.forApplications`
(`dispatchjob/processing/DeliveryCredentials.java`) resolves job →
subscription (or the job's own code) → application → the application's
oldest active service account's webhook credentials, behind the same
one-minute-per-application cache the scheduled-job dispatcher uses
(`OutboundCredentials`, moved to `platform.serviceaccount` so both share
it) — wired into `Platform`'s `ProcessingApi.State` in place of
`DeliveryCredentials.none()`. §5 "Credentials" above is otherwise accurate
as written.

**Update 2026-09-22 (`docs/go-mirror/2026-09-22-delivery-credentials-handoff.md`,
`docs/spec/catch-up-2026-09-22.md` slice C2) — reverses the 2026-09-19 update
directly above.** `DeliveryCredentials.forApplications` is replaced by
`DeliveryCredentials.resolve`: the first of `subscription.serviceAccountId`,
`subscription.connectionId → connection.serviceAccountId`, or the
application's oldest active account (the old rule, now step 3's fallback
only) that **names** an account decides, with no fall-through past a named
account — an inactive/missing/credential-less named account is declined with
a reason, never silently signed by a different account. `Resolved` gains
`reason` (non-empty exactly when bare) and `signedBy`; a failed attempt's
`errorMessage` gains `" (delivered unsigned: <reason>)"`; `request_info` on
every attempt records what was sent (never a secret); a 401/403 is terminal
on the first attempt (`ProcessingApi#advance`). §5 "Credentials" above still
describes the wire-level mechanics (the header set, the WARN-and-degrade
failure mode) correctly — only the resolution order changed.
