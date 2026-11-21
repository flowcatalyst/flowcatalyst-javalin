> Mirroring is paused (2026-10-16); this port was the owner's exception. What Java is still missing
> from Go is in `PENDING.md` in this directory.

# Java mirror of Go's dispatch-job write permissions and payload edit (2026-11-21)

Source: Go branch `feat/payload-table` of `../flowcatalyst-go` (read at `88b1914e`): the
permission split of `ad37de21` (PENDING K1) and the payload edit of `29e8cb11` as it stands after
`9d31e4b7` gave it the payload-table shape (PENDING K5), with migrations 085 and 123. Read with
the Go hand-off `docs/java-handoff-2026-11-20-payload-table.md` sections 2.2 and 9.8, Go
`docs/wire-contract.md`, Go `docs/published/20-messaging-and-delivery.md` ("Edit payload") and the
Java requirement note `2026-10-19-dispatch-job-operator-tooling.md` sections 2 and 5 (whose K5
section is out of date in two places: the cap and the race's answer, both corrected below). The
owner asked for this port explicitly; everything else in `PENDING.md` stays paused, K2, K3, K4,
K6 and K7 included. Predecessors: `2026-11-21-payload-table.md` (its "no payload edit" rows now
point here) and `2026-11-21-stale-claim-takeover.md`. Specification in this repository:
`docs/spec/dispatchjob.md` §2.5 (the edit) and §3 (the permissions), `docs/spec/payload-store.md`
("Writers", "Request caps").

## What Go change this mirrors

| Go commit | Part | State in this port |
|---|---|---|
| `ad37de21` | the five write permissions, the seed, migration 085 | mirrored (V38) |
| `ad37de21` | requeue, cancel and complete gated each on its own permission | mirrored |
| `ad37de21` | `redrive-completed` checked by a requeue with `redriveCompleted` (K3) | **not mirrored** (K3): the permission is in the catalogue only, checked by nothing, held by no built-in role |
| `ad37de21` | the mandatory window (K2), the requeue status guard and redrive (K3) | not mirrored (pending) |
| `29e8cb11` | `PUT /{id}/payload` on both mounts, the operation, the event, audit masking | mirrored |
| `9d31e4b7` | the edit through the payload table (its own payload row with the switch on, `payload_id` cleared with it off), the cap of the largest payload, the previous payload resolved for the digest | mirrored |
| `9d31e4b7` (migration 123) | the event's two optional payload ids and their schema | mirrored (V39) |
| Go `transitionConflict` | a status that changes under the edit: 409 `STATUS_CHANGED` | mirrored for the edit; **not** for cancel and complete (below) |

## Changes

Not committed: the orchestrator reviews and commits. The Java commit is `EDIT_COMMIT_HASH`.

- `shared/auth/Permission.java`, `seed/Permissions.java`: `DISPATCH_JOB_REQUEUE`,
  `_REDRIVE_COMPLETED`, `_CANCEL`, `_COMPLETE`, `_EDIT_PAYLOAD` (the role editor's catalogue reads
  the enum, so all five show there).
- `seed/PlatformRoles.java`: `platform:messaging-admin` gains requeue, cancel, complete and
  edit-payload (Go's seed exactly; not redrive-completed).
- `V38__dispatch_job_write_permissions.sql` (Go 085's Up, statement for statement) and
  `V39__payload_edited_payload_ids.sql` (Go 123's Up, statement for statement), in
  `db/migration.index`.
- `dispatchjob/api/DispatchJobApi.java`: the three gates (below); `PUT {id}/payload` on `/api`
  (group `API_WRITE`) and `/bff`, body cap `payloadRequestMaxBytes`; `EditPayloadRequest`; the
  lifecycle's `StatusChangedException` answered 409 `STATUS_CHANGED`.
- `dispatchjob/operations/EditDispatchJobPayload.java`, `EditPayloadCommand.java` (new; the
  command is `AuditMasked` on `payload` and never prints it), `DispatchJobEvents`
  (`PAYLOAD_EDITED`, `DispatchJobPayloadEdited`).
- `dispatchjob/DispatchJob.java` (`editPayload`, the transition, 409 `NOT_EDITABLE`),
  `DispatchJobStatus.java` (`payloadEditable`), `DispatchJobRepository.java` (`payloads()`),
  `DispatchJobLifecycle.java` (`PAYLOAD_EDITABLE`, `PayloadEdit`, `prepareEdit`,
  `editPayloadWriter`, the two statements, `StatusChangedException`).
- `seed/PlatformEventTypes.java`, `PlatformEventSchemas.java`: the event type and its schema as
  after Go 123.
- `openapi.lock.json`: below.
- Comments only: `DispatchJobReaper` and `QueueMaintenance` no longer say the reaper owns the
  redrive of `PROCESSING` jobs.
- Docs: `docs/spec/dispatchjob.md` (§2.1, new §2.5, §3, §5, §6, §6.1, §7, §11),
  `docs/spec/payload-store.md`, `docs/spec/dispatch-seam.md` (§5's answer table brought in line
  with `dispatchjob.md` §2.3 and §2.4, and §8's gates), `PENDING.md`,
  `2026-11-21-payload-table.md`, `docs/STATUS.md`, this ledger. No role or permission spec in
  this repository lists permissions by role (`docs/spec/role.md` has none), so none was changed.

### The gates, before and after

| Route | Before | After |
|---|---|---|
| `POST /api/dispatch-jobs/requeue`, `/bff/dispatch-jobs/requeue` | `dispatch-job:view` | `dispatch-job:requeue` |
| `POST /api/dispatch-jobs/{id}/cancel`, `/bff/dispatch-jobs/{id}/cancel` | `dispatch-job:view` | `dispatch-job:cancel` |
| `POST /api/dispatch-jobs/{id}/complete` (`/api` only, as before) | `dispatch-job:view` | `dispatch-job:complete` |
| `PUT /api/dispatch-jobs/{id}/payload`, `/bff/dispatch-jobs/{id}/payload` | (no route) | `dispatch-job:edit-payload` |
| every read | `view` / `view-raw` | unchanged |

### The permissions in the built-in roles

| Role | requeue | cancel | complete | edit-payload | redrive-completed |
|---|---|---|---|---|---|
| `platform:super-admin` (`platform:*:*:*`) | yes | yes | yes | yes | yes (the wildcard only) |
| `platform:messaging-admin` | yes | yes | yes | yes | no |
| `platform:viewer` (holds `view`) | no | no | no | no | no |
| every other built-in role | no | no | no | no | no |

Catalogue counts: role-permission grants 214 → 218 (`PlatformCatalogueTest`, `SeederTest`); event
types and their schemas 140 → 141; roles 18, unchanged. `SeederTest`'s fixture
(`go-seed-expected.tsv`) gains the four `perm` rows and the `payload-edited` eventtype and schema
rows, read from Go's seed source (not re-dumped).

### The two write statements

With `FC_PAYLOAD_TABLE_WRITES` on, after the new payload was prepared before the transaction (it
may be offloaded to the store):

```sql
WITH edited AS (UPDATE msg_dispatch_jobs j SET payload = NULL, payload_id = ?, payload_content_type = ?,
                       updated_at = GREATEST(?, j.updated_at + interval '1 microsecond')
                 WHERE j.id = ? AND j.created_at = ? AND j.status || '' IN ('PENDING', 'FAILED', 'ERROR')
                 RETURNING j.created_at),
     p AS (INSERT INTO msg_payloads (id, created_at, data, ref, size)
           SELECT ?::varchar, edited.created_at, ?::text, ?::text, ?::integer FROM edited)
SELECT count(*)::int FROM edited
```

With it off:

```sql
UPDATE msg_dispatch_jobs j SET payload = ?, payload_id = NULL, payload_content_type = ?,
       updated_at = GREATEST(?, j.updated_at + interval '1 microsecond')
 WHERE j.id = ? AND j.created_at = ? AND j.status || '' IN ('PENDING', 'FAILED', 'ERROR')
```

Either matching no row throws `DispatchJobLifecycle.StatusChangedException` from the unit of
work's writer: the transaction rolls back (no event, no audit row, no payload row) and the route
answers 409 `STATUS_CHANGED`.

### A claim that read the old payload

As Go arranges it: the edit moves `updated_at`, and the scheduler's mark-`QUEUED` is optimistic
on the version its claim read, so a claim that read the job before the edit (and published its
message) is refused; the job stays `PENDING`, and the delivery of that message, or of the next
claim's, reads the job and its new payload afresh. Shown by
`DispatchJobPayloadEditTest.switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal` (the stale
mark refused, a fresh one accepted, then the delivery posts the new bytes). A `QUEUED` or
`PROCESSING` job cannot be edited, so the stale-claim takeover, which reloads and resolves the job
again, never meets an edit. `updated_at` moves by `GREATEST(now, updated_at + 1 µs)`, not Go's
`NOW()`, so it moves even if the clock stepped back.

**Left open, as in Go:** a delivery that read a `PENDING` job and resolved its payload (a message
published before mark-`QUEUED` ran) and claims it after an edit committed in between delivers the
payload it read: `ResolvedJob` is resolved before the claim, and `claimForDelivery` is guarded on
the status only. The window is the time between the delivery's read and its claim (a store read at
most). Closing it needs the delivery claim to be optimistic on the version it read and the lost
claim to read again: a change to the delivery path, not made here. Not pinned by a test.

### OpenAPI lock

Added, copied from Go's lock where identical: the path `/api/dispatch-jobs/{id}/payload` with
operation `put` `editDispatchJobPayload` (path `id`, body `EditPayloadRequest`, 200
`DispatchJobResponse`, default `ErrorModel`, summary and tag as Go's), without Go's `x-sdk: admin`
(this lock has no `x-sdk` anywhere, PENDING F); and the component `EditPayloadRequest` exactly as
Go's (`payload` required, `minLength 1`, Go's description; `payloadContentType`;
`additionalProperties: true`; `$schema`). The `/bff` twin is not in the lock, as no `/bff` route
is. Nothing else changed. `tools/sdk-drift.sh` was not run (PENDING H).

## Migrations, and what an operator does

- **V38 (Go 085)**: every database this port serves needs it; the platform runs it at start. On a
  database that existed before it, every role holding `platform:messaging:dispatch-job:view`
  except `platform:viewer` (the built-in `platform:messaging-admin`, custom roles, application
  roles) gains requeue, cancel, complete and edit-payload, once; `redrive-completed` goes to
  nobody. A database Go already took to 085 changes nothing. Data only, a few rows of
  `iam_role_permissions`. To see who will gain the writes before deploying:
  `SELECT r.name FROM iam_roles r JOIN iam_role_permissions p ON p.role_id = r.id WHERE
  p.permission = 'platform:messaging:dispatch-job:view' ORDER BY 1;`
- **V39 (Go 123)**: changes something only on a database a Go seed wrote before Go 123 (it holds
  the payload-edited 1.0 schema without the two ids, which the seeder never replaces); there it
  replaces that schema while it is still exactly what the Go seed wrote. On a database only this
  port has seeded it changes nothing: the seeder adds the event type with the new schema at the
  next start. Idempotent; a hand-changed schema is left alone.
- **Tokens must be minted again.** Permissions are copied into a token when it is minted. Until a
  user signs in again, or a service account mints a new token, a token minted before V38 lacks the
  four write permissions, and since the gates moved off `view` it is refused 403
  `PERMISSION_REQUIRED` on requeue, cancel and complete (it never had the edit). A token carrying
  `platform:*:*:*` is unaffected. Automation that requeues, cancels or completes jobs through the
  API with a service account (custom roles holding `view`) must mint a new token after the
  deploy.
- **The SPA**: this port's console offers requeue, cancel and complete to anyone who can see the
  dispatch-job pages; after the change a `platform:viewer` user sees the buttons and gets a 403.
  It has no payload edit dialog (below).

## Tests (mutation-checked)

Go tests ported, by Go name:

| Go test | Java home |
|---|---|
| `operations/edit_payload_pg_test.go` `TestEditDispatchJobPayload_EditableStatuses` | `DispatchJobPayloadEditTest#editsAnEditableJobAndTouchesNothingElse`, `#refusesAJobThatIsBeingDeliveredOrIsHistory` (also `IN_PROGRESS`, and no event or audit on a refusal) |
| `_NotFound` | `#anUnknownJobIsNotFound` |
| `_Validation` | `#theJsonRuleFollowsTheEffectiveContentType`, `#theStatusIsCheckedBeforeTheJson` |
| `_ResourceScope` | `#aClientCallerEditsItsOwnClientsJobsOnly` (404, not Go's 403) |
| `_AuditHoldsNoPayload` | `#neitherTheEventNorTheAuditRowHoldsThePayload` (reads `msg_events.data` and `aud_logs.operation_json` as stored; the masked value is `***`) |
| `edit_payload_test.go` `TestEditPayloadValidate`, `TestIsJSONType`, `TestDigest` | `EditDispatchJobPayloadTest` (the table, plus byte-versus-character size, surrogates, NUL, the 100-byte content type, the order of the checks, the given cap) |
| `edit_payload_shape_pg_test.go` `TestEditDispatchJobPayload_PreviousPayloadOfTheNewShape` | `DispatchJobPayloadEditTest#anOffloadedPreviousPayloadIsReadForTheAudit`, `#aStoreThatCannotBeReadRefusesTheEdit`, `#aPayloadThatIsGoneDoesNotBlockTheEdit` (also with no store configured) |
| `edit_payload_write_pg_test.go` `TestEditPayload_NewShapeGivesTheJobItsOwnRow` | `#switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal` (own row under the job's `created_at`, sibling and event keep the original, the stale mark-`QUEUED` refused, delivery posts the new bytes and the sibling's the original) |
| `TestEditPayload_CapIsTheLargestPayload` | `#switchOnOffloadsALargeEditAndItResolves` (300 KiB, offloaded, resolves and delivers), `#anEditOverTheLargestPayloadIsRefused`, `#anEditTheStoreCannotTakeIsRefusedForNow` |
| `TestEditPayload_SwitchOffClearsThePayloadID` | `#switchOffWritesTheColumnAndClearsThePayloadId` (delivered bytes the edited ones) |
| `TestEditPayload_AuditPayloadIDsOfALegacyJob` | `#theEventNamesThePayloadRowsReplacedAndMade` (all four combinations of previous shape and switch, every field read back) |
| `api/edit_payload_pg_test.go` `TestEditPayload_HTTP` | `DispatchJobPayloadEditApiTest` (both mounts, content type, 409, empty payload on each mount, `PAYLOAD_NOT_JSON`, 404, 403, scope as 404, plus the body cap, 500 `PAYLOAD_STORE_UNAVAILABLE`, an offloaded answer, 409 `STATUS_CHANGED`) |
| `seed/payload_edited_test.go` | `PayloadEditedEventTest#theDataValidatesInEveryShapeAndCarriesOnlyTheIdsSet`, `#theSchemaStaysClosedSoThePayloadCannotBeAdded`, `#theStoredEventValidatesInEveryCombination` (the event the operation stored, four combinations) |
| `seed/payload_edited_pg_test.go` `TestMigration123_PayloadEditedPayloadIDs` | `PayloadEditedEventTest#theMigrationWritesTheSeedsSchemaOverWhatAGoSeedWrote`, `#replacesAGoSeedsSchemaOnlyWhileItIsWhatThatSeedWrote`, `#isANoOpOnADatabaseThisPortSeeded` (no Down in Flyway) |
| `migrate/dispatch_job_write_permissions_pg_test.go` `TestMigration085_...` | `DispatchJobWritePermissionsMigrationTest` (no Down in Flyway) |
| `api/window_guard_pg_test.go` `TestPermissionMatrix` | `DispatchJobWritePermissionsTest` (requeue, cancel, complete, edit; the redrive half is K3) |
| `seed/roles_test.go` `TestDispatchJobWritePermissionsInBuiltInRoles`, `shared/bff/roles_test.go` `TestBuiltinPermissionsListTheDispatchJobWriteActions` | `PlatformCatalogueTest#dispatchJobWritePermissionsInBuiltInRoles` |

New beyond Go: `DispatchJobTest` (the transition, every status, the guard and the aggregate agree
on every stored status), the statement's status guard under a race
(`DispatchJobPayloadEditTest#aJobThatLeavesTheEditableStatusesBeforeTheWriteIsNotEdited`, both
shapes: the unit of work's connection is taken after the scheduler marked the job `QUEUED`).

Existing tests changed, and why:

- `DispatchJobApiTest`: the requeue, cancel and complete tests ran as a client caller holding
  only `view`; they now run as `OPERATOR_A` (view and the three writes). The two gate tests are
  renamed (`requeueRequiresTheRequeuePermissionAndTheIdsField`,
  `cancelAndCompleteRequireTheirOwnPermissions`) and now assert that `view` alone is refused.
- `PlatformCatalogueTest`, `SeederTest`, `EmittedEventSchemaTest`: the counts (218 grants, 141
  event types and schemas), the emitter and the two optional fields of the new event.
- `go-seed-expected.tsv`: the rows above and a header note.
- `MigratorTest`, `GoAdoptionTest`: 39 migrations (on the goose fixture V38 and V39 are no-ops: it
  has no roles and no event types). `SchemaFingerprintTest` needs no change: both are data only.
- `LockfileTest`: the lock's counts, 189 paths and 255 operations (one more of each).
- `RouteGroupTest`: `PUT /api/dispatch-jobs/{id}/payload` pinned as `API_WRITE` beside the other
  routes `registerAt` mounts through a variable prefix.

Mutants, applied by a script that replaced one string in the main code or migration, ran the
named tests through the reactor (`mvn -o -q -pl server -am test -Dtest=... -Dsurefire.timeout=600`)
and restored the file. All 44 were killed. The first form of C1 (an invalid statement) was killed
only by the migration failing, so it was replaced by the one below, killed by the assertions.

| # | Mutant | Killing tests (first failures) | Result |
|---|---|---|---|
| K1 | edit gate is view | `DispatchJobPayloadEditApiTest#outOfScopeIsTheSame404AsMissing`, `DispatchJobPayloadEditApiTest#theEditNeedsItsOwnPermission` | killed |
| K2 | requeue gate is view | `DispatchJobApiTest#requeueRequiresTheRequeuePermissionAndTheIdsField`, `DispatchJobWritePermissionsTest#eachWritePermissionAllowsExactlyItsOwnWrite`, `DispatchJobWritePermissionsTest#theBuiltInRolesAsSeeded` | killed |
| K3 | cancel gate is view | `DispatchJobApiTest#cancelAndCompleteRequireTheirOwnPermissions`, `DispatchJobWritePermissionsTest#eachWritePermissionAllowsExactlyItsOwnWrite`, `DispatchJobWritePermissionsTest#theBuiltInRolesAsSeeded` | killed |
| K4 | complete gate is view | `DispatchJobApiTest#cancelAndCompleteRequireTheirOwnPermissions`, `DispatchJobWritePermissionsTest#eachWritePermissionAllowsExactlyItsOwnWrite`, `DispatchJobWritePermissionsTest#theBuiltInRolesAsSeeded` | killed |
| K5 | complete gate is cancel | `DispatchJobWritePermissionsTest#eachWritePermissionAllowsExactlyItsOwnWrite` | killed |
| K6 | messaging-admin lacks edit-payload | `DispatchJobWritePermissionsTest#theBuiltInRolesAsSeeded`, `PlatformCatalogueTest#dispatchJobWritePermissionsInBuiltInRoles`, `PlatformCatalogueTest#roleCatalogueShape` | killed |
| K7 | viewer gains requeue in the seed | `DispatchJobWritePermissionsTest#theBuiltInRolesAsSeeded`, `PlatformCatalogueTest#dispatchJobWritePermissionsInBuiltInRoles`, `PlatformCatalogueTest#roleCatalogueShape` | killed |
| K8 | V38 viewer exclusion dropped | `DispatchJobWritePermissionsMigrationTest#grantsTheFourWritesToEveryViewHolderButTheViewerOnceAndRedriveToNoOne` | killed |
| K9 | V38 view filter dropped | `DispatchJobWritePermissionsMigrationTest#grantsTheFourWritesToEveryViewHolderButTheViewerOnceAndRedriveToNoOne` | killed |
| K10 | V38 grants redrive-completed | `DispatchJobWritePermissionsMigrationTest#grantsTheFourWritesToEveryViewHolderButTheViewerOnceAndRedriveToNoOne` | killed |
| K11 | V38 leaves out complete | `DispatchJobWritePermissionsMigrationTest#grantsTheFourWritesToEveryViewHolderButTheViewerOnceAndRedriveToNoOne` | killed |
| E1 | QUEUED editable in memory | `DispatchJobTest#editPayloadOnlyWhileNotBeingDeliveredAndNotHistory`, `DispatchJobTest#theStatementGuardsTheSameStatusesTheAggregateEdits`, `DispatchJobPayloadEditTest#refusesAJobThatIsBeingDeliveredOrIsHistory` | killed |
| E2 | guard drops ERROR | `DispatchJobTest#theStatementGuardsTheSameStatusesTheAggregateEdits`, `DispatchJobPayloadEditTest#editsAnEditableJobAndTouchesNothingElse` | killed |
| E3 | column statement has no status guard | `DispatchJobPayloadEditApiTest#aStatusChangeUnderTheEditAnswers409StatusChanged` | killed |
| E4 | row statement has no status guard | `DispatchJobPayloadEditTest#aJobThatLeavesTheEditableStatusesBeforeTheWriteIsNotEdited` | killed |
| E5 | matched count not checked | `DispatchJobPayloadEditApiTest#aStatusChangeUnderTheEditAnswers409StatusChanged` | killed |
| E6 | switch off keeps payload_id | `DispatchJobPayloadEditTest#aPayloadThatIsGoneDoesNotBlockTheEdit`, `DispatchJobPayloadEditTest#switchOffWritesTheColumnAndClearsThePayloadId` | killed |
| E7 | the edit does not move updated_at (`COALESCE(j.updated_at, ?)`) | `DispatchJobPayloadEditTest#switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal` | killed |
| E8 | the payload row inserted under the job's created_at minus 1 s | `DispatchJobPayloadEditTest#switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal`, `DispatchJobPayloadEditTest#switchOnOffloadsALargeEditAndItResolves`, `DispatchJobPayloadEditTest#theEventNamesThePayloadRowsReplacedAndMade` | killed |
| E9 | prepareEdit ignores the switch (always column) | `DispatchJobPayloadEditTest#anEditTheStoreCannotTakeIsRefusedForNow`, `DispatchJobPayloadEditTest#switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal`, `DispatchJobPayloadEditTest#switchOnOffloadsALargeEditAndItResolves` | killed |
| E10 | prepareEdit writes a row with the switch off | `DispatchJobPayloadEditTest#aClientCallerEditsItsOwnClientsJobsOnly`, `DispatchJobPayloadEditTest#anEditOverTheLargestPayloadIsRefused`, `DispatchJobPayloadEditTest#editsAnEditableJobAndTouchesNothingElse` | killed |
| E11 | the edit resets attempts | `DispatchJobTest#editPayloadChangesThePayloadAndContentTypeOnly` | killed |
| A1 | payload not masked in the audit | `DispatchJobPayloadEditTest#neitherTheEventNorTheAuditRowHoldsThePayload`, `DispatchJobPayloadEditTest#theEventNamesThePayloadRowsReplacedAndMade` | killed |
| A2 | previousPayloadId written empty when null | `DispatchJobPayloadEditTest#theEventNamesThePayloadRowsReplacedAndMade`, `PayloadEditedEventTest#theDataValidatesInEveryShapeAndCarriesOnlyTheIdsSet` | killed |
| A3 | previousPayloadId never named | `DispatchJobPayloadEditTest#anOffloadedPreviousPayloadIsReadForTheAudit`, `DispatchJobPayloadEditTest#switchOffWritesTheColumnAndClearsThePayloadId`, `DispatchJobPayloadEditTest#switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal` | killed |
| A4 | payloadId never named | `DispatchJobPayloadEditTest#switchOnGivesTheJobAPayloadRowOfItsOwnAndLeavesTheOriginal`, `DispatchJobPayloadEditTest#switchOnOffloadsALargeEditAndItResolves` | killed |
| A5 | previous/new content type swapped | `DispatchJobPayloadEditTest#theEventNamesThePayloadRowsReplacedAndMade` | killed |
| P1 | store failure treated as missing | `DispatchJobPayloadEditApiTest#aStoreThatCannotBeReadAnswers500` | killed |
| P2 | missing payload refuses the edit | `DispatchJobPayloadEditTest#aPayloadThatIsGoneDoesNotBlockTheEdit` | killed |
| P3 | previous digest over the new payload | `DispatchJobPayloadEditTest#anOffloadedPreviousPayloadIsReadForTheAudit` | killed |
| V1 | size counted in characters | `EditDispatchJobPayloadTest#validateRefusesWithGosCodes` | killed |
| V2 | a constant cap, not the service | `DispatchJobPayloadEditApiTest#theBodyCapIsTheSinglePayloadRequestCap` | killed |
| V3 | trailing content accepted as JSON | `DispatchJobPayloadEditTest#theJsonRuleFollowsTheEffectiveContentType`, `EditDispatchJobPayloadTest#isJsonIsExactlyOneValue` | killed |
| V4 | +json not a JSON type | `EditDispatchJobPayloadTest#isJsonTypeIsApplicationJsonOrAJsonSuffix` | killed |
| V5 | no JSON check in execute | `DispatchJobPayloadEditApiTest#notJsonUnderAJsonContentTypeIsRefused` | killed |
| V6 | NUL accepted | `EditDispatchJobPayloadTest#theChecksRunInGosOrder`, `EditDispatchJobPayloadTest#validateRefusesWithGosCodes` | killed |
| V7 | content type of 101 bytes accepted | `EditDispatchJobPayloadTest#validateRefusesWithGosCodes` | killed |
| V8 | unpaired low surrogate accepted | `EditDispatchJobPayloadTest#validateRefusesWithGosCodes` | killed |
| S1 | no scope check (findById) | `DispatchJobPayloadEditApiTest#outOfScopeIsTheSame404AsMissing` | killed |
| H1 | status change not mapped to 409 | `DispatchJobPayloadEditApiTest#aStatusChangeUnderTheEditAnswers409StatusChanged` | killed |
| H2 | no body limit on the edit route | `DispatchJobPayloadEditApiTest#theBodyCapIsTheSinglePayloadRequestCap` | killed |
| H3 | the edit only on /api | `DispatchJobPayloadEditApiTest#anEmptyPayloadIsRefusedOnBothMounts`, `DispatchJobPayloadEditApiTest#bothMountsEditAndAnswerTheJobReloaded`, `DispatchJobPayloadEditApiTest#theBodyCapIsTheSinglePayloadRequestCap` | killed |
| C2 | payloadId required in the seed schema | `EmittedEventSchemaTest#eachSchemaAdmitsTheDataItsEventEmits`, `PayloadEditedEventTest#replacesAGoSeedsSchemaOnlyWhileItIsWhatThatSeedWrote`, `PayloadEditedEventTest#theDataValidatesInEveryShapeAndCarriesOnlyTheIdsSet` | killed |
| C1 | V39 overwrites a changed schema (the old-schema condition removed) | `PayloadEditedEventTest#replacesAGoSeedsSchemaOnlyWhileItIsWhatThatSeedWrote`, `#isANoOpOnADatabaseThisPortSeeded`, `#theMigrationWritesTheSeedsSchemaOverWhatAGoSeedWrote` | killed |

## Deviations from Go

- **Out of scope is 404** `DispatchJob_NOT_FOUND`, byte-identical to a missing job (ruling PR-3);
  Go answers 403 `SCOPE_FORBIDDEN`.
- **A NUL is refused** in validation (400 `PAYLOAD_NOT_UTF8`) whatever the switch; Go refuses it
  only with the switch on (`prepare`), and with it off its write would fail in Postgres. The
  "not UTF-8" check is, in Java, an unpaired surrogate (a JSON body can carry `\ud800`).
- **The event's `status`** of a job stored with the legacy `ERROR` is `FAILED` (this port reads
  `ERROR` as `FAILED`); Go writes `ERROR`. The stored status is not changed by the edit in either.
- **`updated_at`** moves by `GREATEST(now, updated_at + 1 µs)` instead of `NOW()`.
- **The JSON check** is the shared mapper's streaming parser: like Go's `json.Valid` it takes
  exactly one value and a repeated key; unlike it, Jackson's stream read limits apply (on number
  length, nesting depth and string length), so a payload past one of them is refused as
  `PAYLOAD_NOT_JSON` (the limits' values were not checked here).
- **The OpenAPI operation** has no `x-sdk` tag (PENDING F).
- **Cancel and complete** still answer their own race (the job left `FAILED` between the read and
  the write) with a 500 (`PERSIST`, their writer's `IllegalStateException`); Go's
  `transitionConflict` answers 409 `STATUS_CHANGED` for them too. Not changed here.

## Not verified

- No Go test was run, and Go and Java were not run against one shared database: the Go behaviour
  is from reading the code and its tests.
- No deployed or dev database was migrated; V38 and V39 ran on embedded scratch databases only.
- The read-then-claim window above is described from the code, not shown by a test.
- No native build; the SPA was not built or run.
- The parity harness's scenario run (`ParityRunTest`) skipped itself (no Go toolchain given), so
  the dispatch-jobs scenario was not replayed against Go.

## What the SPA would need (not done: `frontend/` is out of scope)

`tools/frontend-drift.sh` against the Go branch reports, in the dispatch-jobs area: Go-only
`PayloadEditDialog.vue`, `payloadEdit.ts`, `jobDetail.ts` and the tests
`dispatch-jobs-payload-edit.test.ts`, `dispatch-job-write-permissions.test.ts`; differing
`api/dispatch-jobs.ts`, `DispatchJobDetailDrawer.vue`, `DispatchJobListPage.vue`,
`utils/dispatch-job-permissions.ts`, `api/generated/types.gen.ts` (plus the K2, K3, K4, K6 files:
`RequeueByFilterDialog.vue`, `RedriveConfirmStep.vue`, `jobWindow.ts`, `jobFilters.ts`, ...). For
K1 and K5 alone the SPA needs: the five permission codes in `utils/dispatch-job-permissions.ts`
and the actions shown only to a holder (requeue, cancel, complete, edit); the drawer's edit
dialog calling `PUT /bff/dispatch-jobs/{id}/payload` with `{payload, payloadContentType?}`,
showing `PAYLOAD_NOT_JSON`, `PAYLOAD_TOO_LARGE`, `NOT_EDITABLE` and `STATUS_CHANGED` inline and
refreshing the row from the job answered; `types.gen.ts` regenerated from this lock (never Go's).
Merge by hand, not with `pull-frontend-from-go.sh` (PENDING K7).
