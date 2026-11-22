# The Java platform is paused again (2026-11-22): where it stands, and what was decided but not built

The owner's words, 2026-11-22: "I think document this work and pause the java version of flowcatalyst
now. Only work on the java framework if any of that touches this".

He added: "To be clear anything in the java framework can carry on".

So the pause is of the Java **platform**, this repository's port of the Go platform: nothing further
is built here until the owner resumes it. The Java **framework**, the Java form of the framework that
applications are built on, is not paused and its work carries on.

This file is the place to start from when the port resumes. It changes docs only.

## Where the port stands

`main` is `37e1917b`, pushed to `origin` on the owner's word on 2026-11-22. It holds everything built
between 2026-11-20 and 2026-11-22, each with its own ledger in this directory:

| Work | Ledger | Migrations |
|---|---|---|
| Payload table, payload store, request caps | `2026-11-21-payload-table.md` | V37 |
| Stale-claim takeover in dispatch delivery | `2026-11-21-stale-claim-takeover.md` | none |
| Dispatch job payload edit | `2026-11-21-payload-edit.md` | V38, V39 |
| Function-created dispatch jobs (`dispatch.create`) | `2026-11-21-function-dispatch.md` | none |
| Platform-config secrets encrypted at rest | `2026-11-21-platform-config-secrets.md` | V40 |
| External secret references | `2026-11-21-external-secret-references.md` | none |
| Ingestion, platform side (slices 1, 2, 3, 4, 5a, 5b, 6, 7) | `2026-11-21-ingestion.md` | V41 to V47 |
| The owner's three rulings of 2026-11-22 (application delete removes its config; 503 for internal errors of delivery; the 75-minute stale-`PROCESSING` sweep) | `2026-11-22-owner-rulings.md` | V48 |

**Go renumbered its two migrations when the branch was merged (2026-11-22, Go `88ca8e1f`).** Go's `main` had taken 122 for the field-worker photos, so the payload table is Go **123** (`123_payload_table.sql`) and the edited-payload ids are Go **124** (`124_payload_edited_payload_ids.sql`). The ledgers, comments and docs of this repository were written before that and say "Go 122" and "Go 123" for them: read 123 and 124. This repository's own numbers are unchanged.

The next free migration is V49. The OpenAPI lock has 220 paths and 295 operations; the catalogue has
157 event types, 24 roles and 248 role permissions. Ingestion is behind `FC_INGESTION_ENABLED` (off in
the server, on in fcdev).

The last full run, on `37e1917b`: server 7,174 tests, function host 494, parity 56, sdk 93, usecase
47, function-api 148, event-loop check 16, all passing; fcdev 279 with one failure,
`ConnectionSyncEndToEndTest`, which also fails on the tree from before this work.

Never run against this port: a Go runtime or a Go platform, a database shared with Go, real AWS
(Secrets Manager, Parameter Store, S3), a native image.

## Decided by the owner on 2026-11-22 and NOT built here

Each row is a decision the owner took the day the pause began. None is in this repository. "Go" says
whether the same change was made in the Go platform. Those are in Go's `main` since `b0529fde`
(2026-11-22), as F54 to F62 of Go's `docs/platform-bug-fixes.md` (migrations 125 and 126), with the
contract a port must mirror in Go's `docs/java-handoff-2026-11-22-owner-rulings.md`, one section per
decision. They are ordinary Go changes for this port to mirror when it resumes. The section named is where the ledger describes today's
behaviour.

| # | Decision | Go | Where today's behaviour is described |
|---|---|---|---|
| D1 | **A runtime id belongs to the account that first registered it**; another account using it is refused. An account then reaches only the bound secrets of ingestions its own runtimes hold. `instanceId` stays optional. | yes | ingestion ledger, slice 5a decision 1, slice 5b decision 1 |
| D2 | **Posting trace records for a polled ingestion needs the lease**, as the jobs call does. | yes | ingestion ledger, slice 6 decision 3 |
| D3 | **An ingestion's target URL is guarded as Go guards it** (no login in the URL, not `localhost`, not a loopback, link-local, multicast, private or reserved address, with Go's `FC_DELIVERY_ALLOW_PRIVATE` and `FC_DELIVERY_ALLOW_HOSTS`). Ingestion targets only: subscriptions and scheduled jobs keep the ruling of 2026-09-25. | Go has it | ingestion ledger, slice 2 decision 1 and deviation 1; slice 4 deviation 8 |
| D4 | **The function dispatch route runs the delivery-signing check**: a function may name a connection only if it may sign as that connection's account. The owner: "will need to apply to go as well". | yes | `2026-11-21-function-dispatch.md`, "Signing" |
| D5 | **Applying a set with no artifact store configured answers a named 503**, not a bare 500. No default store. | no (Go defaults to a local directory) | ingestion ledger, slice 3 decision 3 |
| D6 | **Exporting an ingestion whose extension source has no settings works**: the file carries the source's kind alone and reads back as the same definition. | yes | ingestion ledger, slice 3 decision 1 |
| D7 | **`secretsSet` on `config-set`, and `type` / `previousType` on `application:updated`, are added to the catalogued schemas** by a migration on both platforms, and this port then emits them. | yes | ingestion ledger, slice 2 deviation 4 and decision 2, slice 4 deviation 1 and decision 1 |
| D8 | **A draft create's `save.version` is 1** (the draft that was saved), and its message says so. | yes | ingestion ledger, slice 2 decision 3 |
| D9 | **A first poll takes a transaction lock on the runtime id** before its row is read, so two first polls of a new id are decided in turn. | yes | ingestion ledger, slice 5a decision 2 |
| D10 | **The lease of an EVENT target's ingestion is checked in the insert's transaction**, as the jobs' is. | yes | ingestion ledger, slice 5b decision 3 |
| D11 | **Only a real NUL escape is replaced in a trace record**, so a batch holding the text `\\u0000` is stored and not refused whole. | yes | ingestion ledger, slice 6 decision 2 |
| D12 | **Large request bodies are bounded before authentication, both ways**: on the five large ingest routes, answer 401 at once when neither an `Authorization` header nor the session cookie is present; and admit a body over 1 MB only within a process-wide budget, answering 503 with `Retry-After` beyond it. | no (a Java matter) | `2026-11-21-payload-table.md`, "Open risk for the owner" |
| D13 | **Fix the failing and the flaky tests**: fcdev's `ConnectionSyncEndToEndTest` (fails on every run), and the five that fail now and then in a full run and pass alone: `SessionCsrfTest`, `HttpMediatorVersionTest`, `Http2Test.http1Dot1StillWorks`, `Http2Test.h2cByUpgrade` (a 404 on a fresh port), `FnHostProcessTest.p1_platformUnreachableAfterAFailedFirstReconcile`. | no | this file |

Also in Go's `main` since the pause, and to mirror with the rest: **F63** (Go `b3f52efc`), the outbound
guard judges an address without its IPv6 zone and refuses a zoned one, and the ingestion source guard
refuses a host with a `%` in it. This port's source guard needs the same, and D3 brings the delivery
guard it applies to.

## Decided on 2026-11-22: stays as it is

No work follows from these; they close questions the ledgers left open.

- **What a trace shows a reader without `view-bodies`**: Go's rule is kept (the path, client and
  failure text of an http record, and a poll record's message and data fields, are shown).
- **A set apply makes its versions live without the promote permission**: kept. The set permission is
  the authority to make live.
- **Setting patterns are read as RE2** (the `Re2` translator), as Go's platform reads them.
- **Retention runs on every instance**, not only the leader.
- **`ing_kind_requirements` is not pruned**: a kind's last declared permission keeps the kind closed
  while no runtime reports it.
- **Concurrent resends of one keyed event** can store two events; left as Go has it.

## Found in Go and mirrored as it is

About 25 behaviours of Go that look wrong were mirrored and recorded in the ledgers ("Found in Go and
mirrored as it is", "In Go that looks wrong, mirrored"). By the owner's word they are being gathered
into one list in the Go repository; nothing changes here until Go changes.

## Not to be built without the owner's word (unchanged by the pause)

- `dispatch.create` for wasm and JS guests.
- Ingestion console pages (Go has only server-rendered ones, so they are new design here).
- `fcdev ingest`.
- The SPA work for the payload edit dialog and the function drawer.

## Resuming

1. Read `PENDING.md` (what Go had that Java lacked on 2026-10-16, and what was mirrored since).
2. Read this file's table, then Go's `docs/java-handoff-2026-11-22-owner-rulings.md` and F54 to F63
   of its `docs/platform-bug-fixes.md` for D1, D2, D4, D6 to D11 and the zone fix; mirror each as a Go
   change with its own ledger. D3, D5, D12 and D13 are this port's own.
3. `Claude.md`'s rules hold: every change with mutation-checked tests, the OpenAPI lock changed by
   insertion only unless Go's lock changed.
