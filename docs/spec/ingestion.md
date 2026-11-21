# Spec — ingestion (`io.flowcatalyst.platform.ingestion`)

An **ingestion** takes data from wherever a system keeps it (HTTP push, SFTP, S3, SQS, RabbitMQ, a
polled table or API, or a source a runtime extension adds), splits each payload into records, and
turns each record into a dispatch job or a platform event. It is the inbound twin of subscriptions.
The ingestor runtime that reads the sources is outside the platform; it talks to the platform's
runtime API.

Source of the behaviour: the Go platform, `internal/platform/ingestion` at `88b1914e`, and its design
`docs/ingestion-design.md`. The port is done in slices; the ledger
`docs/go-mirror/2026-11-21-ingestion.md` lists every Go file and which slice takes it. **This spec
covers slice 1 (the schema, the definition model with its validation, and the definition
repository, §1–§6) and slice 2 (the permissions, roles and events, reach and authoring, the
resolver, the operations, the routes and `FC_INGESTION_ENABLED`, §8), slice 3 (definition files
and sets, §9, §10), slice 4 (config entries and bound secrets, §11), slice 5 (the runtime API, §12,
§13), slice 6 (traces, §14) and slice 7 (retention, the unheld count and the metrics, §15).** What
the port still does not have is §7. Rulings that hold for the whole port: ingestion is
internal (operators and applications' service accounts, no client users); vendor sources are
build-time extensions of the ingestor, not built-in kinds; Java loaded into the ingestor runtime is
our own code; an ingestion's secrets are platform-config `SECRET` values and may be external
references (`docs/spec/platformconfig.md`, `docs/spec/secret-references.md`).

The routes are mounted only while `FC_INGESTION_ENABLED` is on (§8.13), the runtime API's (§12.7)
included; the tables, permissions, roles and event types exist either way.

## 1. Parity is the contract

Both platforms read and write the same rows, so the model is held to Go's answers, not to a
description of them: `IngestionGoVectorsTest` replays Go's own results (§6). Where this spec and
the vectors disagree, the vectors win and the spec is wrong.

## 2. The model

### 2.1 Definition

`ingestion = (application, client, code) + definition + active`. A `Definition` is the editable part
and what a version keeps: `name`, `keepFailedPayloads`, `source`, `split`, `target`. It holds what
was written, as Go holds it: a text not given is `""`, a number not given is `0`, and only what Go
keeps as optional (a pointer there) is `null` when absent. `source` and `split` are `null` when not
given; `target` is never `null` (`Target.empty()`). Whether it is a definition the platform saves is
`validate()`'s answer (§4), never a decoding error.

`sameAs` is Go's `Equal`: the JSON written (§3.2) is equal once the defaults are written as absent:
a target kind `DISPATCH_JOB` is `""`; an http `accept` with no content types and a body of `""` or
`NONE` is no accept; an accept body `NONE` is `""`. An update that changes nothing writes nothing
(the operations slice uses this).

`warnings()`: an sftp source with neither `knownHosts` nor `acceptAnyHostKey` saves with the warning
`source.knownHosts is empty and source.acceptAnyHostKey is off: …` (the runtime refuses to start it).

### 2.2 Source kinds

The platform knows eight kinds (`BuiltInKind`): `http`, `sftp`, `s3`, `sqs`, `rabbitmq`,
`database-poll`, `api-poll`, `custom`. A vendor kind (MiX, WebIQ) or `camel-route` is a runtime
extension's: a `custom` source whose `type` is the kind's name. A runtime reports the kinds it
carries (`RuntimeKind`); `SourceKinds.carriedKinds(reported, builtin)`:

| Runtime reports | Carries |
|---|---|
| `builtinKinds` declared (even empty) | exactly those built-ins, plus its extension kinds |
| none declared, no built-in named among its kinds | the baseline (every built-in but `custom`) plus its extension kinds |
| none declared, built-ins named among its kinds (contract v2) | only those built-ins, plus its extension kinds |

`custom` and names the platform does not know never carry anything; each kind once, no blank.
`runKind(src)` is the built-in kind, or a custom source's type (inline or by reference).
`camel-route` needs `platform:ingestion:ingestion:route` whatever a runtime reports
(`builtInRequirement`; §8.5, §8.6).

**Single owner** (`BuiltInKind.singleOwner`): `http`, `sqs`, `rabbitmq` run on every runtime that
carries them; `sftp`, `s3`, `database-poll`, `api-poll` and `custom` on one runtime at a time. A
reference answers as its kind does.

### 2.3 Split

`none`, `csv {header}`, `json {arrayPath}`, `xml {element}` (`Split`).

### 2.4 Sources

| Kind | Settings (Go's field order) | Optional (`null` when absent) |
|---|---|---|
| `http` | `auth`, `rateLimit {requests, per}`, `accept {contentTypes, body}` | `auth` (refused), `rateLimit`, `accept` |
| `sftp` | `host`, `port`, `directory`, `username`, `credential`, `knownHosts`, `acceptAnyHostKey`, `include`, `every` | `knownHosts`, `include` |
| `s3` | `region`, `bucket`, `prefix`, `every`, `credential {accessKeyId, secretAccessKey}` | `prefix`, `credential` (none: the runtime's own identity) |
| `sqs` | `region`, `queue`, `credential` | `credential` |
| `rabbitmq` | `uri`, `queue`, `username`, `password` | |
| `database-poll` | `jdbcUrl`, `username`, `password`, `table`, `track`, `maxRows`, `every` | `track` (refused) |
| `api-poll` | `url`, `method`, `headers [{name, value}]`, `body`, `auth`, `results`, `cursor {from, param, initial}`, `every`, `idleDelay` | `body`, `cursor`, `initial`; `auth`, `results` (refused) |
| `custom` | `type`, `settings` | `settings` |

Unions: http `auth` is `flowcatalyst-token {application, principalId?}`, `basic {username,
password}` or `bearer {token}`; api-poll `auth` is `none`, `basic`, `bearer`, `api-key {header,
value}`, `oauth-client-credentials {tokenUrl, clientId, clientSecret, scope?, audience?,
credentialsIn}` or `login {url, format, usernameField, passwordField, username, password,
extraFields?, tokenPath, expiresInPath?, lifetime, header, prefix}`; `track` is `watermark {column,
type}` or `status {column, keyColumn, pending, processed}`; `results` is `records`, `json-path
{path}` or `header {name, equals?}`.

Closed sets held as written text, with an enum naming the members (so validation can say what is
wrong with a value Go would also have read): `Target.Kind`, `Target.Mode`, `Source.Accept.Body`,
`Track.Watermark.Type`, `Source.ApiPoll.Method`, `ApiAuth.Login.Format`,
`ApiAuth.ClientCredentials.CredentialsIn`. None has a CHECK constraint (they live inside `jsonb`);
the one CHECK of the `ing_*` tables, `chk_ing_failures_category` (`payload`, `rejected`), is pinned by
`IngestionSchemaAdoptionTest` until the failures slice types it.

An extension's `settings` hold any JSON as Go's `any` does (`SettingValue`: text, a double, a
boolean, `null`, a list, an object with keys in Go's byte order). The platform knows nothing of
them beyond §4.1's plainness check and §4.3's URL check.

### 2.5 Target and secrets

`Target {kind?, code, targetUrl?, pool?, connection?, serviceAccount?, mode?, batchSize, dataOnly?,
wrapNonJson?}`. `kind` absent is a dispatch job (`effectiveKind`). The job's client is the
ingestion's. `pool`, `connection`, `serviceAccount` are codes resolved at save by the resolver
(§8.8). A secret is `SecretRef {name}`: `name` or `store:name`, never a value.

### 2.6 Durations

`IsoDuration`: ISO 8601 days, hours, minutes and seconds with up to nine decimals, read
case-insensitively with Unicode folding (Go's `(?i)`: `PT5ſ` is five seconds); not `P`, not ending
in `T`; each part at most `2^62` ns, the sum wrapping as Go's does. Written as Java's `Duration`
prints (`PT24H`, `PT1.5S`, `PT0S`), the seconds in Go's shortest form. Errors: `"<in>" is not a
duration such as PT30S`, `"<in>" is too long` (Go `%q` quoting).

### 2.7 Config references

A source names a platform config entry instead of holding settings (`Source.Configured`):
`{kind, config}` for a built-in, `{kind: custom, type, config}` for an extension. `config` is `true`
(`ConfigRef.Own`: the ingestion's code) or a key (`ConfigRef.Key`). Anything else written beside it
is kept in `others` (sorted) for validation to refuse. The entry lives in section `ingest`
(`SecretSlots.CONFIG_SECTION`); resolving it into the effective definition is the config slice's.
`SettingField` is a field of an extension's reported schema, read leniently as Go reads it.

### 2.8 Secret slots

`SecretSlots.of(src)`: the secret settings of a built-in source by path (`credential`,
`credential.secretAccessKey`, `password`, `auth.password`, `auth.token`, `auth.value`,
`auth.clientSecret`). `customSlots(fields, settings)`: an extension's `SECRET` fields.
`secretNames(src)`: every name a source names (`""` dropped); for an extension, every text setting
and every text in a list. `deriveSecretName(key, path)`: `<key>-<path in kebab case>`, refused (never
cut) when not a valid name; `secretNameFor(next, current, key, path)`: the value's name, else the
entry's, else the derived one; `bindSecretName` returns a copy. Values live in section `secrets`
(`SECRETS_SECTION`) at the ingestion's client.

### 2.9 What a save steers

`SecretSteering` (the facts the authoring check of the permissions slice asks for):
`usesRuntimeIdentity` (sqs or s3 without a credential), `acceptsAnyHostKey`, and
`steersSecretsExcept(live, next, supplied)`: false when `next` names no secret beyond `supplied`;
true for another run kind; for an extension, when its settings differ once supplied secrets (and
settings whose new value is supplied) are left out; else when the outbound addresses differ (field
and value, in order) or the unsupplied names differ as sets.

### 2.10 The aggregate

`Ingestion` (immutable; `ing_…`): `version` is the live number (0 while none), `latestVersion` the
highest saved (`0 ≤ version ≤ latestVersion`, the table's CHECK). `create(…, live, …)` saves version 1
(live or not; active). `saveVersion(def, live)` saves the next number; live moves the pointer and the
definition; not live leaves them, except while nothing is live, when the row shows the draft.
`makeLive(v)` (any saved version, rolling back included; another ingestion's or an unsaved number is
`NotSaved.NoSuchVersion`), `takeInto(set, apply)` (stamps the pending versions), `release`, `pause`,
`resume`, `isLive` (active and a live version). Times are kept to the microsecond. `origin` is `New`
or `Read(version, latestVersion)`; `pending` the versions saved since.

## 3. The JSON form

### 3.1 Text rules (`GoText`)

White space is Go's `unicode.IsSpace` (U+00A0 counts, U+001C does not); lengths are UTF-8 bytes;
lower-casing is per character (`İ` → `i`); `%q` quoting is Go's.

### 3.2 Writing (`GoJson`, `DefinitionCodec.encode`)

Byte for byte Go's `encoding/json`: struct field order, `omitempty` as Go's tags say (§2.4's optional
fields left out when absent; `acceptAnyHostKey`, `dataOnly`, `wrapNonJson` when false; `kind`,
`targetUrl`, `pool`, `mode` of a target when `""`; empty lists and maps), a union's `kind` first, a
missing `auth`/`track`/`results`/`source`/`split` as `null`, map keys in byte order, strings with
`<`, `>`, `&`, U+2028, U+2029 escaped, floats in Go's shortest form (`1`, `1e+21`, `1e-7`, `5e-324`).
A version's digest is the database's hash of the `jsonb` text, which keeps a number's scale, so the
same definition must reach the database as the same numbers Go sends.

### 3.3 Reading (`DefinitionCodec`)

Strict, in `encoding/json`'s order, so the same definitions are refused and the first problem is the
one Go reports:

- a field name matches exactly, else ignoring case; any other field is `json: unknown field "x"`;
- `null` leaves a text, number or flag not given and an optional setting absent; a duration given
  as `null` reads as `""` and is refused;
- a whole number takes an integer literal of 64 bits (`1.5`, `1e2` refused);
- a mismatch or unknown field is remembered and the reading goes on; a duration that does not read
  ends it at once (so it wins over an earlier unknown field);
- a union reads its exact `kind` key (`<what> needs a kind`, `<what> must be an object with a
  kind`, `<what> kind "x" is not known`), then its other fields in key order, its errors prefixed
  `<what> <kind>: `;
- a definition's own fields are read before its source and split; an http source's `auth`, a
  poll's `track`, and an api-poll's `auth` then `results`, after their other fields;
- a source with a `config` key is a reference: `source needs a kind`, `source kind "x" is not
  known`, `source <kind>: config is true (the ingestion's own code) or the key of the entry`,
  `source custom: type must be text`;
- JSON `null` is the empty definition; trailing data is refused.

Go's own words are kept; `encoding/json`'s type and syntax errors are worded by this port (only the
refusal is compared).

## 4. Validation

### 4.1 The shape checks (`DefinitionValidator`, `Problems`)

Every problem at once, as `{field, code (INVALID | NOT_NULL), message}`, in the order: name, target,
split, source, then the source's addresses. `Problems.toException()` is the 400 `INGESTION_INVALID`
with message `field message; …` and details `{"fields": [...]}`. Patterns match the whole value.

| Field | Rule (message) |
|---|---|
| `name` | 1 to 200 bytes, not blank (`must be 1 to 200 characters`) |
| `code` (`Ingestion.validateCode`) | `[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?` |
| `target.kind` | `""`, `DISPATCH_JOB` or `EVENT`; otherwise reported alone (the batch size is not judged) |
| dispatch job target | `code` four lowercase parts; `targetUrl` http(s) with a host unless `""` under a reference; `pool` a code; `connection`/`serviceAccount` codes and not both; `mode` one of three; no `wrapNonJson` |
| event target | `code` four parts; no `targetUrl`, `pool`, `connection`, `serviceAccount`, `mode`, `dataOnly`; `wrapNonJson` unless the records are known JSON (a `json` split, or `none` under an http accept body `JSON`/`JSON_OBJECT`) |
| `target.batchSize` | 1 to 1000 |
| `split` | required; `arrayPath` `$(.field)*`; `element` an XML name |
| http | auth required; token `application` a code, `principalId` `prn_…`; basic username non-blank without `:`; content types `type/subtype`; body one of four; rate `requests` 1..1e6, `per` 1 ms..1 day, at most one request a microsecond |
| sftp | host name chars ≤ 253; port 1..65535; directory; username; credential; `every` 1 s..1 day; not `acceptAnyHostKey` with `knownHosts` |
| rabbitmq | `amqp(s)://host` without a login; queue 1..255 bytes; username; password |
| sqs / s3 | region; queue name not URL / bucket name; prefix folders ending `/`; every; credential key id and secret |
| database-poll | `jdbc:`; username; password; table `name` or `schema.table`; track (watermark column and `NUMBER`/`TIMESTAMP`; status columns, pending, processed ≠ pending); `maxRows` 1..10000; every; split `none` |
| api-poll | url http(s), no login, no fragment, plain path without `//`, `.` or `..`; `GET`/`POST`; header names, not reserved (`authorization`, `host`, `content-length`, `transfer-encoding`, `connection`, `cookie`), values without line breaks or NUL; body with POST only; auth (each kind's fields; login lifetime 10 s..1 day); results; cursor; every; idleDelay |
| custom | type lowercase words joined by `-`, not a built-in kind (then nothing else is judged if the type is malformed); each setting named `[a-zA-Z][a-zA-Z0-9]*`, not `kind`, plain (text, number, boolean, list of text) |
| reference | nothing beside `config` (`remove a, b, or remove config`); key a code; an extension's type as custom's |
| secret | named (`NOT_NULL must name a secret`), then `name` or `store:name` at `<field>.name` |

The exact words are Go's; `IngestionGoVectorsTest` compares every one.

### 4.2 Addresses (`GoUrl`)

A URL is read as Go 1.27's `net/url.Parse` reads it: control characters refused, the scheme
lower-cased, a rootless URL opaque, the authority's login, a host's escapes (non-ASCII only, `%25`
for a zone), a bracketed host that must be an IPv6 address, and for http and https the port after
the first colon (strict colons). `java.net.URI` is not used.

### 4.3 The source address guard (`SourceAddressGuard`, `GoAddr`) — security control

Owner ruling R4b. Applied in `validate()` (every save and every test of an unsaved definition) and on
its own (`checkSourceAddresses`, a saved definition being tested). The addresses: an sftp host, a
RabbitMQ URI's host, a JDBC URL's hosts, an api-poll URL and its token or login URL, and every
absolute URL among an extension's text settings. A host is trimmed, lower-cased (Go's way), stripped
of brackets and one final dot, then:

| Host | Answer |
|---|---|
| empty | `must name a host` |
| `localhost`, `*.localhost` | `<h> is the runtime's own machine` |
| a metadata name (`metadata`, `metadata.google.internal`, `metadata.goog`, `instance-data`, `instance-data.ec2.internal`, `metadata.azure.internal`, `metadata.tencentyun.com`, `metadata.platformequinix.com`) | `<h> is a cloud metadata service` |
| an address (netip's grammar: four decimal fields without leading zeros, or IPv6 with an optional zone) equal, unmapped and without zone, to `100.100.100.200` or `fd00:ec2::254` | `<ip> is a cloud metadata address` |
| an address, unmapped: unspecified (no zone), multicast, link-local unicast, loopback | `<ip> is the unspecified address` / `a multicast address` / `a link-local address` / `a loopback address` |
| any other address (private, CGNAT, reserved, public) | allowed |
| every dot-separated label numeric (`[0-9]+` or `0x[0-9a-f]*`) | `<h> is a number, not a host name or a plain IP address` |
| any other name | allowed (not resolved: the runtime checks what it connects to) |

A field's problem is `is not allowed: <answer>`, the first refused host of an address only. A JDBC
URL: Oracle `@host:port`, `@//host`, `(HOST=…)` (a bare TNS alias or no `@` is refused); otherwise
the authority after `//` (comma-separated, `user@` and `\instance` dropped, brackets kept whole, an
`address=` authority skipped) and every `host`/`server`/`serverName` property; no host at all is
`must name the database server, as …`. A JDBC URL setting `socketFactory`, `socketFactoryArg`,
`sslfactory`, `sslfactoryarg`, `sslhostnameverifier`, `sslpasswordcallback`,
`authenticationPluginClassName`, `loggerFile`, `allowLoadLocalInfile`, `allowLoadLocalInfileInPath`,
`allowUrlInLocalInfile`, `autoDeserialize`, `queryInterceptors`, `statementInterceptors`,
`exceptionInterceptors`, `connectionLifecycleInterceptors` or `INIT` (any case) is `may not set <p>:
it makes the driver load code or read or write files on the runtime`.

This port had no outbound address guard to reuse (delivery URLs are checked as `http(s)://` only,
owner ruling 2026-09-25); the rules are Go's, written out. Two inputs Go lets through and so does
this port, reported to the owner: `::%eth0` (the unspecified address with a zone) and `fe80::1%`
(an empty zone, which is no address, so it is judged as a name).

## 5. Schema

### 5.1 Migrations

| Java | Go | What |
|---|---|---|
| V41 | 088 | `ing_sets`, `ing_ingestions`, `ing_versions`, `ing_runtimes`, `ing_leases`, `ing_state`, `ing_route_states`, `ing_exchange_metrics`, `ing_failures`, `ing_set_applies`, `ing_test_requests` |
| V42 | 089 | `ing_job_keys` |
| V43 | 090 | `ing_runtimes.builtin_kinds`; `ing_failures.category` (CHECK `payload`/`rejected`), `dismissed_at`, `dismissed_by`; `ing_exchange_metrics.created_at` (default `now()`); `ing_kind_requirements`; index changes |
| V44 | 093 | `ing_versions.definition_digest` (backfilled) and its index; `ing_secret_fetches` |
| V45 | 094 | `ing_trace_windows`, `ing_trace_log`; `ing_exchange_metrics.polls`, `last_poll_at`; the trace permission grants (no-ops until the ingestion permissions exist here) |
| V46 | 097 | `ing_runtimes.instance_id`, `left_at` |
| V47 | 114 (its `ing_*` statements) | drops the foreign keys of `ing_leases`, `ing_route_states`, `ing_secret_fetches` |

Each is Go's Up statement for statement (goose annotations removed), so a database Go already took
past 114 changes nothing and the two schemas are identical; `IngestionSchemaAdoptionTest` proves
both against Go's own statements (`db/go-ingestion-migrations.sql`). Six foreign keys remain
(`ForeignKeysTest`): an ingestion's application, client and set; a version's and a state row's
ingestion; a set apply's set.

### 5.2 jOOQ

Generated by `mvn -pl server -Pjooq-codegen process-test-classes`; `tools/jooq-verify.sh` is clean. The regeneration also brought the
committed code up to V36, which had dropped three `iam_*` foreign keys without regenerating: their
join paths are gone from `IamMfaEmailPins`, `IamMfaTrustedDevices`, `IamResetApprovalRequests` and
`IamPrincipals` (nothing used them).

### 5.3 The definition repository (`IngestionRepository`)

`findById`, `findByCode(application, client, code)`, `countByApplication`, `list(ListFilter)`,
`findVersion`, `findVersionByDefinition`, `listVersions` (newest first), `persist`, `delete`.

- **Persist.** A `New` ingestion is inserted (`INGESTION_CODE_EXISTS` 409 on
  `uq_ing_ingestions_code`); a `Read` one is updated only where `version` and `latest_version` still
  hold what was read (`INGESTION_VERSION_CONFLICT` 409 otherwise, nothing written). Then each pending
  version is inserted, its `definition_digest` computed by the database:
  `encode(sha256(convert_to((definition::jsonb)::text, 'UTF8')), 'hex')`, Go 093's expression.
- **Digest lookup.** The newest version with the same digest and the same `jsonb`.
- **Delete.** The ingestion (versions and state cascade), then the rows without a foreign key: lease,
  route states, secret fetches, trace window and trace records. Failures, metrics and job keys are
  left for retention.
- **List.** `applicationCode`, `clientId`, `q` (code or name, case ignored, `%` and `_` literal),
  `status` (`ACTIVE`/`PAUSED`; the wire reader `Status.parseWire` refuses anything else with 400
  `INGESTION_FILTER_INVALID`), `kind` (a custom source matches by its type too), the caller's
  clients (`Visibility`, required) and applications (`Applications.All | Only`, required), keyset by
  id (`after`), `limit` 50 by default, at most 200, `next` the last id of a full page.
- **Corrupt rows.** A column that does not read as a definition is a `CorruptRowException` (500
  `CORRUPT_ROW`) naming the row; never another definition.

## 6. Verification against Go

`tools/ingestion-go-vectors/gen.sh` copies the Go model's files (read-only) into a scratch module and
writes `server/src/test/resources/ingestion/go-vectors.jsonl.gz`: about 5,000 definitions (the Go
tests' cases, then every field of each removed, nulled, given each wrong type, renamed in capitals)
with Go's parse result, written JSON, problems, warnings and round trip; 131 hosts through the guard
and netip; 94 URLs; durations; floats. `IngestionGoVectorsTest` requires this port to answer each
the same. Regenerate after a Go change to the model and see what moved.

## 7. Not here

Every Go file of the four ingestion packages is ported (the ledger's closing section). Outside them
and not ported: the console's ingestion pages, the SDK resources and conformance cases, and
`fcdev ingest`.

## 8. Slice 2: permissions, reach, authoring, the resolver, operations and routes

Source: Go `resolver.go`, `reach.go`, `authoring.go` (`CheckAuthor`, `RequireKindPermission`,
`HoldsKindPermission`), `kinds.go` (`LiveKinds`, `RequiredPermission`, `AnyLiveRuntimeCarries`),
`failures.go` (the read half and the dismissal), `operations/{events,load,create,update,save,version,
delete,pause,dismiss}.go`, `api/{api,dto}.go` (definition, versions, history, failures, source-kind
routes), the seed catalogue, and Go `d061e387` (an application's type on update).

### 8.1 Permissions

Fourteen, exactly Go's codes (`Permission.INGESTION_*`, `seed.Permissions.INGESTION_*`):

| Code | Gates |
|---|---|
| `platform:ingestion:ingestion:view` | every read route |
| `platform:ingestion:ingestion:create` | create |
| `platform:ingestion:ingestion:update` | update, save a version, pause, resume, dismiss a failure; and seeing what a config entry holds |
| `platform:ingestion:ingestion:delete` | delete; also what makes a user an ingestion administrator for routes (§8.5) |
| `platform:ingestion:ingestion:promote` | make a version live; save a version live; without it a create or update is a draft |
| `platform:ingestion:ingestion:test` | the test connection (slice 5) |
| `platform:ingestion:ingestion:route` | an ingestion of `camel-route` (§8.5) |
| `platform:ingestion:ingestion:runtime-identity` | an SQS or S3 source without a credential (R4a) |
| `platform:ingestion:ingestion:bind-secrets` | naming secrets and pointing them somewhere new (R4d) |
| `platform:ingestion:set:apply` | sets (slice 3) |
| `platform:ingestion:runtime:operate` | the runtime API (slice 5); no human role holds it |
| `platform:ingestion:trace:manage`, `:view`, `:view-bodies` | traces (slice 6) |

A refused route answers 403 `PERMISSION_REQUIRED` `permission required: <code>`. Anchor scope
grants nothing (permissions from roles at every tier).

### 8.2 Seeded roles

Appended to the built-in roles, names, descriptions and grants verbatim from Go `seed/roles.go`:

| Role | Grants |
|---|---|
| `platform:ingestion-admin` "Ingestion Administrator" | view, create, update, delete, promote, test, set:apply, route, runtime-identity, bind-secrets, trace:manage, trace:view, trace:view-bodies |
| `platform:ingestion-operator` "Ingestion Operator" | view, update, test, trace:view |
| `platform:ingestion-viewer` "Ingestion Viewer" | view |
| `platform:ingestion-route-author` "Ingestion Route Author (pipeline)" | view, create, update, route, bind-secrets |
| `platform:ingestion-runtime` "Ingestion Runtime" | runtime:operate |

The seeder creates a built-in role that does not exist yet, whole, so no migration is needed and
V45's trace grants (no-ops when V45 ran) are in effect for these roles. A database Go seeded keeps
Go's rows (the seeder never rewrites an existing role).

### 8.3 Events

Source `platform:ingestion`, subject `platform.ingestion.<id>` (audit entity type `Ingestion`),
message group `platform:ingestion:<id>`; data field for field Go's:

| Type | Data | Emitted by |
|---|---|---|
| `…:ingestion:created` | `ingestionId, applicationId, clientId, code, version` (the live one, 0 for a draft) | create |
| `…:ingestion:updated` | `ingestionId, code, version` | an update that saved and made live |
| `…:ingestion:deleted` | `ingestionId, code` | delete |
| `…:ingestion:paused`, `…:resumed` | `ingestionId, code` | pause, resume |
| `…:ingestion:version-saved` | `ingestionId, code, version, live` | a saved version (and an update saved as a draft) |
| `…:ingestion:version-live` | `ingestionId, code, version` | make live (and a save that matched a draft) |
| `…:ingestion:failure-dismissed` | `ingestionId, code, failureId, category` | dismiss |

Catalogued (event type and `1.0` schema) because they are emitted; slice 3 adds `managed` and the
two set events (§10.7), slice 4 `:config-set` and `:config-deleted` (§11.8), slice 6
`platform:ingestion:trace:enabled` and `:trace:disabled` (§14.6). Every ingestion event Go catalogues is
catalogued and emitted here (157 event types in all).

### 8.4 Reach (`IngestionReach`)

Not authority; the route's permission is separate. `checkReach`: the client axis
(`Checks.checkScopeAccess`: below anchor tier only the caller's clients, 403 `SCOPE_FORBIDDEN` "no
access to this resource's client"; `UNAUTHENTICATED` without a caller), then the application axis
(an application-scoped principal, even at anchor tier, only its applications: 403 `SCOPE_FORBIDDEN`
"no access to this ingestion's application"). `listReach`: the caller's `Visibility` and
`Applications.All | Only(applications)` (none reached when it has none). A missing id is 404
`INGESTION_NOT_FOUND` "Ingestion not found: <id>" to anyone holding view; an existing one out of reach
is 403, as Go (reach is checked after the read).

### 8.5 Authoring (`IngestionAuthoring`)

`checkAuthor(ac, Change{current, live, next, supplied}, kinds)`, on the effective definitions (§8.7):

1. For the stored definition's source, then the new one's: a run kind that is not a built-in asks
   `kinds.requiredPermission(kind)` and `requireKindPermission`.
2. An SQS or S3 source without a credential, new or different from the live source (Go's JSON
   compared): `runtime-identity`, else 403 `INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED`.
3. Accepting any sftp host key when the live one did not: `bind-secrets`, else 403
   `INGESTION_BIND_SECRETS_PERMISSION_REQUIRED` ("accepting any sftp host key …").
4. Naming a secret not in `supplied`, when nothing is live or `steersSecretsExcept` (§2.9): `bind-secrets`.

`requireKindPermission(ac, kind, perm)`: `""` asks nothing; not held: 403
`INGESTION_KIND_PERMISSION_REQUIRED` `permission required for source kind <kind>: <perm>`. The route
permission additionally counts only at anchor tier (R2, `INGESTION_ROUTE_ANCHOR_REQUIRED`) and only for
a SERVICE principal or a holder of `delete` (owner ruling 2026-10-25, `INGESTION_ROUTE_PIPELINE_REQUIRED`).
`holdsKindPermission` is the boolean form. Removing an ingestion of any kind needs only `delete`.

### 8.6 What the live runtimes report (`IngestionRuntimeKinds`)

A runtime's poll writes what it reports (§12.3). A runtime is live when `last_seen_at` is within the
lease of now and it has not left since (`left_at` null or before `last_seen_at`); the lease is
`FC_INGESTION_LEASE_SECONDS` (§12.8, 3 minutes by default). `kinds` is read as `encoding/json` reads
`[]RuntimeKind` (keys ignoring case, unknown ignored, missing text `""`); a row that does not read is
skipped with a throttled WARN. Rows are read in runtime id order (Go's query has none).

- `liveKinds`: one entry per named kind, the first runtime's description and settings, a required
  permission from any runtime kept, camel-route's built-in requirement imposed.
- `requiredPermission(kind)`: the built-in requirement, else a live runtime's, else
  `ing_kind_requirements` (the last runtime to report it), else `""`.
- `anyLiveRuntimeCarries`: the union of `SourceKinds.carriedKinds(kinds, builtin_kinds)` over live runtimes.

### 8.7 The config entry a source names (`Resolved`, `ConfigEntries`)

`Resolved(key, status, definition, problems, updatedAt)`, `status` `INLINE | SET | MISSING |
INVALID`; `runnable` is INLINE or SET; `redacted(reference)` keeps the status, problems and time and
puts back the reference (INLINE unchanged); `warnings()` is `CONFIG_MISSING: the config entry is not
set for this client in this environment; the ingestion does not run until it is (entry <key>)` for
MISSING, then the runnable definition's own warnings. Slice 2 read no entry (a stand-in answered
MISSING for every reference); slice 4 reads them: `ConfigEntries` and the effective definition are
§11.

### 8.8 The resolver (`IngestionResolver`)

All 400 validation errors with Go's words (`%q` quoting):

| Call | Refusals, in order |
|---|---|
| `application(code)` | `INGESTION_APPLICATION_INVALID`: `no application with code "x"`, `application "x" is not of type INTEGRATION`, `… is not active` |
| `applicationById(id)` | none (an existing ingestion's application is not checked for being active) |
| `client(ref)` | a `clt_` id is looked up by id, anything else by identifier; `INGESTION_CLIENT_INVALID` `no client "x"` |
| `clients()` | every client, by identifier (for sets) |
| `target(app, client, t)`, event | `INGESTION_TARGET_INVALID`: `target.code: no event type with code "x"`, `… event type "x" is archived` |
| `target`, dispatch job | the job code's application (before the first `:`) equals the ingestion's, Unicode case folded (`target.code: "c" belongs to application "a"; an ingestion of "b" makes jobs of its own application only`); not a connection and a service account (`target.serviceAccount may not be set with a connection: …`); the pool of the client, else of no client (`target.pool: no dispatch pool with code "x" usable by this client`), active (`… is suspended`/`archived`); the connection of this application and client, this application, this client, then shared (`target.connection: no connection with code "x" usable by this application and client`); the service account exists, is active, is bound to an application, to this one, and reaches the client (none linked: all) |

**The delivery URL is not guarded here** (Java ruling, owner 2026-09-25, `docs/backlog.md` "SSRF
policy for delivery URLs": "leave as is … the URLs come from a trusted author"). It is checked as
`http(s)://` with a host by the definition's validation (§4.1). Go's resolver also applies
`netguard.Default` and refuses, as `target.targetUrl …`: a URL with a login (`user:pw@`), a host
`localhost` or `*.localhost`, and an IP literal that is unspecified, loopback, link-local (the cloud
metadata address 169.254.169.254 included), multicast, or private/reserved (10/8, 172.16/12,
192.168/16, fc00::/7 and the like) unless `FC_DELIVERY_ALLOW_PRIVATE` or `FC_DELIVERY_ALLOW_HOSTS`
says otherwise. This port saves all of those; a decision for the owner (ledger, slice 2).

### 8.9 Failures (`IngestionFailure`, `IngestionFailureRepository`)

`category` is `payload` or `rejected` (`chk_ing_failures_category`; a stored other value is a
`CorruptRowException`). `list(ingestionId, Filter{undismissed, category, after, limit})`: by id,
newest first, `after` the previous page's last id, limit 50 by default, at most 200, `next` the last
id of a full page. `noticesOf(ids)`: the undismissed `rejected` failures per ingestion, how many, the
newest one's message and the newest `created_at`. `persist` writes a dismissal only where nobody has
(409 `INGESTION_FAILURE_DISMISSED` otherwise); `delete` is refused (retention removes failures).

### 8.10 Load and the checks every save makes (`operations/Access`)

`load` = find or 404 `INGESTION_NOT_FOUND`, then reach. `loadEditable` = `load`, then 409
`INGESTION_SET_OWNED` "the ingestion belongs to set <id> and is changed by applying the set, or after
releasing it" while `managed_by` is set. `requireId`: 400 `ID_REQUIRED` "id is required".
`checkAuthor`/`judge`: resolve the next definition (an INVALID entry is 400 `INGESTION_INVALID` with
each problem prefixed `(config entry <key>) `), and the live one when a version is live (judged as a
first save when it is not runnable), then §8.5. `requirePromote`: 403 `INGESTION_PROMOTE_REQUIRED`.
`liveIfPermitted(requested)`: live only for a holder of promote.

### 8.11 Operations and the version rules

| Operation (audit command) | Validate | Authorize | Execute |
|---|---|---|---|
| `CreateIngestion` (`CreateCommand`) | code, definition, `application` required: every problem as one 400 `INGESTION_INVALID` | the client's reach; promote when live (`creating a live ingestion needs …`) | application (§8.8), its reach, authoring, target, code free (409 `INGESTION_CODE_EXISTS` "an ingestion with code 'c' already exists for this application and client"), save version 1, `created` |
| `UpdateIngestion` (`UpdateCommand`) | id, definition | open | editable; `expectedVersion` is the live one (409 `INGESTION_VERSION_CONFLICT` "expected live version N but it is M; read the ingestion again and retry"); the table below |
| `SaveVersion` (`SaveVersionCommand`) | id, definition | promote when live (`saving a version as live needs …; save it with live: false`) | editable; the table below (no expected version) |
| `MakeVersionLive` (`MakeVersionLiveCommand`) | id | open | editable; the version (404 `INGESTION_VERSION_NOT_FOUND` "Ingestion <code> has no version N"); authoring judged against the version live now, no shape check; `version-live` |
| `PauseIngestion`, `ResumeIngestion` (both `PauseCommand`) | id | open | load (a set-owned one too); resume refuses a reference whose entry is not set or valid, and one whose entry binds secrets that have no value (§11.5); `paused`/`resumed`, written again when already so |
| `DeleteIngestion` (`DeleteCommand`) | id | open | editable; `deleted` |
| `DismissFailure` (`DismissFailureCommand`) | id; `FAILURE_ID_REQUIRED` | open | load; the failure of this ingestion (404 `INGESTION_FAILURE_NOT_FOUND` "Ingestion <id> has no failure <fid>"); dismissed already: answered as it is, nothing written; else `failure-dismissed` |

A save (update, or a saved version) of a definition, deduplicated by digest (owner ruling 2026-10-25):

| The definition is | live asked and promote held | otherwise |
|---|---|---|
| the live version's (`sameAs`, or the same digest) | `UNCHANGED`, nothing written | `UNCHANGED` |
| a saved version's that is not live | `MADE_LIVE`: that version made live, audited `MakeVersionLiveCommand`, `version-live` | `DRAFT_EXISTS`, nothing written |
| new | `SAVED`: saved and live; an update emits `updated` (audited `UpdateCommand`), a saved version `version-saved` live true | `DRAFT`: saved not live, audited `SaveVersionCommand`, `version-saved` live false |

An update asks for live always and gets it with promote; a saved version asks when `live` is true
and is refused without promote. A draft never moves the live pointer; while nothing is live the row
shows the newest draft. The outcome names the live version (UNCHANGED, SAVED, MADE_LIVE) or the draft
(DRAFT, DRAFT_EXISTS), with Go's messages. A create's outcome is `SAVED` or `DRAFT` naming the live
version, which is 0 for a draft (Go's answer; see the ledger).

### 8.12 Routes

| Method, path | Permission | Answer |
|---|---|---|
| `GET /api/ingestions` | view | 200 `IngestionListResponse` `{ingestions, nextCursor?, hasMore}`; filters `applicationCode`, `clientId` (id or identifier, 404 when unknown), `q`, `status` (`ACTIVE`/`PAUSED`), `kind`, `after`, `limit` (0..200); reach applied |
| `POST /api/ingestions` | create | 201 `IngestionResponse` with `save`; `live` default true, a draft without promote; the client resolved after the permission (400 `CLIENT_REQUIRED`, 404 `CLIENT_NOT_FOUND` "Client not found: <ref>", the identifier lower-cased, trimmed) |
| `GET /api/ingestions/{id}` | view | 200 `IngestionResponse` |
| `PUT /api/ingestions/{id}` | update | 200 `IngestionResponse` with `save`, the saved definition's warnings added |
| `DELETE /api/ingestions/{id}` | delete | 204 |
| `POST /api/ingestions/{id}/pause`, `/resume` | update | 200 `IngestionResponse` |
| `GET /api/ingestions/{id}/versions` | view | 200 `{versions}` newest first, `live` (= the live number), `draft` (above it), `digest` |
| `POST /api/ingestions/{id}/versions` | update, and promote when `live` | 201 `IngestionVersionResponse` with `save` and `warnings` |
| `POST /api/ingestions/{id}/versions/{version}/live` | promote | 200 `IngestionResponse` |
| `GET /api/ingestions/{id}/definition` | view | 200 `application/yaml`: the definition file (§9.4) |
| `GET /api/ingestions/{id}/history` | view | 200 `{entries: [{id, operation, principalId?, principalName?, details, performedAt}], hasMore}` from the audit log (entity `Ingestion`), newest first, `limit` (default 50, ≤ 200), `offset` |
| `GET /api/ingestions/{id}/failures` | view | 200 `{failures, nextCursor?, hasMore}`; `after`, `limit`, `undismissed` (Go's `ParseBool`), `category` |
| `POST /api/ingestions/{id}/failures/{failureId}/dismiss` | update | 200 `IngestionFailureResponse` |
| `GET /api/ingestion-source-kinds` | view | 200 `{kinds}`: the seven built-ins (not `custom`) with `builtIn` and `singleOwner`, then each live runtime kind that is not built in (`singleOwner` true, `description?`, `requiredPermission?`, `settings?`); no reach |

The lockfile's request validation applies (huma's checks; this port answers them 400 `VALIDATION`
where huma answers 422): required fields, `Target` refusing other fields, the `status` and
`category` enums, `limit` bounds, `version` ≥ 1. A definition is then read strictly from the body's
`name`, `keepFailedPayloads`, `source`, `split`, `target` (400 `INGESTION_INVALID` with the reader's
words). `IngestionResponse` field order and `omitempty` are Go's: `id, applicationId,
applicationCode, clientId, clientIdentifier, code, status, version, latestVersion, name,
keepFailedPayloads?, source, split, target, managedBy?, runtimeNotice?, save?, warnings?, config
{key?, status, problems?, updatedAt?}, notices, latestNotice?, latestNoticeAt?, createdAt,
updatedAt`. `config` shows an entry's settings only to a holder of update (§8.7). `runtimeNotice` is
`no runtime carries this kind` for a live ingestion (active, a live version) whose run kind no live
runtime carries, else, for a polled one no runtime has held for a lease and two minutes, `not
running: no runtime has held it since <RFC 3339>` (§15.2, by the database's clock and the configured
lease). `notices`/`latestNotice*` are §8.9's.

The set routes are §10.6, the config and secrets routes §11.7, the test routes §13.4, the trace
routes §14.4.

### 8.13 `FC_INGESTION_ENABLED`

Default false for fc-server, true for fcdev (unless set), Go's defaults. On, the routes of §8.12,
§10.6, §11.7, §12.7, §13 and §14.4 are mounted and, in platform mode, the retention sweep and the
unheld count run (§15.3); off, none is, so each route answers 404 as an unknown route. `GET /api/config/platform` and
`/api/public/platform` answer `features.ingestion` with the value (the console shows its ingestion
pages only then). The permissions, roles, event types and tables exist either way.

### 8.14 An application's type (Go `d061e387`)

`PUT /api/applications/{id}` takes an optional `type` (`APPLICATION` or `INTEGRATION`, anything else
400 `APPLICATION_TYPE_INVALID` "type must be APPLICATION or INTEGRATION"). To an integration is always
allowed; to an application is refused with 409 `APPLICATION_TYPE_IN_USE` "application <code> owns N
ingestion(s); delete them or move them to another application first" while it owns any, and then
nothing else of the update is saved. `application:updated` keeps its data `{applicationId, name}`:
Go also writes `type` and `previousType` there, which Go's own catalogue schema
(`additionalProperties: false`) does not admit (ledger, slice 2).

## 9. Slice 3: the definition file

Source: Go `file.go` (`File`, `ParseFiles`, `File.YAML`, `AllClients`), its tests, the file-form tests
of `event_target_test.go` and `config_test.go`, and `go.yaml.in/yaml/v3` v3.0.6 (the version Go's
`go.mod` pins), whose decoder, resolver and emitter this port follows.

### 9.1 The file (`IngestionFile`)

`{application, client, code, active?, definition}`: the fields the API takes to create an ingestion,
without what the platform adds (id, versions, times, the owning set). `application` is a code,
`client` an id or identifier, or `*` ([`IngestionFile#ALL_CLIENTS`]): every client there is when a
set is applied, whatever its status. `active` is `null` when the file does not say (§10.4).

The JSON form (`toJson`, `fromJson`; Go `File.MarshalJSON`/`UnmarshalJSON`), which a set archive
holds: the definition's own fields beside `application`, `client`, `code` and `active` (only when
said), keys in a map's order (sorted, Go's byte order). Reading it checks the identity's types with
Go's words (`code: json: cannot unmarshal number into Go value of type string`, `active: … of type
bool`), refuses anything that is not an object (`a definition is an object`), and reads every other
field as the definition, strictly (§3.3). Go reads the four identity fields from a map, so with two
of them wrong either may be reported; this port names the first of application, client, code,
active.

### 9.2 Reading YAML (`IngestionFile.parseFiles`, `GoYaml`)

Every YAML document of a stream, one at a time as Go's `yaml.Decoder` reads them (an error in a
later document is found only after the earlier ones are taken); an empty document (or `~`) is
skipped; the error names the document (`document 2: …`, counting from 1). Each document is decoded
into Go's `any` as go-yaml v3 decodes it, then (for a mapping) its `clients` expanded and its source
unflattened, then written as `encoding/json` writes it and read as §9.1's JSON form. The syntax is
read by snakeyaml-engine (on the classpath through `jackson-dataformat-yaml`); composing the events
into nodes and decoding them is go-yaml's own code, ported:

- **Scalars** (`GoYaml.resolve`): `true`/`True`/`TRUE`, `false` alike are flags; `~`, `null`, `Null`,
  `NULL` and the empty plain scalar are null; `yes`, `no`, `on`, `off`, `y`, `n` are **text** (YAML
  1.2, not 1.1); a whole number is what Go's `strconv.ParseInt(s, 0, 64)` reads with every `_`
  removed (`0777` octal, `0o17`, `0x1F`, `0b101`, `1_000`, `+12`), then `ParseUint` (above int64),
  then a float of the pattern `[-+]?(\.[0-9]+|[0-9]+(\.[0-9]*)?)([eE][-+]?[0-9]+)?` (`08` is the float
  8; `1e400`, out of range, is text); `.inf`, `-.inf`, `.nan` are floats `encoding/json` refuses
  (`json: unsupported value: +Inf`); no sexagesimal (`1:30` is text); a timestamp
  (`2001-12-14`, `2001-12-14t21:59:43.10-05:00`, `2001-12-14 21:59:43.10`, by Go's four layouts, the
  day checked against the month) is a time, written as RFC 3339 text (`2001-12-14T00:00:00Z`).
  A quoted or block scalar is text. An explicit tag is held to (`!!int abc`: `yaml: cannot decode
  !!str \`abc\` as a !!int`; `!!float 1` is the float 1; `!!binary` is decoded base64); the
  non-specific `!` resolves as plain; an unknown tag (`!foo bar`) keeps the text.
- **Mappings**: a key given twice is refused by its text (`yaml: unmarshal errors:\n  line N:
  mapping key "x" already defined at line M`; `"1"` and `1` clash); `<<` merges a mapping, an alias of
  one or a list of them, the mapping's own keys winning, then earlier merges over later ones; a
  mapping whose keys are not all text decodes to a map `encoding/json` writes only when each key is
  text, a whole number or a time (`json: unsupported value: jsontext: object member name must be a
  string within "/source" after offset N` otherwise); a list or map as a key is refused.
- **Anchors and aliases**: an alias names the latest anchor of that name, **an earlier document's
  included**; a collection that contains an alias of itself is refused (`anchor 'x' value contains
  itself`); an unknown alias is refused; aliasing is bounded by go-yaml's ratio (`document contains
  excessive aliasing`, a billion laughs refused); anchor names are libyaml's (letters, digits, `_`,
  `-`).
- **Directives and limits**: `%YAML` other than 1.1 is refused (`yaml: found incompatible YAML
  document`, go-yaml's rule); flow nesting or block indentation beyond 10,000 levels is refused by the
  reader (`yaml: line N: exceeded max depth of 10000`), a value nested beyond 10,000 by the JSON writer
  (`exceeded max depth`); a document nested beyond 1,000 levels is decoded on a thread with a 512 MiB
  stack (`GoYaml.onDeepStack`). No size limit (Go has none); a stream is decoded strictly as UTF-8
  (`document 1: yaml: invalid leading UTF-8 octet`).

Then, per document that is a text-keyed mapping:

- **`clients`** (`expandClients`): `clients: [acme, globex]` gives one definition per client, in the
  order listed, each with that client (as written) and everything else the same; `clients: "*"`
  gives one whose client is `*`. Refused: `client and clients: give one or the other`; anything
  but a non-empty list or `"*"` (`clients: a list of client ids or identifiers, at least one, or "*"
  for every client`); an entry that is not text or is blank (`clients[n]: a client id or
  identifier`); `*` in a list (`clients[n]: "*" is every client, written alone (clients: "*"), not
  in a list`); the same client twice, compared trimmed and lower-cased (`clients[n]: <as written> is
  listed twice`).
- **A flat extension source** (`unflattenSource`): a source whose `kind` is text and not one of the
  eight built-in kinds becomes `{kind: custom, type: <kind>, settings: {every other field}}`, or
  `{kind: custom, type: <kind>, config, …}` when it names a config entry (anything beside `config`
  is kept for validation to refuse); `kind: custom` is read as it is.

### 9.3 Writing YAML (`IngestionFile.yaml`, `GoYamlEmitter`)

Fields in a fixed order: `application, client, code, name, active` (only when the file says),
`keepFailedPayloads` (only when on), `source, split, target`; an extension's source flat (its type as
the kind, its settings beside it, sorted), a reference to an entry flat (`kind: mix`, `config: k`).
Each value is Go's JSON of it read as YAML nodes (object key order kept, a key given twice kept): a
string is `!!str` (a literal block when it holds a line break), a number `!!int` or `!!float` by its
JSON text, then go-yaml's encoder and emitter (indent 2, no line folding): the tag is dropped when the
plain text resolves to it, and text that would read as something else (`"true"`, `"123"`, `""`,
`"2001-12-14"`) is double-quoted; the emitter's analysis picks plain, single-quoted, double-quoted
(escapes as libyaml writes them: `\t`, `\x01`, `\u0085`→`\N`, `\U0001F600` for any character beyond
the BMP, and every character of a value that starts with a BOM) or literal (`|`, `|-`, `|+`, `|2`
when it starts with a space or a break); a key longer than 128 bytes or holding a break is written
`? key`; an empty list or map is `[]` / `{}`; a stream whose last value keeps its trailing breaks
ends `...`. Reading the output gives the same file.

Refused, as Go refuses it (`IngestionFile.RenderError`): an extension's source with no settings. Go
holds a stored one's settings as a missing map, which its flat form cannot write (`marshalTagged` of
a nil map); this port cannot tell a missing map from an empty one and follows the stored form.

### 9.4 The export route

`GET /api/ingestions/{id}/definition` (view, the ingestion's reach): 200, `Content-Type:
application/yaml`, the file of §9.3 with the client written by its identifier (it ports between
environments) and `active` the state the ingestion is in. 404 `INGESTION_NOT_FOUND`, 403 out of
reach, as the other by-id reads. A definition that does not render answers 500 `MARSHAL`
"definition does not render" (Go's answer).

Nothing compares or hashes the YAML a server writes: the export is for people and `fcdev`, a set
archive holds the JSON form (§10.3), a version's digest is of the definition's JSON. Byte identity
with Go's text matters only for a person diffing an export, and holds (§9.5).

### 9.5 Verification against Go

`tools/ingestion-go-vectors/gen-files.sh` builds Go's `file.go` with the model and go-yaml v3.0.6 from
the local module cache in a scratch module and writes `go-file-vectors.jsonl.gz`: 1,691 files (the
Go tests' files; 160 YAML scalars, quoted forms, tags and numbers put into a name, a port, a batch
size, a duration, a flag, an extension setting, `active` and `code`; keys given twice; anchors,
aliases and merges; directives; empty and several documents; tabs, CRLF, a BOM, control characters
and invalid UTF-8; flow and block nesting to 10,001; a billion laughs; every `clients` shape; flat
sources) with what `ParseFiles` answers and what `YAML` writes for each file read; 2,422 writes (every
definition the model vectors parse, and 125 strings that need quoting, a block or a complex key, as a
value, a key and a name); and two large files (1,000 and 20,000 settings) by digest.
`IngestionFileGoVectorsTest` holds this port to every one, but for the deviations the ledger lists
(slice 3), each counted so that a fix or a new difference shows.

## 10. Slice 3: sets

Source: Go `set.go`, `set_repository.go`, `set_test.go`, `operations/set_apply.go`,
`operations/set_release.go`, the set events of `operations/events.go`, `api/sets.go`, the set shapes
of `api/dto.go`, `api/sets_pg_test.go`; `docs/ingestion-design.md` section 5.

### 10.1 The model (`IngestionSet`)

A set (`ins_…`, `ing_sets`) is a named group of ingestions applied together from definition files;
it owns what it applied (`managed_by` on each) until it is released, and an owned ingestion is
read-only meanwhile (409 `INGESTION_SET_OWNED`, §8.10; pausing and resuming stay). A name is
`^[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?$`. An apply (`isa_…`, `ing_set_applies`) records `archive_uri`
(the archive's sha256, hex), `summary` (`{items, files, goingBackTo?, changes}`), `applied_by`,
`applied_at`; the newest 10 ([`IngestionSet#MAX_APPLIES`]) are kept.

A change (`SetChange`): `{application, client (identifier), code, action, ingestionId?, changed[],
warnings?}`, `action` one of `CREATE` (not there: created, owned), `CHANGE` (owned and different: the
next live version), `ADOPT` (there, made by hand: taken in, changed if it differs), `UNCHANGED`,
`REMOVE` (owned and no longer listed: deleted). `changed` names, in a file's order, `name`,
`keepFailedPayloads`, `source`, `split`, `target` (by their JSON: a default written out is a
change, `Definition#changedFields`), then `active` when the file says another state, or `live` for a
draft (nothing live) that reads the same.

### 10.2 The repository (`IngestionSetRepository`)

By name; names by ids; the list by name with how many ingestions each owns; the applies newest first
(`applied_at`, then id); one apply; inside the transaction: the sets' lock
(`pg_advisory_xact_lock(hashtext('ingestion-sets'))`, Go's, so a Go and a Java server on one database
wait for each other), insert, touch, and record an apply, which deletes the applies beyond the newest
10 and answers their archive digests. `IngestionRepository#listManagedBy`: a set's ingestions by
client and code. A summary that does not read is a corrupt row (500 `CORRUPT_ROW`).

### 10.3 The archive (`IngestionSet.Archive`, `SetArchiveStore`)

What an apply was given: `{set, applyId, appliedAt (RFC 3339 with nanoseconds, Go's time), appliedBy,
goingBackTo?, items (§9.1's JSON form), files [{path, content}]}`, written as Go writes it and stored
under the sha256 of those bytes, so Go and Java store the same archive under the same digest. The
store is the platform's artifact store (`FC_FN_ARTIFACT_STORE`, `file://` or `s3://`), under its own
name `ingestion_set_archives` beside the function artifacts (`ArtifactBlobStore#delete` removes one
blob). Without a store (`SetArchiveStore.none()`), an apply that would record itself and every read of
an archive answer 500 `INGESTION_SET_ARCHIVE_UNAVAILABLE`; a dry run works.

### 10.4 Apply (`ApplySet`)

One transaction (`TxOperation`): the shape (400 `INGESTION_INVALID`: `name` "must be lowercase letters,
digits and '-', at most 64"; each item as a create checks it, at `items[n].<field>`, with
`application` and `client` required); then, unless a dry run, the sets' lock; then each item planned
in order: its application (cached per item text), its client (`clt_` id as given, an identifier
trimmed and lower-cased; for `*` every client by identifier, which needs a caller that reaches every
client: 403 `SCOPE_FORBIDDEN` `client "*" is every client, which needs a caller that reaches every
client (anchor tier)`), the client's and the application's reach, the same application, client and
code twice (400 `INGESTION_INVALID` `items[n].code is also item m's, for the same application and
client`), what exists, the authoring checks of a save (§8.10) and the target. A refusal keeps its kind
and code and says where: `items[n]: ` (and `client <identifier>: ` for an every-client item). Then
the action (§10.1); an ingestion another set owns stops the whole apply (409 `INGESTION_SET_OWNED`
`ingestion <code> is owned by set <name>; release that set first`). Then the removals: what the set
owns that no item planned, each in reach.

A dry run, or an apply where everything is `UNCHANGED`, answers there, writing nothing. Otherwise:
the set is created if new; each item written with its event (create: a live first version, paused
when the file says `active: false` or, saying nothing, when its source names a config entry, owner
ruling 2026-10-29; change or adopt: the next live version when the definition differs or nothing is
live, the state when the file says one, the owner; an unchanged adoption emits `managed`, anything
else `updated`); each removal deleted (`deleted`); the archive put in the store (inside the
transaction: when it cannot be kept, 500 `INGESTION_SET_ARCHIVE_UNAVAILABLE` "what the apply was
given could not be kept in the set archive; nothing was applied", and nothing is); the apply recorded
and the set touched; `set:applied`. Every write's audit row records Go's command
`setAuditCommand {name, items, files, dryRun, goingBackTo?}` (the archive holds the definitions).
After the commit the forgotten archives are deleted from the store (a failure is a WARN).

The items' versions are made live without the promote permission, as Go makes them.

### 10.5 Release (`ReleaseSet`)

400 `INGESTION_SET_NAME_INVALID` for a bad name; the sets' lock; 404 `INGESTION_SET_NOT_FOUND`
"Ingestion set not found: <name>"; every owned ingestion in reach, or nothing is released; each let go
of (owner cleared, nothing else) with `managed`; `set:released`. A set that owns nothing answers 0.
The set row stays.

### 10.6 Routes (`IngestionSetApi`)

| Method, path | Permission | Answer |
|---|---|---|
| `GET /api/ingestion-sets` | view, a caller at anchor tier and not application-scoped (else 403 `INGESTION_SET_ANCHOR_ONLY`) | 200 `{sets: [{id, name, ingestions, createdAt, updatedAt}]}` by name |
| `PUT /api/ingestion-sets/{name}` (`?dryRun`) | `platform:ingestion:set:apply` | 200 `IngestionSetPlanResponse` `{name, dryRun, applyId?, changes}`; body `{items: [IngestionSetItem], files?: [{path, content}]}` |
| `GET /api/ingestion-sets/{name}/applies` | as the list | 200 `{applies: [{id, set, appliedAt, appliedBy?, goingBackTo?, items, files, changes}]}` newest first; 404 `INGESTION_SET_NOT_FOUND` |
| `GET /api/ingestion-sets/{name}/applies/{applyId}` | as the list | 200 `{set, applyId, appliedAt, appliedBy, goingBackTo?, items, files}`; 404 `INGESTION_SET_APPLY_NOT_FOUND` "the set does not keep apply <id>" (forgotten, or the archive lost); 500 `INGESTION_SET_ARCHIVE_UNAVAILABLE` "the set archive could not be read; try again" |
| `POST /api/ingestion-sets/{name}/applies/{applyId}/reapply` (`?dryRun`) | set apply | 200 as the apply, with that apply's items and files, `goingBackTo` the apply (`*` resolved again) |
| `POST /api/ingestion-sets/{name}/release` | set apply | 200 `{name, released}` |

An item is `{application, client, code, active?, name, keepFailedPayloads?, source, split, target}`,
its definition read strictly (400 `INGESTION_INVALID` `items[n]: <reader's words>`). Files: at most 500
(the lockfile's `maxItems`: 400 `VALIDATION`), each path 1 to 300 bytes (400
`INGESTION_SET_FILES_INVALID` `files[n].path: must be 1 to 300 characters`), at most 2,000,000 bytes in
all (`files: at most 2000000 characters in all`) — which the request body limit (1,000,000 bytes here,
huma's 1 MiB in Go) reaches first on both platforms. The request validator gained `maxItems` (huma's,
checked before the items).

### 10.7 Events

| Type | Subject, group | Data | Emitted by |
|---|---|---|---|
| `platform:ingestion:ingestion:managed` | the ingestion's | `ingestionId, code, managedBy?` (absent once released; Go writes `null`) | an unchanged adoption; a release, per ingestion |
| `platform:ingestion:set:applied` | `platform.ingestion-set.<id>`, `platform:ingestion-set:<id>` | `setId, name, applyId, goingBackTo?, created, changed, adopted, removed` | an apply that changed something, after its ingestions' events |
| `platform:ingestion:set:released` | as above | `setId, name, released` | a release |

Catalogued with Go's schemas (153 platform event types; 155 with slice 4's, §11.8).


## 11. Slice 4: config entries and the secrets an ingestion binds

Go `config.go`, `config_schema.go` (`CheckSettings`, `KindSchema`, `SchemaOf`), `secrets.go`
(`SecretNamesOf`), the read half of `secretfetch.go`, `operations/config.go`, `api/config.go`,
`api/secrets.go`; the reserved section of platform config (`platformconfig.md` §1.3). Ledger:
`docs/go-mirror/2026-11-21-ingestion.md`, "Slice 4".

### 11.1 The entry (`ConfigEntry`, `ConfigEntries`)

A source that names an entry (`{kind, config: true | "<key>"}`, §2.7) keeps its settings in platform
config: application = the ingestion's application's code, section `ingest` (`ConfigEntries.SECTION`,
which platform config reserves), scope `CLIENT` at the ingestion's client, property = the key
(`config: true` is the ingestion's own code). One entry may serve several ingestions of one
application and client. A row of the section that is a `SECRET` is not an entry: it reads as
INVALID ("the entry is a secret value; an ingestion's settings are a PLAIN entry holding a JSON
object") and its stored form is not kept. A `GLOBAL` row of the section is never an entry.

Reads (`ConfigEntries`, over the routed pool): `entry(app, client, key)`; `resolve(app, client, code,
def)` (no read for inline settings); `missingSecrets(app, client, names)`: the names with no `SECRET`
value in the application's `secrets` section at the client (no global fallback, a `PLAIN` row does not
count: where the runtime's fetch looks), in name order, each once; `namingConfig(applicationId,
clientId, key)`: the ingestions of that application and client whose live or latest saved version
names the key (by the key as a JSON string, or by `config: true` with the ingestion's code; the key
`"true"` is not `config: true`), in id order; `configNamed(i)`: the live version's definition and key
when it names one, else the latest saved version's, else none; `resolveListed(items)`: for the
runtime API's poll, every entry read once, an ingestion naming one given its effective definition and
left out while it is not runnable (a runtime never sees a reference).

### 11.2 The effective definition (`ConfigEntries.apply`, Go `ApplyConfig`)

| The definition | The entry | Status | Definition answered |
|---|---|---|---|
| holds its settings | (not read) | INLINE | itself |
| names an entry | none | MISSING | the reference |
| names an entry | its value makes a valid definition | SET | the effective definition |
| names an entry | anything else, a `SECRET` row included | INVALID, with problems | the reference |

The value is read as `encoding/json` reads it into `map[string]json.RawMessage`: not JSON, not an
object, `null`, trailing data, or nested deeper than 10,000 is `config` "must be a JSON object: the
kind's settings, and optionally targetUrl". `targetUrl` is taken out: text is the delivery URL, `null`
is none, anything else `config.targetUrl` "must be text: the delivery URL". `kind` or `config` in the
value is `config.<name>` "is not a setting: the definition names the kind and the entry". A lone
surrogate escape reads as U+FFFD. Then:

- a built-in kind: the settings plus `kind` are read strictly as an inline source (§3.3). A failure is
  one problem at `config` that never quotes the value: a wrong type is `settings.<path> must be of
  type <Go type>` (`settings.credential.name must be of type string`, `settings.headers.0 must be of
  type ingestion.Header`: Go's field path, with list indices and map keys), an unknown field `settings
  has an unknown field "<name>"`, anything else `the settings do not fit the kind: a field has the
  wrong type or shape`;
- an extension kind: the value is the settings object, each value as Go's `any` (a number beyond a
  float64 is `encoding/json`'s error at `config`);
- the delivery URL: an event target takes none (the entry's is ignored); else exactly one of the
  definition and the value gives it: both is `target.targetUrl` "is given in the definition and in
  the config entry: give the delivery URL in one of them", neither "is required: give the delivery URL
  in the definition or as targetUrl in the config entry";
- the effective definition is validated (§4, the source address guard included); its problems follow
  the URL's.

`warnings()` of a SET are the effective definition's own (an sftp source that checks no host key);
`redacted` (§8.7) hides them. An entry nested deeper than 500 (Jackson's read limit) is resolved on a
thread with a deep stack. Held to Go by `IngestionConfigGoVectorsTest` (§11.8).

### 11.3 Where the definition is read against its entry

The real read replaces slice 2's stand-in everywhere: every save's authoring check (§8.10: an INVALID
entry refuses the save with its problems prefixed `(config entry <key>) `; a live version whose entry
is not runnable is judged as a first save), the get and list answers' `config` and `warnings`
(redacted for a caller without update, §8.7), resume's readiness (§11.5), a set apply (an item naming
an INVALID entry is refused with the entry's problems; a MISSING one is a `CONFIG_MISSING` warning on
the change, and a create that does not say `active` is paused), and the config routes (§11.7).

### 11.4 The settings of an extension kind (`SettingsCheck`, `Re2`)

`IngestionRuntimeKinds.schemaOf(kind)` is the field list of the runtime report `liveKinds` keeps for
the kind, when it parses (§2.8's `SettingField.parse`); unchecked while no live runtime reports the
kind with fields. `secretNamesOf(src)`: for an extension kind with a schema, only the settings typed
`SECRET` name a secret; otherwise every text setting (the authoring check keeps the cautious count).

`SettingsCheck.check(fields, settings)` (Go `CheckSettings`), problems at `config.<name>`, `INVALID`:
first each setting the kind does not have ("is not a setting of the kind"), in Go's key order; then
each field in reported order. Not given, `null`, or blank text (Go's white space) except for
`MULTILINE` is "is required" when required without a default. Otherwise by type (a type the
platform does not know checks nothing):

| Type | Refused with |
|---|---|
| `TEXT` | not text "must be text"; not matching "must match <pattern>" |
| `MULTILINE` | not text "must be text" |
| `INTEGER` | not a whole number (a fraction, beyond ±1e18, text not `-?[0-9]{1,18}`) "must be a whole number"; outside `min`/`max` (Go `ParseInt`) "must be <min> to <max>", "must be at least <min>", "must be at most <max>" |
| `BOOLEAN` | "must be true or false" |
| `DURATION` | not an ISO duration (§2.6) "must be a duration such as PT30S"; outside the bounds as `INTEGER` |
| `URL` | not an http(s) URL with a host (Go `url.Parse`) "must be an http or https address" |
| `SECRET` | not text "must be a secret's name, such as api-password" |
| `CHOICE` | "must be one of <choices joined by ', '>" |
| `LIST` | not a list "must be a list of text"; too few or many "must hold <bounds> items"; an item not text "item <n> (<Go %v>) must be text", not matching "item <n> (<text>) must match <pattern>" |

`rule`, when given, replaces the plain message (not the list bounds). A pattern is matched whole
(`^(?:p)$`) as Go's `regexp` (RE2) reads it: `Re2.compile` parses it with Go's syntax rules and writes
the language as a Java pattern (literals as code points, classes as explicit ranges, Go's `\s`, `.`
without `\n`, case folding by Go's simple-fold orbits, `^`/`$`/`\b` as Go means them). A pattern Go
does not compile is not checked (Go leaves it to the runtime); one this reader does not read (none in
the vectors) is not checked either; a match that needs more than 2,000,000 reads of the text is left to
the runtime instead of holding the request.

### 11.5 Resume's readiness (`ResumeIngestion`)

Inline settings: not checked. A reference: MISSING is 409 `INGESTION_CONFIG_NOT_SET` "the config entry
<key> is not set for client <id>; set it before resuming", INVALID the same with "is not valid"; then
the secrets `secretNamesOf` the effective source names that have no value (`missingSecrets`): 409
`INGESTION_SECRET_MISSING` "the secrets the ingestion binds are not set for client <id>: <a, b>; set
each on the platform config page (application <app>, section secrets, client <id>, type SECRET) before
resuming". Names only, never a value.

### 11.6 Writing and deleting an entry (`SetIngestionConfig`, `DeleteIngestionConfig`)

`SetIngestionConfig` (audit command `SetConfigCommand {id, value, secrets?, secretFields?}`, with
`value`, `secrets`, `secretFields` masked in the audit row):

1. Validate (before anything is read): `ID_REQUIRED`; `value` required (400 `INGESTION_CONFIG_INVALID`);
   each `secrets` name a valid secret name ("secrets: <name> is not a secret name (lowercase letters,
   digits and '-')"), each `secretFields` path a dotted setting path ("secretFields: <path> is not the
   path of a setting, such as password or auth.clientSecret"); each value neither the mask nor blank
   (`SECRET_VALUE_MASKED`, `SECRET_VALUE_REQUIRED`) nor a reference no allow-list entry could admit
   (`SecretReferences.precheckWrite`), each refusal `<which>: <message>` with its code.
2. Load with reach (a set-owned ingestion is not refused: the entry is the environment's part of it);
   the key `configNamed` gives, else 400 `INGESTION_CONFIG_NOT_NAMED` "the ingestion's source holds
   its settings inline; name an entry with source.config first".
3. Each secret value through `SetProperty.validSecretValue` for its row (owner: the ingestion's
   application and client): an external reference outside the allow-list is `SECRET_REFERENCE_NOT_ALLOWED`.
4. `secretFields`, in path order: the name is the one the value gives at the path, else the one the
   current entry has there, else `<key>-<path in kebab case>`; it is written into a copy of the value
   (plain text for an extension kind, `{"name": …}` for a built-in one); a name given two different
   values is "secrets: <name> is given two different values".
5. The value is stored as Go's `json.Marshal` of a `map[string]any` writes it (keys sorted at every
   level, numbers as float64, HTML characters escaped).
6. Judge it against every ingestion naming the key (`namingConfig`, and this one): each one's live and
   latest-saved definitions that name the key are read against the new value; INVALID problems are
   collected, each message prefixed `ingestion <code>: `; for an extension kind with a schema the
   settings are checked (§11.4), without one a `SCHEMA_UNCHECKED: no live runtime reports the settings
   of <type>, so the value was not checked against them; the runtime checks it before it builds the
   route` warning (once per type); a delivery URL the value gives is resolved as a target; the caller
   must be allowed to save it over the live version under the old value (§8.5; a supplied secret is the
   author's own when it has no value yet or an ingestion of the entry binds it now). Any refusal names
   the ingestion. Then each supplied secret the new value does not bind is "secrets.<name>: not a
   secret this entry uses" (the first only). All problems refuse together: 400 `INGESTION_INVALID`.
7. Write: without secrets, the entry row (`PLAIN`, the description kept) with `config-set`; with
   secrets, refused first with 400 `ENCRYPTION_NOT_CONFIGURED` when no key is configured, then one
   transaction: the entry row and each secret row (`SECRET`, sealed, application's `secrets` section at
   the ingestion's client), each with its `platform-config:property-set` event naming it (never a
   value), `config-set` as the rollup.

`DeleteIngestionConfig` (audit `DeleteConfigCommand {id}`): load with reach, the key (400
`INGESTION_CONFIG_NOT_NAMED`), the entry (404 `INGESTION_CONFIG_NOT_FOUND` "the config entry <key> is
not set"); deleted with `config-deleted` naming every ingestion that names it (now MISSING). No
definition is judged: update is enough.

### 11.7 Routes (`IngestionConfigApi`)

| Method, path | Permission | Answer |
|---|---|---|
| `GET /api/ingestions/{id}/config` | view | 200 `IngestionConfigResponse` |
| `PUT /api/ingestions/{id}/config` | update | 200 `IngestionConfigWritten`: the GET's answer plus `ingestions` (every ingestion checked) and `warnings?` |
| `DELETE /api/ingestions/{id}/config` | update | 200 `IngestionConfigDeletedResponse` `{key, ingestions}` |
| `GET /api/ingestions/{id}/secrets` | view | 200 `IngestionSecretListResponse` |

`IngestionConfigResponse` = `key?, status, problems?, updatedAt?, value?, valueHidden?, schemaChecked,
secrets?`. Inline: `{"status":"INLINE","schemaChecked":false}`. `value` is the entry read into a
`map[string]any`, for a caller who can update ingestions (`canSeeEntries`), and absent when it is not
an object (or nested deeper than 500); for any other caller an entry that exists is `valueHidden:
true`. `schemaChecked` is true for a built-in kind, and for an extension's while a live runtime reports
its fields. `secrets` (an updater only): for an extension kind the settings its schema types `SECRET`,
for a built-in kind the secret slots of the effective source while runnable: `{field, name?, set,
updatedAt?}` where `set` says the secret has a `SECRET` value at the client and `updatedAt` is its
time, RFC 3339 to the second. Never a value.

`IngestionSecretListResponse` = `{secrets: [{name, bound, fetches: [{runtimeId, version,
principalId?, lastFetchedAt, fetchCount}]}], namesHidden?}`: a reference's names are withheld from a
caller who cannot update (`{secrets: [], namesHidden: true}`). Otherwise the names `secretNamesOf`
gives for the effective live source (none while nothing is live or the entry is not runnable), in
name order, each `bound: true`, then names a runtime fetched under an earlier live version (`bound:
false`), each with its fetch rows (`ing_secret_fetches`, newest first; the runtime API writes them).

### 11.8 Events

| Type | Data | Emitted by |
|---|---|---|
| `platform:ingestion:ingestion:config-set` | `ingestionId, code, key, settings[]` (the value's top-level names, `targetUrl` included), `ingestions[]` | a write |
| `platform:ingestion:ingestion:config-deleted` | `ingestionId, code, key, ingestions[]` | a delete |

On the ingestion's subject (its history). Go's `config-set` also carries `secretsSet` (the names a
write set; `null` when none), which Go's own catalogued schema (`additionalProperties: false`) does
not admit; this port leaves it out and the secrets' own `property-set` events name them. 155 platform
event types.

### 11.9 Verification against Go

`tools/ingestion-go-vectors/gen-config.sh` copies Go's `config.go` (its pure part) and
`config_schema.go` into the scratch module of §6 and writes
`server/src/test/resources/ingestion/go-config-vectors.jsonl.gz`: 8,845 definitions read against an
entry (every valid inline source of the model vectors turned into a reference and an entry, then each
field of the entry given each wrong value, removed, joined by an unknown one; the URL in either, both,
neither; `SECRET` rows; values that are not objects; deep and out-of-range values; Go's own tests'
cases) with Go's status, key, problems, effective definition and warnings; 2,289 settings checks
(every field type and constraint over 70 values, several fields at once, reports that are not field
lists); 14,283 pattern and text pairs (207 patterns at the RE2 and Java regex edges). 
`IngestionConfigGoVectorsTest` holds this port to every answer: the effective definition byte for byte,
every problem word for word (the words of a number beyond a float64 compared without the number), every
pattern refused where Go refuses it and matching where Go matches. Known: the integer `-0` reads as `0`
(§3, one vector each).

## 12. Slice 5a: the runtime API (register, poll, leases, reports, state)

Source: Go `runtime.go`, `lease.go`, `release.go`, `report.go`, `activity.go`, the write half of
`failures.go` (`StripNUL`), `kinds.go`'s `rememberRequirements` and `decodeCarried`, `repository.go`'s
`WithLease`, the queries of `ingestion_runtime.sql`, `ingestion_fairshare.sql` and
`ingestion_reads.sql` these use, `runtimeapi/api.go` and `dto.go` (poll, release, report, state),
`auth.RequireIngestionRuntime`, and `internal/server`'s `FC_INGESTION_LEASE_SECONDS` with
`CheckIngestionLease`. Slice 5b adds the jobs, events, secrets and test-connection calls (§12.10).

### 12.1 The contract (`IngestionRuntime`)

The contract version is **2**; the platform serves 2 and the one before it (1). A poll naming any
other is 426 `CONTRACT_VERSION_UNSUPPORTED` "contract version N is not supported; the platform serves
1 to 2", `details: {maxContractVersion: 2, minContractVersion: 1}` (Go's map, in key order), and
registers nothing. Additive changes do not bump it: a newer runtime may add a field anywhere in its
poll or report and it is ignored (the lockfile's `PollRequest`, `ReportRequest` and their items admit
other properties: Go's `RelaxRequestBodiesDeep`).

### 12.2 Who may call

Every runtime route requires, in this order (403 each, Go's codes and words):

1. `platform:ingestion:runtime:operate` (`PERMISSION_REQUIRED` "permission required: …"); the seeded
   `platform:ingestion-runtime` role grants it and nothing else does;
2. a service account (`INGESTION_RUNTIME_SERVICE_ACCOUNT_REQUIRED`; a user, or no principal type);
3. at anchor tier (`INGESTION_RUNTIME_ANCHOR_REQUIRED`; a client- or partner-tier account);
4. bound to no application (`INGESTION_RUNTIME_APPLICATION_BOUND`: not all applications and a
   non-empty list; an account with no list passes whether it holds every application or none).

Such an account reaches every client and every application (owner ruling R1): one fleet runs the
whole platform's ingestions and the fair share spreads them over its instances. Its requests are
answered for that reach (`runtimeReach`), never confined to a narrower one.

**A runtime is the runtime id it sends.** All runtimes of a fleet hold the same kind of credentials;
the platform tells them apart by `runtimeId` (and, when sent, `instanceId`, §12.4), not by the
account. A runtime cannot read, write, report on, renew or release what another runtime id holds;
nothing stops a runtime account from sending another runtime's id, which Go does not prevent either
(ledger, slice 5a, decisions).

### 12.3 The poll (`IngestionRuntimeRepository#poll`)

`POST /api/ingestion-runtime/v1/poll` `{runtimeId, contractVersion, kinds?, builtinKinds?, url?,
instanceId?}`, one transaction, timed by one clock (§12.6):

1. the runtime's row is read and locked (`FOR UPDATE`); the instance guard (§12.4) may refuse here,
   before anything is written;
2. the row is upserted: `kinds` (as Go writes `[]RuntimeKind`: `kind`, then `description`,
   `requiredPermission`, `settings` when set), `builtin_kinds` (`null` when the poll sent none; the
   built-in kinds this platform knows of those it sent, without `custom`, unknown names or
   repeats), `contract_version`, `url`, `instance_id` (also `null` when none was sent), `last_seen_at`
   now, `left_at` cleared; `first_seen_at` only on insert;
3. each extension kind's declared permission is remembered (`ing_kind_requirements`, the first report
   of a kind in the poll; built-in and unnamed kinds not), so it holds while no runtime reporting the
   kind is live (§8.6);
4. the live ingestions are read: active, a live version, a client that is `ACTIVE`, in id order; a
   row that does not read is left out (logged), never stopping the poll;
5. each one that names a config entry is given its effective definition (§11.2), and left out
   (not listed, leased or counted) while the entry is missing or invalid;
6. the lease section, one poll at a time (`pg_advisory_xact_lock(hashtext('ingestion-leases'))`, Go's
   key; a Go and a Java platform on one database serialise together; always after the runtime row's
   lock): see §12.5;
7. the answer: every shared (not single-owner) live ingestion of a kind the runtime carries, and the
   polled ones whose lease it now holds.

What a runtime carries is `SourceKinds.carriedKinds(kinds, builtinKinds)` (§2.2): an undeclared
`builtinKinds` is the v2 baseline, a declared one exactly those built-ins (an empty list: none),
plus every extension kind reported. A runtime never gets, leases or is counted for a kind it does not
carry.

The answer (`PollResponse`, field for field Go's): `asOf` (the time it was answered as of, six
fractional digits), `leaseFor` (the lease as ISO 8601, `PT3M`), `ingestions` (`RuntimeIngestion`:
`id, version, clientId, clientIdentifier, applicationCode, code, name, source, split, target,
keepFailedPayloads`; the live version's effective definition in Go's JSON, never a config reference),
`tests` (§13.4), `traces` (the open trace windows of the ingestions listed, §14.5; left out when none
is open).

### 12.4 The instance guard

`instanceId` (`^[A-Za-z0-9-]{8,64}$`, new on every start of a runtime process) is optional. A runtime
is live at `now` when it polled within one lease and has not said goodbye since
(`last_seen_at > now − lease` and `left_at` null or before `last_seen_at`). A poll naming an instance
while **another** instance is stored for the runtime id and that runtime is live is refused: 409
`RUNTIME_ID_IN_USE` "runtime id <id> is in use by another live process", and writes nothing (not
`last_seen_at`, not a lease). A poll naming none is not checked and stores none. A goodbye frees the id
at once. A release naming an instance other than the stored one is refused the same way (no liveness
condition: an imposter cannot release another process's leases).

The row lock decides two processes polling as one id at once **when the id has a row**: exactly one is
accepted. For an id never seen there is no row to lock, and both first polls may be accepted (the
row's insert decides, not a lock; Go has the same gap); from the next poll on, the instance not stored
is refused.

### 12.5 Leases, fair share and placement

A lease (`ing_leases`, one row per polled ingestion) is held by a runtime id until `expires_at`. Taking
or renewing one is one statement (Go's `IngestionLeaseClaim`): it succeeds for the holder of an
unexpired lease (a renewal: `acquired_at` kept) or for anyone once it has expired or there is none
(`acquired_at` now); it always ends one lease from now and clears `released`. Two runtimes racing for
one ingestion are serialised on its row, so exactly one affects it. A lease is **held** (state, reports)
while it has not expired, released or not: a released lease still belongs to its holder, who may be
finishing its last batch, and passes on only when it expires.

| State at T (A the holder) | A claims | B claims | held by A | held by B | A's release | B's release |
|---|---|---|---|---|---|---|
| none | taken | taken | no | no | 0 | 0 |
| held (ends after T) | renewed | refused, unchanged | yes | no | 1, ends at T | 0, unchanged |
| released, ends after T | renewed, released cleared | refused | yes | no | 1 | 0 |
| expired (ends before T), released or not | taken anew | taken | no | no | 1, end kept | 0 |
| ends at T | taken anew | taken | no | no | 1 | 0 |

In the lease section of a poll, per kind of polled (single-owner) ingestion:

- **live carriers**: the runtimes that polled within one lease (after `now − lease`, not after `now`),
  have not left since, and carry the kind, the asker included; a runtime whose stored kinds do not
  read is left out (logged);
- **share** = ⌈polled of the kind ÷ live carriers of it⌉ (a kind no live runtime carries counts one);
- **returning**: a runtime that was not live before this poll (new, silent for a lease, gone with a
  goodbye) claims at most min(share, ⌈polled ÷ carriers seen within the recent window⌉) **new**
  leases of a kind in this poll; renewals are not capped. After an outage longer than a lease every
  runtime returns at once, and the first would otherwise count only itself;
- **avoid**: a polled ingestion this runtime reported `FAILED` or `FAILING` within the unhealthy
  cooldown, while another live carrier of the kind has not: neither renewed nor claimed. One every
  live carrier has failed stays where it is. A runtime has one state per ingestion, the latest:
  `STARTED` again is not avoided;
- **rescue**: an ingestion another runtime reported failing within the cooldown and this one has not:
  renewed or claimed beyond the share, so one avoided elsewhere is never left unheld because every
  healthy runtime is at its share.

Order: renew what it holds that it rescues; renew the rest it holds while under its share; claim
unleased ones under the share (or rescued ones beyond it), unless capped or avoided; then every lease
of the runtime not renewed or claimed in this poll is marked released (it expires as it would, and
only then passes on: a lease is never handed over directly).

`POST /api/ingestion-runtime/v1/leases/release` `{runtimeId, instanceId?, ingestionIds (≤ 1000),
goodbye}`, one transaction, runtime row then lease lock: the named leases the runtime id holds end
now (one already expired keeps its earlier end) and are marked released, and their count is answered
`{released}`; one it does not hold, or that does not exist, is ignored and not counted. `goodbye` sets
`left_at` now: the runtime stops counting as live at once, for shares and the guard. Never 404 (a
runtime reads a 404 as a platform without the call); a runtime id never seen is 200 `{released: 0}`
and no row is created.

### 12.6 Time

Every decision about a lease is made as of one instant read once per transaction: the database's
`now()` in production (replicas whose clocks disagree still agree on who holds what), a test's own
time otherwise; to the microsecond. A time a runtime sends (a failure's `at`, a window's `from` and
`lastPollAt`) more than **5 minutes** ahead of it is recorded as it.

### 12.7 Routes (`IngestionRuntimeApi`) and reports

| Method, path | Group | Answer |
|---|---|---|
| `POST /api/ingestion-runtime/v1/poll` | API_WRITE | 200 `PollResponse`; 409 `RUNTIME_ID_IN_USE`; 426 |
| `POST /api/ingestion-runtime/v1/leases/release` | API_WRITE | 200 `ReleaseResponse`; 409 `RUNTIME_ID_IN_USE`; 400 `RELEASE_TOO_MANY` (behind the schema's `maxItems`) |
| `POST /api/ingestion-runtime/v1/report` | API_WRITE, body ≤ `FC_INGESTION_REPORT_MAX_BYTES` | 204 |
| `GET /api/ingestion-runtime/v1/state/{ingestionId}/{key}?runtimeId=` | API_READ | 200 `StateValue`; 404 `INGESTION_NOT_FOUND`, `STATE_NOT_FOUND` "nothing is stored under that key"; 409 `LEASE_NOT_HELD` |
| `PUT /api/ingestion-runtime/v1/state/{ingestionId}/{key}?runtimeId=` | API_WRITE | 204; 404 `INGESTION_NOT_FOUND`; 409 `LEASE_NOT_HELD`; 400 `STATE_VALUE_TOO_LONG` |

`LEASE_NOT_HELD` is "runtime <r> does not hold the lease of ingestion <i>". State (`ing_state`) is a
polled source's small values (watermark, cursor): only the holder of an unexpired lease reads or
writes them; the lease row is locked while a value is written, so it cannot pass on in between; the
value stays for the next holder. `key` and `runtimeId` are `^[A-Za-z0-9._:-]{1,100}$`; a value is at
most 4,000 characters (code points, not bytes).

**A report** `{runtimeId, routes? (≤ 2000), metrics? (≤ 2000), failures? (≤ 500), tests? (≤ 20)}`,
one transaction. Checked first, in Go's order, each 400 refusing the whole report: a window must end
at or after it starts and last at most a day (`REPORT_WINDOW_INVALID` "a window ends after it starts
and lasts at most a day: <ingestionId>"); a failure's category is `payload` (also when absent) or
`rejected` (`REPORT_FAILURE_CATEGORY_INVALID`, behind the schema's enum); a test answer's step is at
most 500 characters (`REPORT_STEP_TOO_LONG` "a step of test <id> is longer than 500 characters").
Then each entry about an ingestion that does not exist (or does not read), that the caller does not
reach, or whose polled source the runtime id does not hold the lease of, is **ignored**, not refused:
a runtime that lost its lease may still be reporting the batch it finished. Shared sources have no
lease and are recorded. Recorded:

- a route state (`ing_route_states`, one per ingestion and runtime id: version, `STARTED | FAILING |
  FAILED`, error ≤ 2000, now);
- an exchange window (`ing_exchange_metrics`, keyed by ingestion, runtime id and window start; sent
  again it **replaces** the counts, never adds; `window_secs` the whole seconds of the window; `polls`
  clamped to 0..2³¹−1; `created_at` when the platform first wrote it);
- a failure (`ing_failures`, a new `ifl` id: version, kind `REJECTED | NOT_DISPATCHED | SOURCE | AUTH`,
  category, message ≤ 2000, `afterRecords` (0 when absent), the excerpt ≤ 2048 kept **only** for an
  ingestion that keeps failed payloads, `occurred_at`, `created_at` now). A `rejected` one is a notice
  on the ingestion until dismissed (§8.9).

NUL characters in an error, a message, an excerpt or a kind are dropped (Postgres refuses them, and
one would fail the whole report). A report's test answers are recorded in the same transaction
(§13.4); an answer's outcome outside the five is 400 `REPORT_TEST_OUTCOME_INVALID` (behind the
schema's enum).

What a runtime may send is bounded as Go bounds it, by the lockfile and the handlers: the counts
above; `kinds` ≤ 100 (a kind `^[a-z0-9][a-z0-9-]*$` ≤ 50, description ≤ 500, permission ≤ 200),
`builtinKinds` ≤ 50, `url` `^https?://[^\s]+$` ≤ 500, `runtimeId` and `instanceId` as above; bodies ≤
1,000,000 bytes (a report ≤ 4 MiB by default). Go does not bound, and neither does this port: the length
of an `ingestionId` in a report or release (only the body bounds it), a kind's `settings` (stored as
sent), the number of distinct runtime ids or kind names a fleet may register (rows of `ing_runtimes`
and `ing_kind_requirements`; slice 7's retention prunes runtimes unseen for a week), or how often a
runtime reports.

### 12.8 Settings (`IngestionRuntimeSettings`)

Read once at startup, whether or not the routes are mounted:

| Variable | Default | Meaning |
|---|---|---|
| `FC_INGESTION_LEASE_SECONDS` | 180 (unset, unparseable or ≤ 0) | how long a lease lasts without a renewal, and how long after its last poll a runtime is live (the poll, the runtime notice, the source kinds, the settings check); **below 120 the server does not start** ("FC_INGESTION_LEASE_SECONDS=N is too short: a lease is at least 120 seconds (the runtime polls every minute and must stop a single-owner route before its lease ends)") |
| `FC_INGESTION_UNHEALTHY_COOLDOWN` | `10m` (unset, unparseable or not positive) | a Go duration: how long a failing route keeps an ingestion away from the runtime that reported it |
| `FC_INGESTION_RECENT_WINDOW` | `10m` | a Go duration: the fleet a returning runtime's claims are capped by |
| `FC_INGESTION_REPORT_MAX_BYTES` | 4,194,304 (unset, unparseable or ≤ 0) | the largest report body; larger is 413 `BODY_TOO_LARGE` |
| `FC_INGESTION_JOBS_MAX_BYTES` | 10,485,760 (unset, unparseable or ≤ 0) | the largest jobs request body (§13.1; up to 1,000 records, about 10 KB each at the most); larger is 413 `BODY_TOO_LARGE` |

### 12.9 What the pages read, and verification

`IngestionRuntimeRepository#routeStates` (one per runtime id, by runtime id; a status this build does
not know is a corrupt row) and `#activityOf` (exchanges over the last day and week by window start,
the newest window with an exchange, the newest poll end, the newest failure kept) are Go's
`ListRouteStates` and `ActivityOf`. Go's routes do not answer them; its pages do, and the pages are
not ported. The operator routes that show what runtimes report (§8.6: the runtime notice, the source
kinds, the settings check of §11.4) read what a real poll writes.

`tools/ingestion-go-vectors/gen-runtime.sh` copies Go's declarations word for word into the scratch
module of §6 and writes `server/src/test/resources/ingestion/go-runtime-vectors.jsonl.gz` (1,542
cases): contract versions −3..6 and the 426's words, the fair share over 0..40 polled and −1..12
runtimes, liveness over three leases and last-seen and goodbye times around their edges, the
clock-skew clamp, `StripNUL`, `knownBuiltins`, `CarriedKinds` over reported and declared kinds, and
`leaseFor`. `IngestionRuntimeGoVectorsTest` holds this port to every answer.

## 13. Slice 5b: jobs, events, the secret hand-out, test connection

Go `jobs.go`, `secretfetch.go` (the write and the metrics), `testrequest.go`, `runtimeapi/jobs.go`,
`events.go`, `secrets.go`, the test rendering of `runtimeapi/api.go`, `api/tests.go`. Ledger:
`docs/go-mirror/2026-11-21-ingestion.md`, "Slice 5b".

### 13.1 The jobs call (`IngestionRuntimeApi#createJobs`, `RuntimeJobs`, `IngestionRecords`)

`POST /api/ingestion-runtime/v1/ingestions/{id}/jobs?runtimeId=` (API_WRITE, body ≤
`FC_INGESTION_JOBS_MAX_BYTES`), `{records: [{payload, payloadContentType?, messageGroup?, externalId?,
correlationId?, subject?}]}` (≤ 1,000 records; a record has only these fields: any other, such as
`targetUrl` or `clientId`, is 400 `VALIDATION`; a field beside `records` is ignored). Answer 200
`{kind: DISPATCH_JOB | EVENT, created, results: [{index, id?, error?, existing?}]}`, one result per
record in order. In this order, each refusal answering the whole request:

1. the caller is a runtime (§12.2); the ingestion exists (404 `INGESTION_NOT_FOUND`) and is live (409
   `INGESTION_NOT_LIVE` "ingestion <id> is paused or has no live version"); the runtime id has polled
   reporting the ingestion's kind (409 `RUNTIME_KIND_NOT_CARRIED` "runtime <r> has not reported that it
   carries kind <k>; it must poll first");
2. the target resolves as at save, from the effective definition (§11.2): an entry that is missing or
   invalid is 409 `INGESTION_CONFIG_NOT_READY` "the ingestion's config entry <key> is <status>; it runs
   once the entry is valid"; a target that no longer resolves (a pool suspended, an event type
   archived) is the resolver's code and words as 409 (`INGESTION_TARGET_INVALID`); a connection gone
   since is 409 `INGESTION_TARGET_INVALID` "target.connection: the connection no longer exists";
3. each record is checked on its own (`IngestionRecords.problem`, Go's words, first problem in this
   order): `payload is required`; `payloadContentType` ≤ 100, `messageGroup` ≤ 200 characters; an
   `externalId` that Go's `TrimSpace` empties is `externalId may not be blank`; `externalId`,
   `correlationId` ≤ 100, `subject` ≤ 500 (characters are code points; "<field> is longer than <n>
   characters"). A refused record answers `error` and makes nothing; the others go on;
4. the payloads are prepared (`DispatchJobLifecycle#prepare`, with `FC_PAYLOAD_TABLE_WRITES` on: held
   in the database, or offloaded to the payload store above `FC_PAYLOAD_OFFLOAD_MIN_BYTES`, **before**
   any transaction opens). A refused payload answers `PAYLOAD_TOO_LARGE: …`, `PAYLOAD_NOT_TEXT: …` or
   `PAYLOAD_STORE_UNAVAILABLE: … send it again later` in the record's `error`. With the switch off
   nothing is refused for its size beyond the request's own cap (Go's §9.7 note);
5. one transaction (`IngestionRuntimeRepository#withJobKeys`): for a polled source the runtime's
   unexpired lease row is read `FOR SHARE` (409 `LEASE_NOT_HELD`), so a takeover waits for the jobs to
   commit; the client is `ACTIVE` (409 `CLIENT_NOT_ACTIVE` "client <id> is <STATUS>: its ingestions take
   no jobs"); each record's `externalId` is claimed in `ing_job_keys` (`ON CONFLICT DO NOTHING`, one
   statement after another in code point order, so two requests sharing keys wait on each other; the
   order is stable, so of two records of one request with the same key the earlier makes the job); a
   record whose key another request or an earlier record holds answers that job with `existing: true`
   and makes nothing; the others are inserted, each with its payload row in the same statement. A
   refusal is answered before anything is written; a failure rolls back every key and job.

A job is the ingestion's own: kind `EVENT` (the ingest default), the target's code, URL (the entry's
when the definition leaves it out), mode, `dataOnly`, the resolved pool, the connection (so pausing it
holds the job) with the connection's service account signing, else the target's service account, else
unsigned; the ingestion's client; source `ingestion:<application>:<code>`; metadata `ingestionId` and
`runtimeId`; the record's payload (content type `application/json` by default), message group,
external id, correlation id and subject. The delivery URL is not guarded beyond `http(s)://` (the
Java ruling, §8.8); Go's `NewJobFromItem` refuses a private or loopback address per record.

**What a refused request leaves.** No job, key or payload row. A payload offloaded in step 4 before a
refusal in step 5 stays in the payload store, referenced by nothing, and expires with the store (Go
leaves the same).

### 13.2 An EVENT target's records (`RuntimeJobs#createEvents`)

The same call, for an ingestion whose target is an EVENT. Steps 1 to 3 as above; then the lease and
the client are checked as for the secret call (§13.3), before the insert and not in one transaction
with it (Go's design: the events go through the event repository's own connection). A record's data
(`IngestionRecords.eventData`): the record itself when its content type is JSON (`application/json`,
`…+json`, none; parameters and case ignored) and it is valid JSON (`encoding/json`'s `Valid`, nesting
to 10,000); else, with the target's `wrapNonJson`, `{"contentType": <type or text/plain>, "body":
<record>}` as Go's `json.Marshal` writes it; else the record's error "the record is not JSON and the
target's wrapNonJson is off". The event: a new id, spec version 1.0, the target's code as type, source
`ingestion:<application>:<code>`, the record's subject (`""` when none), now, the ingestion's client,
the record's message group and correlation id, deduplication id `ing:<ingestionId>:<externalId>`
(else `<type>-<tsid>`). Events whose deduplication id is already stored, or repeats an earlier record
of the request, are not inserted (Go's `dropDuplicates`; the event ingest routes make no such lookup,
§ "payload-store"); the rest go through `EventRepository#ingest`, the path `POST /api/events/batch`
takes (the payload table as there; a refusal is the record's error), and the stream fans them out to
the subscriptions of the type. A keyed record is then answered the earliest stored event of its key,
`existing: true` when that is not its own. Concurrent resends can both pass the lookup and both store,
each answering its own (Go accepts the window: a runtime's retries are sequential); a later resend
answers the earliest.

### 13.3 The secret hand-out (`RuntimeSecrets`, `PlatformConfigRules#fetchBoundSecretForIngestionRuntime`) — security control

`GET /api/ingestion-runtime/v1/ingestions/{id}/secrets/{name}?runtimeId=` (API_READ; `name`
`^[A-Za-z0-9._:-]{1,201}$`). Answer 200 `{value, updatedAt}` with `Cache-Control: no-store` (set on
every answer here). Checks, in order: the caller is a runtime (§12.2); the ingestion exists, is live,
the runtime carries its kind, and for a polled source holds an unexpired lease (a released one counts
until it expires); the client is `ACTIVE`; the ingestion's application is read; the effective live
source (§11.2; 409 `INGESTION_CONFIG_NOT_READY` while its entry is not usable) names `name` among
its secrets, counted cautiously (`SecretSlots.secretNames`: every text setting of an extension's
source, which can only count too many; Go's `SecretNames`) — else 404 `SECRET_NOT_FOUND` "the
ingestion's live definition binds no secret <name>"; a `SECRET` is set at the ingestion's application,
section `secrets`, **at the ingestion's client** (no global fallback) — else 404 `SECRET_NOT_FOUND`
"the secret <name> has no value at the ingestion's client"; a `PLAIN` value there is 400
`NOT_A_SECRET`. The value is decrypted (no app key: 500 `REVEAL`, this port's rule that without a key
no secret is handed out) and, if it is an external reference, resolved for the ingestion's own
application and client (`docs/spec/secret-references.md`): 409 with the reference's code, or 503
`SECRET_REFERENCE_UNAVAILABLE` when the store cannot be reached and the resolver's cache holds no value
fetched within `FC_SECRET_REFERENCE_MAX_STALE`.

It is not a reveal (owner ruling 2026-10-25): no reveal permission, no `aud_logs` row on success.
Each fetch is telemetry instead:

- **success**: an INFO log line `security.ingestion_secret_fetch` (`event`, `outcome=success`,
  `ingestionId`, `applicationCode`, `secretName`, `runtimeId`, `principalId`, `clientId`, `version`);
  `fc_ingestion_secret_fetch_total{outcome="success"}`; the row of (ingestion, name, runtime id) in
  `ing_secret_fetches` created or updated (live version, principal, the database's now, count + 1),
  shown by `GET /api/ingestions/{id}/secrets`. A row that cannot be written is logged and the answer
  stands.
- **refused** (any 4xx, a caller that is not a runtime included): a WARN line with `reason` (the
  code) and `message`; `outcome="refused"`; an `aud_logs` row (`Ingestion`, the ingestion id named,
  `SECRET_FETCH_REFUSED`, `{secretName, runtimeId, reason, message, applicationCode?}`, the
  principal, and the ingestion's client and application once it was read), read in the ingestion's
  history. `applicationCode` is there only when the refusal came after the application was read.
- **error** (any 5xx, the unreachable store included): an ERROR line; `outcome="error"`; no audit row.

The value is in no log line, audit row, fetch row, event or error body. The counter is registered on
the platform's registry (all three outcomes from the start).

**What a runtime account can fetch.** Every runtime account reaches every client and application, and
the routes trust the `runtimeId` a request names (§12.2, Go's design): an account that names the id of
the runtime holding a polled ingestion's lease is handed that ingestion's secrets, and any id that has
polled reporting a kind is handed a shared source's. So any holder of
`platform:ingestion:runtime:operate` (anchor tier, bound to no application) can read every secret that
a live ingestion's effective source binds, of every application and client, by naming a live runtime's
id for a polled source; never a secret no live definition binds, never a value of another application
or client than the ingestion's, never one while the ingestion is paused, a draft or of an inactive
client. Each such read is recorded under the account's principal.

### 13.4 Test connection (`IngestionTestRequest`, `IngestionTestApi`)

| Method, path | Permission | Answer |
|---|---|---|
| `POST /api/ingestion-tests` | `…:test` | 202 `IngestionTestResponse`; 400 `INGESTION_TEST_INVALID`, `INGESTION_INVALID`, `INGESTION_CONFIG_MISSING`, `INGESTION_CONFIG_KEY_UNKNOWN`, the entry's problems; 403; 404 |
| `GET /api/ingestion-tests/{id}` | `…:test` | 200; 403 (scope, application); 404 `INGESTION_TEST_NOT_FOUND` "Ingestion test not found: <id>" |

A request names a saved ingestion (`ingestionId` alone: its definition, reach checked) or a definition
not saved (`application`, `client`, `definition`, and `code` for `config: true`: validated, the client
resolved after the permission check, the scope and application reach checked, and judged by the
authoring rules of a create, §8.5); anything else is 400 `INGESTION_TEST_INVALID` "name either
ingestionId, or application, client and definition". Either way the runtime is given the effective
definition, the entry read when queued: an entry that is not set is 400 `INGESTION_CONFIG_MISSING`
"the config entry <key> is not set for this client; set it (PUT /api/ingestions/{id}/config) before
testing", an invalid one its problems ("(config entry <key>) …"), `config: true` without a code 400
`INGESTION_CONFIG_KEY_UNKNOWN`. A saved definition is held to the source address guard (§4.3) when
tested.

`ing_test_requests` (`itr_` ids): `PENDING` when queued (with the asker), expiring **2 minutes** later.
A poll takes, in its transaction, at most **10** pending, unexpired requests of the kinds the runtime
carries within its reach, oldest first, `FOR UPDATE SKIP LOCKED` (runtimes polling together take
different ones), marks them `RUNNING` with the runtime id and hands them out as `tests: [{id,
expiresAt, ingestion}]`, the ingestion in the contract's form with version 0 and, for a definition not
saved, id `ing_test` and code `test`. One that does not read, or (never queued so) names a config
entry, is taken and not handed out; it expires. A report's answer `{id, outcome, steps, records?,
excerpt?}` is recorded only by the runtime that took the request while it is `RUNNING` and unexpired
(`DONE`, the result, the completion time); any other answer is dropped. The excerpt is kept only for a
definition that keeps failed payloads; NUL is dropped from it and every step. `EXPIRED` is never
stored: an open request at or past its expiry reads as it; an answer does not expire. The response
carries `notice` "no runtime carries this kind" while it is `PENDING` and no live runtime carries the
kind, and leaves out empty steps.

### 13.5 Verification against Go

`tools/ingestion-go-vectors/gen-records.sh` copies Go's `JobRecord`, the field limits, `tooLong`,
`tooLongPtr`, `item`'s switch of refusals, `eventDedupID`, `eventData` and `isJSONContentType` word for
word and writes `server/src/test/resources/ingestion/go-records-vectors.jsonl.gz` (1,072 cases):
content types where `mime.ParseMediaType` and its fallback could differ, 85 payloads over the JSON
grammar's edges and the nesting bound against six content types with and without wrapping, every
field at, below and past its limit in one- to four-byte characters, every white space Go trims.
`IngestionRecordsTest` holds this port to every answer.

### 13.6 What later slices add

The prune of `ing_secret_fetches` with its runtime, of `ing_job_keys` after `JOB_KEYS_RETENTION` (7
days) and of test requests, and the unheld gauge: §15.

## 14. Slice 6: traces

Source: Go `trace.go`, `repository_trace.go`, `operations/trace.go`, `api/trace.go`,
`runtimeapi/traces.go`, the trace parts of `runtimeapi/{api,dto}.go` and `operations/events.go`,
`shared/httptrace`, design `docs/ingestion-trace-design.md`. An operator switches tracing on for one
ingestion for a short window; every runtime that runs the ingestion captures what it does (polls,
exchanges, outbound HTTP calls, errors) and ships the records to the platform, where an operator reads
them. Opt-in, time-boxed, never on by default.

### 14.1 The window and the records (`IngestionTrace`)

A window (`ing_trace_windows`, one row per ingestion ever switched on): `windowId` (`itw_…`, new every
time), `windowSecs` (60, 300 or 900; the default 60, the cap 900), `sampleEverySecs` (1 to 60; default
5), `hardStop`, `enabledBy`, `enabledAt`, `updatedAt`. It is **open** while `hardStop` is after now,
compared when read (the hard stop itself is no longer open), so expiry needs no job. A record
(`ing_trace_log`): `id`, `ingestionId`, `version`, `windowId`, `captureId`, `runtimeId`, `kind` (`poll`,
`exchange`, `http`, `error`), `level` (`info`, `warn`, `error`), `message`, `data` (JSON or none),
`at` (the runtime's time, bounded) and `createdAt` (the platform's). Kind and level are stored text: a
row a newer version wrote may hold a kind this one does not name (§14.7 says what a reader sees of it).

| Setting | Default | |
|---|---|---|
| `FC_INGESTION_TRACE_PICKUP_GRACE` | `2m` (a Go duration; unset, unparseable or not positive is the default) | added to a window's hard stop for a runtime to learn of it |
| `FC_INGESTION_TRACE_RETENTION_DAYS` | `7` (unset, unparseable or not positive is the default) | how long records, and an ended window, are kept (§15.1) |

Both are read once at startup (`IngestionTrace.Settings.fromEnv`); Go reads them at each use.

### 14.2 States and transitions

| State | Switch on (`PUT`) | Switch off (`DELETE`) | A record under its id |
|---|---|---|---|
| never on (no row) | opens a window: 200, `trace:enabled` | 204, nothing written, no event | dropped |
| open | a new window replaces it (new id): 200, `trace:enabled` | hard stop = now: 204, `trace:disabled` | kept if dated no later than the hard stop + 10 s |
| switched off | a new window: 200, `trace:enabled` | 204, nothing written, no event | kept if dated no later than the switch-off + 10 s |
| ran out | a new window: 200, `trace:enabled` | 204, nothing written, no event | kept if dated no later than the hard stop + 10 s |

A refused switch-on (400 `TRACE_WINDOW_INVALID` "windowSecs must be 60, 300 or 900", 400
`TRACE_SAMPLE_INVALID` "sampleEverySecs must be between 1 and 60", 403 for a permission or reach, 404)
changes nothing in any state. Each event is written with its audit row (`EnableTraceCommand`,
`DisableTraceCommand`) in the use case's transaction. The hard stop of a new window is the enable time
plus the window plus the pickup grace, to the microsecond. A paused ingestion, or one a set owns, may
be traced: tracing changes no definition; a paused one is listed to no runtime, so none captures.

### 14.3 Operations (`EnableTrace`, `DisableTrace`)

`EnableTrace` (`TxOperation`): validate (the id, the window and the sample: a zero is the default; they
are checked before the permission, as Go's), authorize (`platform:ingestion:trace:manage`, then
`:trace:view-bodies`: capture records bodies, so whoever starts it must be allowed to read them), then
load with the reach check and upsert the window. `DisableTrace`: `:trace:manage`, load, then lock the
row and end it if open (`hard_stop` and `updated_at` = now); idempotent. Both stamp with the services'
clock.

### 14.4 Operator routes (`IngestionTraceApi`)

| Method | Path | Permission | Status |
|---|---|---|---|
| GET | `/api/ingestions/{id}/trace` | trace:view | 200 `IngestionTraceStateResponse` |
| PUT | `/api/ingestions/{id}/trace` | trace:manage and trace:view-bodies | 200; 400 as §14.2 |
| DELETE | `/api/ingestions/{id}/trace` | trace:manage | 204 |
| GET | `/api/ingestions/{id}/trace-log` | trace:view | 200 `IngestionTraceLogResponse`; 400 `TRACE_TIME_INVALID`, `TRACE_CURSOR_INVALID` |

Every route follows the ingestion's reach both ways (404 `INGESTION_NOT_FOUND`, 403 `SCOPE_FORBIDDEN`
for another client, another application's account refused). The state answer has `live`, `windowId`,
`windowSecs`, `sampleEverySecs`, `enabledAt`, `hardStop`, `enabledBy` (each `null` when never switched
on) and `maxWindowSecs` (900). The log is read newest first by (`at`, `id`), filtered by `kind` (the
lockfile's enum), `runtimeId`, `captureId` (exact), `since`/`until` (inclusive; unix milliseconds or
RFC 3339 as Go's `time.Parse` reads it: capital `T` and `Z`, seconds required, a fraction after `.` or
`,` of any length, an offset of at most 24 hours and 60 minutes), `limit` (default 100, at most 500)
and `cursor` (base64url, unpadded, of `<unix micros>:<id>`; `=` refused, line breaks ignored, as Go's
`RawURLEncoding`). `nextCursor` is set when one more row than the page exists, `null` on the last page.
A record's `data` is its stored JSON written as Go writes a `json.RawMessage` (compacted, `<`, `>`, `&`,
U+2028, U+2029 escaped), or `null`; `redacted: true` (left out otherwise) when something was withheld.

### 14.5 The runtime's side (`IngestionRuntimeApi#traces`, `IngestionTraceIngest`)

The poll's `traces` lists, for the runtime, the open windows of the ingestions its answer lists (a
polled one only to its lease holder, so this follows the answer, not the table), as of the poll's
time, by ingestion id: `ingestionId, windowId, windowSecs, sampleEverySecs, hardStop`; left out when
none is open. `POST /api/ingestion-runtime/v1/traces` (the runtime's service account, §12.2; bodies up
to 1 MiB, Go's pinned batch cap): `{runtimeId, records}`, at most 500 records (the lockfile's
`maxItems`; `TRACE_BATCH_TOO_LARGE` behind it), answered 202 `{accepted, dropped}`; an empty batch is
`{0, 0}`. Dropping is never an error. A record is kept only when all hold, else dropped:

- its ingestion has a window and the record names that window's id (an ingestion that does not exist,
  was never switched on, or was switched on again since, keeps nothing);
- `at` is positive, the kind is one of the four, the capture id is not blank (Go's white space);
- `at`, bounded by the platform's clock (not the database's): more than a minute ahead is clamped to
  the arrival, more than an hour behind is dropped;
- the bounded `at` is no later than the window's hard stop plus 10 seconds.

Nothing checks that the runtime holds the ingestion's lease, carries its kind, or that the window is
open now (Go's rule): a record captured before the hard stop may arrive up to an hour later. Then the
per-ingestion rate cap (a token bucket in each platform process: 50 a second, a burst of one second's
worth; the later records of a batch are the ones dropped; never forgotten, never shared between
instances). A kept record is stored with: the id `itr_<id>` when the runtime's id matches
`[0-9A-Za-z_-]{16,64}` (so a retried batch is stored once: the insert skips an id it holds; one id
twice in one batch is counted accepted twice and stored once, as Go's), else a fresh `itr_` TSID; the
version clamped to 0..2^30; the capture and runtime ids and the message without NUL and with a lone
surrogate as U+FFFD, cut to 100, 100 and 1000 characters; the level `info` unless `warn` or `error`;
the data as sent (`null` and absent are none), the stub `{"truncated":true,"bytes":N}` when its JSON as
sent is over 80 KiB, else with every six-character `\u0000` escape replaced by U+FFFD (textually, as
Go's: inside an escaped backslash this leaves an invalid escape and the batch's insert fails 500);
`createdAt` the platform's clock. The records of a batch go in one statement, `ON CONFLICT (id) DO
NOTHING`, in a transaction (the route is `API_WRITE`).

### 14.6 Events

| Type | Data | Emitted by |
|---|---|---|
| `platform:ingestion:trace:enabled` | `ingestionId, code, windowId, windowSecs, sampleEverySecs, hardStop` | switching on |
| `platform:ingestion:trace:disabled` | `ingestionId, code, windowId` | switching off an open window |

Go's schema has `hardStop` optional; this port always writes it.

### 14.7 What a reader without view-bodies sees (`IngestionTrace#withhold`) — security control

The runtime is trusted to redact what it captures (the platform stores what it is sent, a bound
secret's value included). A reader holding `platform:ingestion:trace:view` but not `:view-bodies` sees,
of each record, Go's `WithholdTraceDetail`:

| Kind | Kept | Message |
|---|---|---|
| `http` | `client`, `request.{method, url (the path only: no scheme, host, login or query), bodyBytes, bodyTruncated}`, `response.{status, bodyBytes, bodyTruncated}` or `null`, `durationMs`, `attempt`, `failure` | rebuilt `METHOD /path -> status` |
| `exchange` | `payloadBytes`, `records`, `jobs`, `outcome` | rebuilt `exchange` or `exchange: <outcome>` |
| `poll` | everything but `error` (keys sorted, values as stored) | kept |
| `error`, or a kind this version does not name | nothing (`data` `null`) | `""` |

The data is read as `encoding/json` reads it into Go's structs (a key matched exactly, else by Go's
case folding; a value of the wrong type anywhere drops the whole of it; `null` keeps a value field and
clears a pointer). `redacted` is true for every http, exchange, error and unknown record, and for a poll
record that had an `error`. **Not withheld (Go's rule, mirrored):** an http record's URL path, client
and failure text; a poll record's message and every field of its data but `error`. A secret a runtime
puts there is shown to every holder of `:trace:view`.

### 14.8 Verification against Go

`tools/ingestion-go-vectors/gen-traces.sh` copies Go's `trace.go`, `httptrace.go`, `envutil.go` whole
and, of `runtimeapi/traces.go`, `runtimeapi/dto.go` and `api/trace.go`, the named declarations word
for word, and writes `server/src/test/resources/ingestion/go-trace-vectors.jsonl.gz` (1,781 cases):
seven kinds (the four, an unknown one, empty, `HTTP`) over 102 data documents (35 URLs, the type and
case-folding edges, HTML characters, duplicates and nesting), stored data at six bounds, cleaned and
cut texts, the version clamp and level default, the clamp at each edge, the record-id pattern, four
rate-cap runs, 52 times, 4 encoded and 28 decoded cursors. `IngestionTraceGoVectorsTest` holds this
port to every answer, byte for byte.

## 15. Slice 7: retention, the unheld count, the metrics

Source: Go `retention.go`, `unheld.go`, the server wiring of `internal/server/run.go`, the unheld half
of `api/tests.go`'s `runtimeNotices`.

### 15.1 Retention (`IngestionRetention`)

| Table | Kept for | Judged by |
|---|---|---|
| `ing_exchange_metrics` | 30 days | `created_at` |
| `ing_failures` | 30 days | `created_at` |
| `ing_test_requests` | a day | `created_at` |
| `ing_job_keys` | 7 days (`JOB_KEYS_RETENTION`) | `created_at` |
| `ing_trace_log` | `FC_INGESTION_TRACE_RETENTION_DAYS` (7) | `created_at`, never the runtime's `at` |
| `ing_trace_windows` | while its hard stop is within the trace retention | `hard_stop` |
| `ing_leases` | an expired lease of an ingestion not running (paused, draft, gone) goes; a running one's stays (its end is when it was last held, §15.2) | `expires_at` |
| `ing_route_states`, `ing_secret_fetches` | while their runtime was seen within 7 days and their ingestion exists | the runtime's `last_seen_at` |
| `ing_runtimes` | 7 days unseen | `last_seen_at` |

A row is deleted when its time is strictly before `now` less the period (the edge itself stays).
The high-volume tables (metrics, failures, test requests, job keys, trace log) go in chunks of 10,000,
at most `FC_INGESTION_RETENTION_MAX_CHUNKS` (500; unset, unparseable or not positive is the default)
chunks a table a sweep; a backlog drains across sweeps. The statements are Go's, in plain SQL (by
`ctid` for the two tables without an id). Nothing prunes `ing_kind_requirements` or `ing_state` (Go's).
The set archive's applies beyond the newest ten go with an apply (§10.2), not here.

### 15.2 The unheld count (`IngestionUnheld`)

A live polled (single-owner) ingestion is **unheld** when no runtime has held an unexpired lease of it
for longer than one lease and two minutes; its time is the later of the end of its last lease and its
`updated_at` (a resume or promote is an update), or `updated_at` alone with no lease row. Not unheld:
a held one, a shared one, a paused or draft one, one of a client that is not active, one whose config
entry is missing or invalid (it runs nowhere by design). Read in one read-only transaction as of the
database's clock (a test's own otherwise), over every live ingestion or the given ids. It feeds:

- the second runtime notice (§8.12), `not running: no runtime has held it since <RFC 3339, whole seconds>`;
- `fc_ingestion_unheld`, the gauge (§15.4), and one WARN line `ingestions unheld` with `count` (a
  number), `ids` (sorted, at most 20) and `more`; nothing logged when none.

### 15.3 The loops (`IngestionHousekeeping`)

Started by `Server.start` in platform mode with `FC_INGESTION_ENABLED` on (Go's gate), one virtual
thread each, stopped before the pool closes: the retention sweep two minutes after start and then
hourly (an INFO line `ingestion retention sweep` with the counts when anything went, a WARN line when a
sweep fails); the unheld count at once and then every minute (a failed count keeps the gauge and logs a
WARN). Neither is leader-gated: the deletes are bounded and idempotent, so several instances are safe
(Go's posture), and the count is a read every instance makes alike.

### 15.4 Metrics (`IngestionMetrics`, on the shared registry)

| Series | Type | |
|---|---|---|
| `fc_ingestion_secret_fetch_total{outcome}` | counter | runtime fetches of bound secrets: `success`, `refused`, `error` (§13.3) |
| `fc_ingestion_unheld` | gauge | live polled ingestions no runtime has held for a lease and two minutes |

These are every ingestion series Go exposes.

### 15.5 End to end

`IngestionEndToEndTest` runs one ingestion's life through the composed server over HTTP: created live,
its secret bound, polled, the secret fetched, a job made, a report, a trace opened, told to the runtime,
a line posted and read, paused and no longer listed.
