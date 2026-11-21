> Mirroring is paused (2026-10-16); the ingestion port is the owner's exception. What Java is still
> missing from Go is in `PENDING.md` in this directory.

# Java port of Go's ingestion platform side (2026-11-21, in slices)

Source: Go branch `feat/payload-table` of `../flowcatalyst-go` read at `88b1914e`: the design
`docs/ingestion-design.md` (with `ingestion-http-and-event-target.md`, `ingestion-trace-design.md`,
`ingestor-gap-fixes.md`, `published/80-ingestion.md`), the migrations 088, 089, 090, 093, 094, 097 and
the `ing_*` statements of 114 (no later Go migration touches an `ing_*` table), and the code and tests
of `internal/platform/ingestion` (packages `ingestion`, `api`, `operations`, `runtimeapi`; about
13,600 lines of code and 10,800 of tests). Specification in this repository: `docs/spec/ingestion.md`,
which each slice extends.

The port is done by one agent after another, one slice each. This ledger is the plan they share:
**the file list below says which slice takes each Go file.** A slice adds its own section here, with
its commit, and moves its files' status to "ported".

## Rulings that hold for every slice

- Ingestion is internal: no client users call it; it is for the platform's operators and
  applications' service accounts.
- Vendor sources (MiX, WebIQ and the like) are build-time extensions of the ingestor, not built-in
  kinds: the platform has Go's eight kinds and stores an extension's as `custom` with its `type`.
- Java loaded into the ingestor runtime is always our own code.
- An ingestion's secrets are platform-config `SECRET` values (section `secrets`, the ingestion's
  application, `CLIENT` scope at its client) and may be external references
  (`docs/spec/platformconfig.md`, `docs/spec/secret-references.md`).
- Recorded Java ruling that touches a later slice: delivery URLs are checked as `http(s)://` only,
  with no private-address guard (owner ruling 2026-09-25, `docs/backlog.md`). Go's resolver guards a
  target URL with `netguard.Default`; the resolver slice keeps the Java ruling and reports it.

## Every Go file and the slice that takes it

Slices (recommended order, §"The remaining slices" below): **1** this one; **2** resolver, authoring,
reach, permissions and roles, operations and the definition routes, the feature flag; **3** definition
files and sets; **4** config entries and the secrets an ingestion binds; **5** the runtime API, in two
halves: **5a** registration, the poll, leases, fair share, release, reports and state, **5b** jobs,
events, the secret fetch and test connection;
**6** traces; **7** retention, metrics and the unheld count. "Partly" names what of the file this slice took.

### package `ingestion`

| File | Lines | Status |
|---|---|---|
| `entity.go` | 154 | **ported, slice 1** (`Ingestion`, `IngestionVersion`) |
| `definition.go` | 82 | **ported, slice 1** (`Definition`) |
| `source.go` | 559 | **ported, slice 1** (`Source`, `HttpAuth`, `ApiAuth`, `Track`, `Results`, `BuiltInKind`) |
| `split.go` | 56 | **ported, slice 1** (`Split`) |
| `target.go` | 51 | **ported, slice 1** (`Target`) |
| `wire.go` | 158 | **ported, slice 1** (`DefinitionCodec`, `IsoDuration`, `SecretRef`) |
| `validate.go` | 495 | **ported, slice 1** (`DefinitionValidator`, `Problems`) |
| `sourceguard.go` | 295 | **ported, slice 1** (`SourceAddressGuard`, `GoAddr`, `GoUrl`; Go's `netguard.CheckIP` with private networks allowed) |
| `configref.go` | 176 | **ported, slice 1** (`ConfigRef`, `Source.Configured`, the reference checks) |
| `secretslots.go` | 186 | **ported, slice 1** (`SecretSlots`) |
| `secrets.go` | 69 | **ported**: slice 1 `SecretNames`, `SecretsSection`; **slice 4** `SecretNamesOf` (`IngestionRuntimeKinds#secretNamesOf`) |
| `kinds.go` | 233 | partly, slice 1: `RuntimeKind`, `RunKind`, `BaselineBuiltInKinds`, `CarriedKinds`, `Carries`, the built-in requirement of `camel-route` (`SourceKinds`). **Slice 2:** `AnyLiveRuntimeCarries`, `LiveKinds`, `RequiredPermission`, `decodeCarried`/`decodeBuiltin` (`IngestionRuntimeKinds`, read side, the default lease). **Slice 5a:** `rememberRequirements` (`IngestionRuntimeKinds#rememberRequirements`, written by the poll), `decodeCarried` for the fair share, the lease from `FC_INGESTION_LEASE_SECONDS`: **ported** |
| `config_schema.go` | 272 | **ported**: slice 1 `SettingField`, the setting types, `ParseSettingFields`; **slice 4** `CheckSettings`, `KindSchema` (`SettingsCheck`, the patterns through `Re2`), `SchemaOf` (`IngestionRuntimeKinds#schemaOf`) |
| `authoring.go` | 241 | **ported**: slice 1 the facts (`SecretSteering`); **slice 2** `CheckAuthor`, `RequireKindPermission`, `HoldsKindPermission` (`IngestionAuthoring`) |
| `repository.go` | 412 | **ported**: slice 1 `FindByID`, `FindByCode`, `CountByApplication`, `List` with `ListFilter`/`ListItem`/`Page`, `Persist`, `Delete`, `FindVersion`, `FindVersionByDefinition`, `ListVersions` (`IngestionRepository`); **slice 5a** `WithLease`/`Lease` (`IngestionRuntimeKinds(ds, lease, clock)`, `IngestionRuntimeSettings#lease`) |
| `reach.go` | 42 | **ported, slice 2** (`IngestionReach`) |
| `resolver.go` | 269 | **ported, slice 2** (`IngestionResolver`), without the target URL guard (Java ruling; slice 2 "Decisions for the owner") |
| `file.go` | 331 | **ported, slice 3** (`IngestionFile`; the YAML through `GoYaml` and `GoYamlEmitter`, go-yaml v3.0.6's decoding, resolution and emitter) |
| `set.go` | 165 | **ported, slice 3** (`IngestionSet` with `Action`, `Change`, `ApplySummary`, `Apply`, `SetFile`, `Archive`; `Definition#changedFields`; the store as `SetArchiveStore`) |
| `set_repository.go` | 162 | **ported, slice 3** (`IngestionSetRepository`; `IngestionRepository#listManagedBy`) |
| `config.go` | 395 | **ported**: slice 2 `ConfigStatus`, `Resolved` with `Runnable`, `Redacted`, `Warnings`; **slice 4** the entries, `ApplyConfig` and the effective definition, `Resolve`/`ResolveOf`, `ConfigEntry`, `MissingSecrets`, `NamingConfig`, `ConfigNamed`, `resolveListed`, `DescribeProblems` (`ConfigEntry`, `ConfigEntries`; `resolveListed` waits for slice 5's poll to call it) |
| `activity.go` | 86 | **ported, slice 5a** (`IngestionRuntimeRepository#routeStates`, `#activityOf`; no Go route reads them: Go's pages do) |
| `runtime.go` | 520 | **ported**: slice 5a (`IngestionRuntime`, `IngestionRuntimeRepository#poll`, `IngestionRuntimeSettings`); **slice 5b** the poll's `claimTests`, `maxTestsPerPoll` (`IngestionTestRequest#claim`, `MAX_PER_POLL`) |
| `lease.go` | 72 | **ported, slice 5a** (`#getState`, `#putState`, `MAX_STATE_VALUE`) |
| `jobs.go` | 152 | **ported, slice 5b** (`IngestionRuntimeRepository#checkRuntimeKind`, `#checkRuntime`, `#clientActive`, `JobKey`, `#withJobKeys`); **slice 7** `JobKeysRetention` (`IngestionRetention.JOB_KEYS_RETENTION`) |
| `release.go` | 82 | **ported, slice 5a** (`#release`) |
| `report.go` | 273 | **ported**: slice 5a (`#record`, `CLOCK_SKEW`, `clampFuture`); **slice 5b** `TestAnswer`, `answerTest` (`IngestionTestRequest.TestAnswer`, `#answer`) |
| `failures.go` | 214 | **ported**: slice 2 `Failure`, the categories, `ListFailuresFiltered`, `FindFailure`, `NoticesOf`, the dismissal's `FailureStore` (`IngestionFailure`, `IngestionFailureRepository`); **slice 5a** `StripNUL`/`StripNULPtr` (`IngestionRuntime#stripNul`) and the runtime's writes (`IngestionRuntimeRepository#record`) |
| `secretfetch.go` | 131 | **ported**: slice 4 the read, `SecretFetch`, `ListSecretFetches`, `BoundSecret`/`BoundSecrets` (`SecretFetch`, `IngestionRepository#listSecretFetches`); **slice 5b** `RecordSecretFetch` (`IngestionRepository#recordSecretFetch`), the counter and `CountSecretFetch` (`IngestionMetrics`, on the shared registry); **slice 7** the registry's unheld gauge (`IngestionMetrics#setUnheld`) |
| `testrequest.go` | 196 | **ported, slice 5b** (`IngestionTestRequest`; `IngestionRepository#queueTest`, `#findTest`) |
| `unheld.go` | 168 | **ported, slice 7** (`IngestionUnheld`: `Unheld`, `UnheldAfter`, `UnheldNotice`, `CountUnheld`; the gauge `IngestionMetrics`; `RunUnheldGauge` `IngestionHousekeeping`; the second half of `runtimeNotice`, `IngestionApi#runtimeNotices`) |
| `retention.go` | 195 | **ported, slice 7** (`IngestionRetention`: the periods, `Prune`, `PruneWith`, `deleteChunked`, `RetentionMaxChunks`; `RunRetention` `IngestionHousekeeping`) |
| `trace.go` | 243 | **ported, slice 6** (`IngestionTrace`: the limits, `Kind`, `Level`, `Settings` (`TracePickupGrace`, `TraceRetention`), `Window`, `LogRecord`, `Filter`, `Cursor`, `withhold` with `httptrace.OutboundSummary` and `urlPathOnly`) |
| `repository_trace.go` | 250 | **ported, slice 6** (`IngestionTraceRepository`, from `IngestionRepository#traces`) |

Tests of package `ingestion`:

| File | Status |
|---|---|
| `entity_test.go` | **ported, slice 1** (`IngestionTest`) |
| `validate_test.go` | **ported, slice 1** (`DefinitionValidationTest`, `IngestionFixtures.SOURCE_CASES` case for case) |
| `wire_test.go` | **ported, slice 1** (`DefinitionCodecTest`) |
| `secretslots_test.go`, `secrets_test.go` | **ported, slice 1** (`SecretSlotsTest`) |
| `event_target_test.go` | **ported**: slice 1 every validation test (`DefinitionValidationTest`); **slice 3** `TestFileRoundTripOfTheNewFields`, `TestFileRefusesAnUnknownTargetField` (`IngestionFileTest#theNewFieldsRoundTrip`); **slice 4** `TestEventTargetIgnoresTheEntrysTargetURL` (`ConfigEntriesTest#eventTargetIgnoresTheEntrysTargetUrl`) |
| `config_test.go` | partly, slice 1: the reference tests (`TestReference*` but the file-form ones, `TestDeliveryUrlMayBeLeftOutOnlyByAReference`). **Slice 3:** `TestReferenceInTheFlatFileForm`, `TestReferenceInTheFileFormForBuiltInKindsAndOwnCode`, `TestFlatFileRefusesSettingsBesideConfig` (`IngestionFileTest#aReferenceInTheFlatForm`); **slice 4** the effective-definition tests (`TestInlineDefinitionIsItsOwnEffectiveDefinition` onward: `ConfigEntriesTest`, test for test) |
| `hardening_test.go` | **ported**: slice 1: `TestCheckSourceHost`, `TestValidate_SourceAddresses` (`SourceAddressGuardTest`), `TestSteersSecrets_ExtensionSettings`, `TestSteersSecretsExcept_ExtensionSettings`, `TestUsesRuntimeIdentity`, the validation half of `TestSftpHostKey` (`SecretSteeringTest`), `TestCarriedKinds` (`SourceKindsTest`). **Slice 2:** `TestCheckAuthor`, `TestCheckAuthor_SuppliedSecrets`, `TestRequireKindPermission_*`, the authoring half of `TestSftpHostKey` (`IngestionAuthoringTest`). **Slice 5a:** `TestStripNUL` (`IngestionRuntimeTest#stripNul`) |
| `runtime_test.go` | **ported**: slice 1 `TestCarries`, `TestRunKind` (`SourceKindsTest`); slice 5a `TestSupportedContract` (`IngestionRuntimeTest#supportedContract`); **slice 5b** `TestTestRequest_EffectiveStatus` (`IngestionTestRequestTest#effectiveStatus`) |
| `repository_pg_test.go` | **ported**: slice 1 every `TestRepository_*` (`IngestionRepositoryTest`); slice 2 every `TestResolver_*` (`IngestionResolverTest`) |
| `foreign_key_cleanup_pg_test.go` | **ported**: slice 1 `TestRepository_DeleteRemovesTheRuntimeRows` (in `IngestionRepositoryTest.deleteTakesTheVersionsStateAndRuntimeRowsWithIt`); **slice 7** `TestPrune_RemovesRowsOfIngestionsThatNoLongerExist` (`api/IngestionRetentionTest#removesRowsOfIngestionsThatNoLongerExist`) |
| `application_type_pg_test.go` | **ported, slice 2** (`ApplicationTypeGuardTest`; with Go `d061e387`'s type on update, which Java did not have) |
| `reach_test.go` | **ported, slice 2** (`IngestionReachTest`) |
| `config_schema_test.go` | **ported**: slice 1 `TestParseSettingFieldsOfWhatARuntimeReports` (in `SecretSlotsTest`); **slice 4** the `TestCheckSettings*` tests (`SettingsCheckTest`, test for test) |
| `file_test.go`, `set_test.go` | **ported, slice 3** (`IngestionFileTest`, test for test; `IngestionFileGoVectorsTest` holds the reader and writer to Go's answers) |
| `config_pg_test.go` | partly, **slice 4**: `TestSectionNameIsTheOneThePlatformConfigReserves`, `TestResolveReadsTheEntryOfTheIngestionsClient`, `TestNamingConfig_*`, `TestConfigNamed_*` (`ConfigEntriesRepositoryTest`), and the resolution `TestPoll_ListsAnIngestionOnlyWhileItsEntryIsUsable` and `TestPoll_AnEntryIsPerClient` rely on (`#resolveListedGivesTheEffectiveDefinitionAndLeavesOutTheUnusable`). **Slice 5a:** the poll and fair-share tests (`TestPoll_*`, `TestFairShare_DoesNotCountAnIngestionWhoseEntryIsNotUsable`: `IngestionRuntimeRepositoryTest`): **ported** |
| `fairshare_test.go`, `fairshare_pg_test.go`, `hardening_pg_test.go` | **ported, slice 5a** (`IngestionRuntimeTest`, `IngestionRuntimeRepositoryTest`, test for test) |
| `runtime_pg_test.go` | **ported**: slice 5a every test but the five below (`IngestionRuntimeRepositoryTest`); slice 5b `TestTestRequest_Lifecycle`, `_ExpiresWhenTakenButUnanswered` (`IngestionTestRequestTest`); **slice 7** `TestPrune`, `TestPrune_BudgetIsBounded`, `TestRetentionMaxChunks` (`api/IngestionRetentionTest`) |
| `robustness_pg_test.go` | **ported**: slice 5a the instance guard, release, placement and return-cap tests (`IngestionRuntimeRepositoryTest`); **slice 7** `TestUnheld`, `TestUnheldGauge`, `TestCountUnheld_LogsOneLine` (`api/IngestionUnheldTest`) |
| `trace_test.go`, `trace_pg_test.go` | **ported**: slice 6 `trace_test.go` (`IngestionTraceTest`, test for test); slice 7 `TestPrune_TraceLogAndWindows` (`api/IngestionRetentionTest#traceLogAndWindows`) |

### package `operations`

| File | Lines | Slice |
|---|---|---|
| `events.go` | 371 | **ported**: slice 2 the eight events of its operations (`IngestionEvents`); slice 3 `IngestionManaged`, `IngestionSetApplied`, `IngestionSetReleased`; slice 4 `IngestionConfigSet` (without `secretsSet` in its data), `IngestionConfigDeleted`; **slice 6** `TraceEnabled`, `TraceDisabled` |
| `load.go` | 150 | **ported, slice 2** (`operations/Access`) |
| `create.go`, `update.go`, `save.go`, `version.go`, `delete.go`, `pause.go` | 92, 110, 129, 138, 40, 121 | **ported, slice 2**; `pause.go`'s `requireReady` secret check **slice 4** |
| `dismiss.go` | 77 | **ported, slice 2** |
| `set_apply.go`, `set_release.go` | 479, 77 | **ported, slice 3** (`ApplySet`, `ReleaseSet`) |
| `config.go` | 521 | **ported, slice 4** (`SetIngestionConfig`, `SetConfigCommand`, `DeleteIngestionConfig`, `DeleteConfigCommand`) |
| `trace.go` | 178 | **ported, slice 6** (`EnableTrace`, `EnableTraceCommand`, `DisableTrace` with `DisableTrace.read` for `ReadTrace`, `DisableTraceCommand`, `TraceState`) |

### package `api`

| File | Lines | Slice |
|---|---|---|
| `api.go`, `dto.go` | 641, 441 | **partly, slice 2**: every route but `getIngestionDefinition`; `dto.go` but the set and test (5) shapes. **Slice 3:** `getIngestionDefinition`, the set shapes (`IngestionSetApi`) |
| `tests.go` | 220 | **ported, slice 5b** (`IngestionTestApi`, `IngestionDtos.IngestionTestResponse`) |
| `sets.go` | 264 | **ported, slice 3** (`IngestionSetApi`) |
| `config.go`, `secrets.go` | 211, 95 | **ported, slice 4** (`IngestionConfigApi`) |
| `trace.go` | 231 | **ported, slice 6** (`IngestionTraceApi` with its DTOs; `parseTraceTime`, `encodeTraceCursor`, `decodeTraceCursor`) |
| tests: `api_pg_test.go`, `hardening_pg_test.go`, `client_ref_test.go` | | **ported, slice 2** (`IngestionApiTest`), the definition file's checks **slice 3**; `TestSourceAddressGuard`'s test-connection half **slice 5b** (`IngestionTestConnectionApiTest#sourceAddressGuard`) |
| tests: `sets_pg_test.go` | | **ported, slice 3** (`IngestionSetApiTest`, test for test) |
| tests: `config_pg_test.go`, `config_secrets_pg_test.go`, `ready_pg_test.go` | | **ported, slice 4** (`IngestionConfigApiTest`, test for test but `ready_pg_test.go`'s `TestSetApplyActiveIsTriState`, whose set behaviour slice 3 ported as `IngestionSetApiTest#activeIsEnforcedOnlyWhenTheFileSaysIt`; see "Slice 4") |
| tests: `trace_pg_test.go` | | **ported, slice 6** (`IngestionTraceApiTest`, test for test) |

### package `runtimeapi`

| File | Lines | Slice |
|---|---|---|
| `api.go`, `dto.go` | 522, 234 | partly: **slice 5a** poll, release, report, state, `RequireIngestionRuntime`, `runtimeReach`, `knownBuiltins`, the 426, the report's body limit (`IngestionRuntimeApi`, `IngestionRuntimeDtos`); **slice 5b** the jobs and secret routes, `fromTest`, `RuntimeTest`, `TestAnswer`'s recording, `JobRecord`…`CreateJobsResponse`, `SecretValue`, `FC_INGESTION_JOBS_MAX_BYTES`; **slice 6** the traces route, `traceWindows`, `RuntimeTrace`, `IngestionTraceRecord`, `IngestionTraceBatch`, `IngestionTraceAck`, `limiter`: **ported** |
| `jobs.go`, `events.go`, `secrets.go` | 266, 155, 192 | **ported, slice 5b** (`IngestionRuntimeApi#createJobs`, `RuntimeJobs`, `IngestionRecords`, `RuntimeSecrets`, `PlatformConfigRules#fetchBoundSecretForIngestionRuntime`) |
| `traces.go` | 254 | **ported, slice 6** (`IngestionRuntimeApi#traces`, `IngestionTraceIngest`) |
| tests: `api_test.go`, `api_pg_test.go`, `hardening_pg_test.go`, `robustness_pg_test.go` | | **ported**; **slice 7** `TestIngestion_UnheldNotice` (`api/IngestionUnheldTest#theRuntimeNotice`); slice 6 the traces call in `TestRuntimeRoutes_*` (`IngestionRuntimeApiTest#routes`, its body limit in `#bodyLimits`); slice 5a every test of poll, release, report and state (`IngestionRuntimeApiTest`); **slice 5b** the jobs and secret routes of `TestRuntimeRoutes_*` (`IngestionRuntimeApiTest#routes`), their body limits (`IngestionRuntimeJobsApiTest#theJobsCallHasItsOwnBodyLimit`), `TestJobs_*` and the jobs half of `TestRuntime_DatabaseClock` (`IngestionRuntimeJobsApiTest`), `TestIngestionTest_*` (`IngestionTestConnectionApiTest`) |
| tests: `jobs_pg_test.go`, `jobs_test.go`, `events_pg_test.go`, `payload_pg_test.go`, `secrets_ref_pg_test.go` | | **ported, slice 5b** (`IngestionRuntimeJobsApiTest`, `IngestionRuntimeSecretsApiTest`, `IngestionRecordsTest`); **slice 7** the prune half of `TestSecrets_FetchIsSecurityTelemetryNotAnAuditRow` (`IngestionRuntimeSecretsApiTest#fetchIsSecurityTelemetryNotAnAuditRow`) |
| tests: `config_pg_test.go` | | **ported**: slice 4 the ten tests that make no runtime call (`IngestionConfigApiTest`); slice 5a `TestConfig_PollGivesTheRuntimeTheEffectiveSource`; **slice 5b** `_SecretsCallAllowsOnlyNamesOfTheEffectiveLiveSource` (`IngestionRuntimeSecretsApiTest`), `_JobsUseTheValuesTargetUrl` (`IngestionRuntimeJobsApiTest`), `_TestsAreQueuedWithTheEffectiveDefinition` (`IngestionTestConnectionApiTest`). The polls inside two of slice 4's tests stay left out |
| tests: `traces_pg_test.go`, `traces_test.go` | | **ported, slice 6** (`IngestionTraceApiTest`, `IngestionTraceTest`, test for test) |

Outside the four packages and not in any slice above: the pages (`internal/ui/pages/ingestion*`,
waiting on the UI decision), `cmd/fcdev/ingest.go`, the SDK resources and conformance cases. The
server wiring (`FC_INGESTION_*` settings, the route mounting, the background loops) came with the
slices that needed it and is complete (§"What the port does not have").

---

## Slice 1: schema, definition model, validation, definition repository

The Java commit is `d1eeeda9`.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| 088, 089, 090, 093, 094, 097, 114 (`ing_*`) | every `ing_*` table, column, index and constraint | mirrored: V41..V47, statement for statement |
| `entity.go`, `definition.go` | the aggregate and the definition | mirrored |
| `source.go`, `split.go`, `target.go`, `configref.go` | the source, split and target unions; config references | mirrored |
| `wire.go` | strict decoding, tagged unions, durations | mirrored, `encoding/json`'s order of reading included |
| `validate.go` | every shape check, Go's codes and words | mirrored |
| `sourceguard.go` + `netguard.CheckIP` | the source address guard | mirrored (no Java guard existed to reuse) |
| `secretslots.go`, `secrets.go`, `kinds.go`, `config_schema.go`, `authoring.go` | the pure parts (table above) | mirrored |
| `repository.go` | the definition repository | mirrored |

### Changes

- Migrations `V41__ingestion_tables.sql`, `V42__ingestion_job_keys.sql`,
  `V43__ingestion_runtime_hardening.sql`, `V44__ingestion_drafts_and_secret_fetches.sql`,
  `V45__ingestion_trace.sql`, `V46__ingestion_runtime_instance.sql`,
  `V47__drop_ingestion_transactional_foreign_keys.sql`, registered in `db/migration.index`.
- jOOQ regenerated (`mvn -pl server -Pjooq-codegen process-test-classes`): sixteen `Ing*` tables and
  records; `Keys`, `Indexes`, `Tables`, `Public`; join paths on `AppApplications` and `TntClients`.
  The regeneration also removed the join paths of the three `iam_*` foreign keys V36 dropped: the
  committed code had not been regenerated since (nothing used the paths).
- `shared/tsid/EntityType`: `INGESTION("ing")`, `INGESTION_VERSION("inv")` (Go's prefixes).
- `platform/ingestion/` (new): `Ingestion`, `IngestionVersion`, `Definition`, `Source`, `HttpAuth`,
  `ApiAuth`, `Track`, `Results`, `Split`, `Target`, `ConfigRef`, `SecretRef`, `SettingValue`,
  `IsoDuration`, `BuiltInKind`, `RuntimeKind`, `SourceKinds`, `SettingField`, `SecretSlots`,
  `SecretSteering`, `Problems`, `DefinitionValidator`, `DefinitionCodec`, `SourceAddressGuard`,
  `GoAddr`, `GoUrl`, `GoJson`, `GoText`, `IngestionRepository`.
- Tests: `platform/ingestion/` `IngestionGoVectorsTest`, `DefinitionValidationTest`,
  `DefinitionCodecTest`, `SourceAddressGuardTest`, `IngestionTest`, `SecretSlotsTest`,
  `SourceKindsTest`, `SecretSteeringTest`, `IngestionRepositoryTest`, `IngestionFixtures`;
  `shared/database/IngestionSchemaAdoptionTest`. Resources `ingestion/go-vectors.jsonl.gz`,
  `db/go-ingestion-migrations.sql`. Tool `tools/ingestion-go-vectors/` (`gen.sh`, `cmd/main.go`).
- Existing tests changed, each for the seven new migrations and nothing else: `MigratorTest` (40 → 47
  migrations), `GoAdoptionTest` (39 → 46 executed, 47 applied; the `ing_*` lines must be exactly Go's
  and are then left out of the before/after comparison), `SchemaFingerprintTest` (the `ing_*` lines
  must be exactly Go's, and the goose-57 fixture has none), `ForeignKeysTest` (Go's six `ing_*` keys
  allowed; the three V47 drops must stay dropped).

### How the parity was checked

`tools/ingestion-go-vectors/gen.sh` builds Go's own model (its files copied read-only into a scratch
module with Go 1.27) and records its answers for a corpus of 5,072 definitions (the Go tests' cases
and mechanical mutations of each field), 131 hosts, 94 URLs, 39 durations, 22 floats.
`IngestionGoVectorsTest` replays them: this port parses exactly what Go parses, writes byte for byte
what Go writes, reports the same problems with the same words in the same order (as a set for an
extension's settings, which Go reports in map order), the same warnings, the same refusal words where
they are Go's own, and judges every host, URL, address, duration and float the same.
`IngestionSchemaAdoptionTest` runs Go's own migration statements on the Go fixture and compares the
`ing_*` fingerprint with the Java migrations' line for line, and adopts that Go database with no
`ing_*` change.

### Tests (mutation-checked)

Run on this tree: `make test-one T='io.flowcatalyst.platform.ingestion.*Test'` (215
tests in 9 classes), `make test-db` (14, one skipped by design: the fingerprint regeneration),
`make test-one T='ForeignKeysTest,IndexedMigrationsTest,MigrationsAreAdditiveTest,DatabaseDefaultsTest'`
(11), and the full reactor: server 6,749 tests with no failure (one earlier run had
`HttpMediatorVersionTest.devModeNegotiatesHttp1Dot1AgainstAnH2CapableTarget` fail once; it passes alone
and on the next run, a transport timing test this slice does not touch), function-host 494, fcdev 279 with
the one known failure of untouched HEAD (`ConnectionSyncEndToEndTest`), parity 56.

82 mutants, each applied to the code (or a migration), the named test class run, the code restored
(the runner kept its copy outside the repository). 77 killed; 5 survived: one aimed at the wrong
class (a target's empty `kind` always written survives `DefinitionValidationTest` and is killed by
`DefinitionCodecTest.nullIsTheEmptyDefinition` when run against it), and four equivalent, below. By group:

| Mutants | Killed by |
|---|---|
| guard: no loopback refusal; no unmapping; no link-local refusal; no metadata names; no numeric-label refusal; no metadata addresses; no final-dot strip; Java lower-casing (`İnstance-data`); IPv4 leading zeros read; an unspecified address with a zone refused (killed: the test pins Go's gap) | `SourceAddressGuardTest.refused`, `theLowerCasingIsGos`, `goLetsTheseThroughAndSoDoesThisPort` |
| guard: JDBC `host`/`serverName` properties not read; unsafe properties not refused; a TNS alias allowed; Oracle `(HOST=)` hosts ignored; extension URL settings not read; token URL not read; every refused host reported, not the first | `SourceAddressGuardTest.everyOutboundAddressIsGuardedAtItsField`, `onlyTheFirstRefusedHostOfAnAddressIsReported` |
| URL: http(s) strict colons off; a login not seen | `IngestionGoVectorsTest.everyUrlReadsAsGoReadsIt`; `DefinitionValidationTest` (rabbitmq and api-poll logins) |
| validation: name length in chars; Java `isBlank`; `find` for `matches`; an unknown target kind also judging the batch size; event targets not requiring `wrapNonJson`; known JSON for any accept; settings beside `config` allowed; the URL unchecked under a reference; one request a nanosecond allowed; the store length unchecked; the database-poll split unchecked; `null` settings plain; reserved headers case-sensitive | `DefinitionValidationTest` |
| reading: no case-insensitive match; a union's fields read in document order; a bad duration remembered, not ending the reading; unknown fields ignored; an int taking a float; the source read before the definition's own fields | `DefinitionCodecTest` (`aFieldMatchesExactlyElseIgnoringCase`, `aUnionReadsItsFieldsInKeyOrder`, `aDurationThatDoesNotReadEndsTheReadingFirst`, `unknownFieldsAndKindsAreRefusedEverywhere`, `aWrongTypeIsRefusedButNullIsNotGiven`) |
| writing: `acceptAnyHostKey` always written; a target's empty `kind` written; Java float formatting; HTML characters unescaped; floats always plain | `DefinitionCodecTest.whatIsWrittenIsGosFormField`, `nullIsTheEmptyDefinition`; `IngestionGoVectorsTest.everyFloatIsWrittenAsEncodingJsonWritesIt` |
| `sameAs`: accept or target kind not normalised | `DefinitionValidationTest.anAcceptThatChecksNothingIsNoAccept`, `aTargetWithoutKindIsADispatchJob` |
| durations: `…T` accepted; no part bound; days printed | `DefinitionCodecTest` |
| aggregate: the draft not shown over nothing live; `makeLive` of another ingestion's version; a set apply not stamping its versions | `IngestionTest` |
| repository: no version guard; a guard on `version` only; delete leaving the lease or the trace records; no digest; the digest of the text, not the `jsonb`; `LIKE` unescaped; kind not matching a custom type; no next page; no client reach; the code conflict not mapped; a corrupt row read leniently | `IngestionRepositoryTest` |
| steering: no address comparison; supplied secrets ignored; supplied settings not dropped; runtime identity regardless of a credential | `SecretSteeringTest` |
| kinds: a declaration ignored; `custom` carried; named built-ins ignored | `SourceKindsTest` |
| slots: a derived name not in kebab case; the entry's name before the value's; a non-text setting as a slot's name | `SecretSlotsTest` |
| schema: V41 `code` 65 wide; V47 keeping the lease foreign key; V43 keeping the old failures index; V44's digest with a default | `IngestionSchemaAdoptionTest.theJavaMigrationsMakeTheIngestionSchemaGosMake` |

The four equivalent survivors:

- *A union's fields not sorted in `tagged`*, *not sorted in the member*, and *not sorted by the
  field reader* (three mutants): the order was sorted in two places, so removing one changed
  nothing. Fixed by keeping the one place Go has (`tagged` writes the rest in key order, as Go's
  re-marshal as a map does); the mutant of that place is then killed by
  `aUnionReadsItsFieldsInKeyOrder` (counted above).
- *Trailing data accepted* (the explicit `nextToken` check removed): Jackson 3 refuses trailing
  tokens itself (`FAIL_ON_TRAILING_TOKENS` is on by default there), so `trailingDataIsRefused` still
  passes. The check stays as a second guard should the mapper's configuration change.

### Deviations from Go

- **A key given twice in one object** is read once, with its last value (the JSON reader keeps one);
  Go also type-checks the earlier value, so a definition whose earlier duplicate has the wrong type is
  refused by Go and read here. Not reachable from Go's own writes.
- **An extension setting written as the integer `-0`** is read as `0` (Go keeps `-0` as a float). The
  database stores both as `0` (numeric has no negative zero), so no row or digest differs; the one
  vector is named in the test.
- **`encoding/json`'s own error words** (a value of the wrong type, a syntax error) are this port's
  (`json: cannot unmarshal string into field port of type int`); Go names its Go types. The refusal is
  the same; every other message is Go's word for word.
- **A corrupt row** is a `CorruptRowException` (500 `CORRUPT_ROW`, the Java X-06 convention) where Go
  answers 500 `CORRUPT_INGESTION` / `CORRUPT_INGESTION_VERSION`. Kept: a recorded Java convention;
  the routes slice should say so in its lock diff.
- **The list's status filter** is a type (`IngestionRepository.Status`), so the repository cannot be
  handed an unknown one; the wire reader `Status.parseWire` answers Go's 400
  `INGESTION_FILTER_INVALID` "status must be ACTIVE or PAUSED", and the routes slice calls it.
- **Reach in a list** is a required `Visibility` and `Applications` (Java's read-scope convention),
  where Go passes nullable id lists; the same rows.
- **The digest expression** is the one plain-SQL fragment of the repository (Go 093's, so that the
  database computes it the same way at insert, at lookup and in the backfill).
- **Numbers of a definition** are `long` where Go's are `int` (64-bit), so a value out of every
  field's range reads as Go reads it and validation refuses it with Go's words.

### Found in Go, reported, not changed (both platforms)

- The source guard lets **`::%eth0`** through: netip's `IsUnspecified` compares the zone, so an
  unspecified address with a zone is neither unspecified nor anything else `CheckIP` refuses.
- **`fe80::1%`** (an empty zone) is no address to netip, so it is judged as a host name and allowed.
  A runtime would not connect to either, but the guard should refuse them; a fix belongs on both sides
  at once.

### Not verified

- No route, permission or feature flag exists yet, so nothing of this is reachable over HTTP; the
  wire shape of an ingestion in an API answer is the routes slice's (from Go's lock).
- The Go side was not run against a Java-written row; the vectors show Java writes the same JSON, and
  the digest test shows the database hashes it the same, but no Go process read one.

## Slice 2: catalogue, reach, authoring, resolver, operations, routes, the switch

The Java commit is `fe969951`.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| `seed/permissions.go`, `roles.go`, `event_types.go`, `event_schemas.go` | the 14 ingestion permissions, the 5 roles, the event types | mirrored; the 8 event types this slice emits are catalogued (Java catalogues emitted codes only), the other 7 are listed in the spec §8.3 for their slices |
| `reach.go` | `CheckReach`, `CheckApplicationReach`, `ListReach` | mirrored (`IngestionReach`) |
| `authoring.go` | `CheckAuthor`, `RequireKindPermission`, `HoldsKindPermission` | mirrored (`IngestionAuthoring`) |
| `kinds.go` | `LiveKinds`, `RequiredPermission`, `AnyLiveRuntimeCarries` | mirrored, read side (`IngestionRuntimeKinds`); the lease is Go's default |
| `resolver.go` | application, client, clients, target (event type, job code, pool, connection, signer) | mirrored but the target URL guard (`IngestionResolver`; the Java ruling) |
| `config.go` | `ConfigStatus`, `Resolved` and its methods | mirrored; `Resolve` reads no entry yet (`ConfigEntries`: MISSING) |
| `failures.go` | the read half and the dismissal | mirrored (`IngestionFailure`, `IngestionFailureRepository`) |
| `operations/{events,load,create,update,save,version,delete,pause,dismiss}.go` | the use cases | mirrored; resume's secret check comes with the entries (slice 4) |
| `api/{api,dto}.go` | 14 routes | mirrored but `getIngestionDefinition` (YAML, slice 3); `runtimeNotice`'s unheld half unset (slice 7) |
| `internal/server` `IngestionEnabled`, `publicapi` `WithIngestion` | `FC_INGESTION_ENABLED` | mirrored (fc-server off, fcdev on; `features.ingestion`) |
| `d061e387` | an application's `type` on update and the ingestion guard | mirrored but the event's two new fields (deviation 4) |

### Changes

- `shared/auth/Permission.java` (14 `INGESTION_*`), `seed/Permissions.java`, `seed/PlatformRoles.java`
  (5 roles appended), `seed/PlatformEventTypes.java`, `seed/PlatformEventSchemas.java` (8),
  `shared/tsid/EntityType.java` (`INGESTION_FAILURE` `ifl`).
- `platform/ingestion/` (new): `IngestionReach`, `IngestionAuthoring`, `IngestionRuntimeKinds`,
  `IngestionResolver`, `Resolved`, `ConfigEntries`, `IngestionFailure`, `IngestionFailureRepository`;
  `operations/`: `IngestionEvents`, `IngestionServices`, `Access`, `SaveResult`, `CreateIngestion`,
  `UpdateIngestion`, `SaveVersion`, `MakeVersionLive`, `DeleteIngestion`, `PauseIngestion`,
  `ResumeIngestion`, `DismissFailure` and their commands (`CreateCommand`, `UpdateCommand`,
  `SaveVersionCommand`, `MakeVersionLiveCommand`, `DeleteCommand`, `PauseCommand`,
  `DismissFailureCommand`); `api/`: `IngestionApi`, `IngestionDtos`.
- Slice 1 code touched: `Definition.toJson` is the `@JsonValue` (an audit row carries Go's form of the
  definition); `GoText` and three of its methods public (the routes trim and lower-case a client
  reference as Go does).
- `application/`: `UpdateCommand.type`, `IngestionCounter`, `UpdateApplication.of(repo, counter)`,
  `Application.withType`, `ApplicationApi` (`State.ingestions`, `UpdateApplicationRequest.type`).
- **The use-case envelope (module `usecase`), `TxScopedUnitOfWork.writeFailure`**: a repository's own
  non-internal `UseCaseException` passes through instead of becoming 500 `PERSIST` (Go
  `usecasepgx.storeFailure`). Without it slice 1's guarded update (`INGESTION_VERSION_CONFLICT`) and
  code constraint (`INGESTION_CODE_EXISTS`) answered a concurrent writer 500 through any operation;
  Go answers 409. Test `UnitOfWorkTest#aRepositorysOwnRefusalPassesThrough`; `docs/usecase-envelope.md`.
  It applies to every repository. Two others throw a non-internal one from `persist`:
  `ServiceAccountRepository` and `FunctionSettingsRepository` refuse a malformed secret reference with
  400 `INVALID_SECRET_REF` (their comments say "the caller's input, not a server fault: 400, not
  500"), which the envelope had turned into 500 `PERSIST`; it now answers 400, as Go does. No test
  pinned the 500.
- `publicapi/api/PublicApi.java` (`features.ingestion`), `server/Env.java` (`ingestionEnabled`),
  `server/Platform.java` (the mounting, the application counter), `fcdev/StartCommand.java`
  (`FC_INGESTION_ENABLED` defaults true).
- `openapi.lock.json`: 10 paths / 14 operations and their 17 schemas copied from Go's lock without
  `x-sdk` (checked by a script: every copied path and schema equals Go's; `ErrorModel` already did),
  and `UpdateApplicationRequest.type`. A patience diff of the lock is insertions only.
- No migration: the seeder creates a built-in role that does not exist yet, with its permissions, so
  the five roles (trace grants included, V45's no-ops) arrive at the next start.
- Tests (new): `IngestionReachTest`, `IngestionAuthoringTest`, `IngestionResolverTest`,
  `IngestionRuntimeKindsTest`, `ResolvedTest`, `ApplicationTypeGuardTest`, `IngestionTestKit`
  (public fixtures), `operations/IngestionOperationsTest`, `api/IngestionApiTest`,
  `server/IngestionSwitchIntegrationTest`. Changed, for the catalogue and nothing else:
  `PlatformCatalogueTest` (150 event types, 24 roles, 248 role permissions; a test pinning the five
  roles' grants), `SeederTest` (same counts), `go-seed-expected.tsv` (5 role, 24 perm, 8 eventtype, 8
  schema rows), `EmittedEventSchemaTest` (150 emitters), `PermissionTest` (the naming rule for the
  ingestion context), `LockfileTest` (200 paths, 270 operations), `LockfileCoverageTest` (runs with
  the switch on; a test that off mounts none and on mounts exactly the lock's 14), `RouteGroupTest`
  (runs with the switch on, so its source scan finds the ingestion write routes registered as
  `API_WRITE`), `UnitOfWorkTest` (the envelope's pass-through). Also
  `ApplicationApiTest` (the state's counter; a type-change test), `ApplicationOperationsTest`
  (`UpdateApplication.of(repo, id -> 0)`), `PublicApiTest` (`features.ingestion`).

### Tests

Run on this tree: `make test-one T='io.flowcatalyst.platform.ingestion.**.*Test,...'` while working; the
slice's new classes are 72 tests in 9 classes (`IngestionApiTest` 22, `IngestionResolverTest` 16,
`IngestionOperationsTest` 11, `IngestionAuthoringTest` 6, `IngestionRuntimeKindsTest` 6, `ResolvedTest` 4,
`IngestionReachTest` 3, `ApplicationTypeGuardTest` 2, `IngestionSwitchIntegrationTest` 2); the
`platform.ingestion` package now runs 291. The full reactor (`mvn -o clean test -fae`): server 6,825
tests, one failure, `Http2Test.http1Dot1StillWorks` (a `/health` answered 404 on an ephemeral port; it
passes alone and on the rerun below; an earlier full run instead had
`HttpMediatorVersionTest.deployedModeNegotiatesHttp2AgainstAnH2CapableTarget` fail once, also passing
alone: the transport timing family the brief names). Function-host 494, fcdev 279 with the one known
failure of untouched HEAD (`ConnectionSyncEndToEndTest`), parity 56, run with `mvn -o -pl
function-host,fcdev,parity -am test` (server's tests limited to `Http2Test`, which passed).

### Go tests and their Java homes

| Go | Java |
|---|---|
| `reach_test.go` `TestCheckReach`, `TestListReach` | `IngestionReachTest` (case for case) |
| `hardening_test.go` `TestCheckAuthor`, `TestCheckAuthor_SuppliedSecrets`, `TestRequireKindPermission_RouteNeedsAnchor`, `_RoutesArePipelineOrAdmin`, `TestSftpHostKey` (authoring half) | `IngestionAuthoringTest` |
| `repository_pg_test.go` `TestResolver_*` (12) | `IngestionResolverTest`; `TestResolver_BadURLs` becomes `theDeliveryUrlIsNotGuardedHere` (the Java ruling: those URLs resolve) |
| `application_type_pg_test.go`, `application/operations/update_test.go` `TestUpdateApplication_ValidateType` | `ApplicationTypeGuardTest`, `ApplicationApiTest#theTypeChangesOnUpdateUnlessAnIngestionNeedsIt`. `TestApplicationUpdated_DataCarriesTypes`: not ported (deviation 4) |
| `api/api_pg_test.go` `TestPermissionMatrix`, `TestClientTierReach`, `TestApplicationScopedReach`, `TestClientReference`, `TestCreateValidationAndConflicts`, `TestUpdate`, `TestVersionsPauseAndDelete`, `TestSetOwnedIsReadOnly`, `TestKindRequiredPermission`, `TestDefinitionHistoryAndFailures`, `TestCreateEventTarget` | `IngestionApiTest`, test for test; the `/definition` route's lines and the YAML half of `TestDefinitionHistoryAndFailures` go with slice 3 |
| `api/hardening_pg_test.go` (8 tests) | `IngestionApiTest`; `TestSourceAddressGuard`'s two test-connection requests go with slice 5 |
| `api/client_ref_test.go` `TestResolveClient` | `IngestionApiTest#clientReference` (over HTTP) |

New beyond Go: the save table over every state, outcome and caller (`IngestionOperationsTest
#everySaveFromEveryState`, 21 rows), each refusal of each operation with its code and words, the
events' data, the dismissal's compare-and-set, the runtime reports (lease, goodbye, unreadable rows,
`ing_kind_requirements`), every answer checked field for field against the lockfile's schema, the
switch through the composed server.

### Mutants

83 defined, each applied alone to the code, the named classes run (`-Dsurefire.timeout=300`), the
file restored from a copy outside the repository; two (V10, E1) did not compile as first written and
were rerun corrected. **79 killed, 4 survived.** Three
survivors of the first run were killed by tests added for them (P2: an update that says the live
version's definition in other JSON; H13: `config` without an empty `problems`; S2: the switch through
the composed server, `IngestionSwitchIntegrationTest`).

| Mutants | Killed by |
|---|---|
| reach: no application axis, no client axis, every application listed, every client listed (R1–R4) | `IngestionReachTest`, `IngestionApiTest#clientTierReach`, `#applicationScopedReach` |
| authoring: the stored definition's kind not judged; built-in kinds looked up; an unchanged live identity not exempt; runtime identity never required; newly accepting any host key not judged; supplied secrets ignored; steering not judged; route without anchor tier; a pipeline not admitted; an administrator not admitted; route rules on every declared permission; kind permission not required (A1–A12) | `IngestionAuthoringTest`, `IngestionApiTest` (`#kindRequiredPermission`, `#routesAreWritten…`, `#runtimeIdentityPermission`, `#bindSecretsPermission`) |
| runtime kinds: lease ignored; goodbye ignored; remembered requirement ignored; a later runtime's permission dropped; camel-route's requirement not imposed; declared built-ins ignored; live runtimes ignored (K1–K7) | `IngestionRuntimeKindsTest`, `IngestionApiTest#kindRequiredPermission` |
| resolver: application type, activeness; client by identifier only; archived event type; another application's job code; case-sensitive application code; connection with service account; pool of no client first; suspended pool; shared connection not found; client scope before application scope; inactive signer; another application's signer; signer not reaching the client (V1–V14) | `IngestionResolverTest` |
| operations: expected version unchecked; no UNCHANGED shortcut; live without promote; no DRAFT_EXISTS; a draft saved live; set-owned edited; reach unchecked on load; create without client reach, application reach, promote, or code check; save version live without promote; make live without authoring; resume without readiness; dismiss twice; dismissal not compare-and-set; notices of payload failures, of dismissed ones; failures cursor and undismissed filter ignored (P1–P5, P7–P21) | `IngestionOperationsTest`, `IngestionApiTest`; P12 (code checked only by the repository's constraint) is killed because the operation's 409 message is Go's and the constraint's is not |
| routes: runtime notice on a paused ingestion; a runtime redefining sftp; history `hasMore` off by one; save version live without the route's promote check; client reference not lower-cased, not trimmed; create live without promote refused instead of drafted; delete by update; make live by update; `undismissed=true` not read; versions' live flag; empty `problems` written (H2–H13) | `IngestionApiTest` |
| application type: guard removed; type read leniently; type not passed from the request (B1–B3) | `ApplicationTypeGuardTest`, `ApplicationApiTest` |
| envelope: a repository's refusal wrapped as internal (E1) | `UnitOfWorkTest#aRepositorysOwnRefusalPassesThrough` (and `IngestionOperationsTest#aWriteThatLosesToAConcurrentOneIsAConflict`) |
| switch and catalogue: routes mounted with the switch off; `features.ingestion` not wired; always false; switch on by default; route author given promote; `created` schema without `version` (S1–S6) | `LockfileCoverageTest`, `IngestionSwitchIntegrationTest`, `PublicApiTest`, `EnvTest`, `PlatformCatalogueTest`, `SeederTest`, `EmittedEventSchemaTest` |

The four survivors:

- **P6, the reuse of the live version's own digest removed** (`reuseOrDraft`'s `UNCHANGED`): equivalent.
  Both the `sameAs` shortcut before it and the digest are computed from the same canonical JSON, so a
  definition whose digest is the live version's is caught by the shortcut first; the branch is
  reachable only when the live version's row and the ingestion's columns disagree (a hand edit). Kept,
  as Go has it.
- **P22 (an INVALID entry not refused), P23 (a live version that runs nowhere judged as live) and H1
  (an entry's settings shown to a viewer without update)**: not observable while no entry is read
  (`ConfigEntries` answers only INLINE and MISSING; a MISSING reference names no secret, address or
  identity, and redacting it changes nothing). Slice 4 must kill all three when it reads entries.

### Deviations from Go

1. **No delivery-URL guard in the resolver** (owner ruling 2026-09-25, recorded before this port; see
   "Decisions for the owner"). The definition's own validation still requires `http(s)://` with a host.
2. **huma's 422 is 400 `VALIDATION`** for what the lockfile refuses (an unknown target field, a
   missing required field, `status`/`category` outside their enums, `limit` above 200, `version` 0):
   Java's `SchemaValidation`, the port's convention.
3. **A corrupt row is 500 `CORRUPT_ROW`** where Go answers `CORRUPT_INGESTION`/
   `CORRUPT_INGESTION_VERSION` (slice 1's deviation, now reachable over HTTP); a failure row with a
   category other than `payload`/`rejected` likewise.
4. **`platform:iam:application:updated` keeps `{applicationId, name}`.** Go `d061e387` adds `type` and
   `previousType` to the data, but Go's seeded schema of the event (`additionalProperties: false`,
   unchanged by that commit) admits neither, and this port's `EmittedEventSchemaTest` holds every
   emitted event to its schema. The change of type is in the audit row (`UpdateCommand.type`).
5. **What the live runtimes report is read in runtime id order** (Go's query has no order, so "the
   first runtime's description wins" is whichever Postgres returns first).
6. **The lease is fixed at 3 minutes** (Go's `DefaultLease`) until slice 5 brings
   `FC_INGESTION_LEASE_SECONDS`.
7. **No config entry is read**: a source that names one is MISSING (Go's answer when the entry is not
   there) even if platform config holds a value in section `ingest`; such a definition saves with
   `CONFIG_MISSING`, is judged as the reference, and cannot be resumed until slice 4.
8. **`runtimeNotice` never says "not running: no runtime has held it since …"** (the unheld count,
   slice 7); "no runtime carries this kind" is Go's.
9. **Request fields at the top level are matched exactly** (huma's `encoding/json` decoding matches a
   differently cased key too); the definition's own fields keep slice 1's Go matching.
10. **`ID_REQUIRED` and `FAILURE_ID_REQUIRED` use Java's blank** (Go trims Go's white space): differs
    only for an id of U+0085/U+00A0 and the like, which names nothing either way.

### Found in Go and mirrored as it is

- **A create's `save.version` is the live version**, so a draft's is 0 ("Saved as a draft (version 0)
  …"), though the DTO's documentation says a draft's outcome names the draft (1). Mirrored; for the
  owner below.
- **Pausing a paused ingestion (and resuming an active one) writes again**: a row update, an event and
  an audit row. Harmless; mirrored.
- **Go's `config-set` event carries `secretsSet`, which its seeded schema does not admit** (for slice 4;
  this port would refuse it in `EmittedEventSchemaTest`).

### Decisions for the owner

1. **The delivery-URL guard.** The ruling of 2026-09-25 (`docs/backlog.md`, owner question 1: "leave
   as is. Tenants deploy no code; subscriptions, scheduled jobs and ingest targets are the operator's
   own tenant-specific code, so the URLs come from a trusted author") is kept: an ingestion's target URL
   is checked as `http(s)://` with a host and nothing more. Go's resolver refuses, through
   `netguard.Default`: a URL with a login (`https://user:pw@…`); the host `localhost` or `*.localhost`;
   an IP literal that is unspecified, loopback (127.0.0.1), link-local (169.254.169.254, the cloud
   metadata address), multicast, or private or reserved (10.1.2.3 and the rest of RFC 1918, fc00::/7,
   CGNAT) unless `FC_DELIVERY_ALLOW_PRIVATE` / `FC_DELIVERY_ALLOW_HOSTS` allow it. Java saves every
   one of those. The ruling predates ingestion; an ingestion is authored by an operator or a pipeline
   with the create permission, which may be a narrower trust than the subscriptions it was made for.
   Keep, or guard ingestion targets as Go does?
2. **`application:updated`'s data**: emit `type`/`previousType` (and correct the schema on both
   platforms by a migration), or leave both as they are (deviation 4).
3. **A draft create's `save.version`**: 0 as Go answers, or 1 as Go's own documentation says.

### Not verified

- No Go process read a Java-written ingestion or called these routes against a Java database; the
  wire shapes are checked against Go's lock, the behaviour against Go's tests.
- The SDKs, the console and the parity scenarios were not regenerated or run against the new routes.
- No native build.

## Slice 3: the definition file, the export route and sets

The Java commit is `a19f97c6`.

Added in review before the commit: `GoYaml.onDeepStack` passes an `Error` of its work on to the
caller (a stack that still overflowed would otherwise end the thread unseen and read as an empty
document); `IngestionFileTest.theDeepStackPassesOnWhatItsWorkThrows`, which fails without it.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| `file.go` | `File`, its JSON form, `ParseFiles` (`clients`, `clients: "*"`, flat sources), `File.YAML` | mirrored (`IngestionFile`), the YAML read and written as go-yaml v3.0.6 reads and writes it (`GoYaml`, `GoYamlEmitter`) |
| `set.go`, `set_repository.go` | the set, its changes, applies, archive, `ChangedFields`, the repository | mirrored (`IngestionSet`, `IngestionSetRepository`, `SetArchiveStore`) |
| `operations/set_apply.go`, `set_release.go` | apply (plan, dry run, create, change, adopt, remove, `*`), release | mirrored (`ApplySet`, `ReleaseSet`) |
| `operations/events.go` | `IngestionManaged`, `IngestionSetApplied`, `IngestionSetReleased` | mirrored and catalogued |
| `api/sets.go`, `dto.go`'s set shapes, `api.go`'s `getIngestionDefinition` | six set routes, the export | mirrored (`IngestionSetApi`, `IngestionApi#definition`) |

### Changes

- `platform/ingestion/` (new): `IngestionFile`, `GoYaml` (snakeyaml-engine's events composed and
  decoded with go-yaml's rules: resolution, keys given twice, merges, anchors across documents, alias
  bounds, the depth limits, `encoding/json`'s writing of the result), `GoYamlEmitter` (go-yaml's
  encoder and the parts of libyaml's emitter a file reaches), `IngestionSet`,
  `IngestionSetRepository`, `SetArchiveStore`; `operations/`: `ApplySet` (with Go's audit command
  `setAuditCommand`), `ApplySetCommand`, `ReleaseSet`, `ReleaseSetCommand`, three events in
  `IngestionEvents`; `api/`: `IngestionSetApi`, the export route in `IngestionApi`.
- Slice 1 and 2 code touched: `Definition#changedFields`; `IngestionRepository#listManagedBy`;
  `EntityType` `INGESTION_SET` (`ins`), `INGESTION_SET_APPLY` (`isa`), Go's prefixes.
- `function/artifact`: `ArtifactBlobStore#delete(functionId, digest)` with the file and S3
  implementations (the archive forgets an apply's archive; the function routes do not call it).
- `shared/openapi/SchemaValidator`: `maxItems` (huma's, checked before the items; the first lockfile
  array to carry one is `ApplyIngestionSetRequest.files`).
- `seed/PlatformEventTypes`, `PlatformEventSchemas`: `managed` (in Go's place, after `version-live`),
  `set:applied`, `set:released`, Go's schemas.
- `server/Platform`: the set routes mounted with the ingestion routes; the archive over
  `FC_FN_ARTIFACT_STORE` (`SetArchiveStore.none()` without one).
- `openapi.lock.json`: 7 paths / 7 operations (`getIngestionDefinition` and the six set routes) and 11
  schemas copied from Go's lock without `x-sdk` by a script that checks each copied entry equals Go's
  and that the file's own format is reproduced; a patience diff is insertions only.
- No migration (`ing_sets`, `ing_set_applies` exist since V41).
- Tools: `tools/ingestion-go-vectors/gen-files.sh` and `files/main.go` (Go's `file.go` with go-yaml
  v3.0.6 from the module cache, `GOPROXY=off`), resource `ingestion/go-file-vectors.jsonl.gz`.
- Tests (new): `IngestionFileGoVectorsTest`, `IngestionFileTest`, `api/IngestionSetApiTest`. Changed:
  `IngestionApiTest` (the export's permission and reach lines, the YAML half of
  `TestDefinitionHistoryAndFailures`, the export of an extension source with no settings),
  `PlatformCatalogueTest`, `SeederTest` (153 event types), `go-seed-expected.tsv` (3 eventtype, 3
  schema rows), `EmittedEventSchemaTest` (153 emitters; `managedBy` and `goingBackTo` may be
  absent), `LockfileTest` (207 paths, 277 operations), `LockfileCoverageTest` (21 ingestion routes),
  `SchemaValidationTest` (`maxItems`), `FileArtifactBlobStoreTest`, `S3ArtifactBlobStoreTest` (delete),
  `FunctionArtifactUploadApiTest` (its delegating store implements delete).

### How the parity was checked

`gen-files.sh` records Go's answers for 1,691 files and 2,422 writes (`docs/spec/ingestion.md` §9.5).
`IngestionFileGoVectorsTest` replays them: every file reads to the same files (their JSON form byte for
byte) or is refused for the same document, with the same words where they are the platform's own or
emulated (the identity's types, the values `encoding/json` refuses, go-yaml's decoding errors), and
each file read and each definition is written byte for byte as Go writes it; what Go reads back as the
same file this port does too. Byte identity matters for no comparison or digest (nothing hashes the
YAML; a set archive is JSON, hashed by Go's bytes, which this port writes the same).

### Go tests and their Java homes

| Go | Java |
|---|---|
| `file_test.go` (14 tests) | `IngestionFileTest`, test for test |
| `set_test.go` (5 tests) | `IngestionFileTest` (`theJsonFormRoundTrips`, `theJsonFormKeepsAnUnsaidActiveUnsaid`, `theArchiveIsContentAddressed`, `changedFieldsAreNamedInTheFilesOrder`, `aSetName`) |
| `event_target_test.go` `TestFileRoundTripOfTheNewFields`, `TestFileRefusesAnUnknownTargetField` | `IngestionFileTest#theNewFieldsRoundTrip` |
| `config_test.go` `TestReferenceInTheFlatFileForm`, `TestReferenceInTheFileFormForBuiltInKindsAndOwnCode`, `TestFlatFileRefusesSettingsBesideConfig` | `IngestionFileTest#aReferenceInTheFlatForm` |
| `api/sets_pg_test.go` (17 tests) | `IngestionSetApiTest`, test for test |
| `api/api_pg_test.go` the `/definition` lines of `TestPermissionMatrix`, `TestClientTierReach`; the YAML half of `TestDefinitionHistoryAndFailures` | `IngestionApiTest#permissionMatrix`, `#clientTierReach`, `#applicationScopedReach`, `#historyAndFailures` |

New beyond Go: the YAML rules one by one (`IngestionFileTest`: resolution, keys twice, merges, anchors
across documents, `%YAML`, the depth limits, empty documents, invalid UTF-8), the archive store over
the file store, the events' data, the audit command's name, an apply's rollback of a change, a create
and a removal when the archive cannot be kept, a forgotten archive leaving the store, `active` enforced
only when said, the sets' lock (an apply and a release wait for it, a dry run does not), the
application axis of reach, every answer against the lockfile's schema.

### Tests

Run on this tree while working: `make test-one T='io.flowcatalyst.platform.ingestion.**.*Test,IngestionSwitchIntegrationTest'`;
the slice's new classes are `IngestionFileGoVectorsTest` (4 tests over 1,691 files, 2,422 writes and two
large files), `IngestionFileTest` (30), `IngestionSetApiTest` (23); `IngestionApiTest` keeps 22 with
the export's lines. Also run: `PlatformCatalogueTest`, `SeederTest`, `EmittedEventSchemaTest`,
`LockfileTest`, `LockfileCoverageTest`, `RouteGroupTest`, `SchemaValidationTest`,
`SchemaValidationRouteTest`, `SpecRoutesTest`, `FileArtifactBlobStoreTest`, `S3ArtifactBlobStoreTest`,
`FunctionArtifactUploadApiTest`. The full reactor (`mvn -o clean test -fae`): server 6,885 tests with no
failure (one skipped by design), function-host 494, fcdev 279 with the one known failure of untouched
HEAD (`ConnectionSyncEndToEndTest`), parity 56; sdk 93, usecase 47, function-api 148, eventloop-check 16.

**Mutants: 83** defined, each applied alone, the named classes run (`-Dsurefire.timeout=600`), the
file restored from a copy outside the repository (runner and definitions kept in the session's scratch
directory, not committed). One (B1) did not compile as first written and was rerun corrected. **82
killed, 1 survived.** Seven survivors of the first run were killed by tests added for them: Y9 (the
`%YAML` rule was checked in two places; one was removed), Y14 (a merge key keeps a mapping
text-keyed: `IngestionFileTest#mergeKeysAnchorsAndAliases`), Y21 (anchor names: `#anAliasMayName…`),
A4 (a hand-made draft adopted with `changed: [live]`: `IngestionSetApiTest#aDraftIsAdoptedAndMadeLive`),
A16 (an item's application and client required before anything resolves), S7 (an apply recorded
without an archive: `#anApplyWithoutAnArchiveIsNotKept`), SR2 (sets listed by name, not by age).

| Mutants | Killed by |
|---|---|
| reader: YAML 1.1 flags; underscores kept; a leading 0 not octal; timestamps not resolved; a timestamp's trailing zeros; a key twice allowed; a merged key over the mapping's own; anchors forgotten per document; `%YAML 1.2` taken; reader and JSON depth bounds; NaN written; whole-number map keys refused; a merge key making the map general; 1e400 a float; `!!binary` not decoded; a self-containing alias; flow depth unbounded; deep documents on the caller's stack (a StackOverflowError); anchor names (Y1–Y14, Y16–Y21) | `IngestionFileGoVectorsTest`, `IngestionFileTest` |
| file: clients compared by case; `*` in a list; a built-in kind unflattened; a flat reference wrapped; `active` of the wrong type; an unsaid `active` written; `keepFailedPayloads` always written; an extension source with no settings rendered; fields out of order; multi-line text not literal (F1–F10) | the same, and `IngestionApiTest#historyAndFailures` (F8) |
| emitter: single quotes for text that reads as another type; no strip chomping; no indent inside a sequence item; ` #` not an indicator; libyaml's BOM quirk dropped; lower-case escapes; long keys simple; an empty sequence as a block; no `...` after kept breaks (E1–E9) | `IngestionFileGoVectorsTest` |
| apply: a dry run writes; an apply changing nothing recorded; another set's ingestion taken; a draft adopted unchanged; `active` not enforced; a referencing source created running; an unchanged adoption emitting `updated`; a version saved whatever changed; the same ingestion twice; client reach, application reach, `*` below anchor, a removal out of reach unchecked; an archive failure ignored; errors not naming the item; an item's application not required; the sets' lock not taken; adoptions counted as changes; removals not done; `active: false` not created paused (A1–A20) | `IngestionSetApiTest` |
| release: out of reach; the owner kept; no lock (R1–R3) | `IngestionSetApiTest` (the lock: `#anApplyWaitsForTheSetsLockAndADryRunDoesNot`) |
| routes: sets read below anchor tier or by an application's account; apply needing only view; a forgotten archive kept; a re-apply not saying where it goes back to; a path counted in characters; an apply without an archive read; a lost archive read as empty; release with no permission (S1–S9) | `IngestionSetApiTest` |
| repository: eleven applies kept; sets by id; applies oldest first (SR1–SR3) | `IngestionSetApiTest` |
| export: the client by id; `active` left out; not typed YAML; reach ignored (X1–X4) | `IngestionApiTest` |
| archive JSON: a null `goingBackTo` written; a time without its fraction (SET1, SET2); `maxItems` not enforced (SV1); a blob delete deleting nothing (B1) | `IngestionFileTest`, `SchemaValidationTest`, `FileArtifactBlobStoreTest` |

The survivor, equivalent: **Y15, a quoted scalar resolved like a plain one.** The parser already tags a
quoted (or literal, or folded) scalar `!!str`, also under the non-specific tag `!`, and resolving under
`!!str` answers the text, so the decoder's `indicatedString` shortcut and the resolver agree on every
input. Go has the same two paths; kept as Go has it.

### Deviations from Go

1. **YAML 1.1 line breaks.** U+0085, U+2028 and U+2029 are line breaks to go-yaml (libyaml, YAML 1.1)
   and text to snakeyaml-engine (YAML 1.2). A file whose text holds one in a quoted or plain scalar
   reads otherwise: Go's own writer puts such a character raw into single-quoted text, which reads back
   here with the next line's indentation inside the value (3 write vectors).
2. **A tab as the separator after an indicator** (`kind:\tsftp`) is read by go-yaml and refused here by
   snakeyaml-engine (1 vector).
3. **Double-quoted escapes**: `\/` is read here (YAML 1.2) and refused by go-yaml; `\L` and `\P` are
   refused here and read by go-yaml (16 vectors).
4. **An alias name followed by `:` in a flow mapping** (`{*x: 1}`): libyaml ends the name at `:`,
   snakeyaml-engine reads it into the name; both refuse the file (the alias names nothing), with other
   words (1 vector). Anchor and alias names are held to libyaml's characters here: a name holding
   `:` (`&a:b x`, which libyaml ends at `:` and reads on) is refused.
5. **An extension source with no settings is not written**: Go writes one it holds as an empty map (a
   flat source just read from YAML) and refuses one it holds as a missing map (any definition read back
   from storage or JSON, so every export); this port cannot hold the two apart and refuses both (1 file
   and 3 write vectors). Server-visible behaviour is Go's (the export answers 500 `MARSHAL`); a future
   `fcdev ingest export` of a file just read would refuse where Go writes.
6. **`-0`** in an extension setting reads as `0` (slice 1's deviation; 1 file and 1 write vector).
7. **The words of a YAML syntax error** are snakeyaml-engine's (`found character '\t(TAB)' that cannot
   start any token`), compared only as a refusal of the same document; go-yaml's decoding errors
   (`cannot decode`, keys given twice, merges, anchors, aliasing, `%YAML`, depth) are Go's word for word.
   The `encoding/json` error for a map key that is not text is emulated with its JSON pointer and offset
   and compared loosely.
8. **Bytes that are not UTF-8** are refused before any document is read (`document 1: yaml: invalid
   leading UTF-8 octet`); libyaml refuses where its reader reaches them, and also reads UTF-16 with a
   byte-order mark, which this port does not.
9. **Two identity fields of the wrong type**: Go reads them from a map, so either may be reported; this
   port reports the first of application, client, code, active.
10. **`managed` leaves `managedBy` out once released** (Go writes `null`): every event of this port
    drops a null; the catalogued schema admits both.
11. **Without `FC_FN_ARTIFACT_STORE`** an apply that would record itself, and every read of an archive,
    answers 500 `INGESTION_SET_ARCHIVE_UNAVAILABLE` (a dry run works). Go always has a store (a local
    directory by default). And where Go keeps an archive at `sha256/ab/<digest>` of its functions store,
    this port keeps it at `ingestion_set_archives/<digest>` of its artifact store, so a Go and a Java
    server never read each other's archives (their stores are configured apart anyway).
12. As in slice 2: huma's 422 is 400 `VALIDATION` (an item's unknown field, more than 500 files), an
    unreadable apply summary is 500 `CORRUPT_ROW`, and the request body limit is 1,000,000 bytes
    (huma's is 1 MiB).

### Found in Go and mirrored as it is

- **Exporting an ingestion whose extension source has no settings answers 500** (`marshalTagged` of a
  nil map writes `{"kind":"mix",ull`).
- **A set apply makes its versions live without the promote permission**: creates and changes are
  saved live for any holder of `platform:ingestion:set:apply` who passes the authoring checks, where a
  create or update by hand without promote is a draft (owner ruling 2026-10-25).
- **The files limit of 2,000,000 bytes is unreachable**: the route keeps huma's 1 MiB body limit.
- **Go's writer writes some files its reader refuses**, all definitions validation already refuses or
  that cannot be told apart flat: a custom source whose type is a built-in kind (`kind: http` written
  flat reads back as the built-in), a custom setting named `kind` (written twice), an `http`,
  `api-poll` or `database-poll` source with `auth: null`, text starting with a tab and holding a line
  break (a literal block go-yaml cannot read back). This port writes the same bytes.
- **Release does not touch the set** (`updated_at` changes only on an apply), and releasing a set that
  owns nothing still emits `set:released` with 0.

### Decisions for the owner

1. **Exporting an extension source with no settings**: keep Go's 500, or write `kind: <type>` alone
   (both platforms).
2. **A set apply and promote**: keep (the set permission is the authority to make live) or make a
   set's versions drafts for a caller without promote, as a create by hand.
3. **Sets without an artifact store**: keep the 500, or default `FC_FN_ARTIFACT_STORE` for fc-server
   as Go defaults its store to a local directory (fcdev already sets one).

### Not verified

- No Go process read a Java-written archive or set row; the archive's bytes are Go's by construction
  (and the digest test), not by a Go read.
- The S3 store's delete is tested against the fake S3 only.
- `fcdev ingest` (which reads files with this reader) is not ported; the reader is exercised by the
  vectors and the tests only.

## Slice 4: config entries and the secrets an ingestion binds

The Java commit is `94d93b92`.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| `config.go` | the entries, `ApplyConfig` and the effective definition, `Resolve`/`ResolveOf`, `MissingSecrets`, `NamingConfig`, `ConfigNamed`, `resolveListed`, `DescribeProblems` | mirrored (`ConfigEntry`, `ConfigEntries`); `resolveListed` is built and tested, the poll that calls it is slice 5's |
| `config_schema.go` | `CheckSettings`, `KindSchema`, `SchemaOf`; the patterns as Go's `regexp` reads them | mirrored (`SettingsCheck`, `Re2`, `IngestionRuntimeKinds#schemaOf`) |
| `secrets.go` | `SecretNamesOf` | mirrored (`IngestionRuntimeKinds#secretNamesOf`) |
| `secretfetch.go` | the read: `SecretFetch`, `ListSecretFetches`, `BoundSecrets` | mirrored for the secrets route (`SecretFetch`, `IngestionRepository#listSecretFetches`); the write and the metrics are slice 5's |
| `operations/config.go` | `SetIngestionConfig` (with `secrets` and `secretFields`), `DeleteIngestionConfig` | mirrored |
| `operations/pause.go` | `requireReady`'s secret check | mirrored (`ResumeIngestion`) |
| `operations/events.go` | `IngestionConfigSet`, `IngestionConfigDeleted` | mirrored and catalogued, `secretsSet` left out of the data (deviation 1) |
| `api/config.go`, `api/secrets.go`, `api/api.go`'s `canSeeEntries` | four routes | mirrored (`IngestionConfigApi`) |
| `platformconfig` `ReservedSection`, `RequireWritableSection`, `hideReservedValue` (Go `9bda81fd`) | the reserved section `ingest` | mirrored (`PlatformConfigRules`, `SetProperty`, `DeleteProperty`, `PlatformConfigApi`) |

### Changes

- `platform/ingestion/` (new): `ConfigEntry`; `ConfigEntries` (was the stand-in; now the reads, the
  effective definition, `marshalValue`, `valueOf`, `resolveListed`); `SettingsCheck` (with
  `KindSchema`); `Re2` (Go's regexp syntax read and written as a Java pattern of the same language,
  with a bound on a match's work); `SecretFetch`. `operations/`: `SetIngestionConfig`,
  `SetConfigCommand`, `DeleteIngestionConfig`, `DeleteConfigCommand`, two events in
  `IngestionEvents`. `api/IngestionConfigApi` (mounted by `IngestionApi.register`).
- Slice 1 to 3 code touched: `DefinitionCodec` (a failure carries Go's type-error field path and type
  name, with list indices and map keys; `entrySource`, `entryCustom`); `IngestionRuntimeKinds`
  (`schemaOf`, `secretNamesOf`); `IngestionRepository#listSecretFetches`; `IngestionServices` (the
  concrete `IngestionRuntimeKinds`, `ConfigEntries` with its data source, `PlatformConfigRules`);
  `ResumeIngestion` (the secret check); `IngestionApi` (`canSeeEntries` is `IngestionConfigApi`'s).
- `platform/platformconfig/`: `PlatformConfigRules` (`RESERVED_SECTION`, `isReserved`,
  `requireWritableSection`, `shownValue(AuthContext, PlatformConfig)`), `SetProperty`
  (`validSecretShape` split out of `validSecretValue`; the reserved section refused), `DeleteProperty`
  (refused), `PlatformConfigApi` (the list and get hide a reserved value).
- `seed/PlatformEventTypes`, `PlatformEventSchemas`: `config-set`, `config-deleted` in Go's place and
  with Go's schemas (155 event types).
- `server/Platform`: the platform config rules built once, before the ingestion routes, and shared.
- `openapi.lock.json`: 2 paths / 4 operations and 8 schemas copied from Go's lock without `x-sdk` by a
  script that checks each copied entry equals Go's, no old entry changed and the file's own format is
  reproduced; a patience diff is insertions only (489 lines).
- No migration (the entries and secrets are `app_platform_configs` rows; `ing_secret_fetches` exists
  since V44).
- Tools: `tools/ingestion-go-vectors/gen-config.sh` and `config/main.go`; resource
  `ingestion/go-config-vectors.jsonl.gz`.
- Tests (new): `IngestionConfigGoVectorsTest`, `ConfigEntriesTest`, `SettingsCheckTest`,
  `ConfigEntriesRepositoryTest`, `api/IngestionConfigApiTest`, `platformconfig/PlatformConfigReservedSectionTest`.
  Changed: `IngestionTestKit` (the services with platform config, a sealing key and secret references;
  `entry`, `secret`), `ResolvedTest` (the stand-in's test replaced by `ConfigEntries.apply`'s),
  `IngestionSetApiTest` (`anItemNamingAnInvalidEntryIsRefused`), `PlatformCatalogueTest`, `SeederTest`,
  `EmittedEventSchemaTest` (155), `go-seed-expected.tsv` (2 eventtype, 2 schema rows), `LockfileTest`
  (209 paths, 281 operations), `LockfileCoverageTest` (25 ingestion routes).

### How the parity was checked

`gen-config.sh` records Go's answers (spec §11.9): 8,845 definitions read against an entry, 2,289
settings checks, 14,283 pattern and text pairs. `IngestionConfigGoVectorsTest` holds this port to each:
the status, key, problems word for word and in order, the effective definition byte for byte, the
warnings; every check's problems; every pattern refused where Go refuses it and matching each text
where Go matches it. The corpus is every valid inline source of slice 1's vectors turned into a
reference and an entry, each field of the entry (at any depth) given sixteen wrong values, removed and
joined by an unknown field, the delivery URL in either place, both and neither, values that are not
objects, `SECRET` rows, numbers beyond a float64, lone surrogates, a setting 600 deep; settings of
every field type and constraint over 70 values; 207 patterns at the edges where RE2 and Java's regex
differ (POSIX classes, `\s`, `.`, case folding with the Kelvin sign, the long s and the dotted and
dotless i, possessive and nested repetition, lookarounds, backreferences, octal, named groups, flags,
`\Q…\E`, Unicode classes, `{n,m}` bounds) against 69 texts. The vectors found, and this port now
matches: Go's type-error paths carry list indices and map keys (`settings.headers.0.name`), Go reads a
lone surrogate escape as U+FFFD, Go compiles `(?)` and duplicate group names, and refuses `\C` and
escapes inside a class it does not know.

### Go tests and their Java homes

| Go | Java |
|---|---|
| `config_test.go` `TestInlineDefinitionIsItsOwnEffectiveDefinition` … `TestRedactedResolvedKeepsTheStatusAndNotTheEntry` (11) | `ConfigEntriesTest`, test for test |
| `event_target_test.go` `TestEventTargetIgnoresTheEntrysTargetURL` | `ConfigEntriesTest#eventTargetIgnoresTheEntrysTargetUrl` |
| `config_schema_test.go` `TestCheckSettings*` (6) | `SettingsCheckTest`, test for test |
| `config_pg_test.go` `TestSectionNameIsTheOneThePlatformConfigReserves`, `TestResolveReadsTheEntryOfTheIngestionsClient`, `TestNamingConfig_*`, `TestConfigNamed_*` | `ConfigEntriesRepositoryTest`, test for test; `TestPoll_*` and `TestFairShare_*` are slice 5's (the poll), their resolution is `#resolveListedGivesTheEffectiveDefinitionAndLeavesOutTheUnusable` |
| `api/config_pg_test.go` (2), `api/config_secrets_pg_test.go` (4), `api/ready_pg_test.go` `TestResumeChecksReadiness`, `TestResumeChecksOnlyTheSecretsAReportedKindDeclares`, `TestResumeInlineSourceIsNotChecked` | `IngestionConfigApiTest`, test for test (a runtime's fetch of the secret, `FetchBoundSecretForIngestionRuntime`, is replaced by reading the sealed row back: the fetch is slice 5's; Go's check that an event names `secretsSet` by the `property-set` event that names the secret, deviation 1) |
| `api/ready_pg_test.go` `TestSetApplyActiveIsTriState` | not repeated: its set behaviour is slice 3's `IngestionSetApiTest#activeIsEnforcedOnlyWhenTheFileSaysIt`; its write-and-resume step is `#resumeChecksReadiness`. New: `IngestionSetApiTest#anItemNamingAnInvalidEntryIsRefused` |
| `runtimeapi/config_pg_test.go` `TestConfig_SaveWithMissingEntryIsSavedWithAWarning`, `_PutNeedsBindSecretsToPointASecretSomewhereNew`, `_PutIsCheckedAgainstEveryIngestionNamingTheKey`, `_InlineIngestionHasNoEntry`, `_DeleteMakesTheNamingIngestionsMissing`, `_PutIsAuditedOnTheIngestionAndEmitsAnEvent`, `TestMakeLive_JudgedOnTheEffectiveSourceAgainstWhatIsLiveNow`, `_ExtensionKindSchemaIsCheckedWhileARuntimeReportsIt`, `_PutWorksOnAnIngestionASetOwns` | `IngestionConfigApiTest`, without their polls (slice 5) and the set dry run (slice 3 tests `CONFIG_MISSING` on a change); the runtime's report is a row in `ing_runtimes` |
| `runtimeapi/config_pg_test.go` `TestConfig_GenericSetPropertyRefusesTheSection` | `PlatformConfigReservedSectionTest#setAndDeletePropertyRefuseTheReservedSection` |
| `platformconfig/reserved_test.go`, `operations/ops_pg_test.go` `TestSetAndDeleteProperty_RefuseTheReservedSection`, `service_pg_test.go` `TestServiceReads_HideReservedValueFromWhoCannotUpdateIngestions` | `PlatformConfigReservedSectionTest`, test for test (the reads over HTTP) |

New beyond Go: the permission matrix of the four routes; reach both ways (a client-tier caller and an
application's service account refused another client's and another application's entry and secrets,
and what an account writes landing only at its ingestion's application and client); secret references
held to the allow-list for the ingestion's application and client (`{app}/{client}`); a refused value
checked before the ingestion is read; every status and transition as a table through the routes; a
save naming an invalid entry refused (P22); a save judged against the effective live definition
(P23b); the entry's warnings withheld from a viewer (H1); no answer, event, audit row or log line (at
TRACE) holding a secret's value; no secret stored without a key; the deep-entry and nesting bounds;
`marshalValue`; the match bound; every answer against the lockfile's schema.

### Tests

Run on this tree while working: `make test-one T='IngestionConfigGoVectorsTest,ConfigEntriesTest,SettingsCheckTest,ConfigEntriesRepositoryTest,IngestionConfigApiTest,PlatformConfigReservedSectionTest'`
and the suites the change touches (`io.flowcatalyst.platform.ingestion.**.*Test`,
`io.flowcatalyst.platform.platformconfig.**.*Test`, `IngestionSwitchIntegrationTest`,
`PlatformCatalogueTest`, `SeederTest`, `EmittedEventSchemaTest`, `LockfileTest`, `LockfileCoverageTest`,
`RouteGroupTest`). The slice's new classes: `IngestionConfigGoVectorsTest` 3 (8,845 entries, 2,289 checks,
14,283 pattern matches), `ConfigEntriesTest` 15, `SettingsCheckTest` 9, `ConfigEntriesRepositoryTest` 8,
`IngestionConfigApiTest` 29, `PlatformConfigReservedSectionTest` 3; `IngestionSetApiTest` 24.
The full reactor (`mvn -o clean test -fae`): server 6,954 tests with no failure (one skipped by design),
function-host 494, fcdev 279 with the one known failure of untouched HEAD (`ConnectionSyncEndToEndTest`),
parity 56; sdk 93, usecase 47, function-api 148, eventloop-check 16.

**Mutants: 102** defined, each applied alone, the named classes run (`-Dsurefire.timeout=600`), the
file restored from a copy outside the repository (runner and definitions kept in the session's scratch
directory, not committed; the tree was compared with a snapshot afterwards). **99 killed, 3 survived.**
Eight survivors of the first run were killed by tests added for them: C16 (a stored value's numbers not
made float64: a 20-digit integer), C19 (`namingConfig` not filtered by client: an ingestion of the same
application at another client), S12 (a bound read in other digits: `٣`), R5, R8, R13 (the dotted and
dotless i folded, a multi-line `^` after a final line break, `\w` under case folding: patterns added to
the Go corpus, which the reader already answered as Go does), A5 (an entry's secret settings shown to a
viewer), A8 (a `PLAIN` value under a secret's name counted as set).

| Mutants | Killed by |
|---|---|
| effective definition: MISSING as INLINE; a SECRET row read; `targetUrl` left among the settings; `null` URL refused; `kind`/`config` keys allowed; both URLs allowed; an event target taking the entry's URL; the effective definition not validated; a problem quoting the decoder's words; an unknown field told generically; Go's 10,000 nesting bound off; no deep stack; lone surrogates kept; a number beyond a float64 not refused; stored keys unsorted; numbers not float64 (C1–C16) | `ConfigEntriesTest`, `IngestionConfigGoVectorsTest` |
| reads: `"true"` as `config: true`; the latest version ignored; the client not filtered; `configNamed` without the draft; a PLAIN secret counted; another scope's secret counted; a GLOBAL entry read; an unusable entry listed; a kind reported without fields checked; every text setting a secret despite the schema (C17–C26) | `ConfigEntriesRepositoryTest`, `IngestionConfigApiTest` |
| settings check: unknown settings; blank multiline; defaults; ±1e18; 19 digits; duration bounds; URL scheme; list bounds; `%v`; `rule`; the match bound; bounds in other digits; `%g`'s exponent threshold (S1–S13) | `SettingsCheckTest`, `IngestionConfigGoVectorsTest` |
| RE2: `.` and `\n`; Java's `\s`; an unknown POSIX class; no folding; the dotted and dotless i; repeat counts over 1,000; multi-line `^`; `$` as Java's; letter escapes; a single-digit backreference; `(?)`; `\w` folded; `-` before `]` (R1–R5, R7–R14) | `IngestionConfigGoVectorsTest` |
| codec: list indices out of the type path; Go type names unqualified (K1, K2) | `IngestionConfigGoVectorsTest` |
| write: secret name, path, shape and owner checks; the current entry's name; two values for one name; problems not naming the ingestion; `SCHEMA_UNCHECKED`; `CheckSettings`; the authoring check; authored secrets (only missing, all); "not a secret this entry uses"; secrets written PLAIN or application-wide; no-key check; the audit row unmasked; `ingestions` only this one; `secretFields` ignored; an INVALID value accepted (O1–O6, O8–O10, O12–O18, O20–O22) | `IngestionConfigApiTest` |
| delete: a missing entry deleted; the naming ingestions not listed (D1, D2) | `IngestionConfigApiTest` |
| resume: no secret check; the cautious names (RS1, RS2) | `IngestionConfigApiTest` |
| routes: value to a viewer; names to a viewer; names of the stored definition; PUT or DELETE with view; secret states to a viewer; `schemaChecked` always true; `updatedAt` not RFC 3339; a PLAIN row as set; `canSeeEntries` on view (A1–A10) | `IngestionConfigApiTest` |
| slice 2's survivors: H1 (an entry's warnings to a viewer), P22 (an invalid entry not refused), P23b (a runnable live version not judged as live) | `IngestionConfigApiTest#entryContentIsNotInAnyOtherViewersAnswer`, `#aSaveNamingAnInvalidEntryIsRefused`, `#aSaveIsJudgedAgainstTheEffectiveLiveDefinition` (and `IngestionSetApiTest#anItemNamingAnInvalidEntryIsRefused`) |
| platform config: Set and Delete not refusing the section; reads not hiding it; case, white space and the long s (PC1–PC6) | `PlatformConfigReservedSectionTest` |
| events: `secretsSet` in the data; `config-set`'s schema without `settings` (E1, E2) | `EmittedEventSchemaTest`, `SeederTest` |

The three survivors, each equivalent:

- **P23, a live version that runs nowhere judged as live** (slice 2's survivor). Judging the reference
  as the live version decides as judging no live version: a reference names no secret, no address and
  no identity, so every authoring rule that compares with the live version (runtime identity, any host
  key, steered secrets) finds it different from any next definition, as it finds no live version. Kept,
  as Go has it. Its counterpart, P23b (a runnable live version judged as none), is killed.
- **R6, a nested repetition not refused explicitly**: after a quantifier the parser refuses any further
  one as a missing argument, so the explicit check was a second guard. It was removed, as slice 3 removed
  a duplicate check; R6's text no longer exists.
- **O19, the ingestion written through not added to those judged when missing**: `configNamed` and
  `namingConfig` find it by the same versions and key, so it is never missing. Go has the same line.

### Deviations from Go

1. **`config-set` leaves out `secretsSet`.** Go writes it (the names a write set, `null` when none) but
   its own catalogued schema of the event (`additionalProperties: false`) does not admit it, and nothing
   in Go checks an emitted event against its schema; this port's `EmittedEventSchemaTest` does. As with
   `application:updated` in slice 2, the data keeps to the schema; each secret written has its own
   `platform-config:property-set` event naming it, in the same transaction. For the owner below.
2. **A secret write with no encryption key is 400 `ENCRYPTION_NOT_CONFIGURED`** before anything is
   written (Java's platform-config rule, `SetProperty`'s); Go's repository refuses inside the
   transaction and answers 500 `PERSIST_BATCH`. Neither stores anything.
3. **Patterns.** A runtime's pattern is read by a Java reader of RE2's syntax (`Re2`), not by RE2; the
   vectors find no pattern Go reads that it does not, but one outside what it reads would be left to the
   runtime unchecked where Go checks it. A match that needs more than 2,000,000 reads of the text
   (Java backtracks; RE2 does not) is left to the runtime too.
4. **The integer `-0`** reads as `0` (slice 1's deviation): an extension setting `-0` is written `0` in
   the effective definition and told `(0)` as a list item (one vector each).
5. **A number beyond a float64 in an extension's setting** is refused with `encoding/json`'s words, its
   number as this port keeps it (`1e400`, not always as written).
6. **Nesting.** An entry is read to Go's 10,000, but the GET answer leaves out the value of an entry
   nested deeper than 500 (such an entry is always INVALID, and its problem says why), and a PUT body
   nested deeper than 500 is refused by the request validation (Jackson's limit; Go reads to 10,000).
7. **The order of the command's own refusals**: Go checks `secrets` and `secretFields` in map order,
   so which bad one is reported first varies; this port checks them by name and by path.
8. As before: huma's 422 is 400 `VALIDATION` (`value` missing or not an object, a secret value not
   text); the delivery URL an entry gives is resolved as a target but not guarded (slice 2's ruling).

### Found in Go and mirrored as it is

- **`config-set`'s `settings` are the value's top-level names, `targetUrl` included.**
- **A write without secrets emits no `property-set` event** for the entry row (only `config-set`); a
  write with secrets emits one for every row, the entry's included.
- **"not a secret this entry uses"** is reported for the first such name only, and only when nothing
  else is wrong.
- **The entry's delivery URL is resolved only when the value gave it**; a definition's own URL is
  resolved when the definition is saved.
- **P23 is equivalent in Go too**: a live version whose entry is not usable is judged as no live
  version, but judging the reference as live would decide the same, since a reference names no secret,
  address or identity.

### Decisions for the owner

1. **`secretsSet`**: add it to the schema of `config-set` on both platforms (an optional string list,
   by a migration of the catalogue) and emit it here, or drop it from Go's event (deviation 1).
2. **A runtime's patterns are Java patterns** (the runtime is Java), read on the platform as RE2: where
   the two differ, Go's platform and the runtime disagree about a value. Keep RE2 as Go does, or check
   with Java's own regex on both platforms' side where the runtime is Java?

### Not verified

- No Go process read a Java-written entry or secret row; the entry's bytes are Go's by construction and
  the vectors, the secret's sealing is slice "platform-config secrets"' (tested against Go's code then).
- The runtime's fetch of a bound secret, and anything that runs a definition, are slice 5's: nothing
  here was run by a runtime.
- The SDKs, the console and fcdev's `ingest config` were not regenerated or run against the routes.

## Slice 5a: the runtime API's registration, poll, leases, reports and state

The Java commit is `5531f11b`.

Slice 5 was split in two (the brief of 2026-11-21): 5a is the half by which a runtime registers, is
given work and reports on it; 5b (below, "the plan") the jobs, events, secret fetch and test
connection. The seam is where the brief put it: Go's poll also claims pending test requests and its
report also records test answers, but both are separable statements of the same transaction
(`claimTests`, `answerTest`), so 5a builds the poll and the report and gives Go's answer for "nothing
there" (`tests: []`; an answer to no test request is dropped), and marks the two places
`INGESTION-5B`.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| `runtime.go` | contract versions, the poll, liveness, the instance guard, fair share, the return cap, health-aware placement, the database clock, `FC_INGESTION_UNHEALTHY_COOLDOWN`, `FC_INGESTION_RECENT_WINDOW` | mirrored (`IngestionRuntime`, `IngestionRuntimeRepository#poll`, `IngestionRuntimeSettings`) but `claimTests` (5b) |
| `lease.go`, `release.go` | state, the lease release and goodbye | mirrored (`#getState`, `#putState`, `#release`) |
| `report.go`, `failures.go` (`StripNUL`) | route states, exchange windows, failures, the clock-skew clamp | mirrored (`#record`) but `answerTest` (5b) |
| `activity.go` | route states and activity | mirrored (`#routeStates`, `#activityOf`); read by Go's pages only |
| `kinds.go` | `rememberRequirements`, `decodeCarried` for the fair share | mirrored (`IngestionRuntimeKinds`) |
| `repository.go` | `WithLease`/`Lease` | mirrored: the lease of `IngestionRuntimeKinds` is `FC_INGESTION_LEASE_SECONDS` |
| `internal/server` `IngestionLease`, `CheckIngestionLease` | `FC_INGESTION_LEASE_SECONDS`, its default and its 120-second floor | mirrored (`IngestionRuntimeSettings#fromEnv`, read at startup in `Platform` whether or not the routes are mounted) |
| `auth.RequireIngestionRuntime` | permission, service account, anchor tier, no application | mirrored (`IngestionRuntimeApi#requireRuntime`, `#runtimeReach`) |
| `runtimeapi/api.go`, `dto.go` | poll (426, `knownBuiltins`, the effective definition only), release, report (its body limit, `FC_INGESTION_REPORT_MAX_BYTES`, the window, category and step checks), state | mirrored (`IngestionRuntimeApi`, `IngestionRuntimeDtos`); jobs, secrets, test rendering → 5b, traces → 6 |
| `ingestion_runtime.sql`, `ingestion_fairshare.sql`, `ingestion_reads.sql` | the statements these use | mirrored in jOOQ, statement for statement (the advisory lock and `now()` as SQL text) |

### Changes

- `platform/ingestion/` (new): `IngestionRuntime` (the contract, the pure rules: `supportedContract`,
  `fairShare`, `liveAt`, `clampFuture`, `stripNul`, `knownBuiltins`, `leaseFor`, the bounds),
  `IngestionRuntimeSettings` (`FC_INGESTION_LEASE_SECONDS`, `_UNHEALTHY_COOLDOWN`, `_RECENT_WINDOW`,
  `_REPORT_MAX_BYTES`), `IngestionRuntimeRepository` (`AsOf`, `Refusal`, `RouteStatus`, the poll,
  `claimLease`, `leaseHeld`, release, state, report, route states, activity). `api/` (new):
  `IngestionRuntimeApi` (five routes), `IngestionRuntimeDtos`.
- Earlier slices' code touched: `IngestionRuntimeKinds` (`rememberRequirements`, `decodeCarried`,
  `readReported`, `lease()`; `DEFAULT_LEASE` is `IngestionRuntime`'s); `IngestionRepository`
  (`liveIngestions`, `findReadableByIds`: a row that does not read is left out, as Go's
  `rowToIngestion` skip); `ConfigEntries#resolveListed(DSLContext, …)` (the poll's transaction);
  `IngestionReach#reaches` (the boolean form, for a report that leaves out instead of refusing);
  `SecretReferenceConfig#parseGoDuration` public (the Go durations of the settings).
- `server/Platform`: the settings read at startup (a lease below 120 seconds refuses to start, the
  routes on or off), `IngestionRuntimeKinds` given the configured lease, the runtime API mounted with
  the ingestion routes.
- `openapi.lock.json`: 4 paths / 5 operations (`ingestionRuntimePoll`, `ingestionRuntimeReleaseLeases`,
  `ingestionRuntimeReport`, `ingestionRuntimeGetState`, `ingestionRuntimePutState`) and their 14
  schemas (`PollRequest`, `RuntimeKind`, `PollResponse`, `RuntimeIngestion`, `RuntimeTest`,
  `RuntimeTrace`, `ReleaseRequest`, `ReleaseResponse`, `ReportRequest`, `RouteState`, `ExchangeWindow`,
  `Failure`, `TestAnswer`, `StateValue`) copied from Go's lock (they carry no `x-sdk`) by a script that
  checks each copied entry equals Go's, that `Target` and `ErrorModel` already did, that no old entry
  changed and that the file's own format (Go's HTML escaping) is reproduced; a patience diff is
  insertions only. `RuntimeTest` and `RuntimeTrace` come because `PollResponse` names them.
- No migration (every `ing_*` table exists since V41..V47).
- Tools: `tools/ingestion-go-vectors/gen-runtime.sh` and `runtime/main.go` (Go's declarations taken
  word for word from `runtime.go`, `report.go`, `failures.go`, `kinds.go`, `runtimeapi/api.go`);
  resource `ingestion/go-runtime-vectors.jsonl.gz` (1,542 cases).
- Tests (new): `IngestionRuntimeTest`, `IngestionRuntimeGoVectorsTest`,
  `IngestionRuntimeRepositoryTest`, `api/IngestionRuntimeApiTest`. Changed: `LockfileTest` (213 paths,
  286 operations), `LockfileCoverageTest` (30 ingestion routes), `IngestionSwitchIntegrationTest` (the
  runtime API behind the switch, the lease setting through the composed server, a lease below two
  minutes refusing to start). `RouteGroupTest` needed no change: its source scan finds the four
  transaction routes (`uow().inTransaction`) declared `API_WRITE` and the state read `API_READ`.

### How the parity was checked

`gen-runtime.sh` records Go's answers (spec §12.9): contract versions and the 426's words, the fair
share over 41 × 14 counts, liveness over three leases and last-seen and goodbye times at and around
each edge (a microsecond either side), the clamp, `StripNUL`, `knownBuiltins` (nil, empty, unknown,
`custom`, repeats, case), `CarriedKinds` over 11 reported × 9 declared sets, and `leaseFor` for 17
leases. `IngestionRuntimeGoVectorsTest` holds this port to all 1,542. The database half (which leases a
poll takes) is held to Go by its tests, ported test for test with Go's own times and expectations.

### Go tests and their Java homes

| Go | Java |
|---|---|
| `runtime_test.go` `TestSupportedContract`, `fairshare_test.go` `TestFairShare`, `hardening_test.go` `TestStripNUL`, `internal/server/envcfg_test.go` `TestCheckIngestionLease` | `IngestionRuntimeTest` |
| `runtime_pg_test.go` `TestPoll_SharedGoesToEveryRuntime`, `_LeaseRaceExactlyOneWins`, `TestLease_RenewalAndExpiryHandover`, `_ReleasedWhenNoLongerRunnable`, `TestPoll_KindCapabilityFiltering`, `TestAnyLiveRuntimeCarries_UsesConfiguredLease`, `TestState_Fencing`, `TestReport_WindowIsIdempotent`, `_LeaseRule`, `_FailureExcerptRule` | `IngestionRuntimeRepositoryTest`, test for test (`TestTestRequest_*` → 5b; `TestPrune*`, `TestRetentionMaxChunks` → 7) |
| `fairshare_pg_test.go` (5) | `IngestionRuntimeRepositoryTest#fairShare*`, test for test |
| `hardening_pg_test.go` (9) | `IngestionRuntimeRepositoryTest`, test for test (`fairSharePerKindInAMixedFleet` … `failuresFilterAndDismiss`) |
| `robustness_pg_test.go` the instance guard (2), release (3), placement (4), return cap (4) | `IngestionRuntimeRepositoryTest`, test for test (`TestUnheld*`, `TestCountUnheld_LogsOneLine` → 7) |
| `config_pg_test.go` `TestPoll_ListsAnIngestionOnlyWhileItsEntryIsUsable`, `_AnEntryIsPerClient`, `TestFairShare_DoesNotCountAnIngestionWhoseEntryIsNotUsable` | `IngestionRuntimeRepositoryTest`, test for test |
| `runtimeapi/api_test.go` (6) | `IngestionRuntimeApiTest` (`refuseAPrincipalThatIsNotARuntime`, `anApplicationlessAccountIsARuntime`, `unsupportedContractVersionIs426`, `refusedWithoutPermission`, `bodyLimits`, `bodyLimitsAreConfigurable`) over the five 5a routes; the jobs and secret requests of each → 5b |
| `runtimeapi/api_pg_test.go` `TestPoll_ServesCurrentAndPreviousContract`, `_LiveVersionOnly`, `TestState_Routes`, `TestReport_Route`, `TestPoll_ReachIsPlatformWide` | `IngestionRuntimeApiTest`, test for test (`TestIngestionTest_*` → 5b) |
| `runtimeapi/hardening_pg_test.go` `TestRuntime_DatabaseClock` (poll and state), `TestPoll_BuiltinKinds`, `TestReport_FailureCategory` | `IngestionRuntimeApiTest` (`TestJobs_*` and the jobs half of the clock test → 5b) |
| `runtimeapi/robustness_pg_test.go` `TestPoll_RuntimeIDInUse`, `TestRelease_Route`, `_UnknownIsNeverNotFound` | `IngestionRuntimeApiTest` (`TestIngestion_UnheldNotice` → 7) |
| `runtimeapi/config_pg_test.go` `TestConfig_PollGivesTheRuntimeTheEffectiveSource` | `IngestionRuntimeApiTest#configPollGivesTheRuntimeTheEffectiveSource` |

Go's API tests run each on a database of their own; here the class shares one, so every test
pauses what it made and removes what runtimes wrote afterwards. Go's repository tests confine every
poll to the test's client and give each test a day of its own; so do these.

New beyond Go: every lease state (none, held, released, expired, expired and released, ending now)
against every lease operation (claim, held, state read and write, report, release) for the holder and
another runtime, with the row each leaves (`everyLeaseStateAgainstEveryOperation`); concurrent
transactions for an expired lease taken by exactly one of four runtimes, a renewal that lost, a
report racing a takeover, one runtime id from two processes at once (exactly one accepted) and a new
id from two (Go's gap, §"Found in Go"); what a poll stores (Go's JSON of the kinds, `builtin_kinds`,
`url`, `first_seen_at` kept, the first report of a kind deciding its requirement, and the last
runtime's); route states and activity; a corrupt ingestion row left out of the poll and a report; a
report bound to the caller's reach; a released lease claimed, not renewed, under the return cap; another
runtime's failure older than the cooldown not counting; the excerpt over the wire; the seeded runtime role being enough and no other ingestion role
opening the API; a runtime unable to read, write, report on or release what another holds; every
bound of what a runtime may send, at and one past it (21 bounds); test answers' steps counted in code
points; windows of exactly a day; a newer runtime's extra fields ignored; the operator routes fed by a
real poll (the runtime notice, the source kinds, the settings check of an entry); the lease setting
through the composed server.

### Tests

Run on this tree while working: `make test-one T='IngestionRuntimeTest,IngestionRuntimeGoVectorsTest,IngestionRuntimeRepositoryTest,IngestionRuntimeApiTest,IngestionSwitchIntegrationTest'`
and the suites the change touches (`io.flowcatalyst.platform.ingestion.**.*Test`,
`io.flowcatalyst.platform.platformconfig.**.*Test`, `LockfileTest`, `LockfileCoverageTest`,
`RouteGroupTest`, `SchemaValidationTest`, `SpecRoutesTest`, `EnvTest`: 684 tests before the last four
were added, no failure). The slice's new classes: `IngestionRuntimeTest` 7, `IngestionRuntimeGoVectorsTest`
8 (1,542 vectors), `IngestionRuntimeRepositoryTest` 53, `IngestionRuntimeApiTest` 27;
`IngestionSwitchIntegrationTest` 4 (2 new). The eight concurrent tests (`leaseRaceExactlyOneWins`,
`concurrentPollsDoNotDeadlock`, `renewThenClaimDoesNotDeadlock`, `anExpiredLeaseIsTakenByOneOfManyAtOnce`,
`aRenewalThatLostIsRefused`, `aReportRacingATakeoverIsIgnored`, `oneRuntimeIdFromTwoProcessesAtOnce`,
`aNewRuntimeIdFromTwoProcessesAtOnceIsDecidedByTheNextPoll`, several of which loop 5 to 12 times
inside) were run 20 times in a row, each run a fresh Maven test run of the eight: 20 of 20 passed, no failure. The full reactor (`mvn -o clean test -fae`): server 7,051 tests
with no failure (one skipped by design), sdk 93, usecase 47, function-api 148, eventloop-check 16,
parity 56; function-host had one error, `FnHostProcessTest.p1_platformUnreachableAfterAFailedFirstReconcile`
("HTTP/1.1 header parser received no bytes", a transport timing test this slice does not touch), so
fcdev was skipped; rerun with `mvn -o -pl function-host,fcdev -am test` (server's tests not selected):
function-host 494 with no failure, fcdev 279 with the one known failure of untouched HEAD
(`ConnectionSyncEndToEndTest`).

**Mutants: 118** defined, each applied alone, the named classes run (`-Dsurefire.timeout=600`), the
file restored from a copy outside the repository (runner and definitions in the session's scratch
directory, not committed; the tree compared with a snapshot afterwards). None failed to compile.
**112 killed, 6 survived.** Four survivors of the first run were killed by tests added for them: R23 (a
released, unexpired lease renewed as the runtime's own instead of claimed under the return cap:
`returnCapAReleasedLeaseIsClaimedNotRenewed`), R30 (another runtime's failure older than the cooldown
counted: `placementAnOldFailureElsewhereDoesNotCount`), A21 (the report route dropping the excerpt:
`IngestionRuntimeApiTest#failureExcerptOverTheWire`), A23 (state checked against the caller's own
reach, not the runtime's: `#anApplicationlessAccountIsARuntime` now writes and reads state with an
account that holds no application list).

| Mutants | Killed by |
|---|---|
| instance guard and runtime row: liveness ignored, the guard off, the instance compared the wrong way, the row not locked, `left_at` not cleared, the instance not stored, requirements not remembered (R1–R7) | `IngestionRuntimeRepositoryTest` (`instanceGuard*`, `oneRuntimeIdFromTwoProcessesAtOnce`, `aPollStoresWhatTheRuntimeReports`, `requiredPermissionRememberedWhenNoRuntimeIsLive`) |
| return cap and fair share: never returning, always returning, the cap the share, the recent window the lease, no division by carriers (R8–R12) | `returnCap*`, `fairShare*` |
| placement and claims: avoid ignored, the rescue renewal removed, rescue beyond the share removed, the cap ignored, the surplus not released, every lease released, a live lease taken over, a renewal's `acquired_at` reset, `released` not cleared, the advisory lock removed, released leases renewed, kinds not carried listed, shared sources not listed, entries not applied, statuses or cooldown widened (R13–R26, R28–R30, R32, R33) | `placement*`, `everyLeaseStateAgainstEveryOperation`, `renewThenClaimDoesNotDeadlock` (R22), `releasedWhenNoLongerRunnable`, `kindCapabilityFiltering`, `pollListsAnIngestionOnlyWhileItsEntryIsUsable`, `returnCapAReleasedLeaseIsClaimedNotRenewed` (R23), `placementAnOldFailureElsewhereDoesNotCount` (R30), `releaseGoodbyeLeavesTheFairShare` |
| release: the instance check off, the end not kept, `released` not set, goodbye ignored, another runtime's lease released (R34–R38) | `release*`, `everyLeaseStateAgainstEveryOperation`, `IngestionRuntimeApiTest#releaseRoute` |
| state: no lease check on a read, an expired lease writing, `leaseHeld` ignoring the runtime or the expiry, a write ignoring the runtime (R39–R43) | `stateFencing`, `everyLeaseStateAgainstEveryOperation`, `IngestionRuntimeApiTest#stateRoutes`, `#aRuntimeCannotActOnWhatAnotherHolds` |
| reports: no lease rule, no reach, the excerpt kept regardless, no clamp of `at` or the window, NUL kept, windows adding, `created_at` rewritten, the route error's NUL kept, counts wrong, `window_secs` fixed, the category dropped (R44–R55) | `reportLeaseRule`, `aReportIsBoundToTheCallersReach`, `reportFailureExcerptRule`, `reportNulCategoryAndClamp`, `reportWindowIsIdempotent`, `failuresFilterAndDismiss`, `IngestionRuntimeApiTest#windowsAreAtMostADay` |
| activity and route states: the day filter, empty windows as exchanges, the order, the newest failure (R56–R59) | `routeStatesAndActivity` |
| the poll's read: the client status, the live version, `active`, a corrupt row stopping the poll, the reach dropped (IR1–IR5); `reaches` without the application axis (RE1) | `inactiveClientIsNotListed`, `sharedGoesToEveryRuntime`, `oneUnreadableIngestionDoesNotStopThePoll`, `aReportIsBoundToTheCallersReach` |
| kinds: built-ins remembered, a kind twice remembered twice, declared built-ins ignored in the fair share, settings or permissions not stored (K1–K5) | `aPollStoresWhatTheRuntimeReports`, `fairSharePerKindInAMixedFleet`, `IngestionRuntimeApiTest#theOperatorRoutesShowWhatARealPollReports` |
| pure rules: either contract bound, rounding down, no runtime as none, liveness at the edges, the clamp's skew, NUL kept, `custom` or repeats kept, `null` as empty, a window of 25 hours, a step of 501, the 426's words (P1–P14) | `IngestionRuntimeGoVectorsTest`, `IngestionRuntimeTest`, `IngestionRuntimeApiTest` |
| settings and wiring: no lease floor, the lease ignored, a non-positive window taken, the report limit fixed, the live-runtime reads on the default lease, the settings read only when mounted, the runtime API not mounted (S1–S7) | `IngestionRuntimeTest`, `IngestionSwitchIntegrationTest`, `LockfileCoverageTest` |
| routes: each of the four caller checks off, the reach not widened for the poll, no contract check, the 426's details swapped, unknown built-ins stored, the window's order unchecked, steps counted in UTF-16 units, an absent value answered 200, `leaseFor` the default, the report without its limit, a route's group wrong (twice), a missing ingestion as `STATE_NOT_FOUND`, goodbye dropped, the excerpt dropped, `polls` dropped, state on the caller's own reach (A1–A9, A11, A13, A15–A23); the answer's `split` and `version` (D1, D2); a lock path renamed (L1) | `IngestionRuntimeApiTest`, `RouteGroupTest` (A17, A18), `LockfileCoverageTest`, `LockfileTest` (L1) |

The six survivors, each equivalent:

- **R27, R31: the "not this runtime" condition removed** from the avoid decision and from the
  failing-elsewhere query. The other half of each already excludes the runtime's own rows (the avoid
  set only holds ingestions this runtime failed, so it is always among those that failed them; the
  failing-elsewhere query's `NOT IN` removes what this runtime failed). Go has both conditions; kept.
- **CE1: the poll's entries read through the pool instead of its transaction**: the same rows outside a
  concurrent entry write; only the snapshot differs. Kept for the one-snapshot reading Go's has.
- **A10, A12, A14: the handler's own checks behind the lockfile** (an unknown failure category, a
  state value over 4,000 characters, a release of more than 1,000): the request validation refuses each
  first. Go keeps the same second guards ("holds whatever the body check lets through"); kept.


### Deviations from Go

1. **huma's 422 is 400 `VALIDATION`** for what the lockfile refuses (a bound past its limit, an enum,
   a pattern, a required field), as in every slice; the request body limit is 1,000,000 bytes where
   huma's is 1 MiB (the report's own limit is the same 4 MiB).
2. **A corrupt ingestion row** behind a state call is 500 `CORRUPT_ROW` (Go: 500 `REPO`), slice 1's
   deviation. A route state whose status is not `STARTED`, `FAILING` or `FAILED` is a corrupt row when
   read (`#routeStates`); Go reads any text. Only Go's pages read route states.
3. **Request fields are matched exactly** (slice 2's deviation 9): a differently cased optional field
   of a poll, release or report (`Error` for `error`) is ignored here and read by `encoding/json`. The
   `kinds` of a poll are read as Go reads them (keys ignoring case), with the reader of the stored
   column. A required field must be exactly cased on both platforms (huma's schema check).
4. **The placement windows are read once at startup**; Go reads `FC_INGESTION_UNHEALTHY_COOLDOWN` and
   `FC_INGESTION_RECENT_WINDOW` from the environment at every poll (the same values in a running
   process). A `FC_INGESTION_LEASE_SECONDS` beyond Go's duration range (about 292 years) overflows in Go
   and not here.
5. **Guards behind the lockfile**: a route status, an integer, a time or a kinds list the lockfile has
   already refused would be a 400 (`REPORT_ROUTE_STATUS_INVALID`, `INVALID_JSON`) if it reached the
   handler; Go has no such check (it cannot reach its handler either).

### Found in Go and mirrored as it is

- **A runtime is the id it sends.** Every runtime account reaches the whole platform and the routes
  trust the `runtimeId` in the body: an account can poll, report, read and write state, and release
  leases as any runtime id. Only the instance guard tells processes apart, and only when they send an
  `instanceId`.
- **`instanceId` is optional, and a poll without one clears the stored instance**: a second process
  that sends none is never refused, and after its poll the first process's instance is no longer
  checked either.
- **A new runtime id from two processes at once**: with no row yet, the row lock decides nothing, both
  first polls are accepted, and both are answered the same polled ingestions until the next poll
  refuses one (tested: `aNewRuntimeIdFromTwoProcessesAtOnceIsDecidedByTheNextPoll`).
- **A release counts a lease the runtime held even when it had expired** (its end is kept).
- **A report about a shared ingestion is recorded from any runtime id**, also for a paused ingestion
  (only existence, reach and, for a polled source, the lease are checked).
- **A route's `version` and a failure's are `int32` in the table**: a larger number wraps (both
  platforms; the lockfile bounds it below only).
- **Registrations are not bounded**: each new runtime id is a row of `ing_runtimes`, each new kind name
  a row of `ing_kind_requirements` (100 a poll); slice 7's retention prunes runtimes unseen for a week,
  nothing prunes kind requirements.

### Decisions for the owner

1. **Runtime identity.** Keep runtimes as self-named ids under one shared kind of account (Go's
   design), or bind a runtime id to the account that first registered it, and/or require `instanceId`
   (both platforms; it would close the gaps above).
2. **The new-id race**: take a transaction lock on the runtime id (`pg_advisory_xact_lock` of the id)
   before reading its row, so two first polls are decided one at a time too (both platforms).
3. **Pruning `ing_kind_requirements`** (with slice 7's retention, both platforms), or leave it: a kind's
   last declared permission is what keeps the kind from opening up while no runtime reports it.

### Not verified

- No Go runtime (`ingestor/`) polled this port; the wire shapes are held to Go's lock and its tests,
  and the runtime's client (`PlatformApi`) was read for what it sends and expects (`RUNTIME_ID_IN_USE`,
  `STATE_NOT_FOUND`, a release's 404).
- No Go platform shared a database with this port; the advisory lock's key is Go's text, not run
  against a Go process.
- The SDKs, the console and fcdev were not regenerated or run against the routes.

## Slice 5b: jobs, events, the secret hand-out, test connection

The Java commit is `3a447350`.

The second half of slice 5, on top of 5a: what a runtime makes (dispatch jobs, or events for an
EVENT target, through the payload table), the hand-out of the secrets an ingestion binds, and test
connection (queued by an operator, taken by a poll, answered by a report). The four places 5a marked
`INGESTION-5B` are filled and the markers gone.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| `jobs.go` | `CheckRuntimeKind`, `CheckRuntime`, `ClientActive`, `JobKey`, `WithJobKeys` (`FOR SHARE`, keys in a stable order) | mirrored (`IngestionRuntimeRepository`); `JobKeysRetention` is slice 7's prune |
| `runtimeapi/jobs.go` | `createJobs`, `requireRuntimeIngestion`, `resolveTarget`, `item`, `effective`, `FC_INGESTION_JOBS_MAX_BYTES` | mirrored (`IngestionRuntimeApi#createJobs`, `RuntimeJobs`, `IngestionRecords`, `IngestionRuntimeSettings`) |
| `runtimeapi/events.go` | `createEvents`, `eventData`, `isJSONContentType`, `eventDedupID`; `event.Repository.Ingest`'s `dropDuplicates`, `IDsByDeduplicationID` | mirrored (`RuntimeJobs#createEvents`, `IngestionRecords`; `EventRepository#storedDeduplicationIds`, `#idsByDeduplicationId`) |
| payload-table hand-off §9.7 | jobs prepared as §9.5 before the transaction, events as §9.1, refusals per record | mirrored (`DispatchJobLifecycle#prepare`, `#insertPrepared` on the jobs' transaction; `EventRepository#ingest`; `PayloadRefusals#itemError`) |
| `runtimeapi/secrets.go`, `secretfetch.go`'s write and metrics, `platformconfig` `FetchBoundSecretForIngestionRuntime` | the hand-out, its telemetry, the refusal's audit row | mirrored (`RuntimeSecrets`, `PlatformConfigRules#fetchBoundSecretForIngestionRuntime` beside `#handedOut`, `IngestionRepository#recordSecretFetch`, `IngestionMetrics`) |
| `testrequest.go`, `runtime.go`'s `claimTests`, `report.go`'s `answerTest`, `runtimeapi/api.go`'s `fromTest` | test requests, claimed by the poll, answered by the report | mirrored (`IngestionTestRequest`, `IngestionRepository#queueTest`, `#findTest`; the poll and the report) |
| `api/tests.go` | `POST /api/ingestion-tests`, `GET /api/ingestion-tests/{id}` | mirrored (`IngestionTestApi`, `IngestionDtos.IngestionTestResponse`) |

### Changes

- `platform/ingestion/` (new): `IngestionRecords` (a record's refusals, the event's data, Go's
  `json.Valid`, the deduplication id), `IngestionTestRequest` (statuses, outcomes, result, queue,
  find, claim, answer), `IngestionMetrics` (`fc_ingestion_secret_fetch_total{outcome}`). `api/` (new):
  `RuntimeJobs`, `RuntimeSecrets`, `IngestionTestApi`.
- Changed: `IngestionRuntimeRepository` (refusals `RuntimeKindNotCarried`, `ClientNotActive`;
  `checkRuntimeKind`, `checkRuntime`, `clientActive`, `JobKey`, `withJobKeys`; the poll claims tests,
  `PollResult.tests`; `Report.tests` recorded); `IngestionRepository` (`recordSecretFetch`,
  `queueTest`, `findTest`); `IngestionRuntime#compareCodePoints` (Go's string order);
  `IngestionRuntimeSettings` (`jobsMaxBytes`, `FC_INGESTION_JOBS_MAX_BYTES`, `withReportMaxBytes`,
  `withJobsMaxBytes`); `IngestionRuntimeApi` (the state carries the services, the job lifecycle, the
  event repository, the connections and the audit log; the jobs and secret routes;
  `requireRuntimeIngestion`; the poll renders tests; the report reads test answers);
  `IngestionRuntimeDtos` (`RuntimeTest`, `JobResult`, `CreateJobsResponse`, `SecretValue`);
  `IngestionApi` mounts `IngestionTestApi`; `IngestionDtos.IngestionTestResponse`.
- Outside the ingestion package: `PlatformConfigRules#fetchBoundSecretForIngestionRuntime` (no audit
  row, no reveal permission; decrypts and resolves through `handedOut`, which stays private and the
  one place a plaintext leaves); `DispatchJobLifecycle#insertPrepared` (prepared jobs on the caller's
  transaction); `EventRepository#storedDeduplicationIds`, `#idsByDeduplicationId`;
  `PayloadRefusals#itemError`; `EntityType.INGESTION_TEST` (`itr`, Go's prefix); `Platform` (the
  runtime API's wiring, the jobs and events over the platform's payload service); `Server` (the
  counter on the registry).
- `openapi.lock.json`: 4 paths / 4 operations (`ingestionRuntimeCreateJobs`,
  `ingestionRuntimeGetSecret`, `testIngestionConnection`, `getIngestionTest`) and 8 schemas
  (`CreateJobsRequest`, `JobRecord`, `CreateJobsResponse`, `JobResult`, `SecretValue`,
  `TestIngestionRequest`, `IngestionTestResponse`, `IngestionDefinition`, the last named by
  `TestIngestionRequest` and new to this lock) copied from Go's lock without `x-sdk` by a script that
  checks each copied entry equals Go's, that every schema already here that they name (`ErrorModel`,
  `Target`, …) equals Go's, that no old entry changed and that the file's own format (sorted keys,
  two spaces, Go's HTML escaping) is reproduced; a patience diff is 510 insertions and nothing else.
  217 paths, 290 operations.
- No migration (`ing_job_keys` V42, `ing_test_requests` V41, `ing_secret_fetches` V44).
- No new platform event type, role or permission (the events and the catalogue counts stay: 155
  event types, 24 roles, 248 role permissions).
- Tools: `tools/ingestion-go-vectors/gen-records.sh` and `records/main.go`; resource
  `ingestion/go-records-vectors.jsonl.gz` (1,072 cases).
- Tests (new): `IngestionRecordsTest`, `IngestionTestRequestTest`, `IngestionJobKeysTest`,
  `api/IngestionRuntimeJobsApiTest`, `api/IngestionRuntimeSecretsApiTest`,
  `api/IngestionTestConnectionApiTest`, `api/RuntimeApiHarness` (their server). Changed:
  `IngestionRuntimeApiTest` (the route table gains the jobs and secret routes; its server's new state),
  `IngestionRuntimeTest` (the jobs limit's setting), `LockfileTest` (217, 290), `LockfileCoverageTest`
  (34 ingestion routes), `ServerTest` (the counter on `/metrics`).

### How the parity was checked

`gen-records.sh` takes Go's `JobRecord`, the field limits, `tooLong`, `tooLongPtr`, `item`'s switch of
refusals, `eventDedupID`, `eventData` and `isJSONContentType` word for word and records 1,072 answers
(spec §13.5); `IngestionRecordsTest` holds this port to all, byte for byte for the event's data. The
routes are held to Go by its tests, ported test for test, and every answer is checked against the
lockfile's schema.

### Go tests and their Java homes

| Go | Java |
|---|---|
| `runtimeapi/jobs_pg_test.go` `TestJobs_*` (8) | `IngestionRuntimeJobsApiTest`, test for test |
| `runtimeapi/jobs_pg_test.go` `TestSecrets_*` (5) | `IngestionRuntimeSecretsApiTest`, test for test (the prune half of `_FetchIsSecurityTelemetryNotAnAuditRow` → slice 7) |
| `runtimeapi/jobs_test.go` (2) | `IngestionRecordsTest#itemRefusesWhatDoesNotFit`; `_ItemTakesEverythingButTheRecordFromTheTarget` over HTTP in `IngestionRuntimeJobsApiTest#builtFromTheIngestionsTarget` (the job is built by the route here; every field is asserted on the stored job) |
| `runtimeapi/events_pg_test.go` (6) | `IngestionRuntimeJobsApiTest`, test for test (the fan-out through the real `FanOut`) |
| `runtimeapi/payload_pg_test.go` | `IngestionRuntimeJobsApiTest#payloadTableWrites` |
| `runtimeapi/secrets_ref_pg_test.go` | `IngestionRuntimeSecretsApiTest#referenceResolvedAndFailuresMapped` |
| `runtimeapi/hardening_pg_test.go` `TestJobs_SameKeyInOneRequestFirstRecordWins`, `_InactiveClientIsRefused`, `_LeaseCheckedWithTheJobs`, the jobs half of `TestRuntime_DatabaseClock` | `IngestionRuntimeJobsApiTest`; the secret half of `_InactiveClientIsRefused` is `IngestionRuntimeSecretsApiTest#inactiveClientRevealsNoSecret` |
| `runtimeapi/api_test.go` the jobs and secret requests of `TestRuntimeRoutes_*`, `TestRuntimeRoutes_BodyLimits`' and `_BodyLimitsAreConfigurable`'s jobs lines | `IngestionRuntimeApiTest#routes` (both refusal tests run over them), `IngestionRuntimeJobsApiTest#theJobsCallHasItsOwnBodyLimit` |
| `runtimeapi/api_pg_test.go` `TestIngestionTest_Lifecycle`, `_PermissionAndReach` | `IngestionTestConnectionApiTest`, test for test |
| `runtimeapi/config_pg_test.go` `TestConfig_SecretsCallAllowsOnlyNamesOfTheEffectiveLiveSource`, `_JobsUseTheValuesTargetUrl`, `_TestsAreQueuedWithTheEffectiveDefinition` | `IngestionRuntimeSecretsApiTest`, `IngestionRuntimeJobsApiTest`, `IngestionTestConnectionApiTest` (the entry written directly; the private-address half of `_JobsUseTheValuesTargetUrl` is slice 4's and refuses nothing here, the Java ruling) |
| `runtime_test.go` `TestTestRequest_EffectiveStatus`, `runtime_pg_test.go` `TestTestRequest_Lifecycle`, `_ExpiresWhenTakenButUnanswered` | `IngestionTestRequestTest`, test for test |
| `api/hardening_pg_test.go` `TestSourceAddressGuard`'s test half | `IngestionTestConnectionApiTest#sourceAddressGuard` |

New beyond Go: eight concurrent requests with the same twenty keys (half of them in the reverse
order) in real transactions, each key one job and one key row and every answer naming it
(`concurrentDuplicateRequestsMakeEachKeyOnce`, five rounds); concurrent event resends, each answer an
event stored under its key and a later resend storing nothing (`concurrentEventResendsEachAnswerAStoredEventOfTheKey`); a takeover poll waiting on the lease row the jobs
hold (`IngestionJobKeysTest#aTakeoverWaitsForTheJobsBeingMade`); no key outliving a create that
failed; what a refused request leaves (no row; an offloaded segment, as Go leaves it); the store down
(the inline fallback, `PAYLOAD_STORE_UNAVAILABLE` per record, no key so the retry makes it) and the
switch off; every refusal of the secret hand-out in one table (never polled, another runtime's lease,
an expired lease, paused, deleted, draft only, a name the source does not use, a name only other
ingestions bind, a value set only for another application or client, not set, a `PLAIN` value), each
audited, none answering a value; a reference outside the allow-list; the stale cache serving a value
while the store is down and refusing past `FC_SECRET_REFERENCE_MAX_STALE`; the value in no log line,
audit row, fetch row, event or error body; what a runtime account can fetch; every test request
status against every runtime action (`everyStatusAgainstEveryAction`, 10 rows); polls racing for the
same requests (`SKIP LOCKED`); the claim's bound, order and reach; a request that cannot be tried;
NUL in an answer; the counter on `/metrics`.

### Tests

Run on this tree: `make test-one T='IngestionRecordsTest,IngestionTestRequestTest,IngestionJobKeysTest,IngestionRuntimeJobsApiTest,IngestionRuntimeSecretsApiTest,IngestionTestConnectionApiTest,IngestionRuntimeApiTest,IngestionRuntimeTest'`
and the suites the change touches (`io.flowcatalyst.platform.ingestion.**.*Test`, `platformconfig`,
`shared.payloadstore`, `dispatchjob`, `event`, `ingest`, `shared.secretref`, `shared.tsid`, `LockfileTest`,
`LockfileCoverageTest`, `RouteGroupTest`, `SchemaValidationTest`, `SpecRoutesTest`, `EnvTest`,
`IngestionSwitchIntegrationTest`, `ServerTest`, `MetricsReadyTest`, `PayloadPipelineTest`,
`FunctionDispatch*Test`: 1,741 tests with no failure, run on the final tree). The slice's new classes: `IngestionRecordsTest` 5 (1,072 vectors),
`IngestionTestRequestTest` 9, `IngestionJobKeysTest` 3, `IngestionRuntimeJobsApiTest` 26,
`IngestionRuntimeSecretsApiTest` 11, `IngestionTestConnectionApiTest` 4; `IngestionRuntimeApiTest` keeps 27
over seven routes. The four concurrent tests (`concurrentDuplicateRequestsMakeEachKeyOnce`,
`concurrentEventResendsEachAnswerAStoredEventOfTheKey`, `IngestionTestRequestTest#concurrentPollsTakeEachRequestOnce`,
`IngestionJobKeysTest#aTakeoverWaitsForTheJobsBeingMade`) were run 20 times in a row, each a fresh Maven
test run: 20 of 20 passed, no failure. The full reactor was not run for this slice (the owner's word: it is run once at
the end of the port).

**Mutants: 104** defined, each applied alone by a script that replaced one string, ran the named
classes through the reactor (`mvn -o -pl server -am test -Dtest=… -Dsurefire.timeout=600`) and restored
the file from a copy outside the repository (runner and definitions in the session's scratch
directory, not committed; every mutated file compared with its copy afterwards). None failed to
compile. **103 killed, 1 survived.** Eight survivors of the first run were killed by tests added for
them: T7 (`SKIP LOCKED` removed: `IngestionTestRequestTest#aPollSkipsARequestAnotherTransactionHolds`),
R4 (the correlation id and subject checked in the other order: two vectors added), A11 (an EVENT
target's lease check removed: `#eventTargetNeedsTheLeaseAndAnActiveClient`), S18 (the counter scraped
as 0: the collector read in `#fetchIsSecurityTelemetryNotAnAuditRow`), Q7, Q8 (an unsaved test's scope
and application reach: `IngestionTestConnectionApiTest#permissionAndReach`, which had been refused
for the runtime identity first), Q11 (the notice on an answered request), Q14 (empty steps written).

| Mutants | Killed by |
|---|---|
| runtime checks and keys: the kind check, the lease check (twice), the client check (twice), `FOR SHARE`, the lease check in the transaction, the keys unsorted, `existing` never set, `ON CONFLICT` dropped, Go's string order as UTF-16 (J1–J10, J12) | `IngestionRuntimeJobsApiTest` (`kindAndLease`, `inactiveClientIsRefused`, `leaseCheckedWithTheJobs`, `concurrentDuplicateRequestsMakeEachKeyOnce`: half its requests reversed, so unsorted keys deadlock), `IngestionRuntimeSecretsApiTest`, `IngestionJobKeysTest` |
| the poll and the report: no claim, no answer (J13, J14) | `IngestionTestRequestTest`, `IngestionTestConnectionApiTest` |
| test requests: the status, expiry, kind, client and application filters, the bound, `SKIP LOCKED`, the order, a config entry handed out, the excerpt kept regardless, NUL kept, the taker, the status and the expiry of an answer, the expiry's edge, an answer expiring, the TTL, the asker not stored, the names not filled in (T1–T19) | `IngestionTestRequestTest` (`everyStatusAgainstEveryAction`, `aPollTakesTenOldestFirstWithinItsReach`, `aPollSkipsARequestAnotherTransactionHolds`, …), `IngestionTestConnectionApiTest` |
| records: Java's blank, UTF-16 lengths, an exclusive limit, the order, `+json`, case, the nesting bound, leading zeros, `text/plain`, Jackson's escaping, the dedup id, a blank type, control characters (R1–R13) | `IngestionRecordsTest` (Go's answers), `IngestionRuntimeJobsApiTest` |
| the jobs route: live, the client for a lease, the 409 of a target, the connection's signer, an entry not ready, the metadata, the connection, the event dedup lookup, the in-request repeat, `existing`, the event lease check, keys never built, test answers and tests not passed, `ing_test` for a saved one, the report's limit for jobs, an event refusal's words, a payload refusal's words, a refused event counted, the insert a no-op, the latest event answered, an existing job made too (A1–A22) | `IngestionRuntimeJobsApiTest`, `IngestionTestConnectionApiTest` |
| the secret hand-out: the name check, the stored definition's names, the fetch row, the audit row, an error audited, the 503, the value logged, the counters, `Cache-Control`, a global fallback, a reference not resolved, `PLAIN` handed out, the audit row's client, no lease check, the fetch count, the collector, the registration (S1–S19) | `IngestionRuntimeSecretsApiTest`, `ServerTest#metricsIncludeTheIngestionSecretFetchCounter` |
| test connection routes: each permission, scope and reach check, the source guard, the authoring check, a missing entry, `config: true` without a code, the notice, both forms at once, the saved one's entry, empty steps, the code untrimmed (Q1–Q15) | `IngestionTestConnectionApiTest` |
| settings: `FC_INGESTION_JOBS_MAX_BYTES` not read, the default (W1, W2) | `IngestionRuntimeTest`, `IngestionRuntimeJobsApiTest` |

The survivor, equivalent: **J11, the keys claimed in the reverse order.** Any one total order keeps two
requests from deadlocking, and the sort is stable either way, so the first record of a key still
claims it. Kept in Go's order, so that a Go and a Java platform on one database take shared keys in
the same order.

### Deviations from Go

1. **As in every slice**: huma's 422 is 400 `VALIDATION` (a record with a field it may not carry, more
   than 1,000 records, an unknown outcome); the operator routes' body limit is 1,000,000 bytes; a
   corrupt test request read by id is 500 `CORRUPT_ROW` (Go 500 `REPO`).
2. **The delivery URL is not guarded** (the Java ruling, slice 2): Go's `NewJobFromItem` refuses each
   record of a target whose URL (the definition's or the entry's) is a private or loopback address.
3. **No app key, no secret handed out**: the fetch of a `SECRET` without `FLOWCATALYST_APP_KEY` is 500
   `REVEAL` (this port's rule, `function-context.md` §1); Go's repository behaves the same way, but
   resolves a reference without a key.
4. **The event repository's ingest makes no duplicate lookup** (the payload-table port's recorded
   difference), so the ingestion's events make Go's lookup themselves before calling it
   (`storedDeduplicationIds`), with Go's effect.
5. **A JSON record nested deeper than the platform's JSON reader takes** (Jackson's depth and number
   length limits; `encoding/json` reads to 10,000 deep) is valid to the rule (`IngestionRecords`
   follows Go) but answered "the record is JSON this platform cannot read …" instead of an event:
   the legacy shape stores the data as a parsed tree. No runtime sends such a record.
6. **`Cache-Control: no-store` on every answer of the secret call**, refusals included (Go sets it on
   the value only).
7. **Metrics on the shared registry** (this port's pattern; Go: a registry of its own on the metrics
   listener). Same name and labels.
8. **A claim's requests are handed out oldest first** (sorted after the `UPDATE … RETURNING`, whose
   order Postgres does not promise; Go answers them in the order returned).
9. **A payload refusal's words** are this port's refusal message after the code (`PAYLOAD_TOO_LARGE: …`),
   as on the ingest batch routes here; Go's error text also names the job or event id.
10. **The record's subject** is stored as `""` when absent, as Go's `event.New` does; this port's other
    event writers store `null`.

### Found in Go and mirrored as it is

- **Concurrent event resends can store two events of one key**, both fanned out, and each request may
  answer its own as new. The deduplication is a lookup before an insert in its own connection, and
  `msg_events`'s unique index includes `created_at`; Go accepts the window (a runtime's retries are
  sequential). A later resend answers the earliest. (The first version of this port's
  concurrent test asserted that the answers agree, and failed on such a run.)
- **A keyed record whose payload the payload table refuses, repeated later in the same request**: the
  repeat was dropped as a duplicate before the insert, is not refused, finds no stored event of its key
  and is answered its own (never stored) event id as created. Go has the same; reachable only with the
  switch on and a key repeated within one request.
- **The lease of an EVENT target's ingestion is checked before the insert, not with it**, so a request
  that loses its lease meanwhile can repeat events the next holder makes under the same ids.
- **An offloaded payload is written to the store before the lease is checked**: a refused request
  leaves an unreferenced segment, which expires with the store.
- **A runtime that said goodbye still "carries" its kinds** for the jobs and secret calls (only its
  reported kinds are read, not its liveness).
- **`applicationCode` is in a refused fetch's audit row only when the refusal came after the
  application was read** (a lease or client refusal has none).
- **The secret names are the cautious ones** (`SecretNames`: every text setting of an extension's
  source), as Go's comment on `SecretNamesOf` says: a runtime may fetch a secret named by any text
  setting of its extension source, a schema notwithstanding.
- **A runtime is the id it sends** (slice 5a): see the decision below for what that lets it fetch.
- **`SECRET_REFERENCE_UNAVAILABLE` is counted `error` and not audited** (Go's `KindInternal`), though
  it answers 503 rather than 500.

### Decisions for the owner

1. **What a runtime account can fetch.** Any account holding `platform:ingestion:runtime:operate`
   (anchor tier, bound to no application) can read every secret a live ingestion's effective source
   binds, of every application and client, by naming a live runtime's id for a polled source (or
   any id that polled with the kind for a shared one). It cannot read a secret no live definition
   binds, a value at another application or client than the ingestion's, or one of a paused, draft-
   only or inactive-client ingestion. Each read is recorded under the account's principal. Binding a
   runtime id to the account that registered it (5a's decision 1) would confine an account to the
   secrets of the ingestions its own runtimes hold.
2. **Concurrent event resends**: close the window (a transaction-scoped advisory lock on the
   ingestion and external id around the lookup and the insert) or leave it as Go does.
3. **The event lease check**: make it in the insert's transaction as the jobs' is (both platforms), or
   leave it.

### Not verified

- No Go runtime (`ingestor/`) called these routes; the wire shapes are Go's lock and Go's tests.
- No real AWS: the references resolved through `FakeSecretStores`; the payload store was the in-memory
  and failing test stores.
- No Go platform shared a database with this port; `ing_job_keys` rows are Go's shape by the schema
  and the statements, not by a Go read.

## Slice 6: traces

The Java commit is `INGESTION_SLICE_67_COMMIT_HASH`.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| `trace.go` | the limits and defaults, kinds and levels, `ValidTraceWindowSecs`, `TracePickupGrace`, `TraceRetention`, `TraceWindow.Live`, `TraceLogRecord`, `TraceLogFilter`, `TraceCursor`, `WithholdTraceDetail` with its exchange and poll summaries | mirrored (`IngestionTrace`) |
| `shared/httptrace` | `OutboundSummary`, `urlPathOnly` | mirrored inside `IngestionTrace#withhold` (with slice 1's `GoUrl`) |
| `repository_trace.go` | the windows and the log: get, list, live list, upsert, end, insert, query, count | mirrored (`IngestionTraceRepository`, `IngestionRepository#traces`) |
| `operations/trace.go`, `operations/events.go` | `EnableTrace`, `DisableTrace`, `ReadTrace`, `TraceState`, `TraceEnabled`, `TraceDisabled` | mirrored (`EnableTrace`, `DisableTrace`, `TraceState`, `IngestionEvents`) and catalogued |
| `api/trace.go` | four routes, `parseTraceTime`, the cursor | mirrored (`IngestionTraceApi`) |
| `runtimeapi/traces.go`, `api.go`'s `traceWindows`, `dto.go`'s trace shapes | the traces call, its 1 MiB body, the acceptance rule, the clamp, the rate cap, the truncations, the ids; the poll's `traces` | mirrored (`IngestionRuntimeApi#traces`, `IngestionTraceIngest`, `IngestionRuntimeDtos.RuntimeTrace`, `IngestionTraceAck`) |

### Changes

- `platform/ingestion/` (new): `IngestionTrace`, `IngestionTraceRepository`, `IngestionTraceIngest`;
  `operations/`: `EnableTrace`, `EnableTraceCommand`, `DisableTrace`, `DisableTraceCommand`,
  `TraceState`; `api/`: `IngestionTraceApi`.
- Earlier slices' code touched: `GoJson` (`compact`, Go's `json.Compact` with HTML escaping;
  `members`, `elements`, a raw-text reader of an object's members and an array's items);
  `IngestionRepository` (`traces()`, `dsl()`); `IngestionEvents` (`TRACE_ENABLED`, `TRACE_DISABLED`,
  `TraceEnabled`, `TraceDisabled`); `IngestionApi` (`register(routes, state, traceSettings)`, the trace
  routes mounted with the others); `IngestionRuntimeApi` (`State.traceLimiter` with the old
  constructor kept, `State#wall`, the traces route with its own 1 MiB limit, the poll's `traces`);
  `IngestionRuntimeDtos` (`PollResponse.traces` typed, `RuntimeTrace`, `IngestionTraceAck`).
- `seed/PlatformEventTypes`, `PlatformEventSchemas`: `platform:ingestion:trace:enabled`, `:disabled` in
  Go's place with Go's schemas (157 event types). No new role or permission (the trace grants were
  seeded with slice 2's roles: 24 roles, 248 role permissions).
- `server/Platform`: the trace routes with `FC_INGESTION_TRACE_PICKUP_GRACE`.
- `openapi.lock.json`: 3 paths / 5 operations (`getIngestionTrace`, `enableIngestionTrace`,
  `disableIngestionTrace`, `listIngestionTraceLog`, `ingestionRuntimeTraces`) and 7 schemas
  (`IngestionTraceBatch`, `IngestionTraceRecord`, `IngestionTraceAck`, `IngestionTraceStateResponse`,
  `IngestionEnableTraceRequest`, `IngestionTraceRecordResponse`, `IngestionTraceLogResponse`) copied from
  Go's lock without `x-sdk` by a script that checks each copied entry equals Go's, that `RuntimeTrace` and
  `ErrorModel` already did, that every `$ref` resolves, that no old entry changed and that the file's
  own format is reproduced; a patience diff is 588 insertions and nothing else. 220 paths, 295 operations.
- No migration (`ing_trace_windows`, `ing_trace_log` exist since V45).
- Tools: `tools/ingestion-go-vectors/gen-traces.sh` and `traces/main.go`; resource
  `ingestion/go-trace-vectors.jsonl.gz` (1,781 cases).
- Tests (new): `IngestionTraceTest`, `api/IngestionTraceGoVectorsTest`, `api/IngestionTraceApiTest`.
  Changed: `IngestionTestKit` (`services(references, clock)`, `SettableClock`), `api/RuntimeApiHarness`
  (a clock and trace settings; `forget` clears the trace tables), `IngestionRuntimeApiTest` (the traces
  call in the route table, its body limit), `PlatformCatalogueTest`, `SeederTest`, `EmittedEventSchemaTest`
  (157; `hardStop` may be absent by Go's schema), `go-seed-expected.tsv` (2 eventtype, 2 schema rows),
  `LockfileTest` (220, 295), `LockfileCoverageTest` (39 ingestion routes).

### How the parity was checked

`gen-traces.sh` (spec §14.8) records Go's answers for 1,781 cases: every kind (and an unknown, empty
and upper-cased one) over 102 data documents, the stored data, cleaned and cut texts, the clamp, the
record-id pattern, the rate cap, the times and cursors of a trace-log read. `IngestionTraceGoVectorsTest`
holds this port to all, the withheld data byte for byte. The vectors found, and this port now matches:
`strconv.ParseInt` takes ASCII digits only (Java's takes any Unicode digit), Go's general time parser
takes an offset up to 24 hours and 60 minutes (its fast path stops at 23:59), and a poll record whose
data is `null` keeps `null`. The routes are held to Go by its tests, ported test for test, and every
answer is checked against the lockfile's schema.

### Go tests and their Java homes

| Go | Java |
|---|---|
| `trace_test.go` (5) | `IngestionTraceTest` (`retentionAndGraceSettings`, `validWindowSecs`, `liveIsComparedWhenRead`, `withholdHttp`, `withholdExchangePollError`) |
| `runtimeapi/traces_test.go` (4) | `IngestionTraceTest` (`recordAt`, `recordId`, `rateLimiterFiftyASecondPerIngestion`, `newRecordTruncations`) |
| `api/trace_pg_test.go` (4) | `api/IngestionTraceApiTest` (`permissionsAndReach`, `enableDisable`, `logFiltersCursorAndWithholding`, `deletingAnIngestionRemovesItsWindowAndRecords`) |
| `runtimeapi/traces_pg_test.go` (5) | `api/IngestionTraceApiTest` (`pollListsTheOpenWindowsOfTheListedIngestions`, `acceptanceRules`, `limitsAndIdempotence`, `runtimeOnly`, `reportPollsAndLastPollAt`) |
| `trace_pg_test.go` `TestPrune_TraceLogAndWindows` | slice 7's `api/IngestionRetentionTest#traceLogAndWindows` |

New beyond Go: every window state (never on, open, switched off, ran out) against every action (read,
switch on, a refused switch on of each kind, switch off, either without its permission, a record
shipped) with the answer, the state left, the window id, the events and the audit rows
(`everyStateAgainstEveryAction`, 32 rows, the operations' clock injected); reach both ways for every
route (the ingestion's own client and application allowed, another's refused, and a refused caller
changing nothing); what a trace line holding a bound secret's value shows to whom
(`aBoundSecretsValueInATraceLineIsHandledAsGoHandlesIt`); the acceptance rule and the rate cap over one
batch; a body's data measured as sent; one id twice in a batch; the poll's window of a paused
ingestion; the traces call's 1 MiB limit; every answer against the lockfile's schema.

### Deviations from Go

1. **As in every slice**: huma's 422 is 400 `VALIDATION` (more than 500 records, a runtime id outside
   the pattern, a negative version, an unknown `kind` filter); request fields are matched exactly (a
   record's `Data` is not its `data` here; Go's decoder folds case).
2. **The pickup grace and the trace retention are read once at startup**; Go reads them at each use.
   A retention of more than about 106,000 days overflows Go's duration; not here.
3. **The PUT's answer has microseconds** (the window is stamped to the microsecond, so it reads back
   as answered); Go's answer has the nanoseconds of its clock and the stored row microseconds.
4. **A cursor's bytes are read as UTF-8** (a malformed sequence is U+FFFD and matches nothing); Go
   passes them on and Postgres refuses the query (500).

### Found in Go and mirrored as it is

- **What the withholding does not reach**: an http record's URL path, client and failure text, and a
  poll record's message and every field of its data but `error`, are shown to every holder of
  `platform:ingestion:trace:view`. The platform stores what the runtime sends: a bound secret's value
  in a trace line is stored and shown to a holder of `:view-bodies` whole (tested).
- **A runtime may post records for any ingestion's window it knows the id of**: nothing checks the lease,
  the kind or that the window is open now; a record dated before the hard stop is accepted up to an hour
  after it (records queued through an outage).
- **The NUL replacement is textual**: inside an escaped backslash (`"\\u0000"` as sent) it leaves an
  invalid escape, the batch's one insert fails, and the call answers 500 `REPO` for every record of it.
- **One record id twice in a batch** is counted accepted twice and stored once.
- **The rate cap's buckets are never forgotten** (one per ingestion ever traced in the process).
- **Validation before permission**: an enable with a bad window or sample is 400 to a caller who could
  not have enabled anything.

### Decisions for the owner

1. **What a reader without view-bodies sees**: keep Go's rule (an http record's path, client and
   failure, and a poll record's message and other fields, are shown) or withhold those too, on both
   platforms.
2. **The textual NUL replacement**: replace only a NUL escape that is one (on both platforms), so a
   batch holding the text `\u0000` is not refused whole.
3. **Records for a window the runtime does not hold**: require the lease for a polled ingestion's
   records, as the jobs call does, or keep Go's rule.

### Not verified

- No Go runtime (`ingestor/`) shipped records to this port; the shapes are Go's lock and Go's tests.
- No Go platform read a window or record this port wrote; the rows are Go's by the schema and the
  statements.

## Slice 7: retention, the unheld count, the metrics

The Java commit is `INGESTION_SLICE_67_COMMIT_HASH`.

### What Go this mirrors

| Go | Part | State in this port |
|---|---|---|
| `retention.go` | the periods, `Prune`, `PruneWith`, `deleteChunked`, `RetentionMaxChunks`, `RunRetention` | mirrored (`IngestionRetention`, `IngestionHousekeeping`) |
| `unheld.go` | `Unheld`, `UnheldAfter`, `UnheldNotice`, the gauge, `RunUnheldGauge`, `CountUnheld` | mirrored (`IngestionUnheld`, `IngestionMetrics`, `IngestionHousekeeping`) |
| `api/tests.go` `runtimeNotices` | the unheld half of `runtimeNotice` | mirrored (`IngestionApi#runtimeNotices`) |
| `internal/server/run.go` | both loops in platform mode with `FC_INGESTION_ENABLED`, not leader-gated | mirrored (`Server.start`) |
| `jobs.go` `JobKeysRetention` | 7 days | mirrored (`IngestionRetention.JOB_KEYS_RETENTION`) |

### Changes

- `platform/ingestion/` (new): `IngestionRetention`, `IngestionUnheld`, `IngestionHousekeeping`.
- Changed: `IngestionMetrics` (`fc_ingestion_unheld`); `IngestionRepository#liveIngestions` with ids
  (Go's `ids` argument); `IngestionApi#runtimeNotices` (the unheld half, by the database's clock and
  the configured lease); `server/Server` (the loops started and stopped; the `Running` hook
  `ingestionHousekeepingStarted`).
- No migration, no lock change, no new event type, role or permission.
- Tests (new): `api/IngestionRetentionTest`, `api/IngestionUnheldTest`, `IngestionHousekeepingTest`,
  `server/IngestionEndToEndTest`. Changed: `IngestionRuntimeSecretsApiTest` (the prune half),
  `ServerTest` (the gauge on `/metrics`), `IngestionSwitchIntegrationTest` (the loops on and off).

### Go tests and their Java homes

| Go | Java |
|---|---|
| `runtime_pg_test.go` `TestPrune`, `TestPrune_BudgetIsBounded`, `TestRetentionMaxChunks` | `api/IngestionRetentionTest` (`prune`, `theBudgetIsBounded`, `maxChunks`) |
| `foreign_key_cleanup_pg_test.go` `TestPrune_RemovesRowsOfIngestionsThatNoLongerExist` | `api/IngestionRetentionTest#removesRowsOfIngestionsThatNoLongerExist` |
| `trace_pg_test.go` `TestPrune_TraceLogAndWindows` | `api/IngestionRetentionTest#traceLogAndWindows` |
| `runtimeapi/jobs_pg_test.go` the prune half of `TestSecrets_FetchIsSecurityTelemetryNotAnAuditRow` | `IngestionRuntimeSecretsApiTest#fetchIsSecurityTelemetryNotAnAuditRow` |
| `robustness_pg_test.go` `TestUnheld`, `TestUnheldGauge`, `TestCountUnheld_LogsOneLine` | `api/IngestionUnheldTest` (`unheld`, `theGaugeCountsThem`, `theCountLogsOneLine`; the last pauses every other ingestion first, as Go's runs on a database of its own) |
| `runtimeapi/robustness_pg_test.go` `TestIngestion_UnheldNotice` | `api/IngestionUnheldTest#theRuntimeNotice` |

New beyond Go: for every table a row one microsecond inside its period, one at the edge and one a
microsecond outside (`eachTableKeepsWhatIsInsideItsPeriodAndDeletesWhatIsOutside`: metrics, failures,
test requests, job keys, trace log, trace windows, leases, runtimes with their route states and secret
fetches); a sweep's log line; the trace retention setting moving the windows; never unheld for a draft,
an entry that is missing or a suspended client; the edge of the threshold; a lease that ended before
the last update; the notice's order (no carrier first) and its whole seconds; the loops running by the
injected clock and stopping; the loops started only with the switch on; the end-to-end test.

### Deviations from Go

1. **Metrics on the shared registry** (slice 5b's deviation 7).
2. **`FC_INGESTION_RETENTION_MAX_CHUNKS` and the trace retention are read once at startup**; Go reads
   them at each sweep.
3. **A sweep's `now` is cut to the microsecond** before the cutoffs are computed (pgx truncates a time
   it binds the same way, so the rows judged are Go's).
4. **The WARN line's fields are the logger's key-value pairs** (`count`, `ids`, `more`); whether `count` is a
   top-level JSON number depends on the JSON encoder the deployment configures (Go's `slog` JSON handler
   writes one).

### Found in Go and mirrored as it is

- **Retention is not leader-gated and takes no lock**: every instance sweeps; the deletes are
  bounded and idempotent, so a second sweep deletes what the first left.
- **`ing_kind_requirements` and `ing_state` are never pruned** (slice 5a's decision 3 stands).
- **A route state or secret fetch of a live runtime goes once its ingestion is gone**, even if the
  runtime is still reporting it.
- **The unheld count reads every live ingestion each minute on every instance.**

### Decisions for the owner

1. **Pruning `ing_kind_requirements`** (slice 5a's decision 3), now that the sweep exists.
2. **Leader-gating the sweep**, or leave it on every instance as Go does.

### Not verified

- The loops were run against the embedded Postgres only, for one sweep and one count; no long-running
  or multi-instance run.
- No log metric filter was run against the WARN line's encoded form.

### Tests and mutants (slices 6 and 7)

Run on this tree: `make test-one T='io.flowcatalyst.platform.ingestion.**.*Test,io.flowcatalyst.platform.platformconfig.**.*Test,LockfileTest,LockfileCoverageTest,RouteGroupTest,SchemaValidationTest,SpecRoutesTest,EnvTest,IngestionSwitchIntegrationTest,IngestionEndToEndTest,ServerTest,MetricsReadyTest,PlatformCatalogueTest,SeederTest,EmittedEventSchemaTest'`:
835 tests, no failure. The new classes: `IngestionTraceTest` 13, `IngestionTraceGoVectorsTest` 7 (1,781
vectors), `IngestionTraceApiTest` 12, `IngestionRetentionTest` 7, `IngestionUnheldTest` 4,
`IngestionHousekeepingTest` 1, `IngestionEndToEndTest` 1. The full reactor was not run (the owner's word:
it is run once at the end of the port).

**Mutants: 113** defined, each applied alone by a script that replaced one string, ran the named classes
through the reactor (`mvn -o -pl server -am test -Dtest=… -Dsurefire.timeout=600`) and restored the file
from a copy outside the repository (runner and definitions in the session's scratch directory; the
ingestion package compared with a snapshot afterwards). One (RT8) did not compile as first written and
was rerun corrected. **110 killed, 3 survived.** Six survivors of the first run were killed by tests
added for them: I20 (a record's `created_at` its `at`: a record dated before its arrival), R1 (a window
open at its hard stop: a poll at the hard stop and a microsecond before), A7 (a padded cursor read:
padded vectors added to Go's corpus), A10 (no 500 cap on a page: 501 records), RT1 (the metrics period
29 days: the edge test now writes Go's periods out instead of reading the constants), U14 (the unheld
read not confined to the ids asked for).

| Mutants | Killed by |
|---|---|
| withholding: the query kept, the http message, data or exchange data passed through, the exchange message, the poll's `error` kept, `redacted` false for a poll, an error's message, an unknown kind passed through, no case folding, floats as integers, a pointer kept through `null`, no HTML escaping, UTF-16 key order, the first of a key, no cut at `?`, the hard stop open, a window of 600, a negative grace, a retention of 0 days (W1–W20) | `IngestionTraceGoVectorsTest`, `IngestionTraceTest`, `IngestionTraceApiTest` |
| ingest: the window id, the kind, a capture of Go's white space, the slack, the clamp, the age, the rate cap, the cap's ceiling, one bucket for all, the id pattern, the version clamp, the level, cutting in UTF-16 units, characters for bytes, NUL kept in data, `null` stored, NUL kept in text, the first `data` of a record, `created_at` (I1, I3–I20) | the same |
| repository: a window open at its hard stop, no `ON CONFLICT`, the order, the cursor inclusive, `since` exclusive, every switch-off live, no switch-off write, the window id not replaced (R1–R8) | `IngestionTraceApiTest` |
| operations: either permission of switching on, the window check, the sample bound, the grace, one window id, `enabledBy`, reach of switch on and off, the switch-off event always, its permission, `live` without the time (O1–O12) | `IngestionTraceApiTest` (`permissionsAndReach`, `enableDisable`, `everyStateAgainstEveryAction`) |
| routes: either read's permission, bodies to every reader, the log's reach, no next page, no unix milliseconds, padding read, milliseconds in the cursor, `redacted` never written, no page cap, Go's offset range (A1–A11); the traces call's caller check and its body limit, `traces: []` when none, ended windows listed, the runtime's clock (RA1–RA5); the events' `hardStop` and `windowId` (E1, E2) | `IngestionTraceApiTest`, `IngestionTraceGoVectorsTest`, `IngestionRuntimeApiTest` |
| retention: each period (metrics, test requests, job keys), the column judged (failures, test requests, metrics, trace log), the windows' and runtimes' edge, a running ingestion's lease deleted, the orphan rows kept, the secret fetches' runtime clause, one chunk only, the setting, the runtime's edge for route states (RT1–RT11, RT13–RT16) | `IngestionRetentionTest`, `IngestionRuntimeSecretsApiTest` |
| unheld: the grace, the update ignored, single-owner ignored, the entry ignored, the threshold inclusive, the notice's fraction, the gauge not set, the log's cap and order, the notice not given, a line for none, the configured lease ignored, the ids ignored (U1, U2, U4–U14) | `IngestionUnheldTest`, `IngestionHousekeepingTest` |
| wiring: the gauge not collected, the loops without the switch, never (H1–H3); a trace event not catalogued (S1); the trace routes not mounted (S2) | `ServerTest`, `IngestionUnheldTest`, `IngestionSwitchIntegrationTest`, `PlatformCatalogueTest`, `SeederTest`, `LockfileCoverageTest` |

The three survivors, each equivalent:

- **I2, a record at 0 milliseconds accepted by the first check**: the age bound drops it (1970 is more than an
  hour before any arrival). Go has both checks; kept.
- **RT12, a chunked delete not stopping at a short chunk**: it runs its remaining chunks deleting nothing; the
  rows and counts are the same, only the statements more. Kept, as Go's.
- **U3, a lease that has not ended not counted as held**: its end is after now, so the time since it is
  negative and never past the threshold (unless `updated_at` is in the future). Go has the same guard; kept.

## What the port does not have

Checked after slice 7 against Go `88b1914e`:

- **Lock**: every ingestion path, operation and schema of Go's lock is in this port's, equal but for
  `x-sdk`: 30 paths, 39 operations, and the 66 schemas that are ingestion's or that they name
  (checked by script; this port's lock has no ingestion entry Go's lacks).
- **Files**: every Go file of the four packages reads "ported" in the tables above. Outside them and not
  ported: the pages (`internal/ui/pages/ingestion*`), `cmd/fcdev/ingest.go`, the SDK resources and
  conformance cases.
- **Go tests of the four packages without a Java counterpart** (314 Go tests): `api/ready_pg_test.go`
  `TestSetApplyActiveIsTriState`, not repeated because its set behaviour is slice 3's
  `IngestionSetApiTest#activeIsEnforcedOnlyWhenTheFileSaysIt` and its write-and-resume step slice 4's
  `#resumeChecksReadiness`; the polls inside two of slice 4's tests (`runtimeapi/config_pg_test.go`),
  left out there and covered by slice 5's poll tests. Outside the four packages, `application/operations`'
  `TestApplicationUpdated_DataCarriesTypes` (slice 2, deviation 4).
- **Events**: every ingestion event code Go emits (15: `ingestion:{created, updated, deleted, paused,
  resumed, version-saved, version-live, managed, failure-dismissed, config-set, config-deleted}`,
  `set:{applied, released}`, `trace:{enabled, disabled}`) is catalogued and emitted; `config-set` without
  `secretsSet` (slice 4, deviation 1). 157 event types, 24 roles, 248 role permissions.
- **Settings**: every `FC_INGESTION_*` variable Go's platform reads is read here with Go's default:
  `ENABLED` (off; fcdev on), `LEASE_SECONDS` (180, at least 120), `UNHEALTHY_COOLDOWN` (10m),
  `RECENT_WINDOW` (10m), `REPORT_MAX_BYTES` (4 MiB), `JOBS_MAX_BYTES` (10 MiB), `TRACE_PICKUP_GRACE`
  (2m), `TRACE_RETENTION_DAYS` (7), `RETENTION_MAX_CHUNKS` (500). Each is read once at startup.
- **Metrics**: both of Go's ingestion series (`fc_ingestion_secret_fetch_total{outcome}`,
  `fc_ingestion_unheld`).

## The remaining slices

| Slice | Scope | Depends on |
|---|---|---|
| 2 | **done** (above) | 1 |
| 3 | **done** (above) | 2 |
| 4 | **done** (above) | 3 |
| 5a | **done** (above) | 4 |
| 5b | **done** (above) | 5a |
| 6 | **done** (above) | 5 |
| 7 | **done** (above) | 5, 6 |

Every slice is done; what of Go's ingestion the port still does not have is §"What the port does not
have" above.
