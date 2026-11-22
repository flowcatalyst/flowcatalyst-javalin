> Mirroring is paused (2026-10-16); these three items are the owner's rulings of 2026-11-22, each
> of which reverses a position an earlier slice recorded. What Java is still missing from Go is in
> `PENDING.md` in this directory.

# Java mirror of three owner rulings (2026-11-22)

The owner's words: "deleting an application should delete its config." and "yes to 503 and 75
minute sweep."

Sources, Go branch `feat/payload-table` at `88b1914e`: Go `ebdf116c` (its application-delete half:
`internal/platform/application/operations/delete.go`, `repository.go`, `events.go`, the queries
`ApplicationPlatformConfigDelete`, `ApplicationPlatformConfigAccessDelete` and
`ApplicationReferenceCounts` in `internal/sqlc/queries/application.sql`, migration
`internal/migrate/sql/091_platform_config_orphans.sql`, the seed in
`internal/platform/seed/event_schemas.go`) and the rest of Go `2a8cd71e`
(`internal/platform/dispatchjob/processing/processing.go`, `settled/settled.go`,
`internal/platform/scheduler/stale_recovery.go`, `scheduler.go`, `dispatchjob/lifecycle.go`).
Predecessors: `2026-11-21-platform-config-secrets.md` (item 8, "Not mirrored: the application delete
cascade") and `2026-11-21-stale-claim-takeover.md` ("Open with the owner"); both now point here.

## What Go change this mirrors

| Go commit | Part | State in this port |
|---|---|---|
| `ebdf116c` | an application's delete removes its `app_platform_configs` values and `app_platform_config_access` grants in its transaction | mirrored (item A) |
| `ebdf116c` | `application:deleted` carries `platformConfigPropertiesDeleted` and `platformConfigGrantsDeleted`; the seeded schema with them | mirrored (item A) |
| `ebdf116c` | migration 091: the orphans of earlier deletions removed, `platform` and case/space-ambiguous codes kept, a NOTICE; the seeded 1.0 schema replaced while it is still a seed's | mirrored as V48 (item A) |
| `2a8cd71e` | `/api/dispatch/process`: 503 for every internal error, never 500 | mirrored (item B) |
| `2a8cd71e` | `/api/dispatch/process`: a panic answers 503 `internal error` | mirrored (item B) |
| `2a8cd71e` | `/api/dispatch/settled`: a settle failure answers 503 | mirrored (item B), and a guard Go does not have (deviation 4) |
| `2a8cd71e` | stale recovery returns a `PROCESSING` job untouched for 75 minutes to `PENDING` with `StaleProcessingReason` (`TStaleProcessing`) | mirrored (item C) |

## Item A: an application's delete removes its config

**Built.** `ApplicationRepository.delete` removes, in the delete's transaction and before the
application row, the application's disabled client configs (as before), every
`app_platform_configs` row of its code and every `app_platform_config_access` row of its code (Go's
`Repository.Delete`, the same three statements in the same order). `countReferences` counts the two
as `platformConfigs` and `platformConfigGrants` by the application's code (Go's sub-select on
`app_applications.code`); they are not blockers. `DeleteApplication` passes them to
`ApplicationDeleted`, whose data is now `{applicationId, code, platformConfigPropertiesDeleted,
platformConfigGrantsDeleted}` in Go's order, and `PlatformEventSchemas` seeds the schema Go 091
writes (both counts required integers, minimum 0). The audit row is the command, `{id}`, as before.

**V48 = Go 091**, its Up statement for statement: the `DO` block that counts the kept rows, deletes
the orphans and raises Go's NOTICE text, then the `UPDATE` of the seeded 1.0 schema guarded on the
exact old schema. Registered in `db/migration.index`. Data only: no schema change, so jOOQ is not
regenerated and the Go schema fingerprint is unchanged. Flyway has no Down; Go's Down puts back only
the old schema.

**What Go's delete does with what the port has gained since `ebdf116c`**, checked against Go at
`88b1914e`:

- **SECRET rows sealed at rest, and rows holding an external secret reference** (`aws-sm://`,
  `aws-ps://`): Go's delete is a `DELETE ... WHERE application_code = $1`; the rows go as stored,
  nothing is decrypted, resolved or called in AWS. Mirrored exactly (one jOOQ `DELETE`). **Cached
  resolved values**: Go's resolver (`internal/secretref`) caches by the AWS object, not by the row,
  and Go's delete does not touch it; this port's `SecretReferences` cache is keyed the same way and is
  likewise left alone. Nothing can reach a cached value through a deleted row (every read starts from
  a row), and the entry expires by its TTL and `maxStale` as any other. Not changed, as Go.
- **The reserved sections `ingest` (an ingestion's config entries) and `secrets` (an ingestion's
  bound secrets)**: rows like any other; they go with the application. **An application that still
  owns an ingestion** is not deleted: `ing_ingestions.application_id` has a foreign key with no
  action in Go (088; `docs/foreign-keys.md` "blocks deleting an application that has ingestions"; 114
  kept it) and here (V41), so the delete's statement fails and the whole transaction rolls back, its
  configuration included. Go answers this through `storeFailure`: 500 `DELETE` "repository delete
  failed"; this port's unit of work does the same (`TxScopedUnitOfWork.commitDelete`). Mirrored
  exactly, with a test. Neither has a named refusal for it (see "In Go that looks wrong").
- **Function secrets**: they live on the function, not in platform config. Go's delete neither
  blocks on functions nor removes them (`fng_functions.application_id` has no foreign key). This port
  refuses the delete while the application owns a function (409 `APPLICATION_HAS_FUNCTIONS`, a
  recorded Java position, `docs/spec/function-api.md` §4.2), so no function secret can be orphaned
  here. Kept; not part of the ruling.
- **Connections** (`msg_connections.application_code`), dispatch-job idempotency keys
  (`msg_dispatch_job_keys.application_code`), ingestion runtimes: Go's delete neither blocks on nor
  removes them; neither does this port. **OpenAPI specs** go by `ON DELETE CASCADE` in both. Go's push
  tables (also `ON DELETE CASCADE`) do not exist here.
- **Go's blocker list** is unchanged by `ebdf116c` and at `88b1914e`: access grants, enabled client
  configs, service accounts, application roles, principal refs. The port's is the same, then its own
  `APPLICATION_HAS_FUNCTIONS`.

**No value of a deleted SECRET** is in the event (ids and counts only), the audit row (`{id}`) or a log
line: the delete reads no value at all. Tested (below), the logs by capturing every event the root
logger receives during the delete.

Files: `server/src/main/java/io/flowcatalyst/platform/application/ApplicationRepository.java`,
`.../application/operations/DeleteApplication.java`, `.../application/operations/ApplicationEvents.java`,
`.../platform/seed/PlatformEventSchemas.java`, `server/src/main/resources/db/migration/V48__platform_config_orphans.sql`,
`server/src/main/resources/db/migration.index`. Tests: `ApplicationOperationsTest`,
`PlatformConfigOrphansMigrationTest` (new), `EventSchemaFixesMigrationTest`, `MigratorTest`,
`GoAdoptionTest`, `server/src/test/resources/seed/go-seed-expected.tsv`.

## Item B: delivery answers 503 for every internal error

**Built.** In `ProcessingApi` every 500 is now 503 with Go's message: `load failed`, `blocked check
failed`, `revert failed`, `claim failed`, `status update failed` (failing a job whose payload is
gone), and after a lost claim `load failed` / `claim failed`. `serve` runs the handler under a guard
(Go's deferred `recover`): any `Throwable` it did not catch, an `Error` included, is logged at ERROR
with its stack and answered `503 {"ack":false,"message":"internal error"}`. In `SettledApi` a failing
`settleAcked` answers `503` with the empty response (Go's), and the same guard answers 503 for
anything else.

**What the router does with each answer** (Java router, `HttpMediator.classify`, `Pool`):

| Answer | Router outcome | The message | The job |
|---|---|---|---|
| process: 500 (before) | `ErrorConfig.rejected` (R-57) | **acked** to the review flow (`broker.ack(…, "rejected")`): gone | left where it was (`QUEUED` until the 15-minute stale-`QUEUED` sweep; `PROCESSING` after a failed takeover, until item C's sweep) |
| process: 503 (now) | `ErrorProcess`, `RETURN_TO_BROKER` | **nacked** back to the broker (`"target-unavailable"`) after the delivery backoff, counted as a breaker failure on the callback's URL; redelivered | delivered when a copy comes back and the database answers |
| settled: 500 or 503 | `HttpSettledReporter`: any non-200 is a WARN, no retry | (the router already acked the siblings) | left `QUEUED`/`PROCESSING`; the reaper and the stale sweeps are the backstop |

So for `/api/dispatch/settled` the 503 changes nothing in this router (nor in Go's, which also
fire-and-forgets); it only stops the answer reading as permanent. For `/api/dispatch/process` it is the
difference between a lost message and a redelivered one, and that consequence is tested end to end:
`ProcessingRouterConsequenceTest` runs the real `Pool` over the real `HttpMediator` against the real
`ProcessingApi` whose load fails, sees the message nacked `target-unavailable` (not acked) and nothing
sent, then lets the database answer and submits the returned message again: acked `delivered`, the
subscriber called once, the job `COMPLETED`. Its contrast test sends a message to a stand-in that
answers exactly the old `500 {"ack":false,"message":"load failed"}` and sees it acked `rejected` with
the job stranded `QUEUED`. The broker is a recorder; SQS, NATS and the Postgres queue are not run
(their handling of a nack is `DeliverySeamTest`'s and `PoolTest`'s).

A run of 503s counts against the callback URL's breaker (one breaker for every dispatch job), as the
payload store's 503 already did; a database outage can therefore open the circuit for all dispatch
deliveries for a while. Go's router does the same.

**Every path that could still answer 500, and why none can:**

1. Inside either handler: none. Every `ack(…, 500, …)` became 503 (there were seven in
   `ProcessingApi`, none left; `SettledApi` had none of its own, its 500 was the listener's mapper),
   and the guard catches every `Throwable` the body throws, so nothing reaches the listener's
   exception mapper (500) or its "unmapped failure" path (500).
2. The guard's own answer failing (`ctx.status(503).json(...)` throwing, for a three-field record):
   it would propagate to the mapper and answer 500. Not reachable in practice; not tested.
3. Before or after the handler, outside it: the platform-wide `before` handlers (correlation id,
   CORS, the authenticator, which skips these public paths, the two CSRF checks, the profile gate,
   the schema validation) and the correlation id's `after`. A throw there is mapped to 500 as for any
   route. Go's middleware sits outside its handlers the same way. Not changed: outside "the two
   handlers".
4. The listener's own answers for these routes are 503 (a full request queue, the 130 s `DISPATCH`
   deadline, `VertxListener.answerOverloaded` and the deadline override); a body over the handlers'
   caps is their own 400. Read, not tested here.

Files: `server/src/main/java/io/flowcatalyst/platform/dispatchjob/processing/ProcessingApi.java`,
`.../dispatchjob/settled/SettledApi.java`. Tests: `ProcessingApiTest`, `ProcessingPayloadTest`,
`SettledApiTest`, `ProcessingRouterConsequenceTest` (new).

## Item C: the 75-minute stale-`PROCESSING` sweep

**What Go does** (`StaleQueuedJobPoller.recoverOnce`, `Lifecycle.RecoverStaleProcessing`,
`TStaleProcessing`):

- **Which jobs**: status `PROCESSING` only (not the legacy `IN_PROGRESS`), `updated_at <
  now - StaleProcessingAfter`; the claim time (`last_attempt_at`) is not read.
- **What it does**: `PENDING`, `last_error` = `stale recovery: PROCESSING with no outcome recorded;
  returned to PENDING` (`StaleProcessingReason`), `updated_at = NOW()`; `attempt_count`,
  `scheduled_for` and `last_attempt_at` untouched (`staleProcessingChanges`). The poller then
  dispatches it again.
- **Interval and batch**: the stale-recovery loop's tick, `StaleScanInterval` 60 s, after the
  stale-`QUEUED` sweep in the same `recoverOnce`; one unbounded statement.
- **Setting and default**: `Config.StaleProcessingAfter`, 75 minutes in `DefaultConfig`; no
  environment variable sets it (`fc-server` overrides only the buffer, dispatcher and batch sizes).
- **Several instances**: the loop is leader-gated (`IsLeader`), and the statement is a guarded
  `UPDATE`: a second sweep racing the first waits on its row locks and re-evaluates `status =
  'PROCESSING' AND updated_at < cutoff` on the new version, which matches nothing.
- **Against the takeover**: a claim and a takeover stamp `updated_at`, so a job they touch is not
  stale; the takeover's guard is `PROCESSING`, which a swept job no longer is. A job cannot be both.
- **A late outcome**: Go writes it. `TComplete`, `TFail`, `TRetry`, `TDefer` move a job from any live
  status, `PENDING` included, so a swept job whose dead attempt then finishes is `COMPLETED` (or
  failed, or rescheduled), and the next copy finds it settled.

**Built**, the same: `DispatchJobLifecycle.Transition.STALE_PROCESSING` (`PROCESSING` → `PENDING`),
`recoverStaleProcessing(cutoff)` through `enterPending` with `last_error` =
`STALE_PROCESSING_REASON` (Go's words) and the database clock; `QueueMaintenance` runs it on the
same 60 s leader-only tick after the stale-`QUEUED` sweep (a failure of one does not skip the
other), with `Timing.staleProcessingAfter` 75 minutes and no setting, its cutoff from an injected
`Clock`, `fc_scheduler_stale_processing_recovered_total`, a `QueueSweepEvent` `stale_processing`
and a WARN line when it moves anything. `COMPLETE` and the other callback outcomes already moved a
job from `PENDING` (`Statuses.LIVE`), as Go's, so the late outcome needed nothing.

Files: `server/src/main/java/io/flowcatalyst/platform/dispatchjob/DispatchJobLifecycle.java`,
`.../platform/scheduler/QueueMaintenance.java`, `.../scheduler/SchedulerMetrics.java`,
`.../scheduler/jfr/QueueSweepEvent.java` (doc), `.../scheduler/DispatchScheduler.java` and
`.../dispatchjob/DispatchJobReaper.java` (Javadoc). Tests: `StaleProcessingSweepTest` (new),
`QueueMaintenanceTest`, `DispatchJobLifecycleTest`, `DispatchJobPlanTest`, `SchedulerEventsTest`.

## Go tests and their counterparts

| Go test | Java |
|---|---|
| `TestDeleteApplication_CascadesPlatformConfig` | `ApplicationOperationsTest.deleteRemovesThePlatformConfigurationAndCountsItInTheEvent` (also: external references, both reserved sections, another application untouched, no secret in event, audit or logs); `deleteOfAnUnconfiguredApplicationCountsZero`; `deleteOfAnApplicationThatOwnsAnIngestionFailsAndKeepsItsConfiguration` (no Go test; Go's behaviour read from its FK and `storeFailure`) |
| `TestMigration091_PlatformConfigOrphans` | `PlatformConfigOrphansMigrationTest` (both tests; an edited schema left alone added). Its Down half: no counterpart, Flyway runs no Down |
| `TestMigration072_ReplacesTheSeededSchemas` (its `amendedLater` change) | `EventSchemaFixesMigrationTest` (`AMENDED_LATER`, the idempotence check against V27's own corrected schema) |
| `ingestion/runtimeapi/jobs_pg_test.go` (its admin context change) | none needed: a fixture change for Go's confinement; this port's ingestion tests seed secrets with their own fixtures |
| `TestProcess_InternalErrorAnswers503` | `ProcessingApiTest.loadFailureIsA503ThatNacksWithoutDelivering`, and the other 503 tests: `groupHeldBeforeFailureIsA503…`, `rescheduleFailureWhileHeldIsA503…`, `claimFailureIsA503…`, `aReloadOrTakeoverFailureAfterALostClaimIsA503WithoutDelivering`, `ProcessingPayloadTest` (the pre-payload seam's failed write) |
| (no Go test of the panic) | `ProcessingApiTest.anUncaughtFailureBeforeTheClaimIs503AndLeavesTheJobAsItWas`, `anUncaughtFailureAfterTheClaimIs503AndTheNextCopyTakesTheClaimOver` |
| (no Go test of settled's 503) | `SettledApiTest.aDatabaseErrorWhileSettlingIs503AndChangesNothing`, `anUncaughtFailureIs503` |
| (none: the router's handling) | `ProcessingRouterConsequenceTest` (both tests) |
| `TestStaleRecovery_ReturnsAStrandedProcessingJobToPending` | `StaleProcessingSweepTest.aJobJustOutsideThePeriodIsSweptAndOneAtOrJustInsideItIsNot` |
| `lifecycletest/matrix_pg_test.go`, row `stale_processing` | `DispatchJobLifecycleTest` (the table's `STALE_PROCESSING` row, cutoff 30 minutes back as Go's) |
| `poller_plan_pg_test.go` (`StaleRecoveryStatements`, 75 minutes) | `DispatchJobPlanTest` ("stale PROCESSING": the plain status index, no seq scan of a populated partition) |
| (none) | `StaleProcessingSweepTest`: a live claim and a claim just taken over not swept, `IN_PROGRESS` and settled jobs not swept; a swept job whose original delivery finishes late not delivered again; a swept job delivered once by its next copy, and not taken over; two instances sweeping at once take each job once; only the leader sweeps and the tick runs both sweeps; Go's default and words. `SchedulerEventsTest.theStaleProcessingSweepRecordsItsQueueSweepEvent` |

## Tests (mutation-checked)

Changed to the rulings: the five `ProcessingApiTest` tests that asserted 500 now assert 503 and
Go's message, and are renamed (`loadFailureIsA500…`, `groupHeldBeforeFailureIsA500…`,
`rescheduleFailureWhileHeldIsA500…`, `claimFailureIsA500…`,
`aReloadOrTakeoverFailureAfterALostClaimIsA500WithoutDelivering` became `…IsA503…`);
`ProcessingPayloadTest`'s pre-payload seam's failed write asserts 503; `QueueMaintenanceTest` pins
the 75-minute default and no longer calls the `QUEUED` sweep "no PROCESSING sweep here";
`MigratorTest` and `GoAdoptionTest` count V48; `go-seed-expected.tsv` carries Go 091's schema row.

Mutants, applied by a script that replaced one string in the main code (backups kept outside the
repository), ran the named suites through the reactor (`mvn -o -pl server -am test -Dtest=…
-Dsurefire.timeout=600`) and restored the file: **37 mutants, 36 killed, 1 survived** (B10, an
equivalent mutant, below).

| # | Mutant (main code) | Killed by | Result |
|---|---|---|---|
| A1 | the delete keeps the config values | `deleteRemovesThePlatformConfiguration…`, `deleteOfAnApplicationThatOwnsAnIngestion…` | killed |
| A2 | the delete keeps the config grants | `deleteRemovesThePlatformConfiguration…` ("and the grant") | killed |
| A3 | the delete removes by a code prefix (another application's rows too) | same ("another application's rows are untouched") | killed |
| A4 | the event carries zero counts | `deleteRemovesThePlatformConfiguration…`, `…OwnsAnIngestion…` | killed |
| A5 | the two counts swapped | same | killed |
| A6 | the values counted for every application | same | killed |
| A7 | platform config a blocker (`APPLICATION_HAS_REFERENCES`) | same | killed |
| A8 | the event's data carries zero for the values | `deleteRemovesThePlatformConfiguration…` (the stored data) | killed |
| A9 | the seed's schema without the counts | `PlatformConfigOrphansMigrationTest` (both), `SeederTest` | killed |
| A10 | V48: a code matching only by case or spaces treated as an orphan | `PlatformConfigOrphansMigrationTest.removesTheOrphans…` | killed |
| A11 | V48: no grant removed | same | killed |
| A12 | V48: the platform's own rows removed | same | killed |
| A13 | V48: an edited schema replaced too | same (the edited-schema check) | killed |
| B1 | the load failure answered 500 | `ProcessingRouterConsequenceTest.the503IsReturnedToTheBroker…`, `ProcessingApiTest.loadFailureIsA503…` | killed |
| B2 | the group-hold check failure answered 500 | `groupHeldBeforeFailureIsA503…` | killed |
| B3 | the hold revert failure answered 500 | `rescheduleFailureWhileHeldIsA503…` | killed |
| B4 | the claim failure answered 500 | `claimFailureIsA503…` | killed |
| B5 | the reload after a lost claim answered 500 | `aReloadOrTakeoverFailureAfterALostClaimIsA503…` | killed |
| B6 | the takeover failure answered 500 | same | killed |
| B7 | a failed write of a missing payload's failure answered 500 | `ProcessingPayloadTest.whenFailingTheJobFailsTheCallbackNacksAndNothingIsSent` | killed |
| B8 | the process guard catches `RuntimeException` only | `anUncaughtFailureBeforeTheClaimIs503…`, `anUncaughtFailureAfterTheClaimIs503…` | killed |
| B9 | the process guard catches nothing that is thrown (`VirtualMachineError` only) | same | killed |
| B10 | settled's inner catch narrowed to `IllegalArgumentException` | none: the guard answers the same 503 and empty body; only the log line differs | **survived (equivalent)** |
| B11 | settled's settle failure answered 500 | `SettledApiTest.aDatabaseErrorWhileSettlingIs503AndChangesNothing` | killed |
| B12 | the settled guard catches `Exception` only | `SettledApiTest.anUncaughtFailureIs503` (the listener's 500 `INTERNAL`) | killed |
| C1 | `<=` for `<` on the cutoff | `aJobJustOutsideThePeriodIsSweptAndOneAtOrJustInsideItIsNot` | killed |
| C2 | no `last_error` written | same, `concurrentSweepsOnTwoInstances…` | killed |
| C3 | the legacy `IN_PROGRESS` swept too | `aJobWhoseClaimIsLiveIsNotSwept`, `DispatchJobLifecycleTest.theWholeLifecycle…` | killed |
| C4 | the tick runs no `PROCESSING` sweep | `onlyTheLeaderSweepsAndTheTickRunsBothSweeps`, `SchedulerEventsTest.theStaleProcessingSweep…` | killed |
| C5 | the `PROCESSING` sweep runs on a standby | `onlyTheLeaderSweeps…` | killed |
| C6 | the cutoff from the system clock, not the injected one | `aJobJustOutsideThePeriod…`, `aJobWhoseClaimIsLive…` | killed |
| C7 | the default 15 minutes | `theDefaultIsGosSeventyFiveMinutes…`, `QueueMaintenanceTest.theDefaultsAreTheOwnersRulings` | killed |
| C8 | the sweep spends an attempt and clears the claim time | `aJobJustOutsideThePeriod…` | killed |
| C9 | a late completion refused from `PENDING` | `aSweptJobWhoseOriginalDeliveryFinishesLateIsNotDeliveredAgain` | killed |
| C10 | the metric not counted | `aJobJustOutsideThePeriod…` | killed |
| C11 | `QUEUED` swept by the `PROCESSING` sweep | `DispatchJobLifecycleTest.theWholeLifecycle…` | killed |
| C12 | (in the takeover) a takeover that stamps an old `updated_at` | `aJobWhoseClaimIsLiveIsNotSwept` | killed |

Not mutated: the concurrency test's property (two sweeps take each job once) holds by the single
guarded `UPDATE`; a mutant that would break it (a read of the ids, then an unguarded update by id) is
a rewrite, not a one-string change, and was not built. The test shows the property, not that it
would catch every way of losing it.

## Deviations from Go

1. **The metric**: Go counts both sweeps in `fc_scheduler_stale_jobs_recovered_total{status}`; this
   port keeps its existing `fc_scheduler_stale_queued_recovered_total` and adds
   `fc_scheduler_stale_processing_recovered_total` beside it, its naming of the first.
2. **A failure of the `QUEUED` sweep does not skip the `PROCESSING` one** (each is guarded on its
   own, the port's existing `guarded`); Go's `recoverOnce` returns on the first error.
3. **The cutoff's clock** is an injected `Clock` (Go's `time.Now()`); the rows' own stamp is the
   database's `now()`, as Go's `NOW()`.
4. **`/api/dispatch/settled` has a guard** for an uncaught exception (503); Go's settled handler has
   no `recover`, so a panic there reaches chi's recoverer (500). The brief asked for both handlers;
   the router treats 500 and 503 from this hook alike.
5. **The function guard on the delete** (`APPLICATION_HAS_FUNCTIONS`) stays; Go has none. A recorded
   Java position not touched by the ruling.

## In Go that looks wrong, mirrored

1. **Deleting an application that owns an ingestion answers 500** (`DELETE` "repository delete
   failed", the foreign key's violation) rather than a named 409 like the other blockers. Mirrored;
   a refusal of its own would be a change to raise in Go.
2. **The event's counts are read before the transaction** (`CountReferences` on the pool, then the
   delete in the plan's transaction): a config write between the two makes the count inexact (the
   rows themselves all go). Mirrored.
3. **A swept job can be delivered twice**: if its next copy has claimed it before the dead attempt's
   late outcome arrives, both deliveries have gone out (the late outcome then settles the job and the
   new attempt's own outcome is refused). Inherent in at-least-once; Go the same. Only the ordering
   where the late outcome comes first is prevented (and tested).

## Not verified

- No Go and Java against one shared database; no real broker (the router's nack is a recorder's;
  what SQS, NATS or the Postgres queue then do is pinned elsewhere, not here).
- No platform instance killed mid-delivery; the dead attempt is the row it leaves, set by the tests.
- Path 2 of item B (the guard's own answer failing) and the `before`/`after` handlers of path 3 are
  read, not tested.
- The full reactor was not run here; the suites named above were.

## Commit

`OWNER_RULINGS_COMMIT_HASH`, on Java branch `feat/payload-table-gaps`, not pushed.
