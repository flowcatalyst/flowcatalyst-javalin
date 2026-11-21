> Mirroring is paused (2026-10-16); this port was the owner's exception. What Java is still missing
> from Go is in `PENDING.md` in this directory.

# Java mirror of Go's `dispatch.create`: a function creates dispatch jobs (2026-11-21)

Source: Go `internal/platform/function/control/dispatch.go` and its tests `dispatch_test.go` (14),
`dispatch_pool_test.go` (20), `dispatch_payload_test.go`, as they stand at Go `88b1914e`
(`feat/payload-table`, last change to the route `9d31e4b7`); `internal/functions/abi/describe.go`
(`DispatchTarget`, `Validate`, `DispatchPathProblem`), `internal/platform/function/operations/publish.go`
(`DISPATCH_NOT_OWNED`) and `wiring_pg_test.go`; `internal/functions/control/{control.go,client.go}`
and `internal/functions/runner/capabilities.go` for the host side. Read with Go
`docs/platform-bug-fixes.md` F23 and F24, which supersede `docs/java-handoff-2026-10-15-function-dispatch.md`,
and `docs/java-handoff-2026-11-20-payload-table.md` (9.6, the payload of a created job). JVM
functions only, by instruction. Spec in this repository: `docs/spec/function-context.md` §3a; also
`function-registry.md` (the codes), `dispatchjob.md` (the writer), `docs/functions.md` §7.1. PENDING C.

## What Go change this mirrors

| Go | Part | State in this port |
|---|---|---|
| describe `dispatches[]` `{target, path, pool?, connection}` (F23, F24) | the manifest's `dispatches`, connection required, Go's rules and messages | mirrored (`Manifest.DispatchSpec`) with Java's three-label address |
| publish `DISPATCH_NOT_OWNED` | a target of another application refused at publish | mirrored, and in `manifest/check` (so `fcdev fn validate`) |
| `POST /control/functions/dispatch-jobs` | every check, code, status and message | mirrored on Java's `hostId`/`address`/`version` control wire |
| `resolvePool` (F23) | own client, then client-less; ACTIVE; owner | mirrored |
| `resolveConnection` (F24) | four-step visibility, first match decides, status not checked | mirrored |
| the job through `NewJobFromItem`, `PreparePayloads`, `InsertBatch` | kind TASK, `fn.*` provenance, `dataOnly` true, `connection_id`, pool, payload table | mirrored through `DispatchJobIngestMapper`, `DispatchJobLifecycle.prepare`, `insertKeyed` with no key |
| delivery signed by the job's connection (F24) | resolver step 2b | already in Java (`2026-11-06-dispatch-job-connection-idempotency.md`); shown end to end here |
| the claim skips a paused connection's jobs (F24) | | already in Java; shown end to end here |
| runner: `dispatch` capability, strict meta, NOT_DECLARED / TOO_LARGE before the call | | mirrored as `ControlPlaneDispatcher` (typed API, so no unknown keys exist) |
| runner client `Dispatch`, its error classes | | mirrored as `HttpControlPlane.dispatch`, a `DispatchResult` carrying the platform's own code and status |
| Wasm/JS guest op 11, SDK `dispatches` helpers, SPA dispatch list, fcdev describe print | | **not mirrored** (out of scope) |

## Changes

The Java commit is `FUNCTION_DISPATCH_COMMIT_HASH`. No migration (V34 = Go 082 already carries
`msg_dispatch_jobs.connection_id`). No change to `openapi.lock.json` (control routes are outside
it, in `functions.openapi.json`), so `LockfileTest`'s counts are unchanged.

- `function-api`: `Dispatcher`, `DispatchJob` (record, builder, nested `Mode`), `DispatchResult`
  (`Dispatched(jobId)` / `Refused(code, status, message)`, `retryable()`), the form of `EmitResult`
  (owner ruling 2026-09-25, backlog item 11); `FunctionContext.dispatcher()` (abstract, as
  `events()` is).
- `server`: `platform/function/Manifest.java` (`dispatches`, `DispatchSpec`, `dispatchFor`, the
  strict and stored readers, `toJson`); `function/operations/PublishVersion.java`
  (`dispatchOwnershipProblems`); `function/api/FunctionApi.java` (`manifest/check` reports them);
  `function/api/FunctionDispatch.java` (new: the route, `Wiring`); `function/api/FunctionControlApi.java`
  (the route, `State.dispatching` with a constructor keeping the old shape, `requireLiveHost` and
  `resolveServedVersion` package-private); `dispatchjob/DispatchJob.java` (`withMaxRetries`);
  `dispatchjob/operations/EditDispatchJobPayload.java` (`isJsonType`, `isJson` public, reused);
  `server/Platform.java` (wiring); `resources/openapi/functions.openapi.json` (the operation
  `createFunctionDispatchJob`, schemas `DispatchRequest`, `Dispatch`, `KV`, `DispatchResponse`,
  `ManifestDispatch`, `dispatches` on `PublishManifestRequest` and `Manifest`, the publish codes);
  `resources/schemas/function-manifest.schema.json` (`dispatches`).
- `function-host`: `context/ControlPlaneDispatcher.java` (new), `ContextFactory`,
  `HostFunctionContext`, `InvocationEmitDefaults` (`invocationId`), `InvocationRunner`,
  `load/UnimplementedFunctionContext`, `reconcile/ControlPlane` (`dispatch`, `DispatchRequest`),
  `reconcile/HttpControlPlane` (`dispatch`).
- `examples/*/FakeFunctionContext.java`: `dispatcher()` (a refusing fake).
- `parity/surface.json`: the route.
- Docs: `docs/spec/function-context.md` §3a and X11, `function-registry.md`, `dispatchjob.md`,
  `docs/functions.md` §7.1, `PENDING.md` (C, the divergence list), `docs/STATUS.md`, this ledger.

## Tests (mutation-checked)

Go tests ported, by Go name (every Java test was run against a mutant of the code it pins, below):

| Go test | Java home |
|---|---|
| `abi_test.go` dispatch cases (format rules, duplicate, no connection) | `ManifestDispatchesTest` (7: parse and lookup, no connection named, every shape problem with its pointer, the path rules one by one, duplicate, round trip, the stored reader's drops) |
| `operations/wiring_pg_test.go` `TestPublish_DispatchTargets` | `PublishPromoteRetireTest#publishRefusesADispatchTargetOfAnotherApplication`; `FunctionCheckManifestApiTest#aDispatchTargetOfAnotherApplicationIsReportedPerEntry` (the `fn validate` path) |
| `dispatch_test.go` `TestDispatch_Success` | `FunctionDispatchTest#aDeclaredDispatchCreatesTheJob` |
| `_GuestCorrelationAndCausationWin` | `#theFunctionsCorrelationWinsAndItsCausationTravelsAsMetadata` |
| `_ExplicitZeroRetriesIsHonoured` | `#anExplicitZeroRetriesIsHonouredAndAbsentKeepsTheDefault` (also timeout, dataOnly, content type, code, descriptor) |
| `_NotDeclared` | `#aTargetOrPathTheVersionDoesNotDeclareIsRefused` |
| `_DeclaredOnlyByAnotherVersion` | `#aDeclarationOfAnotherVersionDoesNotAuthoriseTheCall` |
| `_TargetOfAnotherApplicationIsRefused` | `#aTargetOfAnotherApplicationIsRefusedEvenWhenItsAddressClaimsTheApplication` |
| `_ForeignTargetDoesNotLeakExistence` | `#aForeignTargetIsNotOwnedEvenWhenNoSuchFunctionExists` |
| `_TargetOfAnotherClientIsRefused` | `#aTargetOfAnotherOwnerIsRefused` (also client to platform) |
| `_TargetMissing` | `#aTargetThatDoesNotExistIsNotFound` |
| `_TargetCannotTakeASignedPost` | `#aTargetThatCannotTakeASignedPostIsUnavailable` (also a disabled target) |
| `_FieldValidation` | `#everyFieldRuleIsAValidationRefusal` (Go's 14 cases plus 10 more and the inclusive limits) |
| `_RequiresTheRunnerRole` | `#onlyAnAnchorHoldingTheHostPermissionMayCall` |
| `_UnknownFunctionAndVersion` | `#anUnservedFunctionOrVersionAndAMissingTargetAreRefused` |
| `_ClientAgainstRealServer` | `function-host` `FunctionHostListenerIntegrationTest#aJvmFunctionDispatchesThroughTheHostAndGetsItsResultBack` (real platform, real host, a real JVM function) and `HttpControlPlaneDispatchTest` (5) |
| `dispatch_pool_test.go`, its 20 | `FunctionDispatchPoolTest` (20, one per Go test, the sub-tests as steps) |
| `dispatch_payload_test.go` `TestDispatch_NewShapePayloadRow` | `FunctionDispatchDeliveryTest#withTheSwitchOnTheJobHasItsOwnPayloadRowAndItsDeliveryIsTheBytesSignedByTheConnection` (held and offloaded, delivered by the real `/api/dispatch/process` with the real credentials resolver, signature checked against the connection's account and not the application's; the 256 KiB cap) |
| F24 `poller_paused_connection_pg_test.go` | `FunctionDispatchPausedConnectionTest` (the route's job held by the real poller while paused, `PENDING`, no attempt, no error; released on reactivation) |
| `runner/capabilities` dispatch checks | `ControlPlaneDispatcherTest` (3) |

New beyond Go: `FunctionDispatchTest#theHostsServedVersionIsTheOneChecked`,
`#aPlatformFunctionsJobHasNoClientAndItsPayloadIsTheBytesSent`;
`FunctionDispatchDeliveryTest#withTheSwitchOffThePayloadIsTheJobsColumn`,
`#aPayloadThePayloadServiceRefusesIsTheIngestRoutesRefusal`; `function-api` `DispatchJobTest` (3).
Existing tests changed, and why: `FunctionOpenApiCoverageTest` (33 → 34 routes, the new route);
`FunctionOpenApiConformanceTest` (the scenario's function declares a dispatch to its own `/hook` and
the route is driven once and refused once; its harness gets the dispatch wiring);
`FunctionManifestSchemaTest` (the `dispatches` level in its three walks);
`CredentialCsrfIntegrationTest` (the new unsafe route decided: a runner bearer token);
`FakeControlPlane` (the new interface method). No test was weakened or deleted.

Mutants (each applied to the main code, the named tests run through the reactor with
`-Dsurefire.timeout=900`, the file restored by copy and `touch` from a backup outside the repo):

| # | Mutant | Killed by |
|---|---|---|
| m1 | a declaration may omit `connection` | `ManifestDispatchesTest#aDeclarationWithoutAConnectionIsRefusedNamingIt`, `PublishPromoteRetireTest#publishRefuses…` |
| m2 | publish skips `DISPATCH_NOT_OWNED` | `PublishPromoteRetireTest#publishRefusesADispatchTargetOfAnotherApplication` |
| m3 | ownership by prefix | `FunctionCheckManifestApiTest#aDispatchTargetOfAnotherApplicationIsReportedPerEntry` |
| m4 | `manifest/check` skips ownership | the same |
| m5 | duplicate keyed on the pool too | `ManifestDispatchesTest#aTargetAndPathMayBeDeclaredOnce` |
| m6 | `toJson` drops `dispatches` | `ManifestDispatchesTest#theStoredShapeRoundTrips`, `PublishPromoteRetireTest` |
| m7 | `%` allowed in a path | `ManifestDispatchesTest#thePathMustBeALiteralAbsolutePath` |
| d01 | the first declaration instead of the matching one | `FunctionDispatchPoolTest#theMatchingDeclarationDecides` and three of `FunctionDispatchTest` |
| d02 | no application pre-check | `#aForeignTargetIsNotOwnedEvenWhenNoSuchFunctionExists` |
| d03 | no application-id check | `#aTargetOfAnotherApplicationIsRefusedEvenWhenItsAddressClaimsTheApplication` |
| d04 | no owner check | `#aTargetOfAnotherOwnerIsRefused` |
| d05 | any endpoint accepted | `#aTargetThatCannotTakeASignedPostIsUnavailable` |
| d06 | a disabled target accepted | the same |
| d07 | pool status not checked | `FunctionDispatchPoolTest#aSuspendedOrArchivedPoolIsRefused` (+2) |
| d08 | pool owner not checked | `#aPoolOwnedByAnotherApplicationIsRefused` |
| d09 | no own-client pool lookup | `#aPoolIsVisibleToItsOwnClientThenClientless` |
| d10 | resolved pool not set on the job | 7 of `FunctionDispatchPoolTest` |
| d11 | connection not set on the job | `FunctionDispatchDeliveryTest` (2), `FunctionDispatchPausedConnectionTest`, 5 of `FunctionDispatchPoolTest` |
| d12 | a paused connection refused | `FunctionDispatchPausedConnectionTest`, `#aPausedConnectionStillCreatesThePendingJob` (+1) |
| d13 | shared connection before the application's | `#aConnectionOfTheFunctionsApplicationWinsAndAnotherApplicationsIsNotFound` |
| d14 | client-less connection before the client's | `#aConnectionIsVisibleToItsOwnClientThenClientless` |
| d15 | explicit 0 retries not kept | `#anExplicitZeroRetriesIsHonouredAndAbsentKeepsTheDefault` |
| d16 | reserved prefix case-sensitive | `#everyFieldRuleIsAValidationRefusal` |
| d17 | `dataOnly` defaults false | `#aDeclaredDispatchCreatesTheJob` |
| d18 | payload not prepared (legacy column with the switch on) | `FunctionDispatchDeliveryTest#withTheSwitchOn…` |
| d19 | the 256 KiB cap raised | `#everyFieldRuleIsAValidationRefusal`, `FunctionDispatchDeliveryTest#withTheSwitchOn…` |
| d20 | `requestCorrelationId` ignored | `#aDeclaredDispatchCreatesTheJob` (+1) |
| d21 | code ownership not checked | `#everyFieldRuleIsAValidationRefusal` |
| d22 | the route's auth gate removed | `#onlyAnAnchorHoldingTheHostPermissionMayCall` |
| d23 | the payload service's size cap skipped | **survived** at first (with the switch on, `prepare` refuses it too); a switch-off case was added to `#aPayloadThePayloadServiceRefusesIsTheIngestRoutesRefusal`, which then killed it |
| d24 | no `fn.address` provenance | `#aDeclaredDispatchCreatesTheJob` |
| d25 | UTF-8 decoded leniently | `#everyFieldRuleIsAValidationRefusal` |
| d26 | `causationId` not carried as metadata | `#theFunctionsCorrelationWinsAndItsCausationTravelsAsMetadata` |
| h1 | the host skips its declaration check | `ControlPlaneDispatcherTest#anUndeclaredTargetIsRefusedWithoutCallingThePlatform` |
| h2 | the host's size check exclusive of the limit | `#aPayloadOver256KiBIsRefusedWithoutCallingThePlatform` |
| h3 | the host drops the invocation id | `#aDeclaredCallNamesTheVersionAndTheInvocationAndReturnsThePlatformsAnswer` |
| h4 | a refusal's status fixed at 400 | `HttpControlPlaneDispatchTest#aRefusalCarriesThePlatformsCodeStatusAndReason` |
| h5 | a created job with an unreadable answer reported as refused | `#aCreatedJobWithAnUnreadableAnswerIsStillDispatched` |
| h6 | no refresh after a 401 | `#a401RefreshesTheTokenOnceAndRetriesTheSameRequest` |
| h7 | an explicit `maxRetries: 0` not sent | `#theBodyCarriesTheServedVersionTheInvocationAndEveryMemberSet` |
| h8 | `Platform` wires the route with no dispatch | `FunctionHostListenerIntegrationTest#aJvmFunctionDispatchesThroughTheHostAndGetsItsResultBack` |

No mutant survived in the end (d23 survived once and its test was strengthened).

## Deviations from Go

- **The control wire is Java's** (ruling): `hostId`, `address`, `version` name the served version,
  checked as the emit route checks it (`HOST_UNKNOWN`, `FUNCTION_NOT_SERVED_BY_HOST`, 409), where Go
  takes `functionId` and any version of it (`Function_NOT_FOUND`, 404). So Go's "unknown function or
  version" answers are 409 here, and a version the host does not serve (neither live nor the newest
  candidate in its pool) cannot dispatch.
- **Addresses have three labels** (ruling): `app.service.name`; the declaration's `target` is
  parsed as one, so Go's two-label message reads `(app.service.name)` here.
- **The manifest's codes are its own**: a shape problem is `DISPATCH_INVALID` and a repeated
  `(target, path)` `DISPATCH_DUPLICATE`, each with its JSON pointer and every one reported, where Go
  reports one `DESCRIBE_INVALID` listing the problems. The messages are Go's.
- **A stored declaration with no connection**: Go's runtime parse refuses the version
  (`CORRUPT_DESCRIBE`, 500); this port's tolerant stored reader drops the entry (logged), so the
  call is `DISPATCH_NOT_DECLARED` (403). Go's defence-in-depth `CONNECTION_REQUIRED` cannot arise
  (a `DispatchSpec` cannot be built without a connection), so it is not coded.
- **A disabled target** is `DISPATCH_TARGET_UNAVAILABLE` (Java addition): no host serves a disabled
  function, so a job for it could never be delivered.
- **Which endpoint a path reaches** is the host's rule (the most specific pattern, a `webhook`
  endpoint is POST only), not Go's method-aware router: a non-webhook endpoint at the path is "not a
  webhook endpoint" unless its methods exclude POST ("no endpoint accepting POST"). Both are
  `DISPATCH_TARGET_UNAVAILABLE`.
- **The delivery URL** is `FC_FN_POOL_URL` with the target's live pool + `/functions/<address><path>`
  (promote wiring's builder here), not Go's runner template `/fn/…`.
- **One wiring, one unwired answer**: the route's dependencies are one optional `Wiring`; absent,
  every call is 500 `DISPATCH_UNWIRED` (checked after the target checks, before the target's live
  version is read). Go checks each repository where it is used.
- **The application code** is the function's address's first label (fixed at create, R1), as
  publish reads it and as Go reads its function's stored code; the emit route reads the application
  row instead. Equal in every function this platform creates.
- **Byte limits**: metadata keys and values, the code and the correlation id are measured in UTF-8
  bytes, as Go's `len`.
- **The payload's size cap of the payload service** (`checkSize`, the largest payload) applies
  after the 256 KiB cap whatever the switch says, as on the ingest routes; Go has only
  `PreparePayloads`' refusal. A refusal answers as the ingest routes' (`PAYLOAD_TOO_LARGE` /
  `PAYLOAD_NOT_TEXT` 400, `PAYLOAD_STORE_UNAVAILABLE` 503).
- **The keyed insert, with no key**: `insertKeyed(List.of(prepared), List.of())`, the singular
  ingest route's insert; a function's job has no idempotency key, so it is not deduplicated, as in Go.
- **Unknown members of the body are ignored** (the platform's Jackson configuration), so a `pool`
  or `connectionId` in the call creates the job on the declaration's (Go's tests accept either a
  refusal or that).
- **The host's correlation default** is the one `emit` gets (the inbound event's correlation, else
  `X-Correlation-Id`, else the invocation id), sent as `requestCorrelationId`; Go's runner sends
  `X-Correlation-Id` only. `causationId` is the function's only, as in Go.
- **The function API is typed**: `DispatchJob` has no pool, connection or URL member, so Go's
  "unknown meta key is BAD_REQUEST" has nothing to refuse; metadata is a `Map` (Go's SDKs also take a
  map), sent as the `[{key, value}]` list. Refusals are a `DispatchResult` carrying the platform's
  own code and status (Go maps them to `NOT_ALLOWED`/`BAD_REQUEST`/`UNAVAILABLE` classes); the host's
  own two refusals use the platform's codes (`DISPATCH_NOT_DECLARED` 403,
  `DISPATCH_PAYLOAD_TOO_LARGE` 400), where Go's runner says `NOT_DECLARED` / `TOO_LARGE`.
- **Signing**: as in Go, any connection the function may see can sign its jobs, a shared
  (application-less) one included. This port's ingest routes also run the delivery-signing guard
  (S3.2: a caller may name a connection only if it may sign as that connection's account); the
  function route does not, because Go's does not and the caller is the host. **For the owner**: a
  shared connection whose account belongs to another application would let a function's jobs be
  signed as that application. Not changed here.

## Where the Go hand-off and PENDING C were out of date

- The hand-off (2026-10-15) has `dispatches: [{target, path}]`; Go now requires `connection` and
  takes an optional `pool` (F23, F24).
- It says the job's `serviceAccountId` and `dispatchPoolId` are unset and that "credential
  resolution needs nothing new" (the application's account signs). Now the declared pool is set,
  the job carries `connection_id`, and the connection's account signs (F24 removed F23's
  `serviceAccountId` rule).
- It lists the target's own dispatch pool as deferred; F23 made the pool the declaration's.
- F23's "a PAUSED connection is `CONNECTION_NOT_ALLOWED`" was reversed by F24: a paused connection
  holds the job.
- It says `DISPATCH_TARGET_UNAVAILABLE` is 409; correct (Go's business-rule kind is 409), as here.
- It names the wire schemas `Dispatch`, `DispatchRequest`, `DispatchResponse`, `KV` "in
  `api/openapi.lock.json`"; this port has them in `functions.openapi.json`, where its control routes
  are documented, not in the main lock.
- It does not mention the payload table; Go's route now prepares the payload through it
  (`9d31e4b7`), the 256 KiB cap kept.
- PENDING C pointed at `function-host/.../context/ControlPlaneEvents.java` for the carrier and said
  "Job creation goes through the existing dispatch-job create path" and "Not idempotent by design";
  all still right. Its list of Go tests named `internal/functions/control/client_test.go`,
  `runner/runner_test.go`, `abi/abi_test.go`, which test the Go runner's own plumbing; their Java
  counterparts are `HttpControlPlaneDispatchTest`, `ControlPlaneDispatcherTest`,
  `ManifestDispatchesTest`. The brief's paths `functions/abi/describe.go` and `ingestor/function-api`
  are `internal/functions/abi/describe.go` and `internal/functions/control` / `runner` in the Go tree
  (there is no JVM function API in Go).

## Not verified

- No WebAssembly or JavaScript guest can dispatch; `UnimplementedFunctionContext` throws for
  `dispatcher()` as it does for `events()`.
- The examples' fake contexts were changed but the examples profile (`-Pexamples`) was not built.
- `frontend/src/api/generated-functions/types.gen.ts` was not regenerated from the changed
  `functions.openapi.json` (SPA out of scope); `tools/frontend-drift.sh` and `tools/sdk-drift.sh`
  were not run.
- A real delivery to a real function host's `webhook` endpoint was not run: the end-to-end tests
  deliver to a stand-in subscriber (signature checked) and, separately, a real JVM function creates
  a real job through a real host and platform. The target endpoint's own verification of the
  connection's signature therefore rests on the connection naming the application's account.
- The parity harness against a real Go platform (`ParityRunTest`) needs a Go toolchain and was
  skipped as always; no parity scenario drives the new route (Go's wire differs: `functionId`).
