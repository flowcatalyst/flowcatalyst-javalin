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
| 5 | Health (`GET /health/payload-store`, `/ready`), the file store's clean-up, ledger | not started |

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
- **Not ported**: `dispatch.create` from a function, the ingestion runtime, the payload edit
  (hand-off 9.6 to 9.8, Go 123).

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
  every other route's cap. The payload edit route is not in this port.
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
| `s3://bucket/prefix` | `S3ObjectStore`: AWS SDK v2 sync `S3Client`, default credential and region chains; ranged `GetObject`; `NoSuchKey`, `NotFound`, bare 404 are not found; 416 or `InvalidRange` is zero bytes; anything else is a store failure (a 403 included) |
| `file:///abs/path` | `FileObjectStore`: temporary file beside the target, forced to disk, renamed into place |

Anything else, or a bucket-less S3 URL, or a relative directory, stops the server.

## Configuration

Read by `PayloadConfig.fromEnv(env.reader())`; every name, default and rule is Go's. A value
that is not a whole number, a codec or a boolean stops the server, unlike the port's other
numeric knobs.

| Variable | Default | Rule |
|---|---|---|
| `FC_PAYLOAD_STORE` | empty | see above |
| `FC_PAYLOAD_OFFLOAD_MIN_BYTES` | `5120` | larger than this is offloaded; `0` never; negative or 1 to 2047 refused; with a store, below the inline maximum |
| `FC_PAYLOAD_INLINE_MAX_BYTES` | `1048576` | 1 to 2 147 483 647 |
| `FC_PAYLOAD_MAX_BYTES` | `5000000` | 1 to 2 147 483 647; with a store, at least the inline maximum |
| `FC_PAYLOAD_CODEC` | `zstd` | `zstd` or `none` once trimmed |
| `FC_PAYLOAD_CACHE_BYTES` | `67108864` | `0` disables; negative refused |
| `FC_PAYLOAD_TABLE_WRITES` | `false` | `1/true/yes/on`, `0/false/no/off`, any case |
| `FC_INGEST_BATCH_MAX_BYTES` | `16777216` | positive; at least twice the largest payload |

The largest payload is `FC_PAYLOAD_MAX_BYTES` when the switch is on, a store is configured and
the threshold is not 0; otherwise `FC_PAYLOAD_INLINE_MAX_BYTES`. The single-payload request cap
is twice that plus 65 536 bytes.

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
every counter, and Go's counter of that name has none.
