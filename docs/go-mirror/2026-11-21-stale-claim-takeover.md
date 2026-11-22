> Mirroring is paused (2026-10-16); this port was the owner's exception. What Java is still missing
> from Go is in `PENDING.md` in this directory.

# Java mirror of Go's stale-claim takeover in dispatch delivery (2026-11-21)

Source: Go commit `2a8cd71e` ("dispatch pipeline: no stranded claims, leased /process claims,
every client's queues"), as `internal/platform/dispatchjob/processing/processing.go` and
`internal/platform/dispatchjob/lifecycle.go` stand on Go branch `feat/payload-table`
(`claimLease`, `lostClaim`, the second `resolvePayload` after a takeover, `ReclaimStaleDelivery`,
transition `TReclaimStale`), with the Go hand-off `docs/java-handoff-2026-11-20-payload-table.md`
section 8 (the second resolution). The owner asked for this port explicitly; everything else in
`PENDING.md` stays paused. Predecessor: `2026-11-21-payload-table.md`, which recorded "no
stale-claim takeover" as an accepted difference; that row now points here. Specification in this
repository: `docs/spec/dispatchjob.md` §2.4 (and §2.3, "Delivery"), `docs/spec/payload-store.md`
("Readers").

## What Go change this mirrors

| Go commit | Part | State in this port |
|---|---|---|
| `2a8cd71e` | `/api/dispatch/process`: a claim has a lease; a lost claim inside it is deferred, past it the claim is taken over | mirrored |
| `2a8cd71e` | `/api/dispatch/process`: the delivery does not follow the request, so a router hanging up does not cut an attempt short | already true in Java (shown by a test, nothing changed) |
| `2a8cd71e` | `/api/dispatch/process`: an outcome that could not be written answers 503 | mirrored |
| later Go (payload table) | the payload resolved again after a takeover | mirrored |
| `2a8cd71e` | `/api/dispatch/process` and `/api/dispatch/settled`: 503 for every internal error, never 500; a panic answers 503 | not mirrored here (open with the owner then, below); **mirrored since, on the owner's ruling of 2026-11-22**: `2026-11-22-owner-rulings.md`, item B |
| `2a8cd71e` | stale recovery returns a `PROCESSING` job untouched for `StaleAfter` (75 min) to `PENDING` (`TStaleProcessing`) | not mirrored here (open with the owner then, below); **mirrored since, on the owner's ruling of 2026-11-22**: `2026-11-22-owner-rulings.md`, item C |
| `2a8cd71e` | the scheduler publishes under its uncommitted claim | not applicable: Java's scheduler leaves a claimed job `PENDING` until it is published (`DispatchJobLifecycle`, "The scheduler's claim"), so a worker that dies mid-publish strands nothing (read from the code, not tested here) |
| `2a8cd71e` | the router-config document lists every client as a tenant with both lanes | not examined in this port |

## Changes

One commit on Java branch `feat/payload-table-gaps`, not pushed: `44f4492e`.

- `DispatchJobLifecycle`: transition `RECLAIM_STALE_DELIVERY` (`PROCESSING` → `PROCESSING`) and
  `reclaimStaleDelivery(id, createdAt, claimedBefore)`; a private `passThrough` for a transition on
  neither side of `PENDING` (refuses one that involves `PENDING`); `Selector.and(condition, value)`.
- `ProcessingTransitions`: `reclaimStaleDelivery`, abstract (not defaulted, so every seam states it).
- `ProcessingApi`: `claimLease(timeoutSeconds)` (`SubscriberDelivery.attemptTimeout` plus
  `CLAIM_LEASE_MARGIN` 30 s), the lost-claim decision (`lostClaim`, a sealed `LostClaim`), the
  second resolution after a takeover, `advance` reporting whether its write ran, the deferral
  answer (`delaySeconds` on the response), the class Javadoc's answer table.
- `DispatchScheduler`: its Javadoc no longer says the reaper recovers `PROCESSING`.
- Docs: `docs/spec/dispatchjob.md` (§2 transition table, §2.3 "Delivery", new §2.4),
  `docs/spec/payload-store.md` ("Readers"), `PENDING.md`, `2026-11-21-payload-table.md`, this
  ledger.

No migration. No wire change but the answers of the process callback below. The lockfile is
untouched (`/api/dispatch/` is outside it).

### The process callback's answers, before and after

| Case | Before | After | What the Java router does with the answer (`HttpMediator.classify`, `Pool`) |
|---|---|---|---|
| claim lost, job not `PROCESSING` | `200 ack:true "already claimed"` | the same | `Success`: acked, message gone |
| claim lost, job `PROCESSING` inside its lease | `200 ack:true "already claimed"` | `200 {"ack":false,"message":"delivery in progress","delaySeconds":n}` | `MediationResponse.resolve` → `Deferred(n)`: on a broker that honours a delayed return (SQS, Postgres) the message is nacked back with exactly `n` s; on NATS it is retried in place on the deferral curve, then nacked after 10 in-pipeline attempts. Its group waits behind it. No breaker failure |
| claim lost, job `PROCESSING` past its lease | `200 ack:true "already claimed"` (the job stayed `PROCESSING` for ever) | taken over and delivered; then as any delivery | as a delivery |
| claim lost past the lease, another copy took it over first | (as above) | `200 {"ack":false,"message":"delivery in progress","delaySeconds":1}` | `Deferred(1)`, as above |
| claim lost, the job reloaded is gone | (as above) | `200 ack:true "job not found"` | acked |
| claim lost, the reload or the takeover fails | (as above) | `500 ack:false "load failed"` / `"claim failed"` (503 since the owner's ruling of 2026-11-22, `2026-11-22-owner-rulings.md`) | R-57: a 500 is `ErrorConfig.rejected`, **acked to the review flow**: the message is dropped and the job stays `PROCESSING` (a 503 is returned to the broker) |
| after a takeover, payload store unavailable / not configured | (no takeover) | `503 ack:false "payload store unavailable"` / `"not configured"`, job `PROCESSING` under the new claim | `ErrorProcess` (`RETURN_TO_BROKER`): nacked back to the broker after the router's delivery backoff, counted as a breaker failure; the copy comes back, is deferred for the rest of the new lease, then takes it over |
| after a takeover, payload missing | (no takeover) | `200 ack:true "payload missing"`, job `FAILED` | acked |
| delivery made, its outcome could not be written | `200 ack:true` (job left `PROCESSING`, no message in flight) | `503 ack:false "status update failed"` | `ErrorProcess`: nacked back, so it **is** redelivered (the brief's condition for the 503 holds; the deferral answer was not needed) |
| delivery made, outcome written | `200 ack:true` | the same | acked |

A 503 counts as a failure on the router's breaker for the callback's URL (one breaker for every
job, keyed by origin and path), exactly as the payload store's 503 already did; a run of failed
status writes can therefore open the circuit for all dispatch deliveries for a while.

## Tests (mutation-checked)

New: `DispatchJobReclaimStaleDeliveryTest` (the guard rule by rule, a `@CsvSource` table: both
stale, both fresh, `last_attempt_at` NULL with `updated_at` stale or fresh, the attempt time
deciding either way, exactly at the cutoff; the winner's fresh claim time and every other column
untouched; of two concurrent callers on each of 20 jobs exactly one wins).

Added to `DispatchJobLifecycleTest` (the table's row: `PROCESSING` → `PROCESSING`, refused from
every other status including `IN_PROGRESS`), `DispatchJobLifecycleRandomTest` (the takeover among
the random operations), `ProcessingApiTest` (`theLeaseIsTheJobsDeliveryBoundPlusThirtySeconds`,
`aDeferralIsWholeSecondsRoundedUpAndAtLeastOne`, `aLostClaimInsideTheLeaseIsDeferredForTheRestOfTheLease`,
`aJobsOwnTimeoutLengthensItsLease`, `aLostClaimPastTheLeaseTakesTheClaimOverAndDelivers`,
`theClaimTimeIsTheLastAttemptNotTheLastUpdate`, `aCopyThatLosesTheTakeoverIsAskedBackInOneSecond`,
`aClaimTakenOverAMomentAgoIsNotTakenOverAgain`,
`twoCopiesPastTheLeaseDeliverExactlyOnce`, `aReloadOrTakeoverFailureAfterALostClaimIsA500WithoutDelivering`,
`anOutcomeThatCannotBeWrittenIs503AndLeavesTheJobProcessing` over the four writes,
`aFailedStatusWriteIsRecoveredByARedeliveryPastTheLease`, `theRouterHangingUpDoesNotCutTheAttemptShort`),
`ProcessingPayloadTest` (`aTakeoverResolvesTheOffloadedPayloadAgainAndSendsItsBytes`: exactly two
store reads and the exact bytes, signed; `aTakeoverWithTheStoreDownAnswers503AndLeavesTheClaimToLapse`;
`aTakeoverThatFindsThePayloadGoneFailsTheJobUndelivered`), and `PayloadFixtures.Flaky` (a store whose
first read answers and later reads fail or find nothing).

Changed to the new rule: `ProcessingApiTest.twoConcurrentCallbacksForOneJobDeliverToTheSubscriberExactlyOnce`
(the loser is now deferred, `delivery in progress`, not acked `already claimed`);
`aJobAlreadyBeingDeliveredIsAckedWithoutASecondDelivery` became
`aJobAlreadyBeingDeliveredIsDeferredWithoutASecondDelivery` (a job claimed just now is deferred for
the rest of a 60 s lease); `aStaleCopyDoesNotMakeAScheduledRetryEarly` also asserts its answer is
`already claimed`; the two test implementations of `ProcessingTransitions` (`ProcessingApiTest.FailingRepo`,
the pre-payload seam in `ProcessingPayloadTest`) implement `reclaimStaleDelivery`.

Mutants, applied by a script that replaced one string in the main code, ran
`DispatchJobReclaimStaleDeliveryTest`, `DispatchJobLifecycleTest`, `ProcessingApiTest` and
`ProcessingPayloadTest` through the reactor (`mvn -o -pl server -am test -Dtest=… -Dsurefire.timeout=600`)
and restored the file:

| # | Mutant (main code) | Pinning test | Result |
|---|---|---|---|
| L1 | the takeover without its claim-time guard | `DispatchJobReclaimStaleDeliveryTest.ofTwoConcurrentCallersExactlyOneWins`, `#takesTheClaimOver…` rows 2, 4, 6, 7, `#theWinnerStamps…`, `ProcessingApiTest.aCopyThatLosesTheTakeoverIsAskedBackInOneSecond` | killed |
| L2 | the guard on `updated_at` only | `#takesTheClaimOver…` rows 5, 6, 7, `ProcessingApiTest.theClaimTimeIsTheLastAttemptNotTheLastUpdate` | killed |
| L3 | the guard on `last_attempt_at` only | `#takesTheClaimOver…` row 3, `DispatchJobLifecycleTest.theWholeLifecycle…` | killed |
| L4 | `<=` for `<` | `#takesTheClaimOver…` row 7 | killed |
| L5 | no fresh claim time stamped | `#ofTwoConcurrentCallersExactlyOneWins`, `#theWinnerStamps…`, `ProcessingApiTest.twoCopiesPastTheLeaseDeliverExactlyOnce`, `#aCopyThatLosesTheTakeover…`, `ProcessingPayloadTest.aTakeoverWithTheStoreDown…` | killed |
| L6 | taken over from any live status but `PENDING` | `DispatchJobLifecycleTest.theWholeLifecycle…` | killed |
| A1 | a lost claim always acked (the old answer) | 13 tests, among them `aLostClaimInsideTheLease…`, `aLostClaimPastTheLeaseTakesTheClaimOverAndDelivers`, the three payload takeover tests | killed |
| A2 | the lease without its 30 s margin | `theLeaseIsTheJobsDeliveryBoundPlusThirtySeconds`, `aLostClaimInsideTheLease…`, `aJobsOwnTimeoutLengthensItsLease`, `aJobAlreadyBeingDelivered…` | killed |
| A3 | the lease from the default timeout for every job | `theLeaseIs…`, `aJobsOwnTimeout…` | killed |
| A3b | the handler passing no timeout to the lease | `aJobsOwnTimeoutLengthensItsLease` | killed |
| A4 | no 2-minute cap | `theLeaseIs…`, `aJobsOwnTimeout…` (the 900 s job) | killed |
| A5 | the whole lease deferred, not its rest | `aLostClaimInsideTheLease…`, `aJobsOwnTimeout…` | killed |
| A6 | a deferral rounded down | `aDeferralIsWholeSecondsRoundedUpAndAtLeastOne` | killed |
| A7 | a deferral of 0 allowed | same | killed |
| A8 | a copy that lost the takeover delivers anyway | `aCopyThatLosesTheTakeoverIsAskedBackInOneSecond` | killed |
| A9 | the takeover's cutoff now, not now minus the lease | none at first (the competing takeover always stamped after this copy's clock reading); `aClaimTakenOverAMomentAgoIsNotTakenOverAgain` added | survived, then killed |
| A10 | no second resolution after a takeover | the three `ProcessingPayloadTest` takeover tests (one store read, not two; a 200 where the store is down; a delivery where the payload is gone) | killed |
| A11 | the claim time read from `updated_at` only | `theClaimTimeIsTheLastAttemptNotTheLastUpdate` | killed |
| A12 | a failed status write reported as written | `anOutcomeThatCannotBeWrittenIs503…` (all four), `aFailedStatusWriteIsRecovered…` | killed |
| A13 | only the refused-credentials branch reporting a failed write as written | `anOutcomeThatCannotBeWrittenIs503…[MARK_FAILED]` | killed |
| A14 | a failed status write answered `200 ack:true` | the same five | killed |
| A15 | the deferral answered `ack:true` | 9 tests | killed |
| A16 | a store failure after a takeover answered `200 ack:true` | `aTakeoverWithTheStoreDownAnswers503AndLeavesTheClaimToLapse` | killed |
| H1 | (in `VertxListener`, the one mutant outside the change) the request's thread interrupted when its connection closes | `theRouterHangingUpDoesNotCutTheAttemptShort` | killed |

Not mutated: the lease boundary (`!now.isAfter(leaseEnds)` against `now.isBefore`): one
microsecond, not pinned cheaply. The `IN_PROGRESS` row of the lifecycle table is pinned by L6's
test.

**The hang-up test** (Go `TestProcess_RouterHangingUpDoesNotCutTheAttemptShort`) showed that
Java does not cut the attempt short: the router's connection is closed while the subscriber is
still answering, and the attempt completes and is recorded. Nothing was changed for it; H1 shows
the test would see the opposite.


## Deviations from Go

- **The 500 answers stayed** (load, hold, claim, and the reload and takeover after a lost claim): Go
  answers 503. Open with the owner then, below; answered 503 since the owner's ruling of
  2026-11-22 (`2026-11-22-owner-rulings.md`, item B).
- **The lease's boundary**: inside the lease up to and including its last instant, where Go takes
  that instant as past it; the takeover's guard is strict in both, so Java's API and SQL agree at
  the boundary (Go would ask for a takeover the SQL then refuses, answering the 1-second deferral).
  One microsecond; not tested.
- **The lease can end before a live attempt does.** `SubscriberDelivery`'s request timeout (the
  lease's bound) starts once a connection exists; the 30 s connect timeout comes before it, and the
  capped body read after it. A subscriber slow on all three can outlast the lease by up to about
  30 s, and a copy arriving then delivers a second time. Go's client timeout covers the whole
  exchange. The margin was kept at Go's 30 s, as the brief says; raising it to 60 s would cover the
  connect time.
- **A legacy `IN_PROGRESS` row**: `DispatchJobStatus.parse` reads it as `PROCESSING`, but the
  takeover's guard (as Go's) is `PROCESSING` only. Such a row's copy past its lease is answered
  the 1-second deferral, and comes back every second for as long as the message lives. Before this
  change it was acked away. No writer has produced `IN_PROGRESS` in either platform; not changed.
- **Time**: the claim and the takeover stamp the application's clock, as Go; the compare-and-set
  holds while the callers' clocks agree to within the lease (60 s at least).
- **At-least-once**: after a takeover the dead attempt may have reached the subscriber, and may
  have recorded its attempt row, so a second row with the same attempt number can exist (Go: the
  same).
- **JFR**: the deferrals emit `DispatchProcessedEvent` with result `InProgress`; the event's
  documentation lists neither it nor the existing `PayloadMissing` / `PayloadUnavailable`.

## Not verified

- No Go and Java against one shared database; no real router: the router's handling of each
  answer is read from `HttpMediator`, `MediationResponse` and `Pool`, not run end to end against
  the process callback.
- No platform process killed mid-delivery: the dead attempt is the row state it leaves
  (`PROCESSING`, an old claim), set by the tests.
- The listener's 130 s `DISPATCH` deadline interrupting an attempt that outlives it was read, not
  tested here.

## Open with the owner (not built here; both ruled and built on 2026-11-22)

The owner ruled on 2026-11-22: "yes to 503 and 75 minute sweep". Both are built:
`2026-11-22-owner-rulings.md`, items B and C. What follows is the question as it was put.

1. **503 instead of 500 for every internal error of the process callback** (Go
   `TestProcess_InternalErrorAnswers503`; also `/api/dispatch/settled` and a panic). Today a load,
   group-hold, revert, claim, reload-after-a-lost-claim or takeover failure answers 500; the router
   takes a 500 as the target's permanent answer (R-57) and acks the message to the review flow, so
   the job stays where it was (`QUEUED` until the 15-minute stale-`QUEUED` sweep, or `PROCESSING`
   for ever after a failed takeover). With 503 the router would return the message to the broker
   and it would be delivered once the database is back. This reverses the recorded Java position
   ("a database load failure in delivery answers 500 where Go answers 503",
   `2026-11-21-payload-table.md`).
2. **A stale-`PROCESSING` sweep** (Go `TStaleProcessing`, `RecoverStaleProcessing`: every
   `PROCESSING` job untouched for 75 minutes back to `PENDING`, with a `last_error` saying why).
   It would recover a `PROCESSING` job that no copy of its message will ever come back for (the
   message dead-lettered, or acked away after a 500 above); today nothing does. At-least-once: the
   dead attempt may have reached the subscriber. Java records that it has no `PROCESSING` sweep
   (`QueueMaintenance`; `docs/spec/dispatch-seam.md` §3, `StaleAfter`: "no `PROCESSING` sweep (the
   reaper's)"); the reaper's 15-minute `PROCESSING` cutoff (owner ruling 2026-09-22,
   `2026-09-22-stale-sweep-and-reaper.md` ruling 2) applies only to the `BLOCK_ON_ERROR` siblings
   it sweeps. A general sweep would be a new recovery path for the owner to rule on, and its
   threshold too (Go 75 minutes; the reaper's 15).
