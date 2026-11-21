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
files and sets; **4** config entries and the secrets an ingestion binds; **5** the runtime API;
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
| `secrets.go` | 69 | partly, slice 1: `SecretNames`, `SecretsSection`. `SecretNamesOf` (needs a live runtime's schema) → slice 4 |
| `kinds.go` | 233 | partly, slice 1: `RuntimeKind`, `RunKind`, `BaselineBuiltInKinds`, `CarriedKinds`, `Carries`, the built-in requirement of `camel-route` (`SourceKinds`). **Slice 2:** `AnyLiveRuntimeCarries`, `LiveKinds`, `RequiredPermission`, `decodeCarried`/`decodeBuiltin` (`IngestionRuntimeKinds`, read side, the default lease). `rememberRequirements` (the write) and `FC_INGESTION_LEASE_SECONDS` → slice 5 |
| `config_schema.go` | 272 | partly, slice 1: `SettingField`, the setting types, `ParseSettingFields`. `CheckSettings`, `KindSchema`, `SchemaOf` → slice 4 |
| `authoring.go` | 241 | **ported**: slice 1 the facts (`SecretSteering`); **slice 2** `CheckAuthor`, `RequireKindPermission`, `HoldsKindPermission` (`IngestionAuthoring`) |
| `repository.go` | 412 | partly, slice 1: `FindByID`, `FindByCode`, `CountByApplication`, `List` with `ListFilter`/`ListItem`/`Page`, `Persist`, `Delete`, `FindVersion`, `FindVersionByDefinition`, `ListVersions` (`IngestionRepository`). `WithLease`/`Lease` → slice 5 |
| `reach.go` | 42 | **ported, slice 2** (`IngestionReach`) |
| `resolver.go` | 269 | **ported, slice 2** (`IngestionResolver`), without the target URL guard (Java ruling; slice 2 "Decisions for the owner") |
| `file.go` | 331 | slice 3 (the definition file: YAML and its JSON form, `clients` lists, `clients: "*"`; used by sets, the export route and fcdev only) |
| `set.go` | 165 | slice 3 |
| `set_repository.go` | 162 | slice 3 |
| `config.go` | 395 | partly, slice 2: `ConfigStatus`, `Resolved` with `Runnable`, `Redacted`, `Warnings` (`Resolved`), and `Resolve`'s answer for an entry that is not there (`ConfigEntries`, which reads no entry). The entries, `ApplyConfig`, the effective definition, `ResolveOf`'s read, `MissingSecrets`, `NamingConfig`, `ConfigNamed`, `resolveListed` → slice 4 |
| `activity.go` | 86 | slice 5 (route states and activity; no route of slice 2 reads it: Go's pages do) |
| `runtime.go` | 520 | slice 5 (contract versions, poll, fair share, leases, the instance guard, health-aware placement) |
| `lease.go` | 72 | slice 5 |
| `jobs.go` | 152 | slice 5 (`ing_job_keys`, idempotency) |
| `release.go` | 82 | slice 5 |
| `report.go` | 273 | slice 5 |
| `failures.go` | 214 | partly, slice 2: `Failure`, the categories, `ListFailuresFiltered`, `FindFailure`, `NoticesOf`, the dismissal's `FailureStore` (`IngestionFailure`, `IngestionFailureRepository`). `StripNUL` and the runtime's writes → slice 5 |
| `secretfetch.go` | 131 | slice 5 (`ing_secret_fetches`) |
| `testrequest.go` | 196 | slice 5 (pull-based test connection) |
| `unheld.go` | 168 | slice 7 (the unheld count, its gauge and WARN line; also the second half of an answer's `runtimeNotice`, which slice 2 leaves unset) |
| `retention.go` | 195 | slice 7 |
| `trace.go` | 243 | slice 6 |
| `repository_trace.go` | 250 | slice 6 |

Tests of package `ingestion`:

| File | Status |
|---|---|
| `entity_test.go` | **ported, slice 1** (`IngestionTest`) |
| `validate_test.go` | **ported, slice 1** (`DefinitionValidationTest`, `IngestionFixtures.SOURCE_CASES` case for case) |
| `wire_test.go` | **ported, slice 1** (`DefinitionCodecTest`) |
| `secretslots_test.go`, `secrets_test.go` | **ported, slice 1** (`SecretSlotsTest`) |
| `event_target_test.go` | partly, slice 1: every validation test (`DefinitionValidationTest`). `TestFileRoundTripOfTheNewFields`, `TestFileRefusesAnUnknownTargetField` → slice 3; `TestEventTargetIgnoresTheEntrysTargetURL` → slice 4 |
| `config_test.go` | partly, slice 1: the reference tests (`TestReference*` but the file-form ones, `TestDeliveryUrlMayBeLeftOutOnlyByAReference`). `TestReferenceInTheFlatFileForm`, `TestReferenceInTheFileFormForBuiltInKindsAndOwnCode`, `TestFlatFileRefusesSettingsBesideConfig` → slice 3; the effective-definition tests (`TestInlineDefinitionIsItsOwnEffectiveDefinition` onward) → slice 4 |
| `hardening_test.go` | partly, slice 1: `TestCheckSourceHost`, `TestValidate_SourceAddresses` (`SourceAddressGuardTest`), `TestSteersSecrets_ExtensionSettings`, `TestSteersSecretsExcept_ExtensionSettings`, `TestUsesRuntimeIdentity`, the validation half of `TestSftpHostKey` (`SecretSteeringTest`), `TestCarriedKinds` (`SourceKindsTest`). **Slice 2:** `TestCheckAuthor`, `TestCheckAuthor_SuppliedSecrets`, `TestRequireKindPermission_*`, the authoring half of `TestSftpHostKey` (`IngestionAuthoringTest`). `TestStripNUL` → slice 5 |
| `runtime_test.go` | partly, slice 1: `TestCarries`, `TestRunKind` (`SourceKindsTest`). `TestSupportedContract`, `TestTestRequest_EffectiveStatus` → slice 5 |
| `repository_pg_test.go` | **ported**: slice 1 every `TestRepository_*` (`IngestionRepositoryTest`); slice 2 every `TestResolver_*` (`IngestionResolverTest`) |
| `foreign_key_cleanup_pg_test.go` | partly, slice 1: `TestRepository_DeleteRemovesTheRuntimeRows` (in `IngestionRepositoryTest.deleteTakesTheVersionsStateAndRuntimeRowsWithIt`). `TestPrune_RemovesRowsOfIngestionsThatNoLongerExist` → slice 7 |
| `application_type_pg_test.go` | **ported, slice 2** (`ApplicationTypeGuardTest`; with Go `d061e387`'s type on update, which Java did not have) |
| `reach_test.go` | **ported, slice 2** (`IngestionReachTest`) |
| `config_schema_test.go` | partly, slice 1: `TestParseSettingFieldsOfWhatARuntimeReports` (in `SecretSlotsTest`). The `TestCheckSettings*` tests → slice 4 |
| `file_test.go`, `set_test.go` | slice 3 |
| `config_pg_test.go` | slice 4 |
| `runtime_pg_test.go`, `fairshare_pg_test.go`, `fairshare_test.go`, `hardening_pg_test.go`, `robustness_pg_test.go` | slice 5 |
| `trace_test.go`, `trace_pg_test.go` | slice 6 |

### package `operations`

| File | Lines | Slice |
|---|---|---|
| `events.go` | 371 | **partly, slice 2**: the eight events of its operations (`IngestionEvents`); `IngestionManaged`, the set events → 3; `IngestionConfigSet`/`Deleted` → 4; the trace events → 6 |
| `load.go` | 150 | **ported, slice 2** (`operations/Access`) |
| `create.go`, `update.go`, `save.go`, `version.go`, `delete.go`, `pause.go` | 92, 110, 129, 138, 40, 121 | **ported, slice 2**; `pause.go`'s `requireReady` checks the entry, its secret check → 4 |
| `dismiss.go` | 77 | **ported, slice 2** |
| `set_apply.go`, `set_release.go` | 479, 77 | 3 |
| `config.go` | 521 | 4 |
| `trace.go` | 178 | 6 |

### package `api`

| File | Lines | Slice |
|---|---|---|
| `api.go`, `dto.go` | 641, 441 | **partly, slice 2**: every route but `getIngestionDefinition` (YAML → 3); `dto.go` but the set (3) and test (5) shapes |
| `tests.go` | 220 | 5 (test connection needs the runtime's pull) |
| `sets.go` | 264 | 3 |
| `config.go`, `secrets.go` | 211, 95 | 4 |
| `trace.go` | 231 | 6 |
| tests: `api_pg_test.go`, `hardening_pg_test.go`, `client_ref_test.go` | | **ported, slice 2** (`IngestionApiTest`) but the definition file's checks (3) and `TestSourceAddressGuard`'s test-connection half (5) |
| tests: `sets_pg_test.go` | | 3 |
| tests: `config_pg_test.go`, `config_secrets_pg_test.go`, `ready_pg_test.go` | | 4 |
| tests: `trace_pg_test.go` | | 6 |

### package `runtimeapi`

| File | Lines | Slice |
|---|---|---|
| `api.go`, `dto.go`, `jobs.go`, `events.go`, `secrets.go` | 522, 234, 266, 155, 192 | 5 (`secrets.go` is also where the secret reference resolver meets the runtime: `shared.secretref` is ready) |
| `traces.go` | 254 | 6 |
| tests: `api_pg_test.go`, `api_test.go`, `jobs_pg_test.go`, `jobs_test.go`, `events_pg_test.go`, `hardening_pg_test.go`, `robustness_pg_test.go`, `payload_pg_test.go`, `secrets_ref_pg_test.go`, `config_pg_test.go` | | 5 (`config_pg_test.go` after slice 4) |
| tests: `traces_pg_test.go`, `traces_test.go` | | 6 |

Outside the four packages and not in any slice above: the pages (`internal/ui/pages/ingestion*`,
waiting on the UI decision), `cmd/fcdev/ingest.go`, the SDK resources and conformance cases, and the
server wiring (`FC_INGESTION_*` settings, the route mounting) which each slice adds as it needs it.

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

The Java commit is `INGESTION_SLICE_2_COMMIT_HASH`.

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

## The remaining slices

| Slice | Scope | Depends on |
|---|---|---|
| 2 | **done** (above) | 1 |
| 3 | `file.go` (YAML: `jackson-dataformat-yaml` is already a dependency; go-yaml v3's 1.2 scalars and node styles must be matched), `set.go`, `set_repository.go`, `set_apply.go`, `set_release.go`, `api/sets.go`, the definition export route (`getIngestionDefinition`, with Go's `TestPermissionMatrix`/`TestClientTierReach` lines for it), the events `managed`, `set:applied`, `set:released` (catalogue them) | 2 |
| 4 | `config.go` (replace `ConfigEntries` with the real read; `Resolved` exists), the rest of `config_schema.go` (`CheckSettings`: runtime-reported patterns are RE2), `secrets.go`'s `SecretNamesOf`, `operations/config.go`, `api/config.go`, `api/secrets.go`, the reserved `ingest` section in platform config, resume's secret check (`ResumeIngestion.requireReady`), the redaction of `config` for viewers (now observable), the events `config-set` (mind `secretsSet` vs Go's schema) and `config-deleted` | 2 (`LiveKinds` is done) |
| 5 | `runtime.go`, `lease.go`, `jobs.go`, `release.go`, `report.go`, the writes of `failures.go` (`StripNUL`; `IngestionFailure`/`Category` exist), `secretfetch.go`, `testrequest.go`, `activity.go`, `kinds.go`'s `rememberRequirements`, `FC_INGESTION_LEASE_SECONDS` (pass it to `IngestionRuntimeKinds`), `runtimeapi/*` but traces, `api/tests.go` (and `TestSourceAddressGuard`'s test half) | 2, 4 (the effective definition), the payload table (done) and `shared.secretref` (done) |
| 6 | `trace.go`, `repository_trace.go`, `operations/trace.go`, `api/trace.go`, `runtimeapi/traces.go` | 5 |
| 7 | `retention.go`, `unheld.go` (and the second `runtimeNotice` in `IngestionApi.runtimeNotices`), the metrics registry, the prune of `foreign_key_cleanup_pg_test.go` | 5, 6 |
