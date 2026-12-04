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

## D9: the platform's events are not an application's (Go 139 = V51)

The owner ruled on 2026-12-04 that an application may no longer receive the platform's own events
(Go `docs/client-lifecycle-spec.md` §4.5): an application could sync a subscription to
`platform:admin:client:*` and receive every client's names, suspension reasons and notes. Mirrored here
with the Go change:

| Go | Here | What |
|---|---|---|
| `internal/platform/platformevents` | `io.flowcatalyst.platform.subscription.PlatformEvents` | the codes an application may bind (the lifecycle announcement, the three field revocations, the seven mail outcomes, each by exact code); since D11 none is delivered unaddressed |
| `fan_out.go` | `FanOut` | an application's subscription (one with an application code) receives a `platform:` event only addressed to it (the field revocations too, since D11); a console subscription (no code) and one of the `platform` application receive every platform event that is not addressed |
| `SyncSubscriptions` Validate | `SyncSubscriptions.validateInput` | a binding to any other platform type, a wildcard included, is a 400 `PLATFORM_EVENT_TYPE_NOT_SUBSCRIBABLE`; nothing of the sync is written |
| function wiring (`reconcileSubscriptions`) | `FunctionTriggerSync.checkPublish` (`checkPlatformEvent`) | a function's manifest is refused the same way, at publish here (Go refuses at promotion) |
| `139_platform_event_bindings.sql` | `V51__platform_event_bindings.sql` | moves the existing bindings that are not allowed to `msg_subscription_event_types_archive` (V26's table) with `archived_reason` `139_platform_event_type_not_subscribable`, and raises the counts as a NOTICE; the archive is the report |

Tests: `FanOutTest.platformEventsReachAnApplicationOnlyAsAllowed`,
`SubscriptionOperationsTest.syncRefusesAnApplicationsBindingToThePlatformsEvents`,
`FunctionTriggerSyncTest.publishRejectsASubscriptionToThePlatformsEventsAndPersistsNothing`, each
mutation-checked by removing its call (the test fails); `ClientLifecycleMigrationsTest.v51…` (run twice;
the console's and the platform's bindings stay). V51 changes no schema (its table and index exist from
V26), so the fingerprint is unchanged.

**D11** (the owner's approval of 2026-12-04; Go `docs/client-lifecycle-spec.md` §4.5): the field
revocations leave the unaddressed list (`PlatformEvents.DELIVERED_UNADDRESSED` is removed). Go writes
each once as the record, unaddressed, and once per application the worker, device or session concerns,
addressed to it, in the same transaction; this port has no field identity, so there is nothing to
address here, only the fan-out rule to mirror. `FanOutTest.platformEventsReachAnApplicationOnlyAsAllowed`
covers it: the record reaches the console's and the platform's subscriptions only, the copy its own
application's only, not another application's that binds the type. No migration. Ship it with the Go
release that writes the copies (`docs/STATUS.md`).
