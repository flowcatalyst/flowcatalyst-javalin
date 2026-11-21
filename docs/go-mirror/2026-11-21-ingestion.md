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
| `kinds.go` | 233 | partly, slice 1: `RuntimeKind`, `RunKind`, `BaselineBuiltInKinds`, `CarriedKinds`, `Carries`, the built-in requirement of `camel-route` (`SourceKinds`). `AnyLiveRuntimeCarries`, `LiveKinds`, `RequiredPermission`, `rememberRequirements`, `decodeCarried`/`decodeBuiltin` (read `ing_runtimes`, `ing_kind_requirements`) → slice 5 (slice 2 needs `RequiredPermission`: take it there if slice 5 is not done) |
| `config_schema.go` | 272 | partly, slice 1: `SettingField`, the setting types, `ParseSettingFields`. `CheckSettings`, `KindSchema`, `SchemaOf` → slice 4 |
| `authoring.go` | 241 | partly, slice 1: `Change`, `UsesRuntimeIdentity`, `acceptsAnyHostKey`, `SteersSecrets`, `SteersSecretsExcept` and their helpers (`SecretSteering`). `CheckAuthor`, `RequireKindPermission`, `HoldsKindPermission` (permissions, anchor tier, principal type) → slice 2 |
| `repository.go` | 412 | partly, slice 1: `FindByID`, `FindByCode`, `CountByApplication`, `List` with `ListFilter`/`ListItem`/`Page`, `Persist`, `Delete`, `FindVersion`, `FindVersionByDefinition`, `ListVersions` (`IngestionRepository`). `WithLease`/`Lease` → slice 5 |
| `reach.go` | 42 | slice 2 (`CheckReach`, `CheckApplicationReach`, `ListReach` over the auth context) |
| `resolver.go` | 269 | slice 2 (application of type INTEGRATION, client by id or identifier, pool, connection, service account of the application reaching the client, event type, job code's application, target URL guard: see the Java ruling above) |
| `file.go` | 331 | slice 3 (the definition file: YAML and its JSON form, `clients` lists, `clients: "*"`; used by sets, the export route and fcdev only) |
| `set.go` | 165 | slice 3 |
| `set_repository.go` | 162 | slice 3 |
| `config.go` | 395 | slice 4 (config entries, the effective definition, `ApplyConfig`, `Resolve`, statuses) |
| `activity.go` | 86 | slice 5 (route states and activity for the API; the API reads of it may come with slice 2's get if needed) |
| `runtime.go` | 520 | slice 5 (contract versions, poll, fair share, leases, the instance guard, health-aware placement) |
| `lease.go` | 72 | slice 5 |
| `jobs.go` | 152 | slice 5 (`ing_job_keys`, idempotency) |
| `release.go` | 82 | slice 5 |
| `report.go` | 273 | slice 5 |
| `failures.go` | 214 | slice 5 (categories `payload`/`rejected`, pinned against `chk_ing_failures_category`; the failures list and dismiss of the API need it, so slice 2 may take the read half) |
| `secretfetch.go` | 131 | slice 5 (`ing_secret_fetches`) |
| `testrequest.go` | 196 | slice 5 (pull-based test connection) |
| `unheld.go` | 168 | slice 7 (the unheld count, its gauge and WARN line) |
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
| `hardening_test.go` | partly, slice 1: `TestCheckSourceHost`, `TestValidate_SourceAddresses` (`SourceAddressGuardTest`), `TestSteersSecrets_ExtensionSettings`, `TestSteersSecretsExcept_ExtensionSettings`, `TestUsesRuntimeIdentity`, the validation half of `TestSftpHostKey` (`SecretSteeringTest`), `TestCarriedKinds` (`SourceKindsTest`). `TestCheckAuthor`, `TestCheckAuthor_SuppliedSecrets`, `TestRequireKindPermission_*`, the authoring half of `TestSftpHostKey` → slice 2; `TestStripNUL` → slice 5 |
| `runtime_test.go` | partly, slice 1: `TestCarries`, `TestRunKind` (`SourceKindsTest`). `TestSupportedContract`, `TestTestRequest_EffectiveStatus` → slice 5 |
| `repository_pg_test.go` | partly, slice 1: every `TestRepository_*` (`IngestionRepositoryTest`). Every `TestResolver_*` → slice 2 |
| `foreign_key_cleanup_pg_test.go` | partly, slice 1: `TestRepository_DeleteRemovesTheRuntimeRows` (in `IngestionRepositoryTest.deleteTakesTheVersionsStateAndRuntimeRowsWithIt`). `TestPrune_RemovesRowsOfIngestionsThatNoLongerExist` → slice 7 |
| `application_type_pg_test.go` | slice 2 (an integration that owns ingestions cannot stop being one: `UpdateApplication` must read `IngestionRepository.countByApplication`, which exists now) |
| `reach_test.go` | slice 2 |
| `config_schema_test.go` | partly, slice 1: `TestParseSettingFieldsOfWhatARuntimeReports` (in `SecretSlotsTest`). The `TestCheckSettings*` tests → slice 4 |
| `file_test.go`, `set_test.go` | slice 3 |
| `config_pg_test.go` | slice 4 |
| `runtime_pg_test.go`, `fairshare_pg_test.go`, `fairshare_test.go`, `hardening_pg_test.go`, `robustness_pg_test.go` | slice 5 |
| `trace_test.go`, `trace_pg_test.go` | slice 6 |

### package `operations`

| File | Lines | Slice |
|---|---|---|
| `events.go` | 371 | 2 (the events of every operation; each later slice adds its own) |
| `load.go` | 150 | 2 |
| `create.go`, `update.go`, `save.go`, `version.go`, `delete.go`, `pause.go` | 92, 110, 129, 138, 40, 121 | 2 (drafts and promote, dedup by digest: `findVersionByDefinition` is ready) |
| `dismiss.go` | 77 | 2 if the failures read comes with it, else 5 |
| `set_apply.go`, `set_release.go` | 479, 77 | 3 |
| `config.go` | 521 | 4 |
| `trace.go` | 178 | 6 |

### package `api`

| File | Lines | Slice |
|---|---|---|
| `api.go`, `dto.go` | 641, 441 | 2 (the definition, versions, history, failures, source kinds routes; `dto.go`'s set and config shapes go with 3 and 4) |
| `tests.go` | 220 | 5 (test connection needs the runtime's pull) |
| `sets.go` | 264 | 3 |
| `config.go`, `secrets.go` | 211, 95 | 4 |
| `trace.go` | 231 | 6 |
| tests: `api_pg_test.go`, `hardening_pg_test.go`, `client_ref_test.go` | | 2 |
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

The Java commit is `INGESTION_SLICE_1_COMMIT_HASH`.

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

## The remaining slices

| Slice | Scope | Depends on |
|---|---|---|
| 2 | `resolver.go`, `reach.go`, the rest of `authoring.go` (`CheckAuthor`, `RequireKindPermission`), `RequiredPermission` of `kinds.go` (reads `ing_kind_requirements`), the permissions and seeded roles of design §4 (with V45's grants then live), `operations` create/update/save/version/delete/pause/load/events, `api.go`/`dto.go` definition routes and the OpenAPI lock, `FC_INGESTION_ENABLED`, `UpdateApplication`'s guard (`countByApplication`) | 1 |
| 3 | `file.go` (YAML: `jackson-dataformat-yaml` is already a dependency; go-yaml v3's 1.2 scalars and node styles must be matched), `set.go`, `set_repository.go`, `set_apply.go`, `set_release.go`, `api/sets.go`, the definition export route | 2 |
| 4 | `config.go`, the rest of `config_schema.go` (`CheckSettings`: runtime-reported patterns are RE2), `secrets.go`'s `SecretNamesOf`, `operations/config.go`, `api/config.go`, `api/secrets.go`, the reserved `ingest` section in platform config, resume readiness | 2 (5 for `SchemaOf`'s live kinds, or take `LiveKinds` here) |
| 5 | `runtime.go`, `lease.go`, `jobs.go`, `release.go`, `report.go`, `failures.go`, `secretfetch.go`, `testrequest.go`, `activity.go`, the rest of `kinds.go`, `runtimeapi/*` but traces, `api/tests.go`, `operations/dismiss.go` | 2, 4 (the effective definition), the payload table (done) and `shared.secretref` (done) |
| 6 | `trace.go`, `repository_trace.go`, `operations/trace.go`, `api/trace.go`, `runtimeapi/traces.go` | 5 |
| 7 | `retention.go`, `unheld.go`, the metrics registry, the prune of `foreign_key_cleanup_pg_test.go` | 5, 6 |
