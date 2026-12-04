# Client lifecycle: the two migrations and the fan-out's audience rule (Go 137, 138; 2026-12-04)

The owner, 2026-12-04, through the session that built the Go side: the Java platform is in use beside
Go, so it mirrors Go's migrations 137 and 138 and the fan-out rule that goes with 138. This is an
exception to the pause of 2026-11-22 (`2026-11-22-pause-and-decisions.md`), like the ones before it;
the rest of the port stays paused.

The Go side is the client lifecycle, items 1 and 2 of the framework contract `tenant-lifecycle.md`
(Go `docs/client-lifecycle-spec.md`, sections 3 and 4; Go commits `e0177fca` and `fbc16977`).

## What is mirrored

| Go | Here | What |
|---|---|---|
| `137_client_lifecycle_revisions.sql` | `V49__client_lifecycle_revisions.sql` | the sequence `app_client_lifecycle_revision_seq`, the table `app_client_lifecycle_revisions` (a revision per application and client), and the grant of `platform:application-service:client-state:view` to an existing `platform:application-service` role |
| `138_event_audience.sql` | `V50__event_audience.sql` | `msg_events.audience_application_code`, nullable, no default, under a 5 s lock timeout |
| `internal/stream/fan_out.go` `matchesAudience` | `Subscription#matchesAudience`, used by `FanOut` | an event with an audience reaches only the subscriptions whose `application_code` equals it; an event without one is matched as before |

Both migrations are Go's Up statements, one for one, and are idempotent, so either platform may run
first on a shared database (`docs/database.md`, ground rules; Go `docs/large-table-schema-changes.md`
rule 6). Neither needs an ops script: adding a nullable column without a default does not rewrite
`msg_events`. The jOOQ code is regenerated (`MsgEvents.AUDIENCE_APPLICATION_CODE`, the new table, and
`Sequences.java`, which now exists because a migration creates a sequence of its own).

Tests: `FanOutTest.addressedEventReachesOnlyItsApplication` (own application only; not another
application's subscription to the same type, not a wildcard, not a subscription with no application
code; an event without an audience reaches all four), mutation-checked by removing `matchesAudience`
from the match (the test fails). `ClientLifecycleMigrationsTest`: V49 grants the read to the existing
service role and no other, run twice; the table takes a revision from the sequence; V50 adds the column
nullable with no default.

## What is not mirrored, and what follows

- **The read** (`GET /api/applications/{appCode}/client-states[/{clientId}]`) is not served here.
- **The announcement is not written here.** Go's event sink raises the revisions and writes one
  `platform:lifecycle:client:changed` per application concerned whenever a client's status or an
  application's enabling changes; this port's use cases do neither. While this port is the running
  platform, an application built on the framework is not told of such a change and the revision does
  not rise; the application sees the change only when it next reads the answer from Go.
- Mirroring those is the rest of Go's items 1 and 2, and items 3 to 5 (offboarding) after them.

## How it ships with Go

This port's audience rule must be released **before, or with,** the Go release that writes addressed
events (Go `fbc16977`). An older build of this port, run against a database where Go has written
addressed events, would deliver each to every subscription to `platform:lifecycle:client:changed`,
whatever its application: another application would learn which clients of others changed. The rule
here makes a rollback from Go to this port safe. The order is in Go's `docs/client-lifecycle-spec.md`
section 9.
