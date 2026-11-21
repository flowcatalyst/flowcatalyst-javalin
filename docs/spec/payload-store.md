# Payload store

The payload table and the payload store: an event's data and a dispatch job's payload kept once,
in a row of `msg_payloads`, and, when a store is configured and the payload is large, in an object
of that store. The contract is shared with the Go platform, which reads and writes the same
database and the same store: Go `docs/java-handoff-2026-11-20-payload-table.md` (the hand-off,
which this follows section for section) and `docs/payload-offload-design.md`.

Package `io.flowcatalyst.platform.shared.payloadstore` (server module). It sits beside the other
shared infrastructure (`shared.database`, `shared.encryption`) because the event and dispatch-job
aggregates, the platform sink, the stream processor and delivery all use it, and it belongs to
none of them.

## Status

| Slice | What | State |
|---|---|---|
| 1 | V37 (Go 122), the partition manager, the package below | built |
| 2 | Readers and delivery (lists join, single reads resolve, `PAYLOAD_MISSING` at delivery) | built |
| 3 | Writers behind `FC_PAYLOAD_TABLE_WRITES` | built |
| 4 | Request caps and 413, the outbox processor's byte cut and 413 split | built |
| 5 | Health (`GET /health/payload-store`, `/ready`), the file store's clean-up, ledger | built |

The ledger of the port, with the operator's steps and every deviation from Go, is
`docs/go-mirror/2026-11-21-payload-table.md`. Not in this port, by the owner's scope: a
function's `dispatch.create`, the ingestion runtime. The payload edit and Go 123 came later
(`docs/go-mirror/2026-11-21-payload-edit.md`; the edit's rules are `docs/spec/dispatchjob.md`
§2.5).

The service is built once at start-up in a process that runs the platform API
(`Server.buildApiAndReaper`) and held by `Platform`, which gives it to `EventRepository`,
`DispatchJobRepository` and the delivery callback (`ProcessingApi.State`), and to the writers:
the platform sink (`PlatformSink`), the lifecycle that creates the ingest routes' jobs
(`DispatchJobLifecycle`) and `EventRepository`'s ingest. A component built without it (tests,
tools, the scheduler's own repository, the reaper's lifecycle) uses `PayloadService.none()`:
the default configuration, no store and the switch off, so it reads legacy rows and payloads
held in the database, an offloaded payload is `StoreNotConfigured`, and it writes the legacy
shape.

## Readers (slice 2)

A reader of an event or a dispatch job selects its rows first, with their own filter, order
and limit, then joins each row to its `msg_payloads` row by primary key with
`PayloadJoin.on(payload_id, created_at)`:

```sql
LEFT JOIN LATERAL (SELECT p.data AS payload_data, p.ref AS payload_ref, p.size AS payload_size
                     FROM msg_payloads p
                    WHERE <payload_id> IS NOT NULL AND p.id = <payload_id> AND p.created_at = <created_at>) pl ON TRUE
```

`JoinedPayload.of(payload_id, data, ref, size)` is the joined row (empty for a legacy row). A
list never calls the store; a read of one record that returns or uses the payload resolves it
with `PayloadService.resolve(joined.stored())`. What each reader returns is in
`docs/spec/event.md` §6a and `docs/spec/dispatchjob.md` §2.3; delivery's outcomes for
`ReadFailure` are:

| `ReadFailure` | Delivery | `sign` | A read of one record |
|---|---|---|---|
| `Missing` | job `FAILED` (`FAIL_UNDELIVERED`), `PAYLOAD_MISSING`, `200 ack:true "payload missing"` | 409 `PAYLOAD_MISSING` | returned without it, `dataUnavailable` / `payloadUnavailable` |
| `StoreUnavailable` | `503 ack:false "payload store unavailable"`, nothing moved | 500 `PAYLOAD_UNAVAILABLE` | same |
| `StoreNotConfigured` | `503 ack:false "payload store not configured"`, nothing moved | 500 `PAYLOAD_UNAVAILABLE` | same |

Delivery resolves the payload before the claim, and **again after a stale-claim takeover**
(`docs/spec/dispatchjob.md` §2.4; Go hand-off section 8): the call that takes over a claim
whose lease ran out delivers the job it reloaded, so it resolves that job's payload, with the
outcomes above. `Missing` fails the job (it is `PROCESSING`, a live status); `StoreUnavailable`
and `StoreNotConfigured` answer the same 503, but the job is then `PROCESSING` under the claim
just taken over rather than unmoved, and that claim lapses: the next copy past the lease takes
it over and resolves again. On that path an offloaded payload is read from the store twice,
unless the cache serves the second read.

## Writers (slice 3)

Behind `FC_PAYLOAD_TABLE_WRITES` (`PayloadService.tableWrites()`, the one place the switch is
read). **Off** (the default): every writer writes exactly what it wrote before (the payload in
the row's own column, an event's data as JSONB) and never calls the store; the only new limit
is the largest payload on the event and dispatch-job ingest routes (slice 4, "Request caps").
**On**:

| Writer | Prepared by | Statement | A refusal |
|---|---|---|---|
| Event ingest (`POST /api/events`, `/api/events/batch`, `/bff/events/batch`) and a function's events (`POST /control/functions/events`), through `EventRepository.ingest` | `prepare`, before the insert, no transaction open | per event: `WITH e AS (INSERT INTO msg_events (…, payload_id) … ON CONFLICT DO NOTHING RETURNING created_at) INSERT INTO msg_payloads … SELECT …, e.created_at, … FROM e` (one JDBC batch) | the event is not written; its batch slot answers (below), the single route 400/503 |
| The platform's own events (`PlatformSink.writeEvent`, the use case's transaction) | `prepareInline`: the bytes always in the row, the store never called | `WITH p AS (INSERT INTO msg_payloads … VALUES (…)) INSERT INTO msg_events (…, payload_id) VALUES (…)`, both under one `created_at`, no `ON CONFLICT` (as before) | `SQLException` from the sink: the use case fails `EVENT_WRITE` and its transaction rolls back |
| Direct jobs (`POST /api/dispatch-jobs`, `/batch`), through `DispatchJobLifecycle.prepare` then `insertKeyed` | `prepare`, before the keys' transaction | per job: `WITH j AS (INSERT INTO msg_dispatch_jobs (…, payload_id) … ON CONFLICT (id, created_at) DO NOTHING RETURNING created_at) INSERT INTO msg_payloads … SELECT …, j.created_at, … FROM j` | the job is not created; its batch slot answers, the single route 400/503 |

- **The bytes are the producer's.** An event's data is the `data` member of the request body
  exactly as it arrived (`RawJsonMembers`: found in the body's bytes, never re-serialised, so
  spacing, key order, a repeated key and the spelling of numbers are kept; a member named
  twice is the last, as the mapper reads it). On the batch route an SDK's encoded string
  (`EncodedJson`) stores the encoded value's own text, less its surrounding JSON whitespace
  (`EncodedJson.storedBytes`). A job's payload is its `payload` string's UTF-8 bytes. An event
  built in memory (`EventRepository.Incoming.of`) stores the mapper's text.
- **An event with no data.** The ingest routes refuse one (`data is required`) and a
  function's events must be objects, as before; an event built in memory with none stores
  the mapper's text `null`, which is what its legacy JSONB holds. The platform sink stores
  `{}`, as before. So every new-shape event has a payload row, and a subscriber receives what
  it received before: `{}` for the platform's events (pinned by `PayloadPipelineTest`).
- **A job with no payload** gets no payload row and is written with neither, as before.
- **The idempotency key.** `prepare` runs before the transaction that claims the keys, so a
  repeat's payload is prepared (and, when offloaded, its segment written) before it is known
  to be a repeat. A job whose key is held is not in the jobs inserted, so no payload row is
  written for it; its segment is referenced by no row and expires with the store. A job row
  the conflict drops inserts no payload row either (the CTE).
- **The projection and the fan-out** follow the event row's shape, not the switch
  (`docs/spec/stream.md` §3, §4): `payload_id` is copied, `data` only for a legacy event; the
  jobs of a new-shape event share its payload row under its `created_at`.
- **Limits.** With the switch on, a payload over the largest payload is `PAYLOAD_TOO_LARGE`
  wherever a payload enters (`prepare` checks it). On the event and dispatch-job ingest routes
  the largest payload holds with the switch off too (slice 4, "Request caps" below).
- **Answers** (`PayloadRefusals`, `docs/spec/sdk-ingest.md` §2.1):

| Refusal | Batch slot | Single route |
|---|---|---|
| `TooLarge` | `BAD_REQUEST`, `PAYLOAD_TOO_LARGE: <message>` | 400 `PAYLOAD_TOO_LARGE` |
| `NotText` | `BAD_REQUEST`, `PAYLOAD_NOT_TEXT: <message>` | 400 `PAYLOAD_NOT_TEXT` |
| `StoreUnavailable` | `INTERNAL_ERROR`, `PAYLOAD_STORE_UNAVAILABLE: the payload store could not be written …; send it again later` | 503 `PAYLOAD_STORE_UNAVAILABLE` |

  The other items of a batch are stored. The outbox processor (`OutboxStatus`) treats
  `BAD_REQUEST` as terminal and `INTERNAL_ERROR` as retryable.

### Differences from Go

- **No duplicate query before the event insert.** Go drops a `deduplication_id` already
  stored, or repeated earlier in the batch, before preparing; this port keeps its own rule,
  the bare `ON CONFLICT DO NOTHING` on `(deduplication_id, created_at)`, which only drops a
  repeat with the same `created_at`. A repeat that is not dropped is prepared and stored
  like any event.
- **The largest payload with the switch off.** Slice 3 enforced it only with the switch on;
  slice 4 enforces it on the event and job routes whatever the switch says, as Go does.
- **A function's events** answer a refusal in the event's slot (the route is a batch here);
  Go's emit takes one event and answers 400/503.
- **Not ported**: `dispatch.create` from a function, the ingestion runtime (hand-off 9.6,
  9.7).
- **The payload edit** (hand-off 9.8, Go 123 = V39; `docs/spec/dispatchjob.md` §2.5) writes
  through the same switch: on, the edited payload is prepared before the transaction as a
  payload row of the job's own under its `created_at` and client, and one guarded statement
  points the job at it and inserts it; the event and the other jobs keep the original row.
  Off, the payload column is written and `payload_id` cleared. A refusal of `prepare` answers
  400 `PAYLOAD_TOO_LARGE`, 400 `PAYLOAD_NOT_UTF8` (Go's code for the edit, where the ingest
  routes say `PAYLOAD_NOT_TEXT`) or 500 `PAYLOAD_STORE_UNAVAILABLE` (the edit's status, Go's).
  The previous payload is resolved for the audit digest: unavailable refuses the edit (500
  `PAYLOAD_STORE_UNAVAILABLE`), missing or not configured lets it go on.

## Request caps (slice 4)

Go hand-off sections 5, 11 and 15. **The largest payload** (`PayloadConfig.largestPayload`,
Go `largestPayload`, the one definition every limit reads): `FC_PAYLOAD_MAX_BYTES` when, and
only when, `FC_PAYLOAD_TABLE_WRITES` is on, a store is configured and
`FC_PAYLOAD_OFFLOAD_MIN_BYTES` is not 0; otherwise `FC_PAYLOAD_INLINE_MAX_BYTES`. So with the
switch off, no store, or the threshold 0, it is 1 MiB by default (pinned by
`PayloadConfigTest.largestPayloadFollowsTheSwitch`). `PayloadService.maxPayloadBytes`,
`checkSize`, `payloadRequestMaxBytes` (`2 x largest + 65536`: 2 162 688 by default,
10 065 536 while offloading) and `batchRequestMaxBytes` (`FC_INGEST_BATCH_MAX_BYTES`, 16 MiB,
refused at start-up below twice the largest) read it.

| Route | Request body cap | Each payload |
|---|---|---|
| `POST /api/events/batch`, `/bff/events/batch`, `POST /api/dispatch-jobs/batch` | `batchRequestMaxBytes` | at most the largest: `BAD_REQUEST PAYLOAD_TOO_LARGE` in its own slot, the rest stored |
| `POST /api/events`, `POST /api/dispatch-jobs` | `payloadRequestMaxBytes` | at most the largest: `400 PAYLOAD_TOO_LARGE` |
| `PUT /api/dispatch-jobs/{id}/payload`, `/bff/dispatch-jobs/{id}/payload` (the edit) | `payloadRequestMaxBytes` | at most the largest, switch on or off: `400 PAYLOAD_TOO_LARGE` |
| every other route (`/api/audit-logs/batch`, `/control/functions/events` included) | 1 000 000 bytes, the listener's default | unchanged |

- The caps are per route (`Routes.withBodyLimit`, `IngestApi.register`), read from the payload
  service of what the route writes. A body over its route's cap is `413 BODY_TOO_LARGE`
  naming the cap, on every route (`vertx-listener.md`, "Body").
- The size checked is what the payload table would store: an event's `data` as sent
  (`RawJsonMembers`; on the batch route `EncodedJson.storedBytes`), a job's `payload` as UTF-8.
  It is checked whatever the switch says, after the batch's whole-request refusals and before
  `prepare`, so with the switch on a payload over the largest is refused here and `prepare`'s
  own check is not reached on these routes.
- Not changed, as Go: a function's events, the platform sink (with the switch off), and
  every other route's cap.
- The outbox processor's side (the byte cut, the 413 split): `docs/spec/outbox.md` §6a.

Buffering. The listener buffers the whole body before the handler runs (as for every
buffered route), so an ingest batch request holds up to 16 MiB, twice for a moment on the
event loop's final copy, and a single route up to 10 MiB while offloading. The handler, the
JSON parse and every payload store call run on the request's worker, never on the loop
(`vertx-listener.md`, "Body", for the measured loop cost).

## Schema (V37, Go 122 statement for statement)

`msg_payloads (id VARCHAR(13), created_at TIMESTAMPTZ, data TEXT, ref TEXT, size INTEGER NOT
NULL)`, primary key `(id, created_at)`, CHECK exactly one of `data` and `ref`, partitioned by
month like the other messaging tables and kept by the partition manager with the global
retention. `payload_id VARCHAR(13)` on `msg_events`, `msg_events_read`, `msg_dispatch_jobs`.

A payload row's `created_at` is its owner's (the event's or job's), never the time it was
written, so it is always read by primary key from the row that points at it.

## The reference (`msg_payloads.ref`)

`v1:<key>:<offset>:<length>:<codec>:<crc32c>`; `PayloadRef.parse` accepts exactly what
`PayloadRef.stored()` writes and nothing else (pinned by `PayloadRefTest`):

| Field | Rule |
|---|---|
| count | six fields split on `:` |
| version | `v1` exactly |
| key | 1 to 512 characters; `/`-separated segments, each non-empty, not `.` or `..`, of `A-Z a-z 0-9 . _ -` |
| offset, length | canonical decimal: digits only, no sign, no leading zero but `0`, at most 19 digits, a signed 64-bit value; length above 0; offset plus length must not overflow |
| codec | `zstd` or `none`, exact case |
| crc32c | CRC-32C (Castagnoli, `java.util.zip.CRC32C`) of the stored (compressed) bytes, 8 lower-case hex digits |

A malformed reference reads as a missing payload.

## Keys, segments, codec

Key `v1/<client segment>/<yyyy-mm-dd>/<segment id>`: the client id when it is 1 to 64
characters of `A-Z a-z 0-9 _ -`, otherwise (or none) `_`; the UTC date of the write; a new
TSID. One write packs the offloaded payloads of each client into one segment, in batch order,
with no header, index or padding, and writes it whole before any row is returned.

`zstd`: one standard frame per payload, written with aircompressor's pure-Java
`ZstdJavaCompressor` (level 3). Decoding writes into a buffer of exactly the row's `size`, so a
frame that would decode past it is refused and cannot allocate without limit. `none`: the bytes.
The golden vectors (`server/src/test/resources/payloadstore/payload_vectors.json`, Go's file
unchanged) must all resolve (`PayloadVectorsTest`); the same test writes this port's own
segments to `server/target/payload_vectors_java.json` for the Go reader.

## Stores (`FC_PAYLOAD_STORE`)

| Value | Store |
|---|---|
| empty | none: nothing is offloaded; a reference reads as "store not configured" |
| `s3://bucket/prefix` | `S3ObjectStore`: AWS SDK v2 sync `S3Client`, default credential and region chains; ranged `GetObject`; `NoSuchKey`, `NotFound`, bare 404 are not found; 416 or `InvalidRange` is zero bytes; anything else is a store failure (a 403 included). Never cleaned by the platform (below) |
| `file:///abs/path` | `FileObjectStore`: temporary file beside the target, forced to disk, renamed into place; cleaned by the partition manager (below) |

Anything else, or a bucket-less S3 URL, or a relative directory, stops the server.

**A 403 from S3.** `S3ObjectStore` treats a `403` (and every other answer that is not a
not-found or a range past the end) as a store failure: a read is `ReadFailure.StoreUnavailable`
(retryable; delivery answers 503 and the queue tries again), a write falls back to the database
or is refused retryable. It is never read as a missing object (pinned by
`S3ObjectStoreTest.anyOtherAnswerIsAFailure`, which includes `403 AccessDenied`, and
`anAccessDeniedPutSaysSo`). S3 answers a key that does not exist with `403`, not `404`, when the role
lacks `s3:ListBucket`; so without that permission a job whose object is gone is retried for ever
instead of failing with `PAYLOAD_MISSING`. Hence the role's three actions below.

## Configuration

This section is the port's reference for these variables. Read by
`PayloadConfig.fromEnv(env.reader())` in a process that runs the platform API; every name,
default and rule is Go's. A value that is not a whole number, a codec or a boolean stops the
server, unlike the port's other numeric knobs; so does a combination the rules refuse. The
readers accept both shapes of a row whatever is set here.

| Variable | Default | Rule |
|---|---|---|
| `FC_PAYLOAD_STORE` | empty (none: nothing is offloaded) | `s3://bucket/prefix` (bucket required, prefix optional and trimmed of `/`, the default AWS credential and region chains) or `file:///abs/path` (an absolute directory, for fcdev, tests and a single node, or nodes sharing the directory). Anything else stops the server. Also read by the stream processor, whose partition manager cleans a `file://` store. Removing it while rows still hold references makes those payloads unreadable (see "Turning offloading off again") |
| `FC_PAYLOAD_OFFLOAD_MIN_BYTES` | `5120` | a payload larger than this (strictly) is offloaded; `0` stops offloading (references already written stay readable) and lowers the largest payload to the inline maximum; negative or 1 to 2047 refused; with a store, below the inline maximum. Ignored with no store |
| `FC_PAYLOAD_INLINE_MAX_BYTES` | `1048576` (1 MiB) | 1 to 2 147 483 647. The largest payload kept in PostgreSQL: with no store (or offloading stopped) the largest accepted; with a store, the most kept in the database when the store cannot be written (a larger one is then refused, retryable) |
| `FC_PAYLOAD_MAX_BYTES` | `5000000` (5 MB, so an envelope still fits a 5 MiB receiver) | 1 to 2 147 483 647; with a store, at least the inline maximum. The largest payload accepted while offloading. Ignored with no store |
| `FC_PAYLOAD_CODEC` | `zstd` | `zstd` or `none` once trimmed. Each reference records its own codec, so changing it leaves stored payloads readable |
| `FC_PAYLOAD_CACHE_BYTES` | `67108864` (64 MiB) | `0` disables; negative refused. A payload larger than an eighth of it is not cached |
| `FC_PAYLOAD_TABLE_WRITES` | `false` | `1/true/yes/on`, `0/false/no/off`, any case. The writers' switch (slice 3); turn it on only once every instance runs a release that reads both shapes. Rolling back past such a release is unsafe once rows are written |
| `FC_INGEST_BATCH_MAX_BYTES` | `16777216` (16 MiB) | positive; at least twice the largest payload as actually configured. The body cap of `POST /api/events/batch`, `/bff/events/batch`, `POST /api/dispatch-jobs/batch`; a larger body is `413 BODY_TOO_LARGE` |
| `FC_OUTBOX_MAX_REQUEST_BYTES` (the outbox processor, `outbox.md` §6a) | `0` = 8 MiB | the largest request body the outbox processor sends; a non-positive value is the default. Keep it at or under half the platform's `FC_INGEST_BATCH_MAX_BYTES`; neither side checks it. Raise the platform's cap before the processor's |
| `FC_STREAM_PARTITION_RETENTION_DAYS` (the stream processor, `stream.md` §6) | `0` = 90 | the retention of `msg_payloads` partitions, as of the other messaging tables; a `file://` store's segments are removed this many days plus 35 after their write date |

The largest payload is `FC_PAYLOAD_MAX_BYTES` when the switch is on, a store is configured and
the threshold is not 0; otherwise `FC_PAYLOAD_INLINE_MAX_BYTES`. The single-payload request cap
is twice that plus 65 536 bytes (2 162 688 by default, 10 065 536 while offloading at the
defaults), not configurable on its own.

## Outcomes

| Where | Outcome | Retry |
|---|---|---|
| `prepare` | `Refusal.TooLarge` (`PAYLOAD_TOO_LARGE`) | never |
| `prepare` | `Refusal.NotText` (`PAYLOAD_NOT_TEXT`): not strict UTF-8, or a NUL byte, at any size | never |
| `prepare` | `Refusal.StoreUnavailable` (`PAYLOAD_STORE_UNAVAILABLE`): segment not written and over the inline maximum; at or under it the row keeps the bytes (`fc_payload_inline_fallback_total`) | yes |
| `resolve` | `ReadFailure.Missing`: no row, neither column, malformed reference, no object, wrong length, wrong checksum, undecodable or wrong size; counted and logged at error with the id, key and reason | never |
| `resolve` | `ReadFailure.StoreUnavailable`: any other store failure | yes |
| `resolve` | `ReadFailure.StoreNotConfigured`: a reference and no store | as unavailable |

`prepareInline` (a writer inside a transaction) never calls the store: every row holds its
bytes, over the inline maximum is `TooLarge`.

## Cache and metrics

Resolved offloaded payloads by payload id, least recently used out, bounded by the sum of their
lengths; nothing over an eighth of the bound; own copies; a `ReentrantLock`.

Series (Go's names and labels): `fc_payload_offloaded_total`,
`fc_payload_offloaded_bytes{form}`, `fc_payload_store_put_seconds`,
`fc_payload_store_get_seconds`, `fc_payload_store_errors_total{operation}`,
`fc_payload_inline_fallback_total`, `fc_payload_cache_hits_total`, `fc_payload_missing_total`.
`fc_payload_offloaded_bytes` is exposed untyped: this Prometheus client appends `_total` to
every counter, and Go's counter of that name has none. No key, id or payload is ever a label.
A missing object is not counted in `fc_payload_store_errors_total`.

## Health (slice 5)

Go hand-off section 13 and Go `docs/wire-contract.md`, "The payload store's health".
`PayloadHealth` records the outcome of every real store operation `PayloadService` makes, and
`PayloadService.health()` derives a report from them at the service clock's time. A report never
calls the store.

| Recorded | Outcome |
|---|---|
| a segment written (`prepare`) | success |
| a segment write that failed (its payloads kept in the database, or refused) | failure, `put` |
| a range read the store answered, including an object that is not there and bytes then found short, damaged or undecodable (each a missing payload: the store answered) | success |
| a range read that failed (`ReadFailure.StoreUnavailable`) | failure, `get` |
| the start-up check failed | failure, `startup` |
| a cache hit, a payload held in the database, `prepareInline` | nothing (no store operation) |

**The start-up check** (`ObjectStore.startupCheck`, made once by `PayloadService.open`, never
fatal): the file store makes its directory and writes and removes a temporary file
(`Proven`: recorded as a success; failure recorded); the S3 store resolves its credential chain
on a virtual thread for at most 5 seconds and records only a failure (`Unproven` when it
resolves: that says nothing of the bucket, and a request cannot either without writing).

**`GET /health/payload-store`** (`PayloadHealthRoute`), on the API listener beside `/health` in a
process that runs the platform API (`Server.buildApiAndReaper`, platform mode only): no
credentials, always `200`, `Cache-Control: no-store`, group `NO_DB` (no database connection, a
virtual thread, never the event loop). Not in the OpenAPI lock, as `/health` is not
(`LockfileCoverageTest` keeps `/health` outside the lockfile by prefix).

```json
{"status":"UP","configured":true,"kind":"file","reachable":true,"offloading":false,
 "lastSuccessAt":"2026-11-20T10:00:00.000000Z","windowSeconds":300}
```

| Field | Value |
|---|---|
| `status` | `NOT_CONFIGURED` (no store: healthy), `DEGRADED` (a failure of any operation less than `windowSeconds` ago), else `UP` |
| `configured` | a store is configured |
| `kind` | `s3` or `file` (`memory` in tests); absent with no store. Never the bucket, prefix or directory |
| `reachable` | `true` when the last recorded outcome was a success, `false` when it was a failure; absent while nothing has been recorded |
| `offloading` | the switch on, a store, and a threshold that is not 0 |
| `lastSuccessAt`, `lastFailureAt` | the last success and the last failure, the platform's time format; absent while there was none |
| `lastFailure` | `put`, `get` or `startup`: the operation of the last failure; absent while there was none |
| `windowSeconds` | `300` |

**The metrics listener's `/ready`** carries `"payload_store": "<status>"`, in Go's key order
(between `outbox` and `platform`), in a process that runs the platform API, and only there.
`Metrics` is bound before the payload service exists, so `Server.start` hands it the status
late (`Metrics.Running.reportPayloadStore`). It stays `"status": "ready"` and `200` whatever
the status says (and leaves the field out if the report ever threw). Neither `/health` changes:
a store that is down never makes the process unready or fails its liveness, because ingest
keeps payloads up to the inline maximum in the database. Alert on `DEGRADED`, or on
`fc_payload_inline_fallback_total` and `fc_payload_store_errors_total`.

## Clean-up (slice 5)

Go hand-off section 10.

- **Rows**: `msg_payloads` partitions are dropped with the others by the partition manager,
  at the global retention (`stream.md` §6).
- **S3: the platform never deletes.** `S3ObjectStore` is not a `PayloadExpirer`, and no S3
  client is built for clean-up. The infrastructure sets a lifecycle rule on the bucket that
  expires objects under `<prefix>/v1/` after the partition retention plus 35 days (a monthly
  partition keeps a row up to 31 days past the retention): 125 days at the default 90. The
  platform neither writes nor checks it.
- **File store: the partition manager's daily pass.** `StreamProcessor.start` opens the
  expirer of `FC_PAYLOAD_STORE` where it builds the partition manager
  (`PayloadExpirer.forStore`: a `file://` store only; a value that cannot be used is logged and
  the store is not cleaned). Each pass, after the partitions, removes under `<dir>/v1/` every
  date directory `<client segment>/<yyyy-mm-dd>` whose date is before the UTC date of
  `now - (retention + 35 days)` (the cutoff's own date is kept), then every client directory
  left empty (`FileObjectStore.removeExpired`). It never touches anything outside the layout: an
  entry under `v1` that is not a directory named as a client segment is, a date directory not
  named exactly `yyyy-mm-dd` or not a real date, a symbolic link (never followed, not even
  inside a removed directory), another version, anything outside `v1`. A directory that cannot be
  removed is reported and the others still go. A failure is logged as a warning and never fails
  the pass or counts against its health. The process that runs the partition manager (the
  stream leader) must see the directory the writers use.

## Turning payload storage on (for an operator)

Go `docs/environment-variables.md`, "Turning payload storage on". In this order; each step is
safe to stop at.

1. **Deploy the release that carries V37 everywhere with `FC_PAYLOAD_TABLE_WRITES` off** (the
   default). V37 adds the payload table and the `payload_id` columns; nothing writes them yet.
   Every instance now reads both shapes. Rolling back is still safe.
2. **Turn `FC_PAYLOAD_TABLE_WRITES=true` on, on every instance, once every instance (Java and
   Go alike) runs a release that reads both shapes.** An older instance would read a row of the
   new shape as having no payload and deliver an empty body. From here, rolling back past this
   release is unsafe once rows are written; rolling back to it with the switch off is safe.
3. **Optionally, offload large payloads**: set `FC_PAYLOAD_STORE` (and
   `FC_PAYLOAD_OFFLOAD_MIN_BYTES` if 5 KiB is not right) on every instance. The largest payload
   accepted rises from 1 MiB to `FC_PAYLOAD_MAX_BYTES` (5 MB); subscribers of event types with
   large payloads must accept a body of that size.
   - **S3**: the role needs `s3:PutObject` and `s3:GetObject` on
     `arn:aws:s3:::<bucket>/<prefix>/*`, and `s3:ListBucket` on the bucket limited to that
     prefix, and nothing that deletes or reconfigures. `s3:ListBucket` is there because without
     it S3 answers a missing key with `403`, which this port reads as a store failure: the job is
     retried and never fails with `PAYLOAD_MISSING`. Keep the bucket private and encrypted at
     rest, and set the lifecycle rule (125 days at the default retention; change it with the
     retention):

     ```json
     {"ID": "fc-payloads", "Status": "Enabled", "Filter": {"Prefix": "<prefix>/v1/"}, "Expiration": {"Days": 125}}
     ```

   - **`file://`**: fcdev, tests and a single node (several only when they share the
     directory). The stream leader's partition manager (`FC_STREAM_PARTITION_MANAGER_ENABLED`)
     cleans it as above and must see the same directory.
4. **The outbox processor's `FC_OUTBOX_MAX_REQUEST_BYTES`** (8 MiB) stays at or under half the
   platform's `FC_INGEST_BATCH_MAX_BYTES` (16 MiB). Raise the platform's cap first.

**Turning offloading off again.** Set `FC_PAYLOAD_OFFLOAD_MIN_BYTES=0`: nothing new is
offloaded, and what is stored stays readable. Wait one retention period plus the month a
partition can outlive it, so every row that refers to the store is dropped; only then remove
`FC_PAYLOAD_STORE`. Removing it earlier makes those payloads unreadable: their jobs are not
delivered (`503 payload store not configured`, the queue tries again) and their reads come back
with `dataUnavailable` / `payloadUnavailable`. A threshold of `0` also lowers the largest
payload accepted to `FC_PAYLOAD_INLINE_MAX_BYTES`: a larger one is then refused
`PAYLOAD_TOO_LARGE`, and the outbox processor does not send it again.

## Differences from Go in health and clean-up

- **Timestamps** in the health report are the platform's wire format (six fractional digits,
  `Z`), not Go's `time.Time` text (up to nine digits, trailing zeros dropped). The same instant.
- **The S3 start-up check** resolves the credential chain when the service starts (on a virtual
  thread, 5 seconds at most), not when the store is built; the outcome recorded is the same.
- **The clean-up runs after the partitions whatever they did**: Go's pass returns before it when
  it cannot tell whether a parent is partitioned; this port runs it after a database failure too
  (it touches no database). A thread interrupt stops it early without reporting a failure (Go
  returns the context's error).
- **`/ready`** leaves `payload_store` out if the report ever threw (it cannot today); Go has no
  such case.
