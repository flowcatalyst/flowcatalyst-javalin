> Mirroring is paused (2026-10-16); this port was the owner's exception. What Java is still missing
> from Go is in `PENDING.md` in this directory.

# Java mirror of Go's payload table, payload store and request caps (2026-11-21)

Source: Go branch `feat/payload-table` of `../flowcatalyst-go` and its hand-off
`docs/java-handoff-2026-11-20-payload-table.md` (sections 1 to 15), with Go
`docs/wire-contract.md` (the three sections of 2026-11-20 on payloads and request caps, and "The
payload store's health") and `docs/environment-variables.md` ("Payload store", "Turning payload
storage on"). The owner asked for this port explicitly; everything else in `PENDING.md` stays
paused. Predecessor: `2026-11-12-security-scan-fixes.md` (a requirements record, not mirrored).
Specification in this repository: `docs/spec/payload-store.md`.

## What Go change this mirrors

| Go commit | Subject |
|---|---|
| `76a528ec` | payloads: a payload table and its store (migration 122) |
| `aa2f7cc0` | outbox processor: a batch is cut by bytes, and a 413 is split |
| `9d31e4b7` | payloads: events and dispatch jobs read and write through the payload table |
| `15bf23da` | payloads docs: the wire contract, the operator's steps and the hand-off for the ports |
| `8d39b417` | payloads: golden vectors for the reference and the codec |
| `88b1914e` | payloads: the vectors test reads a port's file through PAYLOAD_VECTORS_FILE |

## Changes

Five commits on Java branch `feat/payload-table`, not pushed:

| Java commit | Slice | What |
|---|---|---|
| `42bcecb8` | 1 | V37 (Go 122), the partition manager keeps `msg_payloads`, package `platform.shared.payloadstore` (reference, zstd codec on aircompressor's pure-Java code, segments, file and S3 stores, the table's reads and writes, cache, configuration, metrics); a bad `FC_PAYLOAD_*` stops the platform |
| `a754ff0a` | 2 | Readers and delivery accept both shapes: lists join the payload row and never call the store (`dataSize`, `dataOffloaded`), reads of one record resolve (`dataUnavailable`, `payloadUnavailable`), `/sign` 409 `PAYLOAD_MISSING` / 500 `PAYLOAD_UNAVAILABLE`, delivery resolves before the claim (503 with nothing moved; `FAIL_UNDELIVERED` for a payload that is gone) |
| `19c0561b` | 3 | The writers behind `FC_PAYLOAD_TABLE_WRITES`: event ingest (bytes as sent), function events, the platform sink (inline, in the use case's transaction), direct jobs, the projection and the fan-out by row shape; refusals per slot; fcdev `fresh` truncates `msg_payloads` |
| `a2780822` | 4 | Per-route body caps (`FC_INGEST_BATCH_MAX_BYTES`, the single-payload cap), `413 BODY_TOO_LARGE` on every route, the per-item largest payload whatever the switch, the outbox processor's cut by `FC_OUTBOX_MAX_REQUEST_BYTES` and its 413 split |
| `2f219767` | 5 | Health (`GET /health/payload-store`, `payload_store` in `/ready`, the start-up check), the file store's clean-up by the partition manager, this ledger and the documentation |

Slice 5 in detail:

- `platform/shared/payloadstore/PayloadHealth.java` (new): the recorded outcomes, the 300-second
  window, the report (`NOT_CONFIGURED`, `UP`, `DEGRADED`) as Go's JSON.
- `PayloadService`: records a segment write and a range read (success, or failure `put` / `get`;
  a missing object, a short, damaged or undecodable range count as an answer), `health()`,
  `checkAtStartup()` called by `open`.
- `ObjectStore.startupCheck()` (new abstract member, sealed outcome `Proven` / `Unproven` /
  `Failed`): `FileObjectStore` makes its directory and writes and removes a temporary file;
  `S3ObjectStore` resolves its credential chain on a virtual thread for at most 5 seconds and
  reports only a failure.
- `PayloadHealthRoute.java` (new): `GET /health/payload-store`, group `NO_DB`, no credentials,
  always 200, `Cache-Control: no-store`; mounted by `Server.buildApiAndReaper` beside `/health`
  in platform mode only. `Server.ApiAndReaper` carries the payload service out, and
  `Server.start` hands its status to the metrics listener (`Metrics.Running.reportPayloadStore`),
  which was bound before it existed. `Metrics.ready` puts `payload_store` between `outbox` and
  `platform` (Go's key order) and never changes `status` or the 200.
- `PayloadExpirer.java` (new; `SLACK_DAYS = 35`, `forStore` builds a store only for `file://`),
  implemented by `FileObjectStore.removeExpired` only. `PartitionManager` takes an optional
  expirer and runs `expirePayloads` after the parents on every pass (`payloadCutoff`: the
  `msg_payloads` retention plus 35 days, as a UTC date); `StreamProcessor.Settings` gains
  `payloadStore` (`FC_PAYLOAD_STORE`) and `start` opens the expirer where it builds the partition
  manager. `S3ObjectStore` says in its documentation that the bucket's lifecycle rule cleans it.
- Stale comments: `Server.buildApiAndReaper` ("nothing on a request path calls it yet"),
  `EventPayloadReadTest` and `DispatchJobPayloadReadTest` ("no writer produces the new shape
  yet").
- Docs: `docs/spec/payload-store.md` (status, the configuration reference, a 403 from S3, health,
  clean-up, the operator's steps, differences), `docs/spec/stream.md` (§6 and the table),
  `PENDING.md`, `docs/STATUS.md`, this ledger.

**Migration.** Go 122 = Java `V37__payload_table.sql`, statement for statement (`lock_timeout
5s`, the table, one partition per month any of `msg_events` / `msg_dispatch_jobs` has, three
nullable `payload_id` columns, no index). Counts in `MigratorTest`, `GoAdoptionTest`,
`SchemaFingerprintTest` moved in slice 1. **Go 123 was not mirrored here**: it changes only the
seeded schema of `platform:messaging:dispatch-job:payload-edited` for the payload edit, which
this port did not have then (PENDING K5, and K1 for its permission). It is now V39, with the
edit: `2026-11-21-payload-edit.md`. Slice 5 has no migration.

**Wire.** New: `GET /health/payload-store` and `payload_store` in the metrics listener's
`/ready`. Neither is in the OpenAPI lock: `/health*` is outside the lockfile by prefix
(`LockfileCoverageTest`), as in Go ("Not in the OpenAPI document"). The lock was changed only by
slice 2 (`dataSize`, `dataOffloaded`, `dataUnavailable`, `payloadUnavailable`).

## What was mirrored, section by section

| Hand-off section | State in this port |
|---|---|
| 1 What changes | Done as Go, within the scope below (no `dispatch.create`, no ingestion runtime; the edit came later, `2026-11-21-payload-edit.md`). |
| 2.1 Migration 122 | Done as Go: V37. The partition manager keeps `msg_payloads` at the global retention. |
| 2.2 Migration 123 | Not applicable here: it serves only the payload edit. Mirrored with the edit as V39: `2026-11-21-payload-edit.md`. |
| 2.3 The payload row rule | Done as Go (owner's `created_at`, one of `data` / `ref`, `size`, UTF-8 without NUL). |
| 3 The reference | Done as Go (`PayloadRef`, `PayloadRefTest`). |
| 4.1 to 4.3 Keys, segments, codec | Done with a stated difference: zstd frames are written by aircompressor's pure-Java compressor at level 3 (Go: klauspost at its default). The level is not part of the contract; Go's reader was run over Java-written vectors. |
| 4.4 Reading one payload | Done as Go, including the 403 rule: a 403 is a store failure, never a missing object. Decoding writes into a buffer of exactly the row's `size`. |
| 4.5 Cache | Done as Go. |
| Golden vectors | Done as Go: `PayloadVectorsTest` resolves Go's file unchanged and writes `server/target/payload_vectors_java.json` for Go's `PAYLOAD_VECTORS_FILE` run. |
| 5 Configuration | Done as Go: every variable, default and rule; `FC_OUTBOX_MAX_REQUEST_BYTES` with the outbox processor. |
| 6 Errors | Done as Go. `PAYLOAD_NOT_UTF8` came with the edit (`2026-11-21-payload-edit.md`). |
| 7 Readers | Done with stated differences, known and accepted: `/bff/debug/events/{id}` is not client-scoped (Go's is); the event list orders by `created_at` only. |
| 8 Delivery | Done with stated differences: a database load failure answered 500 where Go answers 503 (since answered 503 on the owner's ruling of 2026-11-22, `2026-11-22-owner-rulings.md`). The second resolution after a stale-claim takeover, absent from this port at first, came with the takeover itself: `2026-11-21-stale-claim-takeover.md`. |
| 9 Writers | 9.1 done with stated differences: no duplicate query before the insert (the bare `ON CONFLICT` only); the routes refuse an event without data, as Go's do (`data is required`), but an event built in memory with no data stores the text `null` (what its legacy JSONB held) where Go's prepare gives `{}`; 9.2 to 9.5 done as Go (the sink stores `{}`); 9.6 the function events done (refused per slot, the route being a batch here), `dispatch.create` not applicable (PENDING C); 9.7 not applicable (no ingestion runtime); 9.8 not applicable here (no payload edit then), since mirrored: `2026-11-21-payload-edit.md`. |
| 10 Retention and clean-up | Done as Go (slice 5), with the small differences listed below. |
| 11 Request caps and 413 | Done as Go for every route this port had (the edit routes came later with their cap, `2026-11-21-payload-edit.md`); 413 `BODY_TOO_LARGE` on every route. The open risk of buffering before authentication is below. |
| 12 The outbox processor | Done with a stated difference: a single row's terminal `PAYLOAD_TOO_LARGE` is stored without Go's `[blocking] ` marker (this port's processor has no marker; the group is `BLOCKED` the same). |
| 13 Health and metrics | Done (slice 5) with the differences listed below. Every declared series is recorded on its path (checked: `offloaded`, both `form`s, put and get timings, `errors{put,get}`, inline fallback, cache hits, missing). |
| 14 Not built | Not applicable: none of it is built here either (one segment per client per request, no per-client threshold, no shorter payload retention, no column-dropping migration, no S3 deletion or lifecycle by the platform, no console page). |
| 15 Differences from the design | Mirrored where in scope (the largest payload, `PAYLOAD_NOT_TEXT`, no `PAYLOAD_STORE_NOT_CONFIGURED` code, `{}` for the sink's empty data, the single-route caps and 413, 503 / `INTERNAL_ERROR`, the outbox's own byte cap, the segment's write date, `prepare` without a transaction, health, the clean-up's slack, validation). Not applicable here: the edit's items (since mirrored, `2026-11-21-payload-edit.md`). The second resolution after a takeover: built with the takeover (`2026-11-21-stale-claim-takeover.md`). |

Small items found missing in the completeness pass and fixed in slice 5: the stale comments
above; the configuration reference (`payload-store.md` now documents every `FC_PAYLOAD_*`,
`FC_INGEST_BATCH_MAX_BYTES` and `FC_OUTBOX_MAX_REQUEST_BYTES` with defaults and rules, and the
retention variable's effect on the store). This port has no single environment-variable reference
like Go's `docs/environment-variables.md`; the payload store's variables live in that spec, the
outbox's in `outbox.md` §4 and §6a.

## Tests (mutation-checked)

Each slice's mutants were applied to the main code, the named tests run through the reactor, and
the file restored; the full mutant tables of slices 1 to 4 were reported per slice to the
orchestrator and are not repeated here. The load-bearing mutants re-derivable from the test names:

- **Slice 1.** `PayloadServicePrepareTest` (one segment per client; the threshold exactly stays,
  one byte more goes; threshold 0 stops offloading; too large with a store is permanent; a store
  failure falls back where the payload fits; the store is written before any row is returned;
  `prepareInline` never calls the store), `PayloadServiceResolveTest` (checksum, size and range
  mismatches are missing, not unavailable; an object gone is missing; a malformed reference is
  missing; a store failure is unavailable; no store is not configured; the cache serves the
  second read; inline payloads are not cached), `PayloadRefTest`, `PayloadCodecTest` (a decode
  bounded by the size even when the frame states none), `PayloadConfigTest`, `PayloadCacheTest`
  (byte bound, LRU, the eighth, own copies), `PayloadVectorsTest` (every Go reference resolves),
  `PayloadRepositoryTest` (the CHECK, the owner's partition), `FileObjectStoreTest`,
  `S3ObjectStoreTest` (prefix, inclusive range, the not-found answers, 416, a 403 a failure),
  `PartitionManagerTest.passKeepsThePayloadTable`, `ServerTest.aBadPayloadSettingStopsThePlatformStart`.
- **Slice 2.** `EventPayloadReadTest`, `EventPayloadApiTest`, `DispatchJobPayloadReadTest`,
  `DispatchJobPayloadApiTest` (lists never call the store, one record resolves, an unreadable
  payload is a flagged 200, `/sign` 409 and 500), `ProcessingPayloadTest` (bytes sent and signed
  exactly, 503 leaves the job exactly as it was, a missing payload fails the job without an
  attempt and holds its group), `DispatchJobFailUndeliveredTest`, `RawJsonTest`.
- **Slice 3.** `EventPayloadWriteTest`, `IngestPayloadWriteTest`, `DispatchJobPayloadWriteTest`
  (a conflict-dropped row leaves no payload row, a held idempotency key leaves no payload row,
  refusals per slot, the switch off writes the legacy shape and never calls the store),
  `RawJsonMembersTest` (the bytes as sent), `PlatformSinkPayloadTest` (a rolled-back transaction
  leaves neither row), `PayloadPipelineTest` (two subscribers through one payload row),
  `FunctionControlApiTest`.
- **Slice 4.** `IngestRequestCapsTest` (each cap, the switch's effect on the largest payload),
  `VertxListenerTest` (a route's own body limit, 413 through the envelope),
  `HttpDispatcherCutTest` and `OutboxProcessorCutTest` (the cut by rows and bytes, a larger row
  alone, the 413 split in order, a single row's 413 terminal, a failed request stops the rest and
  releases its rows, grouped rows one to a request).

**Slice 5.** New: `PayloadHealthTest` (every state through the real route with the clock moved:
not configured, up with nothing tried, up after a write, degraded after a failed write, still
degraded inside the window, up at its end, degraded after a failed read, a missing or damaged
object leaves it up; the start-up check of a writable and an unwritable file store and of S3 with
and without credentials; JSON exact, no directory or bucket), `FileObjectStoreExpiryTest`
(Go `TestFileStore_RemoveExpired` and `TestOpenExpirer`, plus symbolic links at each level, a
directory that cannot be removed, exact date names), `MetricsReadyTest` (no field without the
platform API, `DEGRADED` while ready, a report that throws left out). Added to:
`PartitionManagerTest` (the cutoff; a pass removing expired payloads from a real directory; a
failing clean-up, thrown or reported, leaves the pass's partitions made and its health without
error), `StreamProcessorTest` (which stores are cleaned; the started partition manager cleans the
store `FC_PAYLOAD_STORE` names), `ServerTest` (`/ready` in Go's order with `payload_store`; the
route on the API listener without credentials; a store that cannot be used leaves the process
started, ready and healthy and is `DEGRADED` on both).

Slice 5's mutants, applied by a script that replaced one string, ran the named tests through the
reactor (`mvn -o -pl server -am test -Dtest=… -Dsurefire.timeout=600`) and restored the file:

| # | Mutant (main code) | Pinning test | Result |
|---|---|---|---|
| H1 | a failed segment write is not recorded | `PayloadHealthTest.healthFollowsTheOutcomesOfRealOperations` | killed |
| H2 | a failed range read is not recorded | same | killed |
| H3 | an answered range read is not recorded as a success | `#aMissingOrDamagedObjectIsAnAnswerAndLeavesTheStoreUp`, `#healthFollows…` | killed |
| H4 | an answered range read (a missing object) recorded as a failure | same | killed |
| H5 | the window inclusive (`<=`) | `#healthFollows…` (UP exactly at the window's end) | killed |
| H6 | no window: a failure is DEGRADED for ever | `#healthFollows…`, `#aFileStoreThatCannotBeWritten…` | killed |
| H7 | `reachable` ignores a failure after a success | `#healthFollows…` | killed |
| H8 | no store reported `UP` | `#noStoreIsNotConfiguredAHealthyState` | killed |
| H9 | `offloading` ignores the switch | `#aStoreNothingHasTriedIsUpWithReachabilityUnknown` and two more | killed |
| H10 | `open` makes no start-up check | `#aFileStoreThatCanBeWritten…`, `#aFileStoreThatCannotBeWritten…` | killed |
| H11 | the file store's check is not a proof (`Unproven`) | `#aFileStoreThatCanBeWritten…` | killed |
| H12 | the S3 check ignores credentials that do not resolve | `#theS3StoreRecordsOnlyACredentialChainThatDoesNotResolve` | killed |
| H13 | the route not mounted by `Server` | `ServerTest.thePayloadStoreHealthIsOnTheApiListenerWithoutCredentials`, `#aPayloadStoreThatCannotBeUsed…` | killed |
| H14 | `Server` does not hand the status to the metrics listener | `ServerTest.readyListsEverySubsystemToggleInGoOrder`, `#aPayloadStoreThatCannotBeUsed…` | killed |
| H15 | `/ready` never writes `payload_store` | `MetricsReadyTest.aFailingStoreIsReportedAndTheProcessStaysReady` | killed |
| H16 | `/ready` answers not ready while DEGRADED | same, `ServerTest#aPayloadStoreThatCannotBeUsed…` | killed |
| H17 | the route answers 503 while DEGRADED | `PayloadHealthTest` (always 200) | killed |
| H18 | a report that throws breaks `/ready` | `MetricsReadyTest.aReportThatThrowsIsLeftOut` | killed |
| H19 | the last success never moves after the first | `#aMissingOrDamagedObject…`, `#healthFollows…` | killed |
| C1 | the cutoff's own date removed | `FileObjectStoreExpiryTest.removesTheExpiredDateDirectoriesAndNothingOutsideTheLayout`, `PartitionManagerTest.aPassRemovesExpiredFilePayloads` | killed |
| C2 | a date entry's symbolic link followed | `#removesTheExpired…` (`clt_F/2026-01-01` kept) | killed |
| C3 | a client entry's symbolic link followed | `#removesTheExpired…` (`other/clt_A/2026-01-01/seg` kept) | killed |
| C4 | any directory name taken as a client | `#removesTheExpired…` (`clt.C`, the 70-character id) | killed |
| C5 | no `yyyy-mm-dd` shape check before parsing | `#dateNamesAreExactlyARealDate` (`+10000-01-01`) | survived the first run (ISO parsing refused every name the test tried); case added, then killed |
| C6 | a client directory left empty is kept | `#removesTheExpired…`, `PartitionManagerTest.aPassRemovesExpiredFilePayloads` | killed |
| C7 | removal follows links inside an expired directory | `#removesTheExpired…` (the link's target kept) | killed |
| C8 | the pass does not clean the store | `PartitionManagerTest.aPassRemovesExpiredFilePayloads` | killed |
| C9 | the cutoff without the 35 days | `#payloadCutoffIsTheGlobalRetentionPlus35Days` | killed |
| C10 | the cutoff on the scheduled-job retention | same | killed |
| C11 | a clean-up that throws is not caught | `#aFailingCleanupDoesNotFailThePass` | killed |
| C12 | a reported failure counted against the pass's health | same | killed |
| C13 | `StreamProcessor` gives the partition manager no store | `StreamProcessorTest.theStartedPartitionManagerCleansTheFileStore` | killed |
| C14 | `Settings.fromEnv` does not read `FC_PAYLOAD_STORE` | `StreamProcessorTest.thePayloadStoreThePartitionManagerCleans` | killed |

## Deviations from Go

- **Health timestamps** are the platform's wire format (six fractional digits, `Z`); Go writes
  `time.Time` as RFC 3339 with up to nine digits. The same instant.
- **The S3 start-up check** resolves the credential chain when the service starts, not when the
  store is built; 5 seconds at most, on a virtual thread. The outcome recorded is Go's.
- **`/ready`** leaves `payload_store` out should the report ever throw (it cannot today).
- **The clean-up** runs after the partitions even when the database part of the pass failed
  (Go returns before it when it cannot tell whether a parent is partitioned); an interrupt stops
  it without reporting a failure (Go returns the context's error).
- **zstd** is written at level 3 by aircompressor (any conforming frame is valid).
- **`fc_payload_offloaded_bytes`** is exposed untyped, because this Prometheus client appends
  `_total` to every counter and Go's series has no such suffix.
- **The outbox processor** stores no `[blocking] ` marker on a terminal refusal.
- From the scope: no payload edit and no Go 123 (PENDING K1, K5; since mirrored,
  `2026-11-21-payload-edit.md`); no `dispatch.create` (PENDING
  C); no ingestion runtime; no duplicate query before the event insert. (No stale-claim takeover
  either, at first; it is now built, `2026-11-21-stale-claim-takeover.md`.)
- **An event built in memory with no data** (`EventRepository.Incoming.of`) stores the text
  `null` in its payload row, what its legacy JSONB held; Go gives such an event `{}`. The ingest
  routes refuse an event without data in both, and the platform sink stores `{}` in both.
- Known and accepted, recorded and not changed: a database load failure in delivery answers 500
  where Go answers 503 (changed since: 503, on the owner's ruling of 2026-11-22,
  `2026-11-22-owner-rulings.md`); `/bff/debug/events/{id}` is not client-scoped where Go's is; the event
  list orders by `created_at` only; the jOOQ generated code still carries the foreign keys V36
  dropped; fcdev's `ConnectionSyncEndToEndTest` fails on untouched HEAD.

## Open risk for the owner: request bodies are buffered before authentication

From slice 4, five ingest routes take larger bodies: `POST /api/events/batch`,
`/bff/events/batch` and `POST /api/dispatch-jobs/batch` up to `FC_INGEST_BATCH_MAX_BYTES`
(16 MiB), and `POST /api/events` and `POST /api/dispatch-jobs` up to twice the largest payload
plus 64 KiB (2 162 688 bytes, 10 065 536 while offloading). The listener reads the whole body
into memory **before** the handler, and so before authentication runs, as it always has for
buffered routes; the request workers' admission bounds handlers, not this buffering. So any
caller, with no credential at all, can make the process hold up to 16 MiB per connection on
those routes (twice for a moment while the event loop makes its final copy), and nothing bounds
how many such bodies are held at once. Before slice 4 the same was true at 1 MB. Not changed.

What would bound it, for the owner to choose:

- **Refuse before buffering when there is no credential**: on those five routes, check that an
  `Authorization` header or the session cookie is present (cheap, no verification) before reading
  the body, and answer 401 at once otherwise. A forged credential still gets buffered, so this
  narrows the risk to callers who send one.
- **A budget for large bodies**: admit a body over the default 1 MB only while the bytes of all
  large bodies being read stay under a process-wide budget (or only N at a time), answering 503
  with `Retry-After` beyond it; the outbox processor and the SDKs already retry a 503.
- Or both; or verify the bearer before reading the body (more work: authentication runs in the
  handler chain today, after the body is read).

## Not verified

- **No real S3.** The S3 store ran only against a local fake (`PayloadFakeS3`) and the SDK's
  client; the 403 behaviour without `s3:ListBucket`, the lifecycle rule and IAM are documented
  S3 behaviour, not tested here.
- **No native build** (`make native` was not run). That aircompressor's pure-Java codec needs no
  extra native-image configuration is inferred from its having no JNI and no reflection, not
  shown.
- **Cross-implementation**: Java resolves Go's golden vectors (`PayloadVectorsTest`), and Go's
  reader was run over the Java-written vectors in slice 1. Go and Java were not run against one
  shared database or store.
- **No deployed or dev database** was migrated; V37 ran on embedded scratch databases only.
- The clean-up's handling of a directory that cannot be removed was shown with a read-only parent
  on macOS; other file systems were not tried.
- With `FC_ROUTER_HTTP_PREFIX` empty (the router mounted at the root of a platform process), the
  router's guard would cover `/health/payload-store` as it covers every other platform route;
  the default `/router` was the only prefix run.

## What an operator does

**Databases.** Every database this port serves needs V37 (Go 122), and V34 to V36 if they have
not run there yet (V34 = Go 082, V35 = Go 099, V36 = three statements of Go 114). The platform
runs them at start (`Migrator`). V37 is a catalogue change with `lock_timeout = 5s`: on a busy
database it may fail fast on a lock instead of queueing; start again at a quiet moment. A
database Go already took to 122 is unaffected (`IF NOT EXISTS`). No service account needs a new
token: no permission changed.

**Turning payload storage on**, in this order, each step safe to stop at (Go's operator steps;
the full text is `docs/spec/payload-store.md`, "Turning payload storage on"):

1. Deploy this release everywhere with `FC_PAYLOAD_TABLE_WRITES` off (the default). Every
   instance now reads both shapes. Rolling back is still safe.
2. Turn `FC_PAYLOAD_TABLE_WRITES=true` on, on every instance, only once every instance (Go's
   too, as they share the database) runs a release that reads both shapes. From then, rolling
   back past such a release is unsafe once rows are written.
3. Optionally set `FC_PAYLOAD_STORE` (and `FC_PAYLOAD_OFFLOAD_MIN_BYTES`). The largest payload
   rises from 1 MiB to 5 MB; subscribers must accept that.
   - **S3**: the role gets `s3:PutObject` and `s3:GetObject` on
     `arn:aws:s3:::<bucket>/<prefix>/*` and `s3:ListBucket` on the bucket limited to the prefix,
     nothing that deletes. Without `s3:ListBucket` S3 answers a missing key with 403, which this
     port's `S3ObjectStore` treats as a store failure (a read is `StoreUnavailable`, delivery
     answers 503, the queue retries): a job whose object is gone would be retried for ever
     instead of failing with `PAYLOAD_MISSING`. The infrastructure sets a lifecycle rule on
     `<prefix>/v1/` expiring objects after the retention plus 35 days: **125 days** at the
     default 90-day `FC_STREAM_PARTITION_RETENTION_DAYS`. The platform neither writes nor checks
     it, and never deletes from the bucket.
   - **`file://`**: the stream leader's partition manager removes date directories older than
     the retention plus 35 days; it must see the directory the writers use.
4. Keep `FC_OUTBOX_MAX_REQUEST_BYTES` (8 MiB) at or under half the platform's
   `FC_INGEST_BATCH_MAX_BYTES` (16 MiB); raise the platform's first.

**Turning offloading off again**: `FC_PAYLOAD_OFFLOAD_MIN_BYTES=0` (nothing new offloaded,
stored payloads stay readable; the largest payload drops to the inline maximum), wait one
retention period plus a month, and only then remove `FC_PAYLOAD_STORE`.

**Watch**: `GET /health/payload-store` (`DEGRADED`), `payload_store` in `/ready`,
`fc_payload_inline_fallback_total`, `fc_payload_store_errors_total`, `fc_payload_missing_total`.
A store that is down never makes an instance unready.
