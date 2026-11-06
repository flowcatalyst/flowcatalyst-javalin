# Java mirror of the Go dispatch-job connection and idempotency batch: `connectionId`, `idempotencyKey`, outbox metadata shape (2026-11-06)

Source: the dispatch-job half of Go commit `c33249ee` ("ingestion: robust lease placement; dispatch
jobs: connectionId, idempotency keys, SDK direct create"): `internal/platform/shared/sdk/job_connection.go`,
`dispatch_job_create.go`, `dispatch_jobs_batch.go`, `spec.go`; `connection.ScopeProblem` (shared with
the subscription sync); `internal/platform/dispatchjob/keys.go`; migration `099`;
`internal/outbox/http_dispatcher.go`; `docs/wire-contract.md` "Dispatch-job connection" and
"Dispatch-job idempotency". **Not mirrored, by instruction:** the ingestion-runtime half (instance
guard, lease release, health-aware placement, `ing_runtimes.left_at` / migration 097) — Java has no
ingestion runtime — and the Laravel SDK changes (the SDK sources live in the Go repo).
Predecessor: `2026-11-05-partner-users.md`. **Uncommitted** in the working tree; the orchestrator
reviews and commits.

## Was the defect present in Java?

| Item | Present in Java? |
|---|---|
| A. `connectionId` on `POST /api/dispatch-jobs(/batch)` | **Yes** (feature gap), and wider than the route: Java's `msg_dispatch_jobs` had **no `connection_id` column** (Go 082, added for a function's `fn.dispatch`, was never adopted), the delivery-credentials resolver had **no step 2b**, and the scheduler claim held back only paused *subscriptions*. All three were needed for "the connection's service account signs, pausing it holds the job", so they are ported with it. |
| B. `idempotencyKey` | **Yes.** The singular route stored the key on the job row but nothing enforced it; the batch route dropped the field (Java's `DispatchJobBatchItem` had no member for it, and the mapper was handed `null`). No `msg_dispatch_job_keys`. A repeat created a second job. |
| C. Key validation (trim, blank = none, > 100 characters → 400) | **Yes.** Stored as sent; a key over the column width failed as a 500 on the insert. |
| D. Outbox forwarder and object `metadata` | **Yes.** `HttpDispatcher` spliced every payload verbatim, so a `DISPATCH_JOB` row from an SDK that wrote `metadata` as an object (Laravel before 2026-11-05, TypeScript) failed Jackson's decode as a whole-batch 400 and sat terminal `BAD_REQUEST`. |
| E. `Connection.ScopeProblem` shared with the subscription sync | Java's `SyncSubscriptions.resolveConnectionId` carried the two checks inline; now `Connection#scopeProblem`, same messages. |
| F. Lockfile / OpenAPI | **No change.** Java's lock carries neither `POST /api/dispatch-jobs` nor `/batch` (`LockfileCoverageTest.OUTSIDE_LOCKFILE_*`, "outside the lockfile"), so Go's description and schema additions have nothing to land on and `LockfileTest`'s counts are unchanged. |

## Changes

Migrations (`server/src/main/resources/db/migration`), both statement for statement from Go:
- `V34__dispatch_job_connection.sql` (Go 082): `msg_dispatch_jobs.connection_id VARCHAR(17)`, nullable.
  Go 086's read-projection column and index (the dispatch-job list filter) are **not** adopted: the
  Java list does not filter by it.
- `V35__dispatch_job_keys.sql` (Go 099): `msg_dispatch_job_keys`, PK
  `(application_code, client_id, idempotency_key)`, index on `created_at`.
- jOOQ regenerated (`mvn -pl server -Pjooq-codegen process-test-classes`): `MsgDispatchJobKeys`,
  `MsgDispatchJobKeysRecord`, the new column on `MsgDispatchJobs` / its record, `Keys`, `Indexes`,
  `Tables`, `Public`.

Server (`server/src/main/java/io/flowcatalyst/…`):
- `platform/dispatchjob/DispatchJob.java`: new component `connectionId` (after `queue`); a
  secondary constructor keeps the old 39-argument shape (a job with no connection of its own) so
  existing fixtures compile; `withConnectionId`; carried through `requeue()` / `terminal()`.
- `platform/dispatchjob/DispatchJobRepository.java`: `toEntity` reads the column; the claim SQL
  excludes `connection_id` in the paused-connection set, via a new 5-argument `claimPending`
  overload (the 4-argument one delegates with an empty set).
- `platform/dispatchjob/DispatchJobLifecycle.java`: `connection_id` in the create statement;
  `insertNewKeyed(jobs, suppliedIds)` (Go `InsertBatchKeyed` + the S3.3 supplied-id rules in one
  transaction), `JOB_KEYS_RETENTION` (7 days), `pruneJobKeys(cutoff)`.
- `platform/scheduler/PausedConnectionCache.java` + `PendingJobPoller.java`: the cache also holds
  the paused connections' ids; the poller passes them to the claim.
- `platform/dispatchjob/processing/DeliveryCredentials.java` (step 2b, new `Signer.Declined`) and
  `DeliverySigningGuard.java` (its exhaustive switch).
- `platform/ingest/DispatchJobIngestMapper.java`: idempotency key trimmed, blank = none, > 100 →
  `INVALID_IDEMPOTENCY_KEY`.
- `platform/ingest/api/IngestJobConnections.java` (new; Go `JobConnections`) and `IngestApi.java`:
  `connectionId` on the batch item and the singular request; `idempotencyKey` on the batch item;
  `State` gains `connectionLookup` (and `State.of` the `ConnectionRepository`); both routes insert
  through `insertNewKeyed`; the batch answers the resolved ids. `server/Platform.java` wiring.
- `platform/connection/Connection.java` (`scopeProblem`), `subscription/operations/SyncSubscriptions.java`
  (uses it).
- `platform/purger/Purger.java`: `dispatch-job-keys` step (Go ran its own 10-minute loop; Java's
  purger already ticks every minute for the same kind of idempotent bounded delete).
- `outbox/HttpDispatcher.java`: `dispatchJobPayload` (Go `normalizeDispatchJobPayload`).

Docs: `docs/spec/sdk-ingest.md` §4.1.

## Tests (mutation-checked)

New: `ingest/api/IngestDispatchJobConnectionTest` (Go `dispatch_job_connection_pg_test.go` and
`dispatch_job_connection_signing_pg_test.go`, plus the Java-only guard and supplied-id cases).
Added to: `DeliveryCredentialsTest` (step 2b), `DispatchJobLifecycleTest`, `DispatchJobRepositoryTest`
(paused-connection claim), `ConnectionTest` (`scopeProblem`), `HttpDispatcherTest` (Go
`dispatch_job_payload_test.go`), `PurgerTest`, `SchemaFingerprintTest` (named allowances for V34 / V35,
like V30's), and the three `IngestApi.State` constructors / `DispatchJobPlanTest`'s claim arguments.

Each mutant was applied to the main code, the named tests run through the reactor
(`mvn -pl server -am test -Dsurefire.timeout=900 -Dtest=…`), and the file restored by `cp` + `touch`
from a backup (script outside the repo).

| # | Mutant (main code) | Pinning test | Result |
|---|---|---|---|
| M1 | batch ingest drops `connectionId` | `IngestDispatchJobConnectionTest` (stored, subscription's own, paused, signs, guard) | killed |
| M2 | scope check removed | `#connectionIdRefusalsRejectTheWholeBatch` | killed |
| M3 | create statement writes `null` for `connection_id` | `DispatchJobLifecycleTest#creationStoresTheJobsOwnConnection` | killed |
| M4 | key scope ignores the client | `#anIdempotencyKeyAnswersTheFirstJobWithinItsApplicationAndClient` | killed |
| M5 | a batch refused for a taken supplied id keeps its key claims (no rollback) | `#aRefusedBatchKeepsNoKey` | killed |
| M6 | prune deletes the newer side | `DispatchJobLifecycleTest#pruneJobKeysDeletesOnlyKeysOlderThanTheCutoff`, `PurgerTest#dispatchJobKeysOlderThanSevenDaysAreGoneAndNewerOnesStay` | killed |
| M7 | claim ignores the paused-connection set | `DispatchJobRepositoryTest#claimPendingHoldsBackTheJobsOfPausedConnections` | killed |
| M8 | no step 2b | `DeliveryCredentialsTest#t2b_*`, `#theJobsConnectionAccountSignsIt`, the guard case | killed |
| M9 | `scopeProblem` skips the application axis | `ConnectionTest#scopeProblemNamesTheAxisThatReachesAcross`, the refusals test | killed |
| M10 | outbox forwards `DISPATCH_JOB` payloads verbatim | `HttpDispatcherTest#aDispatchJobObjectMetadataIsForwardedAsTheBatchesKeyValueList` | killed |
| M11 | no 100-character check | `#anIdempotencyKeyIsTrimmedBlankIsNoneAndOverlongIsRefused` | killed |
| M12 | a job's missing connection falls through to the application | `DeliveryCredentialsTest#t2b_aJobConnectionThatNoLongerExistsIsDeclinedNotReplaced` | killed |
| M13 | no purger step | `PurgerTest` | killed |
| M14 | key not trimmed | `#anIdempotencyKeyIsTrimmedBlankIsNoneAndOverlongIsRefused` | killed |
| M15 | `scopeProblem` lets a client-owned connection serve client-less work | `ConnectionTest`, the refusals test | killed |
| M16 | supplied-id check covers jobs that are not created | `#aRetryWithTheSameSuppliedIdAndKeyAnswersTheFirstJob` | killed |
| M17 | a blank key is a key | `#anIdempotencyKeyIsTrimmedBlankIsNoneAndOverlongIsRefused` | killed |

## Deviations from Go

- **Supplied ids and keys.** Java refuses a supplied `id` that already names a job (S3.3, 409
  `DUPLICATE_ID`); Go has no such rule (a repeated id is a second row). With a key, Java applies the
  check only to jobs that are actually created, so a retry that sends the same `id` and key answers
  the first job instead of 409. Both sit in one transaction with the key claims, so a 409 keeps no key.
- **The delivery-signing guard also covers the connection's account** (S3.2, Java only): a caller
  that is not the application owning the connection's service account gets 403 for naming it. Runs
  after the `CONNECTION_*` 400s, as the signing check already did for subscriptions.
- **Claimed keys are told from holders by the claim's `RETURNING`**, not by comparing ids as Go does,
  so a retry whose supplied `id` equals the holder's is still a repeat.
- `INVALID_IDEMPOTENCY_KEY` counts characters (`VARCHAR(100)`), Go counts bytes (`len`); the two
  differ only for a key with non-ASCII text.
- The outbox rewrite carries a non-string metadata value as Jackson's compact JSON text; Go keeps the
  value's raw bytes (including inner whitespace). A `null` value becomes `""` in both. Re-serialising
  the item keeps key order (Go re-marshals a `map`, which sorts keys).
- A batch whose `metadata` is an object is refused 400 `INVALID_JSON` as in Go; only the message
  text (Jackson's, not Go's `encoding/json`'s) differs.
- Key retention runs on the purger's minute tick (Go: a dedicated 10-minute ticker).
- The Java list (`GET /api/dispatch-jobs`) has no connection filter, so Go 086's read-table column is
  not adopted.

## Out of scope (noticed, not changed)

- The SDK copies of the lock and the Laravel / TypeScript / Java SDK changes for these fields (PENDING H).
- Go's `fn.dispatch` (function-created jobs) is the other user of `connection_id`; Java has no
  `fn.dispatch`, so the SDK routes are the only writer of the column here.
