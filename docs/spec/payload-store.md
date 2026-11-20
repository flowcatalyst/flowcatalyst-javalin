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
| 3 | Writers behind `FC_PAYLOAD_TABLE_WRITES` | not started |
| 4 | Request caps and 413, the outbox processor's byte cut and 413 split | not started |
| 5 | Health (`GET /health/payload-store`, `/ready`), the file store's clean-up, ledger | not started |

The service is built once at start-up in a process that runs the platform API
(`Server.buildApiAndReaper`) and held by `Platform`, which gives it to `EventRepository`,
`DispatchJobRepository` and the delivery callback (`ProcessingApi.State`). A component built
without it (tests, tools, the scheduler's own repository) uses `PayloadService.none()`: the
default configuration and no store, so it reads legacy rows and payloads held in the database,
and an offloaded payload is `StoreNotConfigured`. No writer uses the service yet (slice 3).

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
