> Mirroring is paused (2026-10-16); this port was the owner's exception. What Java is still missing
> from Go is in `PENDING.md` in this directory.

# Java mirror of Go's platform-config secrets and config gates (2026-11-21)

Source: Go branch `feat/payload-table` of `../flowcatalyst-go` (read at `88b1914e`): the
hand-off `docs/java-handoff-2026-10-23-platform-config-secrets.md`, the published
`docs/published/70-platform-configuration.md`, the lock's `revealPlatformConfigSecret` and
`SecretResponse`, and the code and tests of `internal/platform/platformconfig/` and
`internal/platform/shared/auth` (`RequireConfigView` / `RequireConfigUpdate`) as they stand,
through the commits below. The first of two security prerequisites for a later port of the
ingestion runtime, which stores its secrets as platform-config `SECRET` values. Specification in
this repository: `docs/spec/platformconfig.md` (rewritten), `docs/spec/config-permissions.md`
§A.2 (its masking sentence superseded), `docs/spec/encryption.md` §2a (new).

## What Go change this mirrors

| Go commit | Part | State in this port |
|---|---|---|
| `4d4c6c8c` | `SECRET` encrypted at rest under the app key with the `encrypted:` marker; legacy rows converted at start-up; fail closed without a key | mirrored, in the bound form of `ebdf116c` |
| `4d4c6c8c` | `***` in list, get and PUT for every caller | mirrored (supersedes `config-permissions.md` §A.2's sentence) |
| `4d4c6c8c` | `GET /api/config/{app}/{section}/{property}/secret`, `SecretResponse`, `no-store`, the audit row, refused when it cannot be written | mirrored |
| `446306f1` | a client named by id or identifier, stored as the id; unknown 404; resolved after the permission check | mirrored |
| `991a50c8` | reveal always a permission; `platform:admin:config:reveal` (anchor), `platform:application-service:config:reveal` (confined); the role `platform:config-secrets-admin` | mirrored |
| `44824486` | list, get, set, delete need config view / update (admin, or application-service for an application-bound account); gate before any client lookup | mirrored with Java's `manage` for `update` (deviation 1) |
| `ebdf116c` | client confinement (`ReachFor`): service accounts to their linked clients, below anchor tier to own clients and never the global value | mirrored (Java has no grants: the below-anchor rule applies to holders of the admin permission) |
| `ebdf116c` | delete an audited use case with `property-deleted` (catalogued) | mirrored |
| `ebdf116c` | `***` and an empty value refused as a secret's value | mirrored |
| `ebdf116c` | a set refused for an application code that names no application | mirrored |
| `ebdf116c` | ciphertext bound to its row (v2 envelope with AAD), rebound at start-up and on read repair by compare-and-set | mirrored |
| `ebdf116c` | `X-On-Behalf-Of` on set, delete and reveal, from a service account only, in the audit row | mirrored |
| `ebdf116c` | application delete cascades its config and grants; migration 091 removes earlier orphans; `application:deleted` carries two counts | not mirrored here (below); **mirrored since, on the owner's ruling of 2026-11-22**: `2026-11-22-owner-rulings.md`, item A (V48 = Go 091) |
| `cf92869f` | list rows carry `clientIdentifier` | mirrored |
| later (`98ade61c`, `56c43d68`, `8c7923cb`, `9bda81fd`, `ee627019`, `a2e9f1d0`, `1adbb31c`) | secret references, the reserved `ingest` section, the ingestion runtime's fetch, the reveal's same-origin rule | **not mirrored** (out of scope; below) |

## Changes

The Java commit is `f4df0c30`.

- `shared/encryption/Encryption.java`: `encryptBound`, `decryptBound` (the v2 envelope, Go
  `EncryptBound` / `DecryptBound`), `seal` and `openWith` take an AAD; `BoundDecryption.java`
  (new, `Bound | Unbound | Failed`, masked `toString`).
- `platformconfig/PlatformConfigRepository.java`: an `Optional<Encryption>`; `persist` seals a
  `SECRET` bound to its row and refuses one without a key (`NoEncryptionKeyException`);
  `secretAad` (Go's, byte for byte); `readSecret` / `reveal` (read repair) answering the sealed
  `SecretRead` (`Plaintext | NoKey | Unreadable`, masked `toString`); `encryptLegacySecrets`;
  the compare-and-set `rebind`; `applicationIdByCode`, `serviceAccountClients`,
  `applicationEnabledClients`. The plain-only constructor stays for branding and the public API.
- `platformconfig/PlatformConfigRules.java` (new, Go `Service`): the view/manage gate, the
  application confinement, `requireApplication`, `resolveClientId`, `clientIdentifiers`,
  `Reach` / `reachFor`, the client checks, `list`, `get`, the reveal rule and `reveal` (the
  audit row, refuse when it cannot be written), `onBehalfOf`.
- `platformconfig/PlatformConfig.java`: `ENCRYPTED_PREFIX`; `toString` masks a `SECRET`.
- `platformconfig/operations/SetProperty.java`: built on the rules; authorize phase
  `authorizeSet`; `validSecretValue` (`SECRET_VALUE_MASKED`, `SECRET_VALUE_REQUIRED`, named type
  in validate, kept type in execute); `Application_NOT_FOUND`; `ENCRYPTION_NOT_CONFIGURED`.
  `SetPropertyCommand.java`: canonical `clientId`, `onBehalfOf`, a 7-argument constructor kept,
  `toString` masks the value unless `PLAIN`.
- `platformconfig/operations/DeleteProperty.java`, `DeletePropertyCommand.java` (new);
  `PlatformConfigEvents.java`: `PROPERTY_DELETED`, `PropertyDeleted`.
- `platformconfig/api/PlatformConfigApi.java`: `State(rules, uow)`; the reveal route (`API_READ`);
  set and delete authorise the application before resolving the client; `ConfigResponse` masks
  every `SECRET` and carries `clientIdentifier`; `SecretResponse` (masked `toString`);
  `SetPropertyRequest#toString` masks; `X-On-Behalf-Of`.
- `server/Platform.java`: the repository with the app key; `encryptLegacySecrets` at start-up
  over `pools.api()`; the rules with the audit log.
- `shared/auth/Permission.java`: `CONFIG_REVEAL`, `APP_SVC_CONFIG_VIEW`, `APP_SVC_CONFIG_MANAGE`,
  `APP_SVC_CONFIG_REVEAL`. `seed/Permissions.java`: `ADMIN_CONFIG_REVEAL`; the three
  application-service config codes in `APPLICATION_SERVICE` (after `process:sync`, Go's place).
  `seed/PlatformRoles.java`: `platform:config-secrets-admin` appended (view, manage, reveal).
- `seed/PlatformEventTypes.java`, `PlatformEventSchemas.java`: `property-deleted` and its schema
  (Go's: `optStr("clientId")`).
- `db/migration/V40__application_service_config_permissions.sql` (new, Java-first) and
  `db/migration.index`.
- `openapi.lock.json`: below.
- Tests: below. Docs: `docs/spec/platformconfig.md`, `config-permissions.md`, `encryption.md`,
  `PENDING.md`, `docs/STATUS.md`, this ledger.

### The gates, before and after

| Route | Before | After |
|---|---|---|
| `GET /api/platform-config/{app}`, `GET /api/config/…` | `platform:admin:config:view` | the same, or `platform:application-service:config:view` for an application-bound account; an application-scoped anchor confined to its applications; below anchor tier own clients' rows only |
| `PUT`, `DELETE /api/config/…` | `platform:admin:config:manage` | the same, or `platform:application-service:config:manage` (bound); the client reach; below anchor tier never the global value |
| `GET /api/config/…/secret` | (no route) | `platform:admin:config:reveal` at anchor tier, or `platform:application-service:config:reveal` (bound, linked clients, below anchor tier client values only) |
| a `SECRET` in an answer | unmasked for `manage` | `***` for everyone |

### OpenAPI lock

Copied from Go's lock, without `x-sdk` (this lock has none, PENDING F): the path
`/api/config/{app}/{section}/{property}/secret` (`get` `revealPlatformConfigSecret`, its
`clientId` and `X-On-Behalf-Of` parameters, the 200 `SecretResponse` with the `Cache-Control`
header); the schema `SecretResponse`; `ConfigResponse` with `clientIdentifier`; the get, put and
delete parameters (the `clientId` description, `X-On-Behalf-Of` on put and delete). After the
edit, those three paths and the four schemas equal Go's with `x-sdk` removed (checked by a
script). `LockfileTest`: 190 paths, 256 operations. The SDK copies (`make sdk-spec`) and the
generated SPA/SDK types were not regenerated (no SDK or SPA work in this slice).

## How the stored form was checked against Go's

1. Go's `internal/platform/shared/encryption/encryption.go` copied verbatim into a scratch module
   (with Go's own `bound_test.go`, which passes there), plus `repository.go`'s `secretAAD`.
2. With the golden key of `encryption.md` §2, Go's `EncryptBound` minted a global and a
   client-scoped `SECRET` and Go's `Encrypt` an unbound one; `EncryptionTest` pins all three
   (`GO_BOUND_GLOBAL`, `GO_BOUND_CLIENT`, `GO_UNBOUND`) and opens them only with their own AAD.
   `PlatformConfigSecretStorageTest#aSecretGoStoredReadsBackAndJavaStoresTheSameShape` puts Go's
   global value in a row and reads it through the repository.
3. A fixed-nonce seal (Go `EncryptBound`'s body with the nonce given) equals Java's `seal(…, 0x02,
   aad)` byte for byte (`GO_BOUND_FIXED`).
4. The other direction: Java's `encryptBound` (the source compiled alone) sealed
   `java-bound-secret` under the golden key with the AAD of `orders/sftp/password/clt_0HZXEQ5Y8JY5Z`,
   stored form `encrypted:Auvn3RYXjxGaWvqAh30RL1cPbpfu/OTLcxXasyFl811dP1Oy0V1rxvsYeYd1kw==`; the
   Go copy's `DecryptBound` opened it with that AAD (`bound=true`) and refused it with the global
   value's AAD. See "Not verified" for what this does not prove.

## Migrations, and what an operator does

- **V40** (Java-first; Go has no migration and reaches the same state through its role sync):
  grants `platform:application-service:config:{view,manage,reveal}` to the built-in
  `platform:application-service` role, once. Data only. The new role
  `platform:config-secrets-admin` is created by the seeder at the next start (it creates a
  built-in role that does not exist yet).
- **Start-up conversion**: the first start of this build with `FLOWCATALYST_APP_KEY` set rewrites
  every `SECRET` row stored as plaintext or sealed without its binding (logged at INFO with the
  count). Take a backup first if you want the plaintext rows recoverable without the key. A
  `SECRET` no configured key opens is left alone and counted at WARN; after a key rotation set
  `FLOWCATALYST_APP_KEY_PREVIOUS`.
- **Without `FLOWCATALYST_APP_KEY`** the platform starts and logs (ERROR) how many `SECRET` rows it
  cannot read; every `SECRET` write answers 400 `ENCRYPTION_NOT_CONFIGURED`, every reveal 500.
- **Tokens must be minted again** for the new permissions: an application's service account
  needs a new token to use the application-service config permissions (it was refused before,
  so nothing breaks), and a person given `platform:config-secrets-admin` must sign in again.
- **Behaviour changes for existing callers**: a `SECRET`'s value is now `***` in every list, get
  and PUT answer, including for `platform:admin` (who could read it before) — a caller that read
  secrets that way must switch to the reveal and hold a reveal permission; `platform:admin`
  cannot reveal (grant `platform:config-secrets-admin` deliberately). A set for an application
  code that names no application is now 404 (the platform's own code `platform` is seeded). A
  `clientId` that names no client is now 404 (it was stored verbatim). Below anchor tier a
  holder of `platform:admin:config:manage` can no longer set or delete the application-wide
  value, nor another client's. An application-scoped anchor principal (bound to some
  applications) is confined to them.

## Tests (mutation-checked)

Go tests ported, by Go name:

| Go test | Java home |
|---|---|
| `shared/auth/config_gate_test.go` `TestRequireConfigGate` | `PlatformConfigRulesTest#theViewAndManageGate` (Java: below anchor tier the admin permission is the gate) |
| `service_test.go` `TestConfineApp` | `#anApplicationScopedAnchorIsConfinedToItsApplications` |
| `TestAuthorizeReveal`, `TestAuthorizeReveal_ServiceAccountLinkedClients` | `#theRevealRule` |
| `TestAuthorizeReveal_ClientResolution` | `#theRevealResolvesTheClientOnlyForAnAuthorisedCaller` |
| `TestResolveClientID` | `#aClientReferenceResolvesToTheClientId` |
| `TestReachFor` | `#theClientReach` |
| `TestOnBehalfOf` | `#onBehalfOfIsHonouredOnlyFromAServiceAccount` |
| `confinement_pg_test.go` (enabled clients, explicit clients, anchor unchanged, below anchor) | `PlatformConfigConfinementTest` (four tests of those names) |
| `TestConfinement_NoClientExistenceOracle`, `api/api_pg_test.go` `TestSetProperty_NoClientExistenceOracle` | `PlatformConfigApiTest#aCallerWithoutWriteAccessLearnsNothingAboutWhichClientsExist`, `PlatformConfigRulesTest#theRevealResolvesTheClientOnlyForAnAuthorisedCaller` |
| `TestDelete_IsAuditedWithAnEvent` | `PlatformConfigOperationsTest#deleteIsAnAuditedUseCaseWithAnEvent` |
| `TestReveal_RecordsOnBehalfOf` | `PlatformConfigConfinementTest#aRevealIsAuditedAndRefusedWithoutAnAuditLog`, `PlatformConfigApiTest#aServiceAccountsRevealRecordsWhoItActsFor` |
| `TestSetProperty_RefusesTheMaskAsASecret` | `PlatformConfigOperationsTest#theMaskAndAnEmptyValueAreRefusedAsASecret` |
| `TestSetProperty_RefusesAnUnknownApplication` | `#aValueForAnUnknownApplicationIsRefused` (the grant half has no Java counterpart) |
| `service_pg_test.go` `TestServiceReveal_AuditedAndPermissioned` | `PlatformConfigConfinementTest#aRevealIsAuditedAndRefusedWithoutAnAuditLog`, `#aRevealWhoseAuditRowCannotBeWrittenIsRefused` |
| `TestServiceListAndDelete` | `#listNeedsViewAndNeverCarriesAPlaintext`, `PlatformConfigApiTest#deleteIsIdempotent` |
| `storage_internal_pg_test.go` (4 tests) | `PlatformConfigSecretStorageTest` (`aCiphertextCopiedToAnotherRowDoesNotOpen`, `legacyRowsAreReadAndBroughtToTheBoundFormOnce`, `aRebindIsACompareAndSetOnTheValueRead`, `withoutAKeyNothingIsConvertedReadOrWritten`) |
| `operations/ops_pg_test.go` (secret at rest, no key, legacy conversion, anchor needs update) | `PlatformConfigOperationsTest#aSecretIsStoredSealedAndOnlyItsKeyOpensIt`, `#withoutAKeyASecretIsRefusedNeverStoredInPlaintext`, `PlatformConfigSecretStorageTest#legacyRowsAreReadAndBroughtToTheBoundFormOnce`, `PlatformConfigOperationsTest#anAnchorNeedsManageAndAServiceAccountTheApplicationServicePermission` |
| `operations/audit_mask_test.go` | already covered: `PlatformConfigApiTest#secretConfigValueNeverAppearsInTheAuditRowButPlainValueDoes` |
| `api/api_pg_test.go` `TestListProperties_NamesTheClientIdentifier` | `PlatformConfigApiTest#listRowsNameTheClientIdentifier` |
| `shared/encryption/bound_test.go` `TestEncryptBound` | `EncryptionTest#encryptBoundRoundTripsAndSurvivesARotation`, `#decryptBoundReadsAnUnboundEnvelopeAndSaysSo` |
| `seed/roles_test.go` (the reveal grants) | `PlatformCatalogueTest#platformConfigPermissionsInBuiltInRoles` |

Not ported (out of scope): `secretref_*`, `reveal_origin_pg_test.go`, `reserved_test.go` and the
reserved-section tests, the ingestion runtime fetch, `RevealAuthorised`, the grant tests.

New beyond Go: the Go-minted vectors and the fixed-nonce vector (`EncryptionTest`), the AAD bytes
(`PlatformConfigSecretStorageTest#theAadIsGosLabelThenTheCoordinateNulSeparated`), PLAIN rows
untouched by the conversion, a bound value under a previous key, the reveal over HTTP
(`theRevealAnswersThePlaintextNeverCachedAndAudited`, `theRevealsRefusals`), masking for every
caller (`aSecretIsMaskedForEveryCallerAndViewCannotWrite`), the wire without a key
(`withoutAKeySecretsFailClosedOnTheWire`), a reveal with a missing or PLAIN property, the V40
migration (`ApplicationServiceConfigPermissionsMigrationTest`), and **the log capture**:
`PlatformConfigApiTest#neitherAWriteNorARevealLogsTheSecret` captures every log event of every
logger at every level through two writes (named and kept type) and a reveal, and finds the value
in no message, key-value pair, MDC entry or exception.

Existing tests changed, and why:

- `PlatformConfigApiTest`: `MANAGER` is anchor tier (it writes application-wide values, which a
  caller below anchor tier no longer may); `APP` and `CLIENT` are a real application and client
  (a set needs an application; a client reference is resolved); the masking test
  (`viewWithoutManageCannotWriteOrDeleteAndSecretIsMaskedButManageUnmasks`, now
  `aSecretIsMaskedForEveryCallerAndViewCannotWrite`) asserts `***` for `manage` too and in the
  PUT answer (Go `4d4c6c8c`: the old assertion was the behaviour this slice removes).
  `clientIdQueryParameterAddressesTheClientScopedValue` additionally names the client by
  identifier. Every other test kept its assertions.
- `PlatformConfigOperationsTest`: built on the rules; every application code is created as an
  application; `setOnAnExistingCoordinateUpdatesInPlace` reads a `SECRET` through `readSecret`
  (the column holds the sealed form); `setRequiresConfigManagePermission` became
  `setRequiresConfigManageAndTheClientReach`: its last case (a client-tier `manage` holder writing
  the application-wide value, which succeeded) now writes its own client's value, and the
  application-wide and foreign-client writes are asserted refused.
- Counts: `PlatformCatalogueTest` (142 event types, 19 roles, 224 role permissions),
  `SeederTest` (same) and `go-seed-expected.tsv` (the new role, six `perm` rows, the
  `property-deleted` `eventtype`/`schema` rows), `EmittedEventSchemaTest` (142, `clientId` may be
  absent), `MigratorTest`, `GoAdoptionTest` (V40), `LockfileTest` (190/256).

Mutants (each applied alone, the named classes run, the file restored):

| # | Mutant | Killed by | Result |
|---|---|---|---|
| M01 | `encryptBound` writes version `0x01` | `EncryptionTest#encryptBoundRoundTripsAndSurvivesARotation`, `PlatformConfigSecretStorageTest` (4) | killed |
| M02 | the AAD not fed to the seal | `EncryptionTest#sealBoundWithTheGoldenNonceReproducesGoByteForByte`, `#encryptBoundRoundTrips…`, `PlatformConfigSecretStorageTest` (4) | killed |
| M03 | the AAD not fed to the open | `EncryptionTest#decryptBoundOpensGoMintedBoundEnvelopesOnlyWithTheirOwnAad`, storage tests | killed |
| M04 | `persist` stores the plaintext | `PlatformConfigOperationsTest#aSecretIsStoredSealedAndOnlyItsKeyOpensIt`, `#setOnAnExistingCoordinateUpdatesInPlace`, `PlatformConfigConfinementTest#listNeedsViewAndNeverCarriesAPlaintext`, storage tests | killed |
| M05 | the AAD's fields in another order | `PlatformConfigSecretStorageTest#aSecretGoStoredReadsBackAndJavaStoresTheSameShape`, `#theAadIsGosLabelThenTheCoordinateNulSeparated` | killed |
| M06 | no read repair | `PlatformConfigSecretStorageTest#legacyRowsAreReadAndBroughtToTheBoundFormOnce` | killed |
| M07 | the conversion skips plaintext rows | same | killed |
| M08 | the conversion re-seals bound rows | same (second run changes the value) | killed |
| M09 | the compare-and-set's `value = old` dropped | `#aRebindIsACompareAndSetOnTheValueRead` | killed |
| M10 | the conversion's `value_type = 'SECRET'` filter dropped | — | **survived**: equivalent, the rebind's own `value_type = 'SECRET'` condition holds the rule a second time; M10b removes both |
| M10b | both `value_type` conditions dropped | `#theConversionLeavesPlainRowsAlone` | killed |
| M11 | a legacy plaintext read without a key | `#withoutAKeyNothingIsConvertedReadOrWritten`, `PlatformConfigConfinementTest#withoutAKeyARevealIsRefused` | killed |
| M12 | the `ENCRYPTION_NOT_CONFIGURED` refusal removed | `PlatformConfigOperationsTest#withoutAKeyASecretIsRefusedNeverStoredInPlaintext`, `PlatformConfigApiTest#withoutAKeySecretsFailClosedOnTheWire` | killed |
| M13 | `***` accepted as a secret | `#theMaskAndAnEmptyValueAreRefusedAsASecret`, `PlatformConfigApiTest#validationAndMalformedJsonAre400Envelopes` | killed |
| M14 | a kept `SECRET` type not checked | `#theMaskAndAnEmptyValueAreRefusedAsASecret` | killed |
| M15 | `requireApplication` removed | `#aValueForAnUnknownApplicationIsRefused`, `PlatformConfigApiTest#validationAndMalformedJsonAre400Envelopes` | killed |
| M16 | an `isAnchor()` pass in the gate | `PlatformConfigApiTest#anchorWithoutConfigPermissionIsRefusedOnGetAndPut`, `PlatformConfigRulesTest#theViewAndManageGate` (+2) | killed |
| M17 | the application-service path without `isApplicationScoped` | `#theViewAndManageGate`, `PlatformConfigOperationsTest#anAnchorNeedsManage…` | killed |
| M18 | no confinement of an application-scoped anchor | `#anApplicationScopedAnchorIsConfinedToItsApplications` | killed |
| M19 | the application-service path not bound below anchor tier | `#theViewAndManageGate` (case added after it first survived) | killed |
| M20 | a service account reaches every client | `PlatformConfigConfinementTest` (2), `#theClientReach`, `#theRevealRule` | killed |
| M21 | explicit client ids ignored | `#aServiceAccountsExplicitClientsWin`, `#theClientReach` | killed |
| M22 | below anchor tier writes the global value | `#belowAnchorTierACallerReachesItsOwnClientsOnly`, `PlatformConfigOperationsTest` (2), `#theClientReach` | killed |
| M23 | the list not filtered by reach | `PlatformConfigConfinementTest` (3) | killed |
| M24 | reveal admitted by view | `PlatformConfigApiTest#theRevealsRefusals` (+5) | killed |
| M25 | the admin reveal at any tier | `#theRevealRule` | killed |
| M26 | below anchor tier reveals the global value | `#theRevealRule` | killed |
| M27 | the reveal's `canAccessClient` check dropped | — | **survived**: redundant with the reach for every claim but an `id:identifier` pair, which `canAccessClient` (exact, as Go's) refuses and the reach accepts; that quirk is Go's too and is not pinned |
| M28 | the client resolved before the reveal's permission | `#theRevealResolvesTheClientOnlyForAnAuthorisedCaller`, `PlatformConfigApiTest#theRevealsRefusals` | killed |
| M29 | no audit row | `PlatformConfigApiTest#theRevealAnswersThePlaintextNeverCachedAndAudited`, `PlatformConfigConfinementTest#aRevealIsAudited…` (+2) | killed |
| M30 | an audit failure swallowed | `#aRevealWhoseAuditRowCannotBeWrittenIsRefused` | killed |
| M31 | no audit log wired: reveal anyway | `#aRevealIsAuditedAndRefusedWithoutAnAuditLog` | killed |
| M32 | no `Cache-Control: no-store` | `#theRevealAnswersThePlaintextNeverCachedAndAudited` | killed |
| M33 | no `NOT_A_SECRET` | `#theRevealsRefusals`, `#aRevealOfAMissingOrPlainPropertyIsRefused` | killed |
| M34 | no identifier lookup | `PlatformConfigApiTest` (3), `PlatformConfigRulesTest` | killed |
| M35 | an unknown client passed through | `#aCallerWithoutWriteAccessLearnsNothing…`, `#theRevealsRefusals`, `PlatformConfigRulesTest` (2) | killed |
| M36 | the PUT resolves the client before the write gate | `#aCallerWithoutWriteAccessLearnsNothingAboutWhichClientsExist` | killed |
| M37 | `X-On-Behalf-Of` honoured from anyone | `#aServiceAccountsRevealRecordsWhoItActsFor`, `#onBehalfOfIsHonouredOnlyFromAServiceAccount` | killed |
| M38 | `onBehalfOf` not in the reveal's audit row | `#aServiceAccountsRevealRecordsWhoItActsFor`, `#aRevealIsAudited…` | killed |
| M39 | a `SECRET` unmasked in `ConfigResponse` | `#aSecretIsMaskedForEveryCallerAndViewCannotWrite`, `#theRevealAnswers…` | killed |
| M40 | no `clientIdentifier` | `#listRowsNameTheClientIdentifier` | killed |
| M41 | the delete event without `clientId` | `#deleteIsAnAuditedUseCaseWithAnEvent` | killed |
| M42 | the delete's authorize phase public | `#deleteRequiresManageAndTheClientReach` (+2) | killed |
| M43 | the repository logs the value (DEBUG) | `PlatformConfigApiTest#neitherAWriteNorARevealLogsTheSecret` | killed |
| M44 | V40 without its role filter | `ApplicationServiceConfigPermissionsMigrationTest` | killed |
| M45 | V40 without `:config:manage` | same | killed |
| M46 | reveal given to `platform:admin` | `PlatformCatalogueTest#platformConfigPermissionsInBuiltInRoles`, `SeederTest` (2) | killed |
| M47 | jOOQ execute logging back on | `PlatformConfigSecretStorageTest#neitherTheConversionNorTheRepairLogsALegacyPlaintext` (written red first: it failed on the unfixed code, printing a fetched legacy row) | killed |
| M48 | `PlatformConfig#toString` unmasked | `#listNeedsViewAndNeverCarriesAPlaintext` | killed |
| M49 | `Revealed#toString` prints the value | `#aRevealIsAuditedAndRefusedWithoutAnAuditLog` | killed |

## Deviations from Go

1. **`platform:application-service:config:manage`**, not Go's `:config:update`
   (`config-permissions.md` §A.2: `manage` replaces `update`). The application-service role
   therefore differs from Go's by that code; a database shared with Go has each platform's code
   only after each one's grant ran.
2. **No access grants** (`config-permissions.md` §A.3): Go decides callers below anchor tier by
   the per-role grants; Java by the admin permissions, then the same client reach. Go's
   "grants confined to the caller's clients" is Java's "below anchor tier, own clients".
3. **`ENCRYPTION_NOT_CONFIGURED` is 400** (Java's code for that refusal, `encryption.md` §5);
   Go's persist error is a 500.
4. **Refusal order**: an anchor application-scoped caller is confined before the permission
   (Go's order); below anchor tier the permission comes first (Go has its grants there). The
   reveal's admin path answers `ANCHOR_REQUIRED` below anchor tier, as Go's `anchorWith`.
5. **The PUT body's `clientId`** is resolved too (Go resolves the folded value the same way).
6. **The reveal route is `API_READ`**; its audit row is one `insertBatch` outside a use case, as
   Go's `Audit.Insert`.
7. **jOOQ's execute logging is off** for the platform-config repository (`Settings`), so neither
   the conversion's compare-and-set (which binds a legacy plaintext) nor a fetched legacy row is
   ever written by jOOQ's DEBUG logger. Go has no SQL logging to turn off.
8. **Not mirrored in this slice**: the application delete cascade (Go `ebdf116c`: the
   application's config values and grants deleted in its transaction, the two counts on
   `application:deleted`, Go 091 removing earlier orphans and updating that event's seeded
   schema). Left out then because `docs/spec/application.md` recorded "nothing else is cascaded"
   with the delete's blocker ruling (2026-10-11), and 091 deletes data. **Since mirrored**: the
   owner ruled on 2026-11-22, "deleting an application should delete its config";
   `2026-11-22-owner-rulings.md`, item A, and V48 = Go 091. A new application created with a
   deleted one's code no longer inherits its config values.
9. **Not mirrored, out of scope**: external secret references (the next slice), the reserved
   `ingest` section and `FetchBoundSecretForIngestionRuntime`, `RevealAuthorised`, the reveal's
   same-origin rule for a session cookie (Go `1adbb31c`, security-scan L13, PENDING M), the
   `/ui` Configuration page.

## Where the external-reference slice plugs in

- **The one place a `SECRET`'s new value is validated**:
  `platformconfig/operations/SetProperty.java` `validSecretValue(String value, ConfigCoordinate
  owner)`, called from the validate phase (type named `SECRET`) and the execute phase (type
  kept). Go's `ValidSecretValue` → `secretref.CheckWrite(v, owner)` goes there.
- **The one place a decrypted `SECRET` is handed to a caller**:
  `platformconfig/PlatformConfigRules.java` `handedOut(PlatformConfig c, String plaintext)`,
  called only by `reveal`. Go's `resolveSecret` goes there (and a `Reference` shown in the list
  where the mask is, Go's `withReference`, would go in `ConfigResponse.from`).

## Not verified

- No Go test was run (only Go's own `bound_test.go` in the scratch copy of the package), and Go
  and Java were not run against one shared database: the interop rests on the vectors above.
  The reverse direction (step 4) used the Go copy's `DecryptBound`, not a Go platform reading a
  Java-written row.
- No deployed or dev database was migrated or converted; V40 and the conversion ran on embedded
  databases only.
- The parity harness's scenario run (`ParityRunTest`) was not run against Go; the scenarios
  `config/crud.json` and `platform-config/access.json` expect the old masking (an anchor reading
  a secret unmasked) and set config for application codes that are not applications, so they will
  `DIFF` until re-recorded.
- No native build; the SPA was not built or run.

## What the console and the SDKs would need (not done)

- **SPA**: regenerate `api/generated/types.gen.ts` from this lock (`ConfigResponse.clientIdentifier`,
  `SecretResponse`, `revealPlatformConfigSecret`). The pages that call these routes today
  (Theme, Names, a client's login theme) use `PLAIN` values and need no change. A configuration
  page that lists an application's values would show `***` for a `SECRET`, offer "Reveal" only
  to a holder of `platform:admin:config:reveal` (calling the `/secret` route, never caching the
  answer), and send no value for a secret the user did not change (`***` is refused).
- **SDKs**: `make sdk-spec` and regeneration; the Java SDK's `platformConfig().revealSecret(..)`
  already targets this route (Go hand-off).
