> Mirroring is paused (2026-10-16); this port was the owner's exception. What Java is still missing
> from Go is in `PENDING.md` in this directory.

# Java mirror of Go's external secret references (2026-11-21)

Source: Go branch `feat/payload-table` of `../flowcatalyst-go` (read at `88b1914e`): the hand-off
`docs/java-handoff-2026-11-04-external-secret-references.md`, the spec
`docs/external-secret-references.md`, and the code and tests of `internal/secretref/`
(`resolver.go`, `aws.go`, `config.go`, `errors.go`, `write.go`, `scope.go`, `metrics.go`, the fakes in
`secretreftest/`), the function settings read and write (`ResolveSettingsForControl`, `ListSettings`,
`PutSetting`, `control/document.go` `logUnresolved`) and the platform-config write, reveal and
display (`set_property.go` `ValidSecretValue`, `service.go` `resolveSecret`, `repository.go`
`withReference`, `entity.go` `MaskedValue`, `api.go` `revealSecret`), as they stand through the
commits below. The second of two security prerequisites for a later port of the ingestion runtime.
Specification in this repository: `docs/spec/secret-references.md` (new),
`docs/spec/platformconfig.md` (§3.4, §4, §5), `docs/spec/function-context.md` (§1),
`docs/spec/encryption.md` (§3, §4).

## What Go change this mirrors

| Go commit | Part | State in this port |
|---|---|---|
| `98ade61c` | the resolver: `aws-sm://<name-or-arn>[#key]`, `aws-ps://<parameter>`, ARN region, clients built lazily per region from the default chain, interfaces for fakes | mirrored (`shared.secretref`) |
| `98ade61c` | `FC_SECRET_REFERENCE_ALLOW` (empty = off), checked at the write and at every resolve | mirrored |
| `98ade61c` | the cache: `FC_SECRET_REFERENCE_TTL` 5m, shared fetch detached from the caller, stale on error up to `FC_SECRET_REFERENCE_MAX_STALE` 1h with a WARN, failures remembered 30 s | mirrored |
| `98ade61c` | the codes `SECRET_REFERENCE_NOT_FOUND` / `_DENIED` / `_KEY_MISSING` / `_UNAVAILABLE` / `_NOT_ALLOWED` / `_UNSUPPORTED` | mirrored |
| `98ade61c` | the write checks on function SECRET/DB settings and platform-config `SECRET`s (400) | mirrored (Java's function DB DSN is a secret: one write path) |
| `98ade61c` | the desired document resolves (left out and logged once per function, key, code per TTL) | mirrored |
| `98ade61c` | the config reveal resolves after decryption; 409 / 503; no audit row when unresolved | mirrored |
| `98ade61c` | the ingestion runtime's secret fetch resolves | **not mirrored**: no ingestion runtime in this port (below) |
| `98ade61c` | display: a reference shown where a secret is masked (config list/get, function settings list) | mirrored |
| `98ade61c` | metrics `fc_secret_reference_resolve_total{outcome}`, `fc_secret_reference_errors_total{code}` | mirrored, on the shared registry |
| `98ade61c` | the console (platform-config and function pages), fcdev's help text and `ingest config set --secrets-file` | **not mirrored** (no SPA or fcdev work in this slice) |
| `56c43d68` (`scope.go`, M6) | `{app}` / `{client}` scoped allow-list entries matched against the row's owner at the write and the resolve; `PrecheckWrite`; one WARN per loose entry | mirrored |
| `56c43d68` (M18) | `SECRET_VALUE_INVALID` for a stored ciphertext given as secret input | **not mirrored** (a security-scan fix of its own, PENDING M) |

### What `scope.go` adds (newer than the hand-off)

The hand-off's allow-list is plain text prefixes. `scope.go` (Go `56c43d68`, security-scan M6) adds
**scoped entries**: an entry may hold `{app}` and `{client}`, each a whole path segment, and then
admits a reference only when the reference has, at those segments, exactly the application code
and the client id of the row the secret belongs to (`Owner`). Without it, every application's
service account (which may write and reveal its own application's config secrets) could store a
reference to any secret under an allowed prefix and read it back. Concretely: `Owner{Application,
Client}`; `matchEntry(entry, ref, owner, anyOwner)` (a plain entry is the raw prefix it always was;
a placeholder the owner lacks, an owner value with a `/`, a segment empty, `.` or `..`, or a
placeholder that is not a whole segment never matches); `Allowed`/`Resolve`/`CheckWrite` take the
owner; `PrecheckWrite` for a validate phase that does not know the owner yet (a placeholder meets
any segment); `WarnLooseEntries` logs one WARN per plain entry not ending in `/` and per malformed
placeholder at load.

Mirrored as `SecretOwner`, `AllowEntries.matches` (the table `AllowEntriesTest`, Go `TestMatchEntry`
row for row plus `.`, empty-segment and ARN rows), `SecretReferences.refusal` / `resolve` /
`checkWrite` with the owner, `precheckWrite`, and `AllowEntries.warnLoose` called by
`SecretReferenceConfig.fromEnv`. The owners: a config row's application code and client id
(`PlatformConfigRules.ownerOf`); a function's address application label, which is its
application's code (codes are immutable and must be a DNS label to own a function), and its client
id (`Function.secretOwner`).

## Changes

The Java commit is `SECRET_REFS_COMMIT_HASH`.

- `shared/secretref/` (new): `SecretReferences` (the resolver: `isReference`, `refusal` (Go
  `Allowed`), `resolve` → `Result<ResolvedSecret, SecretReferenceError>`, `checkWrite`,
  `precheckWrite`, the cache, `classify`, `pickKey`), `SecretReferenceConfig` (the three variables,
  Go durations), `AllowEntries` (the matcher, the loose-entry WARN), `SecretOwner`,
  `SecretReferenceError` (sealed, one record per code; `toUseCase`, `isUnavailable`),
  `ResolvedSecret` (masked `toString`), `SecretStores` (the seam: a Secrets Manager and a Parameter
  Store reader per region), `AwsSecretStores` (production: lazy, one client per region, 30 s call
  timeout, Apache 5 HTTP client), `SecretReferenceMetrics`.
- `function/Function.java`: `secretOwner()`.
- `function/FunctionSettingsRepository.java`: a `SecretReferences` (the two-argument constructor
  keeps the feature off); `SecretInfo.reference`; `resolveSecrets(functionId, keys, owner)`
  (replaces `decryptSecrets`; tests `isReference` before decrypting) with `ResolvedSecrets` and
  `UnresolvedSecret`; `secretReferences()`.
- `function/operations/DesiredState.java`: resolves through `resolveSecrets` for
  `f.secretOwner()`; `logUnresolved` (ERROR once per function, key, code per TTL, timed by the
  build's `now`).
- `function/operations/SetFunctionSecret.java`: `precheckWrite` in validate, `checkWrite` for the
  function's owner in execute.
- `function/api/FunctionApi.java`: `SecretKeyResponse.reference`.
- `platformconfig/PlatformConfigRules.java`: a `SecretReferences` (the four-argument constructor keeps
  the feature off); `secretReferences()`, `ownerOf`, `shownValue`; `handedOut` resolves.
- `platformconfig/operations/SetProperty.java`: `validSecretValue(value, owner, references)` runs
  `checkWrite`.
- `platformconfig/api/PlatformConfigApi.java`: list, get and PUT show `shownValue`; the reveal
  answers 503 for `SECRET_REFERENCE_UNAVAILABLE` (WARN with code and message);
  `ConfigResponse.from(c, identifier, shown)`.
- `server/Server.java`: one `SecretReferences` per platform process from `env.reader()`, its
  metrics on the shared registry; `server/Platform.java`: takes it, passes it to the rules and the
  function settings repository.
- `server/pom.xml`: `software.amazon.awssdk:ssm` (BOM 2.54.2, `netty-nio-client` excluded).
- `openapi/functions.openapi.json`: `SecretKeyResponse.reference` (optional); the secret PUT's 400
  description names the two codes.
- Tests: below. Docs: the four specs above, `PENDING.md`, `docs/STATUS.md`, this ledger.

No migration. No change to `openapi.lock.json` (Go's lock has no change for this).

## The dependency

`software.amazon.awssdk:ssm:2.54.2` was not in the local Maven cache. It was fetched once online
with `mvn dependency:get -Dartifact=software.amazon.awssdk:ssm:2.54.2`; a diff of the cache's AWS
jars before and after shows only `ssm-2.54.2.jar` new (its other dependencies were already there for
`secretsmanager`). Every build since ran offline. The AWS service jars carry no native-image metadata
of their own (only `sdk-core` does) and `server/native-config/reachability-metadata.json` holds no
AWS entries (`secretsmanager`, `s3`, `sqs` rely on the GraalVM metadata repository the build
enables), so nothing was added for `ssm`. `make native-server` (Oracle GraalVM 25.0.4.1) built
`server/target/fc-server` with no new warning, and the image contains `DefaultSsmClient` and
`AwsSecretStores`; the image was not run, so no Parameter Store call was made from it.

## Tests (mutation-checked)

Runs (offline, `JAVA_HOME=$(mise where java)`): the new classes, `make test-one
T='SecretReferencesTest,AllowEntriesTest,PlatformConfigSecretReferenceApiTest,PlatformConfigSecretReferenceScopeTest,DesiredStateSecretReferenceTest,FunctionSecretReferenceApiTest'`
(69 tests: 25, 33, 5, 1, 2, 3); the affected packages, `make test-one
T='io.flowcatalyst.platform.function.**,io.flowcatalyst.platform.platformconfig.**,io.flowcatalyst.platform.shared.secretref.**,StructuredLoggingTest,LockfileCoverageTest,EncryptionTest'`
(1155, before `aRefusalInValidateComesBeforeTheFunctionIsLoaded` was added); `make test` (clean reactor): server 6531 run, 0
failures, 1 skipped; function-host 494, 0 failures; fcdev 279, 1 failure, the known
`ConnectionSyncEndToEndTest` (fails on untouched HEAD), so the reactor stopped before parity; parity
run alone, `mvn -o -pl parity -am test -Dtest='io.flowcatalyst.parity.**'`: 56, 0 failures, 1 skipped.

Go tests ported, by Go name:

| Go test | Java home |
|---|---|
| `resolver_test.go` `TestResolveSecretsManagerWhole` | `SecretReferencesTest#aSecretsManagerReferenceResolvesToTheWholeSecretString` |
| `TestResolveSecretsManagerKey` | `#aKeyPicksAFieldOfTheJsonObjectAndTheSecretIsFetchedOnce` (plus exact number text, `false`, a negative number, a duplicate key, an array, trailing text) |
| `TestResolveParameterStore` | `#aParameterStoreReferenceResolvesAndAPathNameKeepsItsLeadingSlash` |
| `TestResolveARNRegion` | `#anArnReadsFromItsOwnRegionAndABareNameFromTheDefaultChain` |
| `TestCacheHitAndTTLExpiry` | `#aSecondReadIsAHitAndARotatedSecretIsReadPastTheTtl` |
| `TestSingleflight` | `#concurrentMissesShareOneFetch` |
| `TestStaleOnErrorWithinMaxStale` | `#aFailedRefreshServesTheLastValueAndIsNotRetriedForThirtySeconds` |
| `TestErrorAfterMaxStale` | `#staleIsServedUpToMaxStaleAfterTheFetchThenTheError` (pins the boundary at 59 and 61 minutes after the fetch) |
| `TestNegativeCache` | `#aFailureWithNothingCachedIsRememberedForThirtySeconds` |
| `TestErrorCodes` | `#awsFailuresAreClassified` (both stores, plus `DecryptionFailure`, KMS, `ParameterVersionNotFound`), `#aClientThatCannotBeBuiltIsUnavailable` |
| `TestAllowList` | `#theAllowList` |
| `TestResolveRefusesWhatIsNotAllowed` | `#aRefusedReferenceNeverReachesAws` |
| `TestCheckWrite` | `#theWriteCheck` |
| `TestValueNeverLogged` | `#aResolvedValueIsNeverLoggedNorInAnError` (every logger at TRACE: message, key-value pairs, MDC, exceptions; and the errors' messages, `toString`s and use-case messages; asserts the reference is logged) |
| `TestToUsecase` | `#theStatusMappingIs409WithTheCodeAndUnavailableIsThe503` |
| `TestConfigFromEnv` | `#theConfigurationFromTheEnvironment`, `#goDurations` |
| `scope_test.go` `TestMatchEntry` | `AllowEntriesTest#theMatcher` (pinned `@CsvSource`, grouped by rule) |
| `TestAllowedAndResolveShareTheOwnerRule` | `SecretReferencesTest#theOwnerIsCheckedBeforeTheCache` |
| `TestPrecheckWrite` | `SecretReferencesTest#thePrecheckRefusesOnlyWhatNoOwnerCouldBeAdmittedFor`, `AllowEntriesTest#thePrecheckLetsAPlaceholderMeetAnySegment` |
| `TestWarnLooseEntries` | `AllowEntriesTest#looseEntriesAreLoggedOnceEach` |
| `function/control/desired_secretref_test.go` (both) | `DesiredStateSecretReferenceTest#theResolvedValueIsCarriedTheBytesAreSteadyAndARotationMovesThem`, `#anUnresolvedReferenceIsLeftOutAndLoggedOncePerFunctionKeyAndCodePerTtl` |
| `function/operations/settings_secretref_test.go` | `FunctionSecretReferenceApiTest#anUnsupportedSchemeOrAReferenceOutsideTheAllowListIsRefusedAndNothingIsStored`, `#aRefusalInValidateComesBeforeTheFunctionIsLoaded` |
| `settings_scope_pg_test.go` TA3 | the same, and `DesiredStateSecretReferenceTest#anUnresolved…` (`STOLEN`) |
| `function/repository_pg_test.go` `TestRepository_ResolveSettingsForControl_SecretReferences` | `FunctionSecretReferenceApiTest#anAllowedReferenceIsStoredVerbatimAndListedAsTheReference`, `DesiredStateSecretReferenceTest` |
| `platformconfig/secretref_pg_test.go` `TestSecretReference_ConfigSecret` | `PlatformConfigSecretReferenceApiTest` (write checks, sealed at rest, display, reveal, 409/503, no audit row) |
| `secretref_scope_pg_test.go` (both) | `PlatformConfigSecretReferenceScopeTest#aClientScopedValueResolvesForItsOwnClientIdOnly`, `PlatformConfigSecretReferenceApiTest` (another application's path refused and not resolved) |
| `api/api_pg_test.go` `TestSecretReference_ListShowsReferenceAndRevealResolves` | `PlatformConfigSecretReferenceApiTest#anAllowedReference…`, `#aReferenceThatDoesNotResolveIs409…` |

Not ported: the ingestion runtime tests (`runtimeapi/secrets_ref_pg_test.go`, the ingestion config
write, `ui/pages/ingestions_secretref_scope_pg_test.go`), the console page tests, fcdev's
`--secrets-file` tests, `api/reveal_origin_pg_test.go` (the reveal's same-origin rule, security-scan
L13, still PENDING M: not part of this feature), the M18 tests.

New beyond Go: an interrupted waiter (`UNAVAILABLE`, its interrupt kept, the shared fetch not
ended); a remembered failure naming each caller's own reference; `env://` and the other schemes never
reaching a store; the metrics through a scrape (a shared fetch counts once; labels carry no
reference); a `SECRET` that cannot be opened staying masked
(`PlatformConfigSecretReferenceApiTest#aSecretThatCannotBeOpenedStaysMasked`); a `SECRET` kept by
leaving `valueType` out checked in execute; a `PLAIN` value not checked; a Parameter Store reference
through the reveal; the desired document not flipping on a failed refresh and moving on a rotation;
the log once per TTL then again past it; the log capture across the reveal path
(`PlatformConfigSecretReferenceApiTest#noLogCarriesTheResolvedValue`).

Existing tests changed: none. (`FunctionSettingsRepository.decryptSecrets` had no caller outside
`DesiredState`.)

Mutants (each applied alone by a script, the named classes run with `-Dsurefire.timeout=300`, the
file restored from a copy kept outside the worktree):

| # | Mutant | Killed by | Result |
|---|---|---|---|
| R01 | `isReference` always false | `DesiredStateSecretReferenceTest#anUnresolved…`, `FunctionSecretReferenceApiTest` (2), `PlatformConfigSecretReferenceApiTest` | killed |
| R02 | the resolve skips the allow-list | `SecretReferencesTest` (4), `DesiredStateSecretReferenceTest#anUnresolved…` (`STOLEN`), `PlatformConfigSecretReferenceScopeTest` | killed |
| R03 | the write check skips the unsupported schemes | `SecretReferencesTest#theWriteCheck`, `#thePrecheck…`, `FunctionSecretReferenceApiTest#anUnsupported…`, `PlatformConfigSecretReferenceApiTest#aReferenceTheSchemeOrTheAllowListRefuses…` | killed |
| R04 | the write check skips the allow-list | the same, `PlatformConfigSecretReferenceScopeTest` | killed |
| R05 | `env://` parsed as a reference | `SecretReferencesTest#envAndTheOtherSchemesNeverResolve` | killed |
| R06 | no cache hit | `#aSecondReadIsAHit…`, `#aKeyPicks…` (one call), `#anInterruptedWaiter…`, `DesiredStateSecretReferenceTest#theResolvedValueIsCarried…` | killed |
| R07 | fresh at exactly the TTL | `#aSecondReadIsAHit…` | killed |
| R08 | no shared fetch | `#concurrentMissesShareOneFetch` | killed |
| R09 | no stale serve on a failed refresh | `#aFailedRefreshServes…`, `#staleIsServed…`, `#aResolvedValueIsNeverLogged…`, `DesiredStateSecretReferenceTest#theResolvedValueIsCarried…` (the document flips) | killed |
| R10 | no negative cache | `#aFailedRefreshServes…` (call count), `#aFailureWithNothingCached…` | killed |
| R11 | max-stale ignored (stale for ever) | `#staleIsServedUpToMaxStaleAfterTheFetchThenTheError` | killed |
| R12 | max-stale measured from the TTL's expiry | the same | killed |
| R13 | `DENIED` codes classified `UNAVAILABLE` | `#awsFailuresAreClassified`, `PlatformConfigSecretReferenceApiTest#aReferenceThatDoesNotResolve…` | killed |
| R14 | `NOT_FOUND` codes classified `UNAVAILABLE` | the same two, `#aFailureWithNothingCached…`, `DesiredStateSecretReferenceTest#anUnresolved…` | killed |
| R15 | the fetch on the first caller's thread | `#anInterruptedWaiterIsUnavailableAndKeepsItsInterrupt` | killed |
| R16 | the stale WARN carries the value | `#aResolvedValueIsNeverLoggedNorInAnError` | killed |
| R17 | a number through `getNumberValue` (`1.50` → `1.5`) | `#aKeyPicks…` | killed |
| R18 | a `null` field usable | `#aKeyPicks…` | killed |
| R19 | `miss` counted per waiter | `#concurrentMissesShareOneFetch`, `#theMetricsCount…` | killed |
| R20 | a remembered failure names the first caller's reference | `#aRememberedFailureNamesEachCallersOwnReference` | killed |
| R21 | the ARN's region dropped | `#anArnReadsFromItsOwnRegion…` | killed |
| I01 | `SetProperty` does not run `checkWrite` | `PlatformConfigSecretReferenceApiTest#aReferenceTheSchemeOrTheAllowListRefuses…`, `PlatformConfigSecretReferenceScopeTest` | killed |
| I02 | a config row's owner without its client | `PlatformConfigSecretReferenceScopeTest` | killed |
| I03 | the reveal hands out a reference unresolved | `PlatformConfigSecretReferenceApiTest` (3), `PlatformConfigSecretReferenceScopeTest` | killed |
| I04 | the reveal skips `handedOut` (so the audit row is written for a reference that would not resolve) | `PlatformConfigSecretReferenceApiTest#aReferenceThatDoesNotResolve…` (no audit row), `#anAllowedReference…`, `#noLogCarries…` | killed |
| I05 | `shownValue` always `***` | `#anAllowedReference…`, `#aSecretThatCannotBeOpenedStaysMasked` | killed |
| I06 | `shownValue` shows any plaintext | `#anAllowedReference…` (`sftp/password` is `***`), `PlatformConfigApiTest#aSecretIsMaskedForEveryCallerAndViewCannotWrite`, `#theRevealAnswersThePlaintext…` | killed |
| I07 | an unreadable `SECRET` shows its stored form | `#aSecretThatCannotBeOpenedStaysMasked` | killed |
| I08 | the reveal route does not answer 503 | `#aReferenceThatDoesNotResolve…`, `#noLogCarries…` | killed |
| I09 | `UNAVAILABLE` a 409 | the same, `SecretReferencesTest#theStatusMapping…` | killed |
| I10 | `SetFunctionSecret` without the owner-exact check | `FunctionSecretReferenceApiTest#anUnsupported…` (another application's path, a sibling name) | killed |
| I11 | `SetFunctionSecret` without the pre-check | `FunctionSecretReferenceApiTest#aRefusalInValidateComesBeforeTheFunctionIsLoaded` (written after this mutant first had no test that could see it: the execute check refuses the same values) | killed |
| I12 | a function's owner without its application | `DesiredStateSecretReferenceTest` (2), `FunctionSecretReferenceApiTest#anAllowedReference…` | killed |
| I13 | the desired document decrypts references instead of resolving them | `DesiredStateSecretReferenceTest` (2) | killed |
| I14 | an unresolved reference sent in place of the value | `DesiredStateSecretReferenceTest#anUnresolved…` | killed |
| I15 | the list shows every stored `value_ref` | `FunctionSecretReferenceApiTest#anAllowedReference…` | killed |
| I16 | the list never shows a reference | the same | killed |
| I17 | the unresolved ERROR on every build | `DesiredStateSecretReferenceTest#anUnresolved…` | killed |
| I18 | the unresolved ERROR once for ever | the same (logged again past the TTL) | killed |
| I19 | the log's key without the code and the key | the same | killed |
| I20 | `SecretKeyResponse.reference` dropped | `FunctionSecretReferenceApiTest#anAllowedReference…` | killed |
| I21 | the `resolve_total` series always 0 | `SecretReferencesTest#theMetricsCount…` | killed |

No survivor. Not mutated (no cheap assertion): the waiter's 35 s bound (`WAIT_MARGIN`), and
everything in `AwsSecretStores` (it would need AWS or a fake AWS endpoint).

## Deviations from Go

1. **One function write path.** Go checks SECRET and DB settings; Java has no DB kind: a `db`
   connection's DSN is a secret named by `db[].secretRef` (`function-context.md` §1), so
   `SetFunctionSecret` is the one check, and it covers both.
2. **No app key, no secrets, references included** (Java ruling, `function-context.md` §1: "no app
   key ⇒ desired state carries no secrets"; the secret routes are 503 `ENCRYPTION_UNCONFIGURED`).
   Go resolves a reference without a key.
3. **A legacy row under a scheme nothing resolves** (`gcp-sm://…`, `vault://…`, `env://…`) is left
   out of the document (Java's existing rule: an `External` decryption is dropped and shows as
   `missingSettings`). Go hands the runner the stored text. Kept Java's: `env://HOME` text reaching
   a guest is harmless but says nothing useful, and Java never did it.
4. **The function settings list carries the reference in `keys[].reference`** (optional, omitted
   when absent). Java's list never had a value field; Go puts the reference in `value`.
5. **One reveal, which resolves.** Go also has `Service.Reveal` (no resolution) for its console's
   administrator reveal, which shows the stored reference; Java has no console page for config
   secrets, and the list and get already show the reference.
6. **Max-stale is measured from when the value was fetched**, as Go's code does
   (`now.Sub(e.fetched) <= MaxStale`). Go's `Config.MaxStale` comment says "past its TTL" and its
   spec "for up to `FC_SECRET_REFERENCE_MAX_STALE`": a doc/code disagreement in Go, reported;
   Java follows the code, and `staleIsServedUpToMaxStaleAfterTheFetchThenTheError` pins it.
7. **No context.** Go's `Resolve(ctx, …)` gives up when the caller's deadline passes
   (`UNAVAILABLE`); Java's caller waits for the shared fetch at most 35 s (the fetch's 30 s plus a
   margin) and an interrupted wait is `UNAVAILABLE` with the interrupt kept. The fetch runs on a
   virtual thread of its own (Go: a goroutine with `context.WithoutCancel`), bounded by the SDK's
   `apiCallTimeout` of 30 s (Go: `context.WithTimeout`).
8. **No process global.** Go has `secretref.Default()` / `SetDefault`; Java builds one
   `SecretReferences` in `Server` and passes it to `Platform`, the rules and the settings
   repository. The constructors without it (tests, readers of plain values) get
   `SecretReferences.disabled()`: the feature off.
9. **Errors are a sealed `SecretReferenceError` in a `Result`** (`CONVENTIONS.md` §8), with a
   masked `ResolvedSecret` in the `Ok` (a bare string's `Ok` would print the secret).
10. **Metrics on the shared registry**, this port's pattern (Go: a registry of its own mounted on the
    metrics listener). Same names and labels.
11. **The stale WARN's `age`** is whole seconds (`600s`); Go's is a Go duration (`10m0s`).
12. **The 503 is logged at WARN** by the reveal route (code and message, which names the reference).
13. **A bad duration is a WARN and the default** (Go's rule), not a refused start as the payload
    knobs are here: these tune a cache.
14. **Not mirrored**: the ingestion runtime's fetch (no runtime here), Go's console pages and
    administrator reveal, fcdev's help text and `--secrets-file`, M18 (`SECRET_VALUE_INVALID`).

## Not verified

- **No AWS call was made.** `AwsSecretStores` (the clients per region, the default credential and
  region chains, `withDecryption(true)`, the 30 s `apiCallTimeout`, the Apache 5 HTTP client) is
  compiled but never exercised: every test uses `FakeSecretStores`. The error codes it maps are the
  ones AWS documents and Go maps; the fakes throw `AwsServiceException` with those codes.
- **The native image was built but not run**: whether the SSM client needs reachability metadata
  at run time (the service jars ship none; `secretsmanager` has none either) is unproven until a
  reference resolves in the image.
- The waiter's 35 s bound is not pinned by a test.
- No deployed environment has `FC_SECRET_REFERENCE_ALLOW` set or the IAM below; until both, every
  reference is refused at the write.
- Go and Java were not run against one database. A config reference is an ordinary sealed `SECRET`
  (the previous slice's stored form), and a function reference is the verbatim text Go stores too,
  so a row either platform wrote reads on the other; not run.
- The SPA was not built and its generated types were not regenerated.

**IAM** the platform's ECS task role needs before a reference resolves (the iac repository's, on
the owner's word): `secretsmanager:GetSecretValue` on the allowed secret ARNs, `ssm:GetParameter`
on the allowed parameter ARNs, and `kms:Decrypt` on the KMS keys that encrypt them (for a
SecureString or a secret under a customer key), scoped to the prefixes `FC_SECRET_REFERENCE_ALLOW`
names.

**The ingestion runtime's fetch, when it is ported**, calls the resolver as the reveal does: test
`SecretReferences.isReference` on the decrypted plaintext; `resolve(plaintext, new
SecretOwner(applicationCode, clientId))`; on `Err(e)` throw `e.toUseCase()`, and in the route
answer `SecretReferenceError.isUnavailable(e)` with 503 and its code (as `PlatformConfigApi.reveal`
does), every other code being the 409 the envelope writes. Its secret writes (`secrets`,
`secretFields`) go through `SetProperty.validSecretValue(value, owner, references)`.

## What the console, the SDKs and fcdev would need (not done)

- **SPA**: regenerate `frontend/src/api/generated-functions/types.gen.ts` from
  `functions.openapi.json` (`SecretKeyResponse.reference`); the function secrets tab shows
  "reference: aws-sm://…" for a key that has one; the platform-config table already receives the
  reference in `value` and could label it. Go's console administrator reveal (answers the stored
  reference) has no Java page to live on.
- **SDKs**: nothing changes shape on the config routes; the function settings list gains an optional
  field.
- **fcdev**: `fn set --secret KEY=aws-sm://…` already sends the value (the platform validates it):
  only help text; `ingest config set --secrets-file` waits for the ingestion port.
