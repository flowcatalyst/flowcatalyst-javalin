# Spec — ingestion (`io.flowcatalyst.platform.ingestion`)

An **ingestion** takes data from wherever a system keeps it (HTTP push, SFTP, S3, SQS, RabbitMQ, a
polled table or API, or a source a runtime extension adds), splits each payload into records, and
turns each record into a dispatch job or a platform event. It is the inbound twin of subscriptions.
The ingestor runtime that reads the sources is outside the platform; it talks to the platform's
runtime API.

Source of the behaviour: the Go platform, `internal/platform/ingestion` at `88b1914e`, and its design
`docs/ingestion-design.md`. The port is done in slices; the ledger
`docs/go-mirror/2026-11-21-ingestion.md` lists every Go file and which slice takes it. **This spec
covers slice 1: the schema, the definition model with its validation, and the definition
repository.** Later slices extend it (§7). Rulings that hold for the whole port: ingestion is
internal (operators and applications' service accounts, no client users); vendor sources are
build-time extensions of the ingestor, not built-in kinds; Java loaded into the ingestor runtime is
our own code; an ingestion's secrets are platform-config `SECRET` values and may be external
references (`docs/spec/platformconfig.md`, `docs/spec/secret-references.md`).

Nothing of this slice is wired into `Platform`/`Server`: there are no routes, no permissions and no
feature flag yet (`FC_INGESTION_ENABLED` comes with the routes). The tables exist either way.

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
(`builtInRequirement`); the permission joins the catalogue with the routes.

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
ingestion's. `pool`, `connection`, `serviceAccount` are codes resolved at save by the resolver (a
later slice). A secret is `SecretRef {name}`: `name` or `store:name`, never a value.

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

## 7. Not here (later slices)

The resolver (`resolver.go`: application, client, pool, connection, service account, event type,
the delivery URL guard), the operations and routes with permissions and reach (`CheckReach`,
`CheckAuthor`, `RequireKindPermission`), the definition file (YAML) and sets, config entries and the
effective definition, the runtime API (poll, leases, fair share, report, state, jobs, secrets, tests),
retention, traces, metrics, the pages, the SDKs and fcdev. Each will extend this spec.
