# Port status — living document

> The function service, in one document for a newcomer: `docs/function-service-overview.md`.

> **Go -> Java mirroring is PAUSED (owner, 2026-10-16).** The outstanding Go changes (F20, F21, `fn.dispatch`,
> fcdev, `x-sdk`, requeue-by-filter) and how to resume are in `docs/go-mirror/PENDING.md`.
> Read it before assuming Java matches Go `main`. The payload table (below) was mirrored as the
> owner's exception, and after it the stale-claim takeover, the payload edit, a function's
> `dispatch.create`, the platform-config secrets, external secret references and the whole of
> ingestion, slices 1 to 7, and the owner's three rulings of 2026-11-22 (below); the rest stays
> paused.

Updated whenever a unit lands. A fresh session (human or agent) should be
able to resume from this file + `CONVENTIONS.md` + `docs/backlog.md` +
`docs/process/agent-prompts.md` without re-deriving anything.

## Applications' mail: Go 151 to 155 (2026-12-04)

Ledger `docs/go-mirror/2026-12-04-mail.md`; mirrored on the owner's word that the Java platform is in
use beside Go. **V52..V56** (Go 151 to 155) create the mail tables (`mail_types`, `mail_domains`,
`mail_senders`, `mail_messages` and `mail_deliveries` partitioned by month, `mail_ingest_keys`, and the
controls) and grant the mail batch and the mail-type sync to an existing application-service role.
Not here: ingest, sending, provider callbacks and the operator's routes and pages, which are Go's
(`/api/mail/*` and `/api/applications/*/mail-types/sync` must reach Go). The fan-out needs nothing new.
Migrations: V52, V53, V54, V55, V56.

## Protected resources for applications' MCP endpoints: Go 170 to 172, migrations only (2026-12-04)

Ledger `docs/go-mirror/2026-12-04-mcp-auth.md` (Go `docs/mcp-auth-spec.md`). **V57** (Go 170) creates
`oauth_resources`; **V58** (Go 171) grants `platform:application-service:resources:sync` to an existing
service role; **V59** (Go 172) adds `oauth_oidc_login_states.oauth_resource`. Go's statements byte for
byte, idempotent; jOOQ regenerated. Nothing else is built: the resources sync and list, the `resource`
parameter, metadata clients, the consent page, the discovery document and `iss` are Go's only, and
while this port serves `/oauth/*` resource-bound grants must not exist (route `/oauth/*` to Go).
`Permissions.APPLICATION_SERVICE` (and the `Permission` enum and the seed) now hold every code Go's seed
grants the application-service role, 23 more, among them `resources:sync`, the mail grants, `client-state:view`
and Go's `:config:update` beside `:config:manage`, so `SyncPlatformRoles` no longer strips a grant Go's
migrations make; `PlatformCatalogueTest` checks the list against every grant migration and against Go's list.
Migrations: V57, V58, V59.

## Client lifecycle: Go 137 and 138, and the fan-out's audience rule (2026-12-04)

Ledger `docs/go-mirror/2026-12-04-client-lifecycle-audience.md`; mirrored on the owner's word that the
Java platform is in use beside Go. **V49** (Go 137) creates `app_client_lifecycle_revisions` and its
sequence and grants `platform:application-service:client-state:view` to an existing service role;
**V50** (Go 138) adds `msg_events.audience_application_code`. `FanOut` gives an event with an audience
only to subscriptions whose `application_code` equals it (`Subscription#matchesAudience`); an event
without one fans out as before. Not here: Go's client-state read and the announcement Go's event sink
writes when a client's status or an application's enabling changes, so a change made through this port
is not announced. This rule ships before, or with, the Go release that writes addressed events.
**D9** (Go 139 = **V51**): an application's subscription no longer receives the platform's own events
except addressed to it (`PlatformEvents`, `FanOut`); the sync and a function's
publish refuse other bindings (400 `PLATFORM_EVENT_TYPE_NOT_SUBSCRIBABLE`); V51 moves the existing ones
to the archive under `139_platform_event_type_not_subscribable`. Migrations: V49, V50, V51.
**D11** (no migration): the three field revocations are no longer delivered unaddressed. Go writes each
once as the record (unaddressed: the console's and the platform's subscriptions) and once per
application it concerns, addressed to it; this port's fan-out delivers an application only its copy.
This port has no field identity and writes no revocation. Ship it with the Go release that writes the
copies: with the old fan-out an application would receive the record and its copy, and every
application the record; with this fan-out and an older Go, no application receives a revocation.

## The owner's rulings of 2026-11-22: the application delete, 503s in delivery, the stale-PROCESSING sweep

Ledger `docs/go-mirror/2026-11-22-owner-rulings.md`; each reverses a position this port had recorded.
**Deleting an application deletes its config** ("deleting an application should delete its config";
Go `ebdf116c`): its `app_platform_configs` rows (secrets included) and its config access grants go in
the delete's transaction, `platform:iam:application:deleted` carries `platformConfigPropertiesDeleted`
and `platformConfigGrantsDeleted`, and V48 (Go 091) removes the configuration earlier deletions left
behind and updates the event's seeded schema. An application that owns an ingestion is still refused
by the foreign key, as in Go (500 `DELETE`). **Delivery answers 503 for every internal error** ("yes
to 503"; the rest of Go `2a8cd71e`): `/api/dispatch/process` and `/api/dispatch/settled` answer 503,
never 500, an uncaught exception included, so the router returns the message to the broker instead of
acking it away (R-57). **The stale-`PROCESSING` sweep** ("75 minute sweep"): the scheduler's leader
returns a job `PROCESSING` and untouched for 75 minutes to `PENDING`, every 60 s after the stale-`QUEUED`
sweep, with Go's `last_error` (`fc_scheduler_stale_processing_recovered_total`). Migrations: V48.

## Ingestion, slices 6 and 7: traces, retention, the unheld count, the metrics (2026-11-21)

Spec `docs/spec/ingestion.md` §14, §15; ledger `docs/go-mirror/2026-11-21-ingestion.md` §"Slice 6",
§"Slice 7", §"What the port does not have". Traces: an operator opens a window on one ingestion
(`PUT /api/ingestions/{id}/trace`, trace:manage and trace:view-bodies; 60, 300 or 900 seconds plus
`FC_INGESTION_TRACE_PICKUP_GRACE`), the poll lists the open windows of what it lists, the runtime ships
records (`POST /api/ingestion-runtime/v1/traces`, 1 MiB, 500 records, 50 a second per ingestion, kept
only under the window's id and no later than its hard stop plus 10 s), an operator reads them
(`GET …/trace-log`, newest first, keyset-paged; without trace:view-bodies Go's withholding: no
headers, query, host, bodies, payloads or error text), switches off (idempotent). Events
`platform:ingestion:trace:{enabled,disabled}` (157 event types). Retention (`IngestionRetention`):
Go's periods and chunked deletes, hourly, after `FC_INGESTION_RETENTION_MAX_CHUNKS` and
`FC_INGESTION_TRACE_RETENTION_DAYS`; the unheld count (`IngestionUnheld`) every minute, the gauge
`fc_ingestion_unheld`, its WARN line, and the second runtime notice ("not running: no runtime has held
it since …"); both loops in platform mode with `FC_INGESTION_ENABLED`, not leader-gated (Go's posture).
Lock: 220 paths, 295 operations; every ingestion entry of Go's lock is here. No migration. Open with the
owner: what the withholding does not reach (an http record's path, client and failure, a poll record's
message), the textual NUL replacement that fails a whole batch, records for a window the runtime does not
hold, pruning `ing_kind_requirements`, leader-gating the sweep.

## Ingestion, slice 5b: jobs, events, the secret hand-out, test connection (2026-11-21)

Spec `docs/spec/ingestion.md` §13; ledger `docs/go-mirror/2026-11-21-ingestion.md` §"Slice 5b". The
runtime's jobs call (`POST /api/ingestion-runtime/v1/ingestions/{id}/jobs`, bodies up to
`FC_INGESTION_JOBS_MAX_BYTES`, 10 MiB): each record a dispatch job under the ingestion's own target
(resolved as at save, the connection's account signing), payloads prepared through the payload table
before one transaction that holds the lease row `FOR SHARE`, checks the client and claims the records'
external ids in `ing_job_keys` (idempotent, the first record of a key wins); for an EVENT target an
event each, through the event ingest path with Go's deduplication by `ing:<ingestion>:<externalId>`. The
secret hand-out (`GET …/ingestions/{id}/secrets/{name}`): a name the effective live source binds, at the
ingestion's application and client, references resolved for that owner (503 when the store is down);
`PlatformConfigRules#fetchBoundSecretForIngestionRuntime` beside the private `handedOut`; no audit row on
success but a security log line, `fc_ingestion_secret_fetch_total{outcome}` and an `ing_secret_fetches`
row; a refusal audited `SECRET_FETCH_REFUSED`. Test connection (`/api/ingestion-tests`): queued with the
effective definition, taken by a poll (ten at most, `SKIP LOCKED`), answered by the taker's report,
expiring after two minutes. Lock: 217 paths, 290 operations. No migration. Open with the owner: what a
runtime account can fetch (any live ingestion's bound secrets, by naming a live runtime's id), the
window in which concurrent event resends store twice, the event lease check outside the insert.

## Ingestion, slice 5a: the runtime API's registration, poll, leases, reports and state (2026-11-21)

Spec `docs/spec/ingestion.md` §12; ledger `docs/go-mirror/2026-11-21-ingestion.md` §"Slice 5a". `IngestionRuntimeRepository`: the poll (the runtime row locked and upserted,
the kinds' permissions remembered, the live ingestions with their config entries applied, then under
Go's advisory lock the per-kind fair share, the cap on a runtime returning after a gap, health-aware
placement, renew-and-claim and the release of the rest), the instance guard, the lease release and
goodbye, polled-source state, reports (route states, idempotent exchange windows, failures with the
excerpt rule, NUL dropped, future times clamped), route states and activity; every lease decision
timed by the database's clock. `IngestionRuntimeApi`: poll (426 for an unsupported contract),
`leases/release`, `report` (4 MiB), state get and put, for a runtime's service account only (the
runtime permission, a service account, anchor tier, no application). `FC_INGESTION_LEASE_SECONDS`
(180; below 120 the server does not start), `FC_INGESTION_UNHEALTHY_COOLDOWN`,
`FC_INGESTION_RECENT_WINDOW`, `FC_INGESTION_REPORT_MAX_BYTES`. Held to Go's own answers by a fourth
vector file for the pure rules and by Go's tests, ported test for test, for the rest. Lock: 213 paths,
286 operations. No migration. (Slice 5b, above, took the jobs, events, the secret fetch and test
connection.) Open with the owner: how a runtime is identified (a self-named id), the
new-id race, pruning kind requirements.

## Ingestion, slice 4: config entries and the secrets an ingestion binds (2026-11-21)

Spec `docs/spec/ingestion.md` §11, `docs/spec/platformconfig.md` §1.3; ledger
`docs/go-mirror/2026-11-21-ingestion.md` §"Slice 4". `ConfigEntries` reads the entries a source names
(platform config, section `ingest`, `CLIENT` at the ingestion's client) and computes the effective
definition (Go `ApplyConfig`), replacing slice 2's stand-in everywhere: saves, make-live, the get and
list answers, resume (now also the secrets the entry binds: `INGESTION_SECRET_MISSING`), set applies.
`SettingsCheck` checks an extension kind's settings against the fields a live runtime reports, its
patterns read as RE2 (`Re2`, a reader of Go's regexp syntax that writes a Java pattern of the same
language). `SetIngestionConfig` / `DeleteIngestionConfig` write the entry through the ingestion, judged
against every ingestion naming the key, with the secrets it binds as sealed `SECRET` values in the same
transaction (every value through `SetProperty.validSecretValue`, references held to the allow-list for
the ingestion's application and client). Four routes (`/api/ingestions/{id}/config` get, put, delete;
`/secrets`); events `config-set`, `config-deleted` (155 event types; Go's `secretsSet` left out of the
data, which Go's schema does not admit). Platform config reserves section `ingest`: its generic writes
refuse it (`CONFIG_SECTION_RESERVED`), its values are `***` to a caller who cannot update ingestions.
Held to Go's own answers by a third vector file (8,845 entries, 2,289 settings checks, 13,317 pattern
matches). Lock: 209 paths, 281 operations. No migration. Open with the owner: `secretsSet` (both
platforms' schema), and the deviations the ledger lists.

## Ingestion, slice 3: definition files, the export route and sets (2026-11-21)

Spec `docs/spec/ingestion.md` §9, §10; ledger `docs/go-mirror/2026-11-21-ingestion.md` §"Slice 3".
`IngestionFile`: the definition file's YAML (go-yaml v3's decoding, resolution and emitter, ported:
`GoYaml` over snakeyaml-engine's events, `GoYamlEmitter`) and its JSON form, `clients` lists and
`clients: "*"`, flat extension sources; held to Go's own answers for 1,691 files and 2,422 writes
(`tools/ingestion-go-vectors/gen-files.sh`, `IngestionFileGoVectorsTest`) but the deviations the
ledger lists (YAML 1.1 line breaks, a tab after an indicator, three double-quoted escapes, an alias
name in a flow key, `-0`, a missing versus an empty settings map, syntax error words). `GET
/api/ingestions/{id}/definition` answers the file. Sets: `IngestionSet`, `IngestionSetRepository`,
`SetArchiveStore` (the archives in `FC_FN_ARTIFACT_STORE`, `ArtifactBlobStore#delete` added),
`ApplySet` (plan and dry run, creates, changes, adoptions, removals, `*` for every client, all or
nothing, the sets' advisory lock, ten applies kept), `ReleaseSet`, six set routes; events `managed`,
`set:applied`, `set:released` catalogued (153 event types). The request validator gained `maxItems`.
Lock: 207 paths, 277 operations. Open with the owner: the 500 Go answers for exporting an extension
source with no settings (mirrored), versions a set apply makes live without promote (mirrored), and
sets without an artifact store.

## Ingestion, slice 2: permissions, reach, authoring, resolver, operations, routes (2026-11-21)

Spec `docs/spec/ingestion.md` §8; ledger `docs/go-mirror/2026-11-21-ingestion.md` §"Slice 2". The
fourteen `platform:ingestion:*` permissions and the five `platform:ingestion-*` roles exactly as Go
seeds them (created by the seeder, no migration), the eight event types the operations emit. In
`platform.ingestion`: `IngestionReach`, `IngestionAuthoring` (kind permissions, the route rules R2 and
2026-10-25, runtime identity R4a, bound secrets R4d), `IngestionResolver` (application, client,
target; no delivery-URL guard, by the Java ruling), `IngestionRuntimeKinds` (what the live runtimes
report, read side), `IngestionFailureRepository`, `Resolved`/`ConfigEntries` (a reference answers
MISSING until the config slice). `operations/`: create, update and saved versions deduplicated by
digest with drafts without promote, make live, pause, resume, delete, dismiss a failure. `api/`: the
fourteen routes of Go's lock but the YAML export, behind `FC_INGESTION_ENABLED` (default off, fcdev
on; `features.ingestion` on `/api/config/platform`). An application's `type` changes on update, and an
integration that owns ingestions cannot stop being one. The use-case envelope now passes a
repository's own refusal through (Go `storeFailure`): a concurrent ingestion write is 409, and a
malformed secret reference on a service account or function setting 400 `INVALID_SECRET_REF` (was 500
`PERSIST`). Open with the owner: the delivery-URL guard, Go's `application:updated` data, a draft
create's `save.version`.

## Ingestion, slice 1: schema, definition model, validation, repository (2026-11-21)

Spec `docs/spec/ingestion.md`; ledger `docs/go-mirror/2026-11-21-ingestion.md` (which also lists every
Go file of the ingestion packages and the later slice that takes it). V41..V47 adopt Go 088, 089, 090,
093, 094, 097 and the `ing_*` statements of 114: the sixteen `ing_*` tables exactly as Go has them
(checked line by line against Go's own statements, and a no-op on a database Go migrated). In
`platform.ingestion`: the definition (eight built-in source kinds, an extension's as `custom`, config
references, split, dispatch-job or event target), its strict JSON form read and written as Go's
`encoding/json` does, every shape check with Go's codes and words, the source address guard (Go's
rules; this port had none to reuse), secret slots, the facts of what a save steers, the aggregate with
versions and drafts, and `IngestionRepository` (guarded update, digest by the database, list with
reach). `IngestionGoVectorsTest` holds all of it to Go's own answers (5,072 definitions, 131 hosts,
URLs, durations, floats; `tools/ingestion-go-vectors/gen.sh`). Not wired: no routes, permissions or
`FC_INGESTION_ENABLED` yet (slice 2).

## External secret references (`aws-sm://`, `aws-ps://`), mirrored from Go (2026-11-21)

Spec `docs/spec/secret-references.md`; ledger `docs/go-mirror/2026-11-21-external-secret-references.md`.
A function secret or a platform-config `SECRET` may be a reference to AWS Secrets Manager
(`aws-sm://name-or-arn[#key]`) or Parameter Store (`aws-ps://name`); the platform stores the
reference and resolves it when it hands the secret out (the function host's desired document,
the config secret reveal) through `shared.secretref.SecretReferences`: an allow-list
(`FC_SECRET_REFERENCE_ALLOW`, empty = off, `{app}`/`{client}` scoped entries) checked at the write
and at every resolve, a cache (`FC_SECRET_REFERENCE_TTL` 5m, shared fetches, stale on error up to
`FC_SECRET_REFERENCE_MAX_STALE` 1h, failures remembered 30 s), the `SECRET_REFERENCE_*` codes (409,
503 for `UNAVAILABLE`) and two Prometheus series. A reference is shown where a secret is masked.
New dependency `software.amazon.awssdk:ssm`. The platform's task role needs
`secretsmanager:GetSecretValue`, `ssm:GetParameter` and `kms:Decrypt` on the allowed prefixes before
a reference can resolve in a deployment. Not done: the ingestion runtime's fetch (no ingestion
runtime here yet), the console, the SDKs, fcdev's help text.

## Platform-config secrets and the config gates, mirrored from Go (2026-11-21)

`docs/spec/platformconfig.md` (rewritten); ledger `docs/go-mirror/2026-11-21-platform-config-secrets.md`.
A `SECRET` is sealed at rest in Go's bound v2 form (`encrypted:` + AES-256-GCM with the row's
coordinate as AAD, `encryption.md` §2a), legacy rows re-sealed at start-up by compare-and-set,
and nothing is written or revealed without `FLOWCATALYST_APP_KEY`. Every list, get and PUT
answers `***` for a `SECRET`, for every caller; `GET /api/config/{app}/{section}/{property}/secret`
reveals it (`platform:admin:config:reveal` at anchor tier, held by the new role
`platform:config-secrets-admin`, or `platform:application-service:config:reveal`), `no-store`,
one audit row per reveal or a refusal. The config routes are gated by view/manage or the
application-service counterparts and confined by application and client; a client is named by id
or identifier; the delete is an audited use case (`property-deleted`); list rows carry
`clientIdentifier`; `X-On-Behalf-Of` is recorded. V40 grants the application-service role its
three config permissions (`:manage`, not Go's `:update`). Not done then: the application delete
cascading its config (Go 091; since built on the owner's ruling of 2026-11-22, above), external
secret references (since mirrored, above), the SPA and SDKs.

## A function creates dispatch jobs, mirrored from Go (2026-11-21)

JVM functions only (`docs/spec/function-context.md` §3a; ledger
`docs/go-mirror/2026-11-21-function-dispatch.md`, PENDING C). A manifest declares `dispatches[]`
(`{target, path, connection, pool?}`, the target a function of the same application, refused at
publish otherwise with `DISPATCH_NOT_OWNED`); `ctx.dispatcher().dispatch(DispatchJob)` answers a
`DispatchResult`; the host posts `POST /control/functions/dispatch-jobs`, which makes Go's checks
with Go's codes and writes a `TASK` job through the payload service, carrying the declared
connection (its service account signs the delivery; pausing it holds the job) and pool. No
migration. Wasm/JS guests, the SPA's dispatch list and the SDK helpers are not done.

## The payload table and payload store, mirrored from Go (2026-11-20/21)

The owner's exception to the paused mirror: Go's `feat/payload-table` (hand-off
`docs/java-handoff-2026-11-20-payload-table.md`), in five commits on branch `feat/payload-table`
(`42bcecb8`, `a754ff0a`, `19c0561b`, `a2780822`, `2f219767`), not pushed. Ledger
`docs/go-mirror/2026-11-21-payload-table.md`; spec `docs/spec/payload-store.md`.

- **Schema:** V37 (Go 122): `msg_payloads`, partitioned and kept by the partition manager, and
  `payload_id` on `msg_events`, `msg_events_read`, `msg_dispatch_jobs`. Every database the port
  serves needs it (the platform runs it at start). Go 123 came with the payload edit (V39, below).
- **Readers** accept both shapes whatever the switch says; lists never call the store; delivery
  resolves before the claim and fails a job whose payload is gone (`PAYLOAD_MISSING`).
- **Writers** write the payload table only with `FC_PAYLOAD_TABLE_WRITES=true`, off by default;
  an optional S3 or `file://` store takes payloads over 5 KiB (zstd, one segment per client per
  write).
- **Request caps:** 16 MiB on the three batch ingest routes, twice the largest payload plus
  64 KiB on the two single routes, `413 BODY_TOO_LARGE` everywhere; the outbox processor cuts at
  8 MiB and splits a 413.
- **Health:** `GET /health/payload-store` (no credentials, always 200: `NOT_CONFIGURED`, `UP`,
  `DEGRADED`) and `payload_store` in `/ready`, never a readiness failure. The partition manager
  cleans a `file://` store after the retention plus 35 days; S3 is cleaned by its bucket's
  lifecycle rule, never by the platform.
- **Open with the owner:** bodies of up to 16 MiB are buffered before authentication on five
  ingest routes, with no bound on how many at once (ledger, "Open risk"). Not in this port:
  the ingestion runtime (`dispatch.create` was mirrored afterwards, above). Built afterwards: the stale-claim takeover
  (`docs/go-mirror/2026-11-21-stale-claim-takeover.md`), and the dispatch-job write permissions
  with the payload edit (`PUT /api/dispatch-jobs/{id}/payload`, V38 = Go 085, V39 = Go 123;
  requeue, cancel and complete gated each on its own permission, so tokens minted before V38
  must be minted again: `docs/go-mirror/2026-11-21-payload-edit.md`).

## Event-loop check (2026-09-28)

A javac plugin (module `eventloop-check`, spec `docs/spec/eventloop-check.md`) fails the compile of
`server` and `function-host` when code on a Vert.x event loop makes a blocking call. Its first run
found a real one: the deadline's `cancelQuery()` ran on the API listener's single loop and opened a
new Postgres connection there. It now runs on its own virtual thread. `/ready` read cgroup files on
its loop (now captured once at start), and `TrustedProxies` uses `InetAddress.ofLiteral`.

## Owner rulings implemented (2026-09-25)

The 19 overnight-review questions were ruled one at a time (`docs/backlog.md` §"Overnight
review", `f6e10994`) and built in the owner's order, one commit per ruling, each with its mutants:

- **Router auth** (`eb21ed2a`…`714f3f2d`, spec `docs/spec/router-api-auth.md`): outside dev mode the
  router API needs a platform bearer token. It needs `platform:messaging:router:view` to read and
  `:operate` to change anything. A new `platform:router-operator` role; `viewer` and
  `application-service` get `:view`. The dashboard signs in through the platform (authorization
  code + PKCE, `FC_ROUTER_DASHBOARD_CLIENT_ID`). Mock and seed routes are dev-mode only. The SDKs
  send the token on the in-flight checks. **Deploy order:** the SDK release reaches apps before a
  router that enforces this.
- **Roles** (items 14, 13, 15): nobody hands out platform authority they do not hold (a ceiling on
  `platform:` permissions across role assignment, service-account roles, sync, IdP role mappings
  and role edits); `admin`/`iam-admin` provision service accounts again; only a super-admin may put
  another application's permissions on a role.
- **Sign-in** (items 3, 4, 6): a multi-tenant Entra provider must pin its tenants
  (`oauth_identity_provider_allowed_tenants`, V19, or the mapping's `requiredOidcTenantId`;
  `TENANT_NOT_PINNED`); a sync never applies `passwordHash` to an existing principal (reported in
  `passwordHashIgnored`); `/oauth/authorize` reads the session cookie only.
- **Ingest** (17a): an event of an application's type only from a caller that may sign as it.
- **Small items:** sync-platform is platform only (16); unmapped OIDC domain 404 (8); a version
  still preparing answers 503 + `Retry-After` (12); outbound function HTTP capped at 16 MiB (9);
  idle keep-alive connections close after 75 s, never mid-request (10).
- **APIs/SDKs:** single-flight session refresh in the TS and Laravel SDKs (5); webhook `check()`
  returning a result in Java, TS and Laravel, and function `emit` returning `EmitResult` (11).
- **Parity** (19): allow-list until cutover. The harness gained `!go-expect` for a step Go itself
  fails (its sync 500s).

## Overnight quality + security sweep (2026-09-24/25)

Owner asked for a quality pass overnight: security, duplication, Result-vs-exception use, error
context. Four read-only reviews (auth surface; functions + delivery; Result/exceptions;
duplication/builders) → fixes, each with a test that fails on the old code (mutant run by the
orchestrator, or by the agent and spot-checked). Spec `docs/spec/security-fixes-2026-09-24.md`
(S0–S3); owner questions and deliberate deferrals in `docs/backlog.md` §"Overnight review".

- **Parity pass (2026-09-25, vs Go `73a6918`):** 171 bad steps → 59, and each of the 59 has a
  cause, in `docs/backlog.md` §"Parity corpus against Go 73a6918". The owner decides between
  allow-listing them and retiring the job.
  - The sync routes' long-standing 500 `AUDIT_WRITE`, in both Java and Go, was
    `aud_logs.entity_id` varchar(17). V18 widens it (`f4611623`). V18 was first left out of
    `db/migration.index`, so native images would have skipped it; that is fixed.
  - Go `a8ff165` is ported: a new service account starts with no application access unless the
    create asks for `allApplications`, and only a caller that itself holds all-applications access
    may ask. The create drawer's application access is now a three-way choice: none, all, or one.
- **W6 landed (2026-09-25): Rust functions** — `clients/function-rust` (`flowcatalyst-function`
  crate: ABI types, caller helpers on the shared case table, `handler` whose author function returns
  `Result` — a panic cannot be caught on `wasm32-unknown-unknown` and traps the instance, so
  builders return `Result` too), `examples/function-hello-rust` (committed module, reproducible
  `--locked` build), `fn init --lang rust`, `WasmFunctionHelloRustTest`; docs `functions.md` §8c.
- **W5 landed (2026-09-25): the Wasm/JS plan is complete** — the SPA's create drawer offers WASM, the
  publish drawer takes a `.wasm` for a wasm manifest, `fn validate` pinned for wasm, docs (overview
  §12), and an e2e step that creates, publishes, promotes and calls the JS sample (e2e 55/55 Java).
- **W3 (JavaScript functions) and W4 (Wasm `fc_db_*`) landed**; JS `handler()` now logs an uncaught
  exception and answers a fixed reason (it put the message in the body).
- **S0 (orchestrator):** `Exchange.path()` is the normalised path (dot-segments bypassed router
  basic auth, the profile-only allowlist and per-IP limits); function host refuses identity tokens
  and reads `clients`/`applications` claims as ids (every non-anchor versioned call 404'd, and
  `Caller.clientId()` was wrong for real tokens); audit-log API redacts on read; fcdev upgrade
  follows GitHub's 302 (upgrade + first-use host fetch never worked), requires the checksum,
  writes secret files 0600 atomically; native fcdev's child host gets `--enable-preview` (it
  crashed) — native boot verified; `/index.html` by name is no-cache.
- **S1 (authority gates):** anchor is reach, never authority — every role/credential-issuing
  `requireAnchor` gate also needs a permission (table in the S1 commit); principal sync stays in
  reach, roles must exist and belong to the app, `passwordHash` on an existing principal only for a
  super-admin; OAuth client `principalId` must be an active reachable SERVICE principal; a role
  holds only its own application's permissions. `AuthorityGatesEndToEndTest` runs the attacks.
- **S2 (sessions/tokens):** credential source on `AuthContext`; `/auth/client/*`, factor
  management, change-password cookie-only; `/oauth/authorize` needs a session-kind token for an
  active principal; `client_credentials` only for SERVICE principals; atomic refresh rotation with a
  10 s replay leeway (siblings in the family; reuse after it revokes the family); one safe-redirect
  rule; reset / 2FA-email mail rate-limited.
- **S3 (delivery):** `SigningReach` — a subscription/connection/ingested job may use a service
  account only if the caller could (no "owning application" exemption — review fix); non-anchors
  cannot write platform-scoped events/jobs; duplicate job ids 409; scheduler reads ≤500 B under one
  deadline. Plus: a stored service-PRINCIPAL id (what app sync writes into connections) now resolves
  to its account for the signer and the reach check — sync-written connections had delivered unsigned.
- **Errors/Result:** delivery failures name exception + cause chain; router bugs leave a throttled
  stack trace; unique violation at persist → 409; unverifiable stored secrets are their own outcome,
  logged; OIDC exchange failures carry the IdP's reason; change-password no longer calls a broken
  factor a wrong code; value parsers return `Result`; fcdev `fn` outcomes sealed; JWKS / reconciler
  refusal / Wasm DB-unavailable failures logged; principal sync no longer strips other apps' SDK roles.

## Wasm functions run in the host (W1+W2); W3 + W4 in progress (2026-09-24, night)

`3b44ecc7` (`docs/spec/function-wasm-runtime.md`): `runtime: wasm` loads through the same
reconciler/listener as JVM functions — Endive 1.1.0 (pure-Java Wasm → bytecode) plus the Extism
host SDK ported onto it (new module `extism-endive`, BSD-3, vendored with a NOTICE). One compiled
module per version, an instance pool per version (instances are not thread-safe), deadline stops a
guest via `Thread.interrupt`, `wasmMemoryMb` caps the guest AND the Extism kernel's own memory
(`theKernelsOwnMemoryIsCappedByWasmMemoryMb`), host functions `fc_secret_get` / `fc_emit_event`,
HTTP only through the manifest allowlist. Reactor from clean: server 5265 · function-host 409 ·
fcdev 256 with one intermittent `FnCliEndToEndTest` "no bytes" — same macOS family as `9d1b4e09`:
the fixture probed-and-released an ephemeral fn port that embedded Postgres (also port 0, on
`localhost`) could then take, and the wildcard host bind succeeds beside it. Fixed test-side:
`fcdev` fixtures take ports below the ephemeral range (`TestPorts`). Not pinned by a test — a
1-in-N race cannot be asserted cheaply. **W4 landed** `d7cb3bef` (`docs/spec/function-wasm-db.md`):
`fc_db_query/execute/begin/commit/rollback` over the manifest's `db[]` pools (the same `DbPools`),
a per-call `DbSession` bound as a ScopedValue (tx ids 128-bit random, unreachable from another
call), force-release in `WasmFunction.handle`'s `finally`, millisecond statement timeouts from the
invocation deadline (pgjdbc `setQueryTimeoutMs`), 10 000-row / 8 MiB caps while streaming, SQLSTATE
→ error values, nothing logged; orchestrator re-ran the release, shared-tx-map and no-timeout
mutants (all killed). function-host 464 · fcdev 256 from clean. Backlog: a connection can return to
the pool mid-transaction (JVM and Wasm alike). **In progress:** W3 (JavaScript guest library,
`function-hello-js`, `fn init --lang js`) in a worktree. **Owed:** native fcdev
boot check now that fcdev links Endive (runtime class definition under native-image).

## fcdev 0.9.0: this repo owns the release stream; function host fetched on first use (2026-09-24, later still)

`docs/spec/fcdev-release-0.9.md` implemented (`28cb5e06`):
`VERSION` → `0.9.0`, `UpgradeCommand.DEFAULT_REPO` → `flowcatalyst/flowcatalyst-javalin`,
`scripts/release.sh dev <bump>` / `make release-fcdev`, `release-fcdev.yml`'s `meta` job now fails a
release whose tag doesn't match `VERSION` at that ref. New: a native `fcdev start` with functions on
and no host jar statically resolvable (flag / env / beside the binary / the first-use cache path)
fetches `fc-fnhost.jar` for its OWN version (never "latest"), checksum required
(`UpgradeCommand#fetchOwnFunctionHostJar`, a `Result<Path, FetchError>`); `fcdev upgrade`'s own
fc-fnhost.jar fetch now requires the checksum too. Scope addition mid-unit: the native child-process
branch also now refuses a `java` below feature version 25 (`FnHostLauncher#MIN_JAVA_FEATURE_VERSION`,
checked via `java -XshowSettings:properties -version`) rather than launching it into
`UnsupportedClassVersionError`. **Owner action, two items**: disable the Go repository's own
`release-fcdev.yml` (identical tag prefix + asset names — do not leave both enabled); a developer
still on the Go-built binary sets `FC_DEV_UPGRADE_REPO=flowcatalyst/flowcatalyst` to keep using Go's
releases. `docs/backlog.md` has the full note.

## Audit logs never store secrets; fcdev 0.9.0; native fixes (2026-09-24, evening)

`04688a4f`: one redaction rule (`docs/spec/audit-redaction.md`, shared vectors) applied at the
source — `PlatformSink`, `OutboxSink` (Java SDK apps), the TS and Laravel SDKs (`7dbf3f7f`) — and
as an ingest backstop; fixes the webhook-credential and SECRET-config leaks. Temporary dashboard
**Redact** card sweeps existing rows (SQL-prefiltered, idempotent, audited) — remove later.
**Owner:** rotate the credentials the sweep finds (they are in backups); decide the Go-side patch.
fcdev 0.9.0 (`28cb5e06`): released from this repo (`make release-fcdev`), host jar fetched on
first use, Java < 25 is a warning. Native: picocli config generated on every compile
(`c2dd3070`), `schemas/` + `function/` resources included (`ac6daeec`). Claude.md routing revised
(`32140aa1`). Plan for Wasm + JS functions: `docs/plan/wasm-and-js-functions.md` (awaiting
D1–D5). Reactor green: server 5264 · fcdev 254 · SPA 68 · TS SDK 138 · Laravel 224.

## Cookie hardening; fn init ships the function API (2026-09-24, later)

`d2cf1fc9` (`docs/spec/cookie-hardening.md`): deployed session cookie is `__Host-fc_session`
(reader accepts only it; logout also expires a leftover `fc_session`; **users sign in once after
the deploy**), fc-server refuses `FC_AUTH_ALLOW_TEST_HEADERS=true` without dev mode, and a composed
login test pins `Secure`/`HttpOnly`/`Lax`/`Path=/`/no `Domain`. `b49b67e7`: `fn init` writes the
function API into the project's `lib/m2` (owner: fcdev, not a Maven repository); a test builds a
fresh scaffold with `mvn package`. Reactor green: server 5258 · function-host 355 · fcdev 232.
Owed: native fcdev check of the `fn-init/` resource; SDK release ownership (Go still has split
workflows) and tokens.

## function-host intermittent: root cause found and fixed (2026-09-24)

`9d1b4e09`: tests bound the host on `0.0.0.0:0` and dialled `127.0.0.1`; on macOS (SO_REUSEADDR) a
wildcard port-0 bind lands on a port a `127.0.0.1` harness listener already holds ~1 in 100, and
that listener gets the connection (404, or no bytes). Test-only (Linux refuses the bind; production
uses fixed ports). Every test binds loopback; `LoopbackBindTest` pins it. Loop: 10/10 random-order
runs of the three listener classes clean (was ~1 failure in 8). **Landed after it:** the manifest
parser reports every independent problem with a JSON Pointer (`5aebadee`, spec
`docs/spec/manifest-all-errors.md`; publish still answers the first); check route, `fn validate`
and the SPA editor show them all, attached by pointer. Reactor green from clean: server 5247 ·
function-host 355 · fcdev 231 · SPA 61.

## SDKs regenerated from the Java lockfile; staleness check in CI; manifest aids in build (2026-09-24)

TS and Laravel SDKs regenerated from the lockfile (`797faa7b`; had been generated from Go's spec),
Laravel generator pinned (jane-openapi 7.11.2, require-dev), new CI job `sdks` fails on drift
(`76b522d1`, first GitHub run unobserved). Not released — owner picks the bump. Spec
`docs/spec/function-manifest-authoring.md` (`47bcc60c`): M1 JSON Schema, M2 plan/apply promote +
`POST /api/functions/{address}/manifest/check` + `fn validate`, M3 `fn init`, M4 SPA editor; **M1 + M3
landed `70c390b5`, M2 landed `943119c9`** (promote = plan then apply, one diff implementation shared
with the check route); full reactor green from clean: server 5189 · function-host 353 · fcdev 231 ·
SPA 47. **M4 landed** (`4b1709e8` editor, `6323ec96` embedded SPA, `6a7f8956` e2e step 12: remove the
subscription in the editor → plan says delete → publish → promote → re-validate says no changes);
SPA vitest 60, e2e 54/54 on Java (platform/documentation flaky once — the known flake). Found on
the way: the function API document's subscription `mode` enum lacked `BLOCK_ON_ERROR` (`2b56db82`,
drift test now compares enums). Owner questions: how function authors get `function-api`
(unpublished); SDK version bump.

## Platform config gated by view/manage; invite sign-in recorded; Result<T, E> (2026-09-23, night)

`docs/spec/config-permissions.md` (ruling CFG-PERM-2026-09-23): config reads need
`platform:admin:config:view`, writes and deletes `platform:admin:config:manage` (replaces `update`;
V17 renames existing role rows), anchor no longer passes by being anchor, `SECRET` values unmasked
only for `manage`; the three access-grant routes and their code are gone (table kept until Go is
off). An invite confirm that mints a session writes a `USER_LOGIN` SUCCESS row. New house type
`io.flowcatalyst.sdk.result.Result<T, E>` (CONVENTIONS §8). Teams batch interval defaults to 60 s
(owner sets the IaC). Owed: TS/Laravel SDK regeneration as its own unit (backlog); drop
`app_platform_config_access` after cutover.

## Go catch-up: OIDC client cache shape + skipped-reset logging (2026-09-23, evening)

Go `7ab071c` and `89f1a08` ported (backlog §"Go catch-up owed", with a correction: `invalidate`
was wired; the gap was cross-node rotation, since `sameSecret` compared only whether a secret was present). The OIDC client
cache is per provider, reused only while every shaping field is unchanged; a secret-less provider
logs INFO; a skipped reset request (ineligible, or queued for approval) logs INFO with the
principal id and reason, never the address. Next: the manifest authoring aids.

## Trust model clarified; DNS verification of domain claims removed (2026-09-23, afternoon)

Owner: "tenants can't deploy their own functions. We deploy our own functions that run for our
tenant solutions." The pool-ownership gate was withdrawn before it was built (`fd9752d4`) and TXT
verification of domain claims removed (`10aa6369`, spec `docs/spec/function-domains-no-dns.md`,
V16 drops the two columns; `PUBLIC_HOSTNAME_NOT_CLAIMED`; `fn domain verify` and the SPA's DNS panel
gone; the additive-migrations gate now exempts Java-only tables per statement). A claim is
verified by being made; point the CNAME (or the wildcard) at the load balancer. Server 5164 ·
fcdev 225 · SPA 47 · e2e 54/54 on the rebuilt jar (`972dfeba`). The declared-access-policies
task is deferred (backlog). Next: the manifest authoring aids.

## Package J landed: zone claims, named aliases, alias-prefixed hostnames (2026-09-23)

On `main`: J1 `bc1be581` (a claim covers its zone; claims never nest; verify/release/publish resolve
through the covering claim — and verify now reads the zone's TXT, not the caller's hostname's),
J2 `f8269fba` (any alias name, READY-gated, HTTP-only; `DELETE` alias with `live` protected; retire
refuses an aliased version; `fn promote --alias`, `fn alias`; SPA promote dialog + aliases table —
and `ALIAS_UNCHANGED` no longer compares every alias against live), J3 `f7c453a8` (manifest
`aliasPrefixes`, `fn_routes` V15, desired state `role: alias`, host derives `qa-myapp.zone` → alias
`qa` through the pinned loader, exact hostname always wins), J4 `6a16efe8` (e2e through the UI;
Promote enabled on the live row). Spec `docs/spec/function-zones-and-aliases.md`. Server 5183 ·
function-host 353 · fcdev 225 · SPA 45 · e2e 54/54 on the rebuilt jar. Production needs a wildcard
certificate and a `*.zone` LB rule (owner IaC, `docs/deployments.md`).

Next candidates: the pool-ownership rule for client-owned functions; the manifest authoring aids.

## Function backlog units S/F/U landed; zone claims and alias prefixes ruled (2026-09-22, evening)

On `main` (`82f91318` server, `8ff9270f` fcdev, `512101b2` + `0e253d55` SPA), spec
`docs/spec/function-backlog-2026-09-22.md`: the settings routes declare over live ∪ the newest
published version (`?version=`, `declaredBy`); `GET /api/function-policies` + `updatedAt`;
`GET /api/function-domains/{hostname}`; the publish 400 codes documented (28) and two driven by the
conformance test; stale hosts purged a day after their last heartbeat, from the heartbeat itself;
`fn config set` / `fn secret set` create the function from `manifest.json`; the SPA's config tab
reads `declaredBy` (N+1 gone), the policies page lists in one call, domain deep links resolve.
Server 5135 · fcdev 210 · SPA vitest 41 · e2e 54/54 on the rebuilt jar.
`function-registry.md` §4.3's error table was reconciled with the parser's codes (`5c04fb32`).

**Owner rulings (backlog §"Function domains: zone claims and alias prefixes"):** a claim covers a
zone; alias prefixes opt-in per route; aliases HTTP-only. Draft spec
`docs/spec/function-zones-and-aliases.md` (package J: zones, named aliases, prefixes — only `live`
is a real alias today). Manifest authoring aids (JSON Schema, dry-run route, SPA form + export,
`fn init`) queued behind it. Not scheduled yet.

**Owed:** the function-host intermittent (backlog: h2c and cold start ruled out, a connection
closed early under a full class run remains); owner: push main, ECR vars, S3 perms, SQS retention.

## Test isolation: every test class has its own database; ports are asked for, not probed (2026-09-21)

On `function-service` (`5892b152`, `369bc5b1`, `5c4bd7ac`). `TestPg.dataSource()` is a **router** to
the database of the test class running now — cloned from a migrated template, dropped `WITH (FORCE)`
when the class ends; a JUnit extension auto-registered through `META-INF/services` tracks the class,
so no test opts in and static fixtures stay static. `TestPg.forEveryDatabase` for schema a fixture
creates outside the migrations; `TestPg.databaseName()` for a test that builds its own connection
string (never hardcode `postgres` — it is no longer migrated). Guard tests in `server` and
`function-host` fail if the extension ever stops being registered. **The whole reactor is green under
`-Dsurefire.runOrder=random`** (server ×2, reactor ×3); the random-order family recorded below
(`StreamEventsTest`, `OutboxProcessorTest`, `PrincipalApiTest`, `PrincipalOperationsTest`,
`DesiredStateTest`) is closed. Cost: about a minute on the server module.

Probe-and-release ports are gone wherever a server can be asked for its port (`Http2Test`,
`TlsAlpnTest`, the function-host integration tests; `Server.Running.tlsPort()` is new). Left, with
the reason at each site: three tests where a URL naming the port is baked into `Env` before the
server that binds it exists, and the deliberately-dead-port cases.

**The four "unexplained" sightings:** `DispatchDeliveryCredentialsWiringTest` — a real `Server` on
the shared database, exposed to any scheduler another class leaked; closed by per-class databases.
`Http2Test.h2cByUpgrade` — probe-and-release; closed. `MainTest.exitAfterStart…` — asserted that a
connect to a freed ephemeral port is refused, which the OS does not promise; now passes on refusal
or on an answer that is not our `/health`, and still fails when the server is not stopped (mutant).
**Follow-up 2026-09-22 (`5f487755`):** the whole function-host module in random order ×4 —
clean, `h4` did not recur; keep the body-printing assertion and treat the next sighting as the
lead. The loop's 5th iteration failed elsewhere: `VertxListenerTest`'s response stall-timer test
missed its 10 s bound once (never alone in 11 class runs); its assertion now reports the bytes
served, which separates the two possible stories. And running that class ALONE exposed a real
defect in the per-class databases: the JVM's first `getConnection()` carried the whole Flyway run,
so a 1 s-deadline test that was the first database touch timed out before its query began (8/8
alone, never behind other classes) — the template is now migrated when the first class starts.
**`FnHttpServerTest` — as recorded on 2026-09-21:** in one of four full reactor
runs (random order) `h4_platformBearerToken` answered **404** for its first request; the class alone
is 12/12 green, so it is an interaction with another class in the same function-host JVM. The
assertion now prints the body (which 404 — `FUNCTION_NOT_FOUND`, `ENDPOINT_NOT_FOUND`,
`VERSION_NOT_AVAILABLE` — was never recorded). Next: loop the function-host module in random order
until it shows its body.

## Package G — function artifacts uploaded through the platform (R14, 2026-09-21)

Landed on `function-service` (`9997a70d` platform side, then the host + CLI slice). Spec
`docs/spec/function-artifact-upload.md`, including what review corrected. `fn publish` uploads the
jar with the caller's service account; the platform writes it to `FC_FN_ARTIFACT_STORE`
(`file:///…` or `s3://bucket/prefix`; `fcdev start` defaults to its state dir); refs are
`platform://<functionId>/<hex>`; hosts download from `GET /control/functions/artifacts/{versionId}`.
Publish-by-reference (`oci://`) still works. The listener gained a streaming request mode and a
streamed response pump, both with **stall** deadlines; every other route is unchanged.
The function-host **image** goes to ECR through GitHub OIDC (`fnhost-image.yml`), skipped until the
owner sets `FNHOST_AWS_ROLE_ARN`, `FNHOST_AWS_REGION`, `FNHOST_ECR_REPOSITORY` (`docs/deployments.md`).
**Not built:** an OCI/ECR *write* backend for artifacts; GC of blobs for retired versions (only
function delete collects); `s3://` needs the platform task role's S3 permissions in the IaC.
Event-ingest ownership is **parked** by owner ruling (`docs/backlog.md`).

## Function service — branch `function-service` (2026-09-18)

Java-first, no Go counterpart. Design `docs/function-runner-plan.md` (§10 decisions), build order
`docs/function-runner-workplan.md`. Split: orchestrator writes the spec, `sonnet` writes the code,
every load-bearing behaviour mutation-checked (spec §8 tables name the mutants).

- **Package A landed** (`2a5ba6f8`..`1170c382`): spec `docs/spec/function-registry.md`; `V13__functions.sql`
  (seven Java-only `fn_` tables); `platform/function/` — addresses, route patterns, manifest
  (strict + stored readers, limits frozen at publish), entities, repositories; `Env.functionLimits`
  (`FC_FN_*`). Server suite 4495 run, 1 failure — the one below.
- **Owner rulings 2026-09-19 landed** (spec §9 R1–R4): non-DNS-label application codes cannot own
  functions (B rejects); platform-owned functions (`FunctionOwner`, nullable `client_id`, the
  `PLATFORM` policy row); desired state carries the newest `PUBLISHED` version so it can become
  `READY` before Promote (B); deleting a function cascades to versions, aliases, routes.
- **Go schema fixture re-dumped at goose 54** on branch `fix/go-schema-redump` (`818623a5`, cut from
  `main`, merged here at `1cabc008`). **`main` is still red on `SchemaFingerprintTest` until that
  branch lands there** — owner's call.
- **Package C landed** (`7d7465b6`, tests deepened `a5e24094`): spec `docs/spec/function-artifacts.md`. Artifact
  store by blob digest (`file://`, `oci://`; `s3://` and ECR credentials deferred — no SDK module) and
  **JDK-only** Sigstore bundle verification (owner ruling 2026-09-19; no new dependency), proven
  against a real cosign bundle from `sigstore/sigstore-conformance`. Written-down limits: no SCT
  check; **Rekor v1 bundles only** — raise again at package E (the pipeline must pin cosign).
- **Package B phase 1 landed** (`6ca75936`..`22dee1ab`): spec `docs/spec/function-api.md`. Functions and
  signer policies, permissions + `platform:function-publisher` / `platform:function-host` roles, events
  (`platform:function:*`), publish/promote/retire with `FC_FN_SIGNATURES` (`off` only in dev mode),
  control plane (desired state + ETag, heartbeat, exactly-one `version:ready`), status, pools,
  `DeleteApplication` guard, parity scenario `functions/functions.json` (17 routes hit, Java-first).
  Routes are outside the lockfile (`/api/function` prefix) — an OpenAPI document is owed to package E.
- **Lesson recorded in the specs:** mutation-check **one condition at a time**. Twice an agent's
  "all mutants killed" report removed whole steps; the orchestrator's single-condition mutants then
  survived (a Sigstore checkpoint unbound from its proof; platform functions leaking into a tenant
  list). Re-run your own mutants on every slice.
- **Owner rulings 2026-09-19/20 (R5–R11), spec `docs/spec/function-invocation.md`** (supersedes the
  trigger proposal): a function is **always invoked over HTTP** at
  `/functions/{address}[:{version}]/{function-path}` (version optional, never generated by the
  platform; private entry only); the manifest declares `endpoints` (each with a required `auth`:
  `webhook` | `platform` | `none`), `subscriptions`, `schedules`, `public`; the platform creates the
  subscriptions/jobs/pool at **promote** and deletes what the manifest no longer lists; subscription
  source **`FUNCTION`** — a deliberate divergence from Go (functions are post-cutover while Go shares
  the database; `cutover.md` §4.1); one dispatch pool per function; pool URL `FC_FN_POOL_URL`
  (`http://fn-{pool}:8080`).
- **Delivery signing landed on `main`** (`41d718cb`, spec `dispatch-delivery-credentials.md`; local,
  not pushed) and is merged here: dispatch-job webhooks were going out unsigned.
- **Landed here:** I1 manifest reshape + `FUNCTION` source + sync protection (pool and scheduled-job
  SDK syncs would have archived function-owned objects); I2 wiring reconciliation (`dde7b963`);
  I3 API jar is HTTP-only — `Request`/`Result`/`Caller`/`Webhook` (`fefb39c5`); D1 loader core;
  D2 reconciler (`dbdc10a1`).
- **Platform facts found on the way, both in `docs/backlog.md` / `Result`'s doc:** a subscription
  binding's `filter` has no column and is silently dropped for every subscription; no delivery path
  lets a subscriber force a non-retryable failure, and scheduled-job deliveries ignore `429`/`Retry-After`.
- **Package D so far:** D1 loader core, D2 reconciler, **D3 listener** (`4e242ede`; its H15 test is
  the in-process acceptance: publish → promote → signed webhook delivery → function acks → job
  `COMPLETED`; `retry` ⇒ deferred, no attempt spent), **D5 process** (`3838fe50`: `fc-fnhost` main,
  `/health` `/ready` `/metrics`, JFR, image 133.7 MB run to `/ready` 200). `FC_FN_POOL_URL`'s `{pool}`
  is optional.
- **Owner rulings 2026-09-20 — R12** config and secrets are platform-stored per function, delivered in
  desired state (declared keys only); **R13** a function emits through the host on its behalf and only
  event types its application owns. Spec `docs/spec/function-context.md`. **Package D is complete:**
  D4a platform config/secrets (`02860307`), D4b host context (`3025f6a3`: logger MDC on the worker
  thread, shared gated DB pools, allow-listed HTTP, settings change ⇒ reload), D4c emit route.
- **Benchmark done** (`f4313295`, `ace734fd`; `docs/function-runner-report.md` §Performance,
  scripts in `bench/function-host/`): a *typical* function (shaded Jackson + schema validator) costs
  **~5.5 MB RSS / 4.4 MB metaspace**, a lean one ~0.1 MB; host baseline ~125 MB; **metaspace is the
  binding limit** — the 25 % fence stops a 2 GiB host at 109 typical functions, ≈226 at 4 GiB. Lazy
  first call p50/p99: lean 3/10 ms, typical 58/97 ms. `/io` 50k req/s at 2 CPUs (directional — load
  generator not cgroup-isolated); noisy-neighbour p99 12 → 29 ms. It found one real defect, fixed:
  an `OutOfMemoryError: Metaspace` escaped the reconcile (now one function's load failure). The
  "lazy 404" was the script's address padding.
- **Owner ruling 2026-09-21:** metaspace is `FC_JVM_METASPACE_PERCENT` of the container, **default 50**
  in the function-host image (runtime env, 10–70), heap is what is left (`e32ec61e`). Measured usable
  capacity with the host's reserve: **212 typical functions in 2 GiB, 438 in 4 GiB**; 100 typical under
  load at 2 GiB/2 CPUs: 11.7k req/s, p99 82 ms, peak heap 212/591 MB. Over-capacity no longer wedges
  the host: loads are refused on headroom, `/health` goes 503 if the listener or loop is down.
- **Package E complete** (spec `function-developer-surface.md`): E1 fcdev hosts functions (`ea6a5b4f`),
  E2 `fcdev fn` CLI + the host discovers the token issuer from the platform's discovery document
  (`9bc5d9c6` — it used to compare `iss` with its own route to the platform, true only in unit tests),
  E3 sample `examples/function-hello` (profile `examples`, `make examples`), workflow templates,
  `docs/functions.md` (`c939dce3`). Default shrinker is shade's `minimizeJar`: ProGuard needs `jmods/`,
  which Temurin 25 no longer ships; ProGuard is the opt-in `shrink-proguard` profile (CLI-verified on
  GraalVM, not via Maven).
- **Corrupt-manifest containment** (`0f345b3d`): one unreadable `fn_versions.manifest` used to fail desired
  state for every pool (found by running the suite in random order). Batch reads now report corrupt
  rows; a corrupt live version fails only its own pool's build (hosts unload what vanishes from the
  document but ride out an outage); `docs/function-runner-report.md` has the what-shipped table.
- **Package F complete** (spec `function-public-routes.md`): F1 domains (TXT verification, `.localhost`
  only in dev mode — pinned at the composed Server), route sync at promote, `publicRoutes` in desired
  state (`525e5219`); F2 the public listener (route by `Host` + longest whole-segment prefix, no
  by-address/versioned access, `X-Forwarded-Host` ignored, trusted-proxy client address), CORS answered
  by the host, fcdev public port 8091, `fn domain …` (`ed3dde9d`). **Every package of the workplan
  (A–F) is now on `function-service`.** Whole reactor green at the end of F2: usecase 30, sdk 51,
  function-api 125, server 4912, function-host 331, fcdev 202, parity 48.
- **Intermittent-failure investigation closed for the shared-`TestPg`/Seeder family (2026-09-20).**
  Two root causes found and fixed by reproduction, not by inspection:
  1. **Shared-database order dependence.** `RouterConfigEndpointTest`, `RouterStartupOrderTest` and
     the two function-host integration tests (`FunctionHostReconcilerIntegrationTest`,
     `FunctionHostListenerIntegrationTest`) all ran `new Seeder(TestPg.dataSource()).run()` against
     the ONE shared embedded-Postgres instance every class in a module shares. The seeder's
     `seedPlatformApplication` writes the well-known, code-unique `platform` application row
     (idempotent — skips if present). `DeveloperBffTest.syncPlatformOpenApiCreatesThenReportsUnchangedOnReSync`
     does a raw `persistApplication("platform")`, assuming that row is absent. Under
     `-Dsurefire.runOrder=reversealphabetical` (default `filesystem` order happens to avoid it on
     this machine, but that order is explicitly not stable across machines/CI) a seeding class now
     runs first and `DeveloperBffTest` gets `duplicate key value violates unique constraint
     "app_applications_code_key"`. Reproduced deterministically with the minimal pair
     `-Dtest='RouterConfigEndpointTest,DeveloperBffTest' -Dsurefire.runOrder=reversealphabetical`
     (fails every time pre-fix, 0/3 post-fix). **Fix:** the four seeding classes now get their own
     database (`TestPg.newDatabase(name)` + `Migrator.migrate(ds)`) instead of the shared
     `TestPg.dataSource()` — this also structurally resolves the `RouterConfigEndpointTest`
     "provision helper 404" sighting, since its whole `Server` now runs against a database nothing
     else can write to.
  2. **Leaked thread-context-classloader (a second, independent mechanism the first fix's own
     regression test exposed).** `ContextClassLoaderTest` (function-host) sets
     `Thread.currentThread().setContextClassLoader(baseline)` in `@BeforeEach` and never restores
     the original in `@AfterEach` — only closes the loaders it made. Harmless before (nothing
     downstream read the thread's context classloader early in a run), but once
     `FunctionHostListenerIntegrationTest`/`FunctionHostReconcilerIntegrationTest` call
     `Migrator.migrate()` themselves (fix 1, above), Flyway's default classpath scan
     (`Thread.currentThread().getContextClassLoader()`) finds `baseline` — empty URLs, no parent —
     and logs "No migrations found on disk", leaving `app_applications` and friends absent:
     `relation "public.app_applications" does not exist`. Reproduced with the minimal pair
     `-Dtest='ContextClassLoaderTest,FunctionHostListenerIntegrationTest'` (fails every time
     pre-fix, 0/3 post-fix). **Fix:** `ContextClassLoaderTest` now captures and restores the real
     context classloader in `@AfterEach`.

  Full reactor (`mvn clean test`, all 8 modules) run 5×: default `filesystem` order (clean),
  `reversealphabetical` pre-fix (reproduced #1), `reversealphabetical` post-fix (clean),
  `reversealphabetical` once more (clean), `random` (seed `266011286948333`, clean through
  `DeveloperBffTest`/`MailSenderTest`/`RouterConfigEndpointTest`/`RouterStartupOrderTest`, all of
  which this pass fixed or touched — see below for what that run also surfaced, unrelated).
  Files: `server/src/test/java/io/flowcatalyst/server/RouterConfigEndpointTest.java`,
  `server/src/test/java/io/flowcatalyst/server/RouterStartupOrderTest.java`,
  `function-host/src/test/java/io/flowcatalyst/fnhost/reconcile/FunctionHostReconcilerIntegrationTest.java`,
  `function-host/src/test/java/io/flowcatalyst/fnhost/http/FunctionHostListenerIntegrationTest.java`,
  `function-host/src/test/java/io/flowcatalyst/fnhost/load/ContextClassLoaderTest.java`.

  **A third, independent mechanism, same shared-`TestPg` family, also fixed:**
  `MailSenderTest.afterSixFailuresTheRowIsDeadAndNoLongerClaimed` used an unscoped delivery counter;
  a prior test IN THE SAME CLASS (`aFailingTransportAdvancesNextAttemptAtByTheLadder`) leaves its own
  row pending in the shared `mail_outbox` table with a `next_attempt_at` that has since passed in
  real wall-clock time (its `ManualClock` only decouples relative timing, not the stored absolute
  timestamp) — this test's own `MailSender` legitimately polls the whole table and can claim that
  leftover row too, inflating the "exactly 6" counter to 8. This is intra-class (JUnit5's default
  method order is reflection-based and can differ per JVM launch, independent of
  `-Dsurefire.runOrder`, which is class-level only) — reproduced by forcing
  `@TestMethodOrder(MethodOrderer.MethodName.class)` temporarily (removed after verification): fails
  every time pre-fix, passes every time post-fix. **Fix:** the counter now only counts deliveries for
  the test's own `to` address. `server/src/test/java/io/flowcatalyst/platform/mail/MailSenderTest.java`.

  **Of the five originally-sighted failures**, `RouterConfigEndpointTest`'s provision-helper 404 is
  addressed above (mechanism: family #1). `FnHttpServerTest.h8…`, `DispatchDeliveryCredentialsWiringTest`,
  `Http2Test.h2cByUpgrade` and `MainTest.exitAfterStartActuallyStopsTheServer` did **not** reproduce
  in any of the 5 full-reactor runs above (2 of them deliberately reordered) — **not established**.
  `Http2Test`/`TransportTestSupport.freePort()`'s probe-and-release remains a real but very narrow
  TOCTOU window (the production listener's own `close()` blocks synchronously on `vertx.close().get()`
  before returning, so the leak isn't from this repo's own server — it would need a genuinely
  external process grabbing that exact ephemeral port in the gap, e.g. concurrent agents/builds per
  this file's own build-hygiene section); left as a documented open risk, not fixed (no reproduction
  to fix against). Do not label these five flaky; the mechanism for the other four is simply
  unconfirmed, not absent.

  **New, separate, unresolved finding — random order surfaced a much larger family:** with
  `-Dsurefire.runOrder=random` (seed `266011286948333`), the server module additionally failed
  `StreamEventsTest.batchWithMatchesRecordsCounts` (expected 2 claimed events, got 293 — a claim
  query over a shared events table with no row-scoping, same shape as the `MailSenderTest` bug
  above), `OutboxProcessorTest` (2 tests timed out waiting on a condition), `PrincipalApiTest` (1
  failure + 1 NPE), `PrincipalOperationsTest` (3 errors) and **all 25** of
  `DesiredStateTest` erroring identically on `IllegalStateException: manifest runtime is unreadable`
  (`RUNTIME_INVALID`) — the last one's uniform, whole-class failure looks like a shared MUTABLE
  fixture (a static `Manifest`/`JsonNode` template mutated in place by an earlier-run test under
  this seed) rather than a database issue. None of this reproduces under `filesystem` (the only
  order any real run — `make test`, CI, or this investigation's other 4 runs — actually uses) or
  `reversealphabetical`; it is a pre-existing, much broader fragility this investigation was not
  scoped to fix. Left open, ranked highest risk if `-Dsurefire.runOrder` or JUnit5 parallel execution
  is ever turned on; **not touched** by this pass beyond the three fixes above.
- **New backlog item from R13:** ordinary event ingest checks no event-type ownership at all
  (`docs/backlog.md`, 2026-09-20) — its own unit on `main`, needs a rollout ruling.
- **Working rules learned here:** one mutant per *condition*; re-run orchestrator mutants every slice
  (survivors on six slices); restore a mutated file from a copy, never `git checkout`; tell coders
  not to spawn forks (one slice was implemented five times concurrently in one tree); `caffeinate -dims`.

## Application-owned connections and the code-first connection sync (owner rulings 2026-09-21)

Mirrors Go `56aea7c`, `291ae7a`, `f06ebc2`, `774a18b`, `abcd9fa` and the SDK commits `bb1b483`,
`be8a52f`, `a2c093b`, `f7b472d`, `bb660d5`. Contract: `docs/go-mirror/2026-09-21-code-first-connections-handoff.md`
(the owner's hand-off, copied); Java spec `docs/spec/code-first-connections.md`. Last synced Go
commit for this unit: `52993a0`.

- **K1** `d3dd8638` — lockfile; `V12__connection_application_scope.sql` = Go 056 statement for
  statement, pre-checks included; Go schema fixture re-dumped at goose 56; the key is
  `(application_code, client_id, code)` with **NULL a value** (`findByCode`, replaced not overloaded,
  in both repositories); connection create/update take `applicationCode`.
- **K2** `29482a38` — `POST /api/applications/{appCode}/connections/sync`; ownership = application
  AND client AND source API/CODE; the application's service account always; `removeUnlisted` refuses
  as a whole on a referenced connection; five permissions, role grants, `roles/sync-platform` grants
  them to existing roles; rollup event + seeded schema.
- **K3** `fd2f828d` — subscription sync is client-scoped; `connectionCode` within an explicit
  namespace, **no fallback either way**; the mismatch and scope errors; legacy requests unchanged;
  router release/deferral log lines; parity scenario `code-first-connections` (Java-first).
- **K4** `6b9e52b0` (TypeScript + Laravel copies at Go head, `tools/sdk-drift.sh` = 0), `9da62a01` +
  `84bd1a3b` (the Java `sdk/` port: connections in code and by `@AsConnection`, per-row client,
  relative targets, merged sets, `DefinitionSyncException` carrying what did sync). End to end in
  `fcdev`: the real SDK over HTTP with an application's own service account — the test that would
  have caught "a subscription cannot be defined in code". **No SDK release is cut.**

Reactor green from clean: usecase 30, sdk 85, server 4257, fcdev 113, parity 48.
**Rollout is the hand-off's:** pre-scan production (`scripts/ops/056-application-scope-prescan.sql`
in the Go repo), deploy, then `POST /bff/roles/sync-platform` as an anchor or every connection sync
is 403. Seed fixture rows were added by hand from Go's seed code, not re-dumped.

**For the owner:** (1) Go's git index names `RoleAssignmentDto.php` / `…DtoNormalizer.php` while the
classes are `…DTO` — PSR-4 cannot autoload them on Linux; fixed here, Go commands in
`docs/go-mirror/2026-09-21-laravel-sdk-filename-case.md`. (2) The seeded schemas for
`connection:created` / `:updated` require fields the events never carry — both repos,
`docs/backlog.md`. (3) `frontend/openapi/openapi.json` is an orphan nothing reads or writes.
**Done at the merge into `function-service`:** the functions migration moved V12 → V13;
`FunctionTriggerSync`'s subscription lookups take the three-part key.

## Next: the verification plan (2026-09-11)

**Start with `docs/verification-plan.md`.** It lays out how to prove Java is
operationally and behaviourally identical to Go, as deployments and not just
as programs: deployment inventory → env/startup parity per role →
observability → router sequence harness → non-HTTP subsystems → shadow run →
cutover rehearsal. Owner smoke test of the UI (portal users) on 2026-09-11:
fine. Last synced Go commit: `f81fd5a` (lockfile + SPA source, 2026-09-14;
the last parity corpus run was against `e87b88d` — re-run owed).

Progress, 2026-09-11 evening:
- **Phase 0 done.** `docs/deployments.md`, taken from `../inhance/iac`, covers
  3 ECS services × np/prod.
- **Router merged.**
  - Missing SQS queues are not consumed and raise no alert (`4b3a42b`).
  - The router honours the Rust/Go task definition, including Teams Adaptive
    Cards (`db7c1bb`).

## Seeded event-type schemas are version `1.0`, not `v1` (2026-09-21)

Only the platform seeder wrote `v1`; `CreateEventType` and the SDKs write
`1.0`, and `SpecVersion#major` cannot pair a `v1` with a later `2.0`. The
seeder now writes `1.0` and counts a legacy `v1` row as attached.
`V11__platform_event_schema_version.sql` renames existing seeded rows
(`platform:%` codes only, guarded against the unique index, idempotent). It
is adopted from Go's `055_platform_event_schema_version.sql`, which was
**uncommitted in the Go tree** when this landed — whichever platform deploys
first does the rename and the other's run matches no rows. Pinned by
`SeededSchemaVersionTest` (four mutants killed: seeder literal, legacy-row
check, migration scope, collision guard) and `SeederTest.specVersionsMatchGo`.
The functions migration was `V12__functions.sql` from here until the connections unit took V12; it is `V13__functions.sql` now.

## Dispatch-job deliveries now carry the application's webhook credentials (2026-09-19)

Fixed the defect `docs/spec/dispatch-delivery-credentials.md` names (owner
ruling 2026-09-19, lands ahead of the function service): every subscriber
webhook Java delivered was unauthenticated and unsigned —
`ProcessingApi`/`Platform` wired `DeliveryCredentials.none()` because the
`serviceaccount` aggregate did not exist yet when that seam was built. It
does now, so `DeliveryCredentials.forApplications`
(`dispatchjob/processing/DeliveryCredentials.java`) resolves job →
subscription's `applicationCode` (falling back to the job's own code's
leading segment) → application → the application's oldest active service
account's webhook credentials, behind the same one-minute-per-application
cache the scheduled-job dispatcher already used — `OutboundCredentials`
moved from `platform.scheduler.jobs` to the neutral `platform.serviceaccount`
package so both callers share one resolver, not two. `Platform` wires the
real resolver into `ProcessingApi.State` in place of `none()`; nothing else
changed (no route, no schema, no env var). Tests: `DeliveryCredentialsTest`
(the resolver, S2–S6), `ProcessingApiTest` (S1 end-to-end signing + S5
header-absence + S7 a throwing resolver degrades to bare with a WARN and no
secret leaked), `DispatchDeliveryCredentialsWiringTest` (S8, the `Platform`
composition root over a real booted `Server`). `docs/backlog.md`'s
"Subscriber deliveries go out unsigned" entry removed; `dispatch-seam.md`
§15 carries a dated correction note.

## Application-managed invitations ported; the SPA source lives here (2026-09-14)

**Owner's stated direction, 2026-09-14:** the move to the Java version is
close, and before it a thorough drop-in check — identical behaviour unless
agreed, same APIs, same environment variables, same UI. That is
`docs/verification-plan.md` (phases 0–6, Phase 0 done); the next session
starts there, with today's two units as the first sync gate.

**Invitations** (`docs/spec/app-managed-invitations.md`; Go's change was
still uncommitted on `f81fd5a`, so ported from the Go working tree):
`8fa8c07` spec, `42c6c8d` sdk (vendored spec refreshed, Javadoc, README
patterns, `PrincipalsResourceTest`), `14e2c2f` server — `sendInvitation` /
`returnInviteLink` on both create bodies with the returnInviteLink-wins
precedence, `CreatePrincipalResponse{id, inviteLink?}`, check-domain's
`passwordSetupRequired` (internal branch only, read-only behind the login
backoff budget), `POST /auth/password-setup/request` (public, silent 200,
safe-relative redirect only), and an INVITE confirm that finishes `ok` on a
domain without 2FA sets `fc_session` with login's issuer/flags/TTL and
answers `sessionEstablished:true`. `Principal.awaitingPasswordSetup()` is the
one eligibility definition. Lockfile re-vendored from Go `f81fd5a` (+`GET
/api/dispatch/router-config`, +4 schemas; `LockfileTest` 187/254).
Evidence: the counting-fake principal tests, the cookie authenticating
`GET /auth/me`, the token row's purpose and 72 h TTL, the attempt-row count
under backoff — mutants per spec §7; **server 4,056 from clean**, lockfile
coverage 254/254; SPA generated types regenerate byte-identical from the
new lockfile; **Java e2e 53/53** with the two new flows in
`e2e/tests/invitations.spec.ts` (login-detected: the create mails nothing,
the login page offers "Create your password", the mailed link sets the
password and lands the user signed in on `/profile` with `fc_session`,
surviving a reload, exactly one mail ever; embedded link: `inviteLink`
redeems the same way and zero mails). Owed: **parity vs Go once Go commits
the change** (no corpus run possible against a working tree), the Go e2e
column, and the backlog question on the invite sign-in recording no
login-attempt row. Found on the way: the e2e runner reuses a cached
`fcdev/target/*.jar` with no staleness check (`docs/backlog.md`).

**Frontend source moved** (owner rulings: import with history; both repos
hold it for now): `24c3fb9` merges `frontend-import` — `git subtree` of the
Go repo's frontend-only split (103 commits, split in a scratch clone; the Go
tree untouched) at `frontend/`, the working-tree login/reset page change on
top, Go's embed glue dropped, `make frontend` (`tools/build-frontend.sh`)
builds the embedded copy from this repo and stamps this repo's commit,
`tools/frontend-drift.sh` against the Go copy (expected drift today: only
`openapi-ts.config.ts`, which now resolves either repo's lockfile, and
`scripts/watch-api.ts`, which pointed at a path in neither repo),
`tools/pull-frontend-from-go.sh` for when Go moves first. Vite builds are
deterministic here (two builds byte-identical). Hand-off for the Go agent:
`docs/go-mirror/2026-09-14-frontend-source-shared.md`. The e2e runner's Go
scratch build is unchanged. `tools/sync-frontend.sh` is gone.

**JVM memory fence in the image** (`docs/spec/jvm-memory.md`, owner
rulings 2026-09-14: the task's hard `memory` limit is the only number an
operator sets; no collector pinned — ZGC rejected on the 2026-09-06
measurements; the cap follows the container minus a reserve of
max(192 MiB, 15%)): `docker/jvm-opts.sh` + `docker/entrypoint.sh` in the
`Dockerfile` and the bench image, `JvmInfo` logged by `Server.start`
(collector, heap, direct, processors), `JvmOptsScriptTest` (the table
from 512 MiB to 256 GiB, the no-limit and opt-out cases; the 15%→25%
mutant killed). **Round 16 bench** (2 CPUs, 2 GB, 200 conns, same day): Go
2,344 / p99 102 ms; Java default 2,543 / 507 ms; Java fenced 2,623 /
584 ms — the fence is correct and free, and the p99 tail is **not** heap or
GC (G1 sat at ~317 MB, pauses ≤ 13.5 ms) but admission queueing, now a
backlog item for the verification plan. The router task's IaC (uncommitted
in `../inhance/iac`) also gained the hard 512 MB limit and the platform
credential.

**Drop-in pass, owner's request** (`docs/audit/2026-09-14-drop-in-pass.md`;
five checks the same day against Go `f81fd5a` + working tree): parity
**1,324 steps, 0 DIFF, 0 ERROR, 0 stale** (`9cd963f`; 13 invitation steps,
22 Go-caught-up entries retired); route surface 188 Go / 184 Java, no
method/listener mismatch; env audit ~108 reads joined; schema
byte-identical; Java e2e **53/53**, Go 46/53 at first (seven classified) and **51/53 after
Go's same-evening fixes** (`3f1d299`: nil slice, `clientScoped`, the two
router intervals, the frontend files); parity re-run vs `3f1d299` 1,324 /
0 DIFF; two Go-side flows left (audit row lost on a cancelled context;
the docs-page flake). Java fixed the
same day: pool deliveries invisible on the dashboard/Prometheus
(`061e91c`, from the owner's staging report), `DELETE /warnings` +
`/warnings/old` and the fingerprint normaliser (`db5dd90`), the
authenticator running for `NO_DB` requests (a warning per unknown `/api/*`
hit), the invitation e2e assertions. **Two rulings owed:** the Teams batch
interval (Java honours the IaC's 300 s, Go hard-codes 10 s) and the
structured-log shape (Go flat slog vs Java logback nested — recommend Java
adopts Go's shape before cutover). Go hand-off
`docs/go-mirror/2026-09-14-drop-in-pass.md`.

**Rulings taken the same evening:** (1) **logs** — Java's JSON lines take
Go's flat slog shape (`docs/spec/logging.md`: `time` RFC 3339 with six
fractional digits, `level`, `msg`, MDC and key-values at the top level,
then the superset keys `logger`, `thread`, `err`, `stack`); `GoJsonEncoder`
replaces logback's `JsonEncoder`, nine tests with nine mutants, the e2e
mail parser reads one shape for both sides; (2) **fcdev** — `completion
{bash|zsh}` added (picocli's script; fish/powershell answer an explicit
error rather than Go's silent help), the stray `-V` removed from every
subcommand so only the root has a version flag, as cobra does. (3) The
router's CPU quota stays deferred (backlog). (4) SDKs: TypeScript and
Laravel are being copied here with history (Go keeps its copies), the
split workflows and `scripts/release.sh` ported; the Java SDK gets Go's
bump-and-tag only — `docs/sdk-release-plan.md`.

**Compact object headers + Leyden AOT cache** (owner ruling 2026-09-15,
`docs/spec/jvm-memory.md` §1a): `-XX:+UseCompactObjectHeaders` always;
the image build runs the server once router-only under
`FC_EXIT_AFTER_START` (new, `Main.exitAfterStart`, pinned by `MainTest`
through a refused socket) with `-XX:AOTCacheOutput`, and the entrypoint
adds `-XX:AOTCache` when the file ships; the bench now builds the product
`Dockerfile`. Measured at a 512 MB limit, router-only: startup to
listening 0.53–0.69 s → 0.32 s, RSS at 15 s ~100 MB → ~80 MB; `-Xlog:aot`
shows the cache opened with compact headers on. Platform-mode classes are
not in the cache yet (the build has no database) — follow-up in §1a.
GraalVM (JIT) is deferred until GraalJS functions need it.

**Explicit mapping scope on identity providers** (Go `c05e1ed`, hand-off
`docs/java-handoff-2026-09-15-idp-mapping-scope.md` in the Go tree; spec
`identityprovider.md` §4): create/update take `mappingScope` (ANCHOR |
CLIENT); four validation codes; the scope-required check runs before any
write; a client can be linked onto an already-routed mapping ("edit later"
fix, emits the mapping's `updated`); results gain `domainsLinked`. Synced
the same day: frontend drawers verbatim, lockfile, SDK versions 0.11.20 /
0.10.18, embedded SPA rebuilt. **Parity vs Go `c05e1ed`: 1,325 steps, 0
DIFF, 0 ERROR** (a scope-required step added).

**Invitees can be sent back to the calling application** (Go `5ce1668` +
`0e07df6`, 2026-09-16; spec `app-managed-invitations.md` §1a): `POST
/api/principals` and `POST /api/principals/users` take an optional
`inviteRedirectUri` — any absolute `http`/`https` URL, typically the
application's own page (Go first tied it to OAuth redirect URIs, then
dropped that the same day: the value is set by a caller already allowed to
create the user and stored on the token, so the set-password page is not an
open redirect). Validated **before any write**; a relative path, a
scheme-less value, `javascript:`/`data:`, embedded credentials → 400
`INVITE_REDIRECT_URI_INVALID` and no user exists afterwards. The URL rides
on the INVITE token for both delivery modes (`InviteEmailer` methods take
it; `ResetLinks` mints with it) and the existing confirm → SPA redirect path
carries the user home. Synced verbatim from Go: lockfile (source `5ce1668`,
187 paths / 254 operations unchanged), TS + Laravel SDK sources and versions
0.11.23 / 0.10.22 (Go also bumped its own `java-sdk` copy to 0.0.6; ours
stays 0.0.4 until we cut a tag), `ResetPasswordPage.vue` + API types,
embedded SPA rebuilt. **Parity vs Go `0e07df6`: 1,326 steps, 0 DIFF, 0
ERROR** (a malformed-redirect step added to `principals-core`).

**Result types: assessed, the 12 in-code catches dealt with** (2026-09-17,
`docs/result-types-plan.md`): the use-case envelope is the one place a
domain value rides inside an exception; a phased plan to make
`Operation.run` return `Result<E>` is written for **after** the cutover, the
handler layer and infrastructure failures stay as they are. Of the 12
`catch (UseCaseException)` sites in production code, 8 are gone — the three
sync batches and the cron parser check as an outcome (`XCode.problem`,
`CronExpression.Parse`), the bulk import's role gate returns its problem,
and three handlers stop hand-writing the envelope `HttpError.install`
already writes — 2 wait on Phase 1 (envelope runs inside the bulk import),
2 are pass-throughs, not control flow. Wire unchanged: parity 1,326 / 0 DIFF.

**A refusing config source no longer holds the others back** (Go `da64e71`,
2026-09-16; spec `router.md` §8.1): `HttpConfigSource` classifies a
response — 5xx, 408/425/429 and a 401 on an authenticated request are
retried on the 12×5 s budget as before; 403, 404, any other 4xx and a 401
without a token are **refusals** that fail the URL on the first attempt, so
the healthy URLs' configuration applies at once instead of waiting a minute
on every poll (what made the staging router look dead behind a 403 from the
platform document). A 401/403 on an unauthenticated request logs a `hint`
naming `FC_ROUTER_PLATFORM_URL` + `FC_ROUTER_CLIENT_ID`/`_SECRET`. Every
apply now logs `router configuration applied` with pool/queue/consumer
counts, the first one included. Tests: refusal on first attempt, refusing
URL costs the healthy one nothing (elapsed < one retry interval), the
classification table; the every-4xx-retryable mutant killed by all three.

**fcdev router provisioning checked** (owner question): `fcdev start`
bootstraps the `fcdev-router` OAuth client + SERVICE/ANCHOR principal +
`platform:router` role + `client_credentials` grant on every boot
(`RouterClientBootstrap`, `DevBootstrap.bootstrapRouterCredentials`), the
router mints a token against its own API listener and fetches
`/api/dispatch/router-config`; `DevDispatchRouterConfigIntegrationTest`
(2 tests, a real `StartCommand` boot, consumer up inside the 3 s window)
green on 2026-09-14.

## The Vert.x second attempt — built and measured on branch `vertx-2` (2026-09-13/14)

Owner ruling 2026-09-13: a deliberate second attempt at the listener move
(`docs/vertx-migration-brief.md` §0; the 2026-09-08 reversion was about MCP
and servlet libraries, not performance). Built on branch `vertx-2` and
**merged into main at `da06195` (owner ruling 2026-09-14)**: Vert.x is the
only HTTP stack again — API and metrics listener, MCP on its own Vert.x
transport, Javalin and Jetty gone from the tree. Report:
`docs/vertx-migration-report.md`.

| Commit | Phase |
|---|---|
| `d02475f` | Vert.x listener restored from `f892f38^`, reconciled with main; MCP kept on its own Jetty for the moment |
| `12b01ce` | Admission part A: routes declare DISPATCH / BFF / API_WRITE / API_READ / LOGIN / OIDC / NO_DB; four pools from one budget (API ½, BFF ¼, DISPATCH ¼, BACKGROUND 4); background subsystems on their own pool |
| `3565581` | Admission part B: the pool is chosen by the request's group; PINNED vs PER_STATEMENT modes; `RequestWorkers` sized by kind (writes 1×, reads 2×, LOGIN/OIDC = cores); queues bounded at 8× with 503 + `Retry-After` from the loop and a queued-request deadline; `Budgets` deleted; metrics by group and pool |
| `289f480` | MCP on a Vert.x streamable-HTTP transport (own listener, HTTP/1.1, Origin/Host allow-list derived from the listener's own address); Javalin and Jetty removed from the tree |
| `0d69a9f` | the bench round (`CONNS` knob on the rig) and the report's verification section |

Verified after every phase, uncontended: server suite green from clean
(4,036 at the end), fcdev 108, **parity 1,311 steps, 0 DIFF, 0 ERROR
against the clean Go `e87b88d` export — byte-identical under the new
listener**, Java e2e 51/51 (2.2 min). **Measured** (`bench/real`, 60 s
warm-up): at 1,000 connections the branch refuses the flood as ruled (97%
of responses 503 `OVERLOADED`, admitted work 2,176 req/s at two CPUs,
memory bounded); at 200 connections, under the bound, **2,573 req/s vs Go's
2,196 at two CPUs (117%)** and **1,311 vs 1,325 on one pinned core (99%)**,
p50 better than Go's on both, p99 worse at two CPUs (539 vs 112 ms — the
default quarter-of-container heap is the first suspect), 10–13 context
switches per request vs Go's 7 (the measured cost of per-statement reads,
`admission.md` §11.4 — a ruling to take with the numbers). Still owed
before a merge: the native image build and `conformance/`. **Read path
ruled 2026-09-14:** reads stay per-statement with twice-the-pool workers —
the ungated general path — because a read pinning a connection while it
does CPU work or an outbound call would block for nothing; transactions
stay gated per request at pool size; if a second, gated read path is ever
wanted it is a separate group, and one-way means ungated. The 10–13
switches per request are the accepted cost. One decision left for the
owner: an explicit `-Xmx` for the images (brief P5; the two-CPU p99).

## Service-account reach follows its client links (2026-09-13, owner go-ahead)

`docs/spec/service-account-reach.md`, the second half of the ruling: a
service account's `clientIds` now decide its linked SERVICE principal's
association — none → `ANCHOR` (unchanged, incl. every application-provisioned
account and `fcdev-router`), exactly one → `CLIENT` homed there, several →
`PARTNER` with each as a grant — derived on create and on update in the same
transaction, every client id validated to exist (`Client` not found
otherwise). `Principal.withServiceReach` holds the mapping. Found while
reviewing: the existing grants writer is add-only (`ON CONFLICT DO NOTHING`),
so a shrinking link set would have left stale reach; a reach-replacement
writer (`withClientGrantsReplaced`) now deletes grants outside the new set,
and three shrink tests pin it (mutant: the add-only writer leaves the third
client's grant). A token minted before an update keeps its claims until it
expires — documented. Go hand-off `docs/go-mirror/2026-09-13-service-account-reach.md`.

Evidence: operations tests (one → CLIENT, two → PARTNER, none → ANCHOR,
update re-derives, unknown client refused, three shrink cases) and API tests
through a real client-credentials token (`tier` CLIENT with `clients`
`[id]`, `GET /api/clients` 403 `ANCHOR_REQUIRED`, `GET /api/subscriptions`
filtered to the account's own client; two ids → PARTNER with both), all
with killed mutants. Server 4,004 and fcdev 108 green from clean. **Parity
against Go `e87b88d` (clean export): 1,311 steps, 392 OK, 919 ACCEPTED,
0 DIFF, 0 ERROR, no stale entries** — the `service-accounts` scenario's
minted token now carries `tier: CLIENT` and its client where Go says
`ANCHOR`/`*`, and a new step pins the linked account refused
`GET /api/clients`; all allow-listed as Java-first with the spec. **Java
e2e 51/51.**

## Reach-only routes gained their permission gates (2026-09-13, owner go-ahead)

`docs/spec/reach-only-routes.md`: the nine API classes that gated on anchor
reach alone now also require the family's permission after `requireAnchor`
— clients, OAuth clients (secret rotation under the regenerate-secret
code), identity providers, anchor domains, auth configs, idp-role-mappings
(folded under the IdP codes), email-domain mappings, platform-config access
grants (folded under the config codes), CORS origins (`/allowed` stays
public), login attempts, the developer BFF. Two routes deliberately not:
the email-domain `lookup` (pre-login IdP discovery) and the platform-config
property routes (their own per-application grant gate — grant-vs-role
question in `docs/backlog.md`). Four permission families existed in the
seed but were held by no role; `iam-admin`/`iam-readonly` gain IdP and
email-domain-mapping, `admin`/`admin-readonly` config and CORS-origin,
`viewer` the four views (+21 permission rows, Java-first; Go hand-off
`docs/go-mirror/2026-09-13-reach-only-routes.md`).

Evidence: per class a read and a write refused for an anchor without the
family (403 `PERMISSION_REQUIRED`) and the read accepted with the family's
view code alone; nine mutants killed (one gate line each). Server 3,993 and
fcdev 108 green from clean. **Parity against Go `e87b88d` (clean export):
1,310 steps, 392 OK, 918 ACCEPTED, 0 DIFF, 0 ERROR, no stale entries** —
the role listings and login permission arrays are allow-listed as
Java-first (whole-list pointers now, replacing the per-index entries), and
the profile-only scenario's service step was re-pointed: past the gate, the
application service account is refused by the route's own permission check
(Java 403, Go 200), which is the proof the step wanted. **Java e2e 51/51.**

Found by the corpus, recorded in `docs/backlog.md`: **every rollup-auditing
sync route answers 500 `AUDIT_WRITE` on Go and Java alike** in the harness
(event types, dispatch pools, subscriptions, principals, processes — roles,
docs, scheduled jobs and OpenAPI syncs work), even for the admin session;
the corpus accepted it because both sides agree. Java's own `SdkSyncApiTest`
passes, so it is environment-specific (the Go-migrated schema, or the
partitioned audit table) and the 500's cause is swallowed on the way to the
wire. Next: reproduce with `PARITY_ONLY=applications/*`, surface the cause,
fix, hand to Go.

## Permissions come from roles at every tier; scope is reach (2026-09-13)

Owner ruling, `docs/spec/permissions-from-roles.md`: "anchor users still
need their roles and permissions applied, but they are global across all
clients; service accounts should be linked to a client or be an anchor."
The permission gate's anchor short-circuit (Java `Checks.require`, Go
`auth.go:409`) is withdrawn: `require`/`requireAny` match held permissions
only; `requireAnchor` and every other `isAnchor()` stay as reach checks;
`requireUserAdmin` lets an anchor reach any target but demands a user-write
permission; `requireAdmin` is gone (dashboard stats gates anchor + a view
permission). The router-config route is back on the ordinary gate. 36 test
fixtures that authenticated as a bare anchor now state their permissions
(`platform:*:*:*`); no assertion was weakened. Go mirror:
`docs/go-mirror/2026-09-13-permissions-from-roles.md`.

Found while building, both recorded in the spec (§3a) and backlog:
- **Nine API aggregates gate on anchor reach alone with no permission at
  all** (clients, OAuth clients, identity providers, auth-admin config,
  email-domain mappings, platform config, CORS origins, login attempts, the
  developer BFF) — an anchor viewer can still write there. Next unit: a
  per-route permission mapping.
- `GET /api/service-accounts` orders by `code` on Java and by something
  else on Go; every earlier corpus row happened to sort the same both ways.
- **Service-account reach** (a linked account confined to its clients) is
  the second half of the ruling and gets its own spec after this.

Evidence: server suite 3,984 green from clean; fcdev 108; `ChecksTest`
(anchor without the permission refused, wildcard and specific pass, CLIENT
unchanged, user-admin needs a write permission) and two API-level proofs
(a provisioned service account's token 403 on `GET /api/principals` and 200
on its own sync route; an anchor holding only `platform:viewer` 403 on
`POST /api/event-types`), each with a killed mutant. **Parity against Go
`e87b88d` (clean export): 1,310 steps, 398 OK, 912 ACCEPTED, 0 DIFF,
0 ERROR, 253/253 + 103/103, no stale entries** — the new `authz` scenario
(self-cleaning: a bypassed write on Go would otherwise leave state later
list steps see) and the dashboard-gate code change are allow-listed as
Java-first with the ruling. **Java e2e 51/51.**

## R3′ — the router-config document is an authenticated API route (2026-09-13)

Owner rulings 2026-09-13 (`docs/spec/router-config-auth.md`): the Service
Connect alias was one deployment's workaround, not a product decision —
FlowCatalyst is run by organisations managing their own infrastructure. The
document now lives on the **API listener** behind bearer auth; the router is
an **OAuth client** (`client_credentials`, `FC_ROUTER_CLIENT_ID` /
`FC_ROUTER_CLIENT_SECRET`, minted against `FC_ROUTER_PLATFORM_URL`, sent
only to that origin — the deployed router's config URL also lists Integral
services); a new built-in role **`platform:router`** carries exactly
`platform:messaging:dispatch-pool:view`; fcdev bootstraps its own
`fcdev-router` client every boot (fresh secret, nothing on disk). Three
things found while building, all recorded in the spec:

- `Checks.require` grants every anchor-scoped caller every permission (Go
  `auth.go:409` too), and a provisioned service account is anchor-scoped —
  so the route checks the permission directly, and the anchor auto-grant
  itself is a new `docs/backlog.md` entry needing a ruling on both sides.
- Roles for a service account go through `PUT /api/service-accounts/{id}/roles`
  (the principals route refuses non-`USER` principals).
- With the document and `/oauth/token` on the API listener, the router's
  election now starts **after both listeners are bound** (Go's `run.go`
  order); `Router.build` + `startElection` replace `Router.start`.
  `--api-port 0` synthesises no config URL and bootstraps no credentials.

Evidence: server suite 3,976 green from clean; fcdev 108 green, including
`DevDispatchRouterConfigIntegrationTest` (a real `fcdev start` fetches the
document through its token on the first attempt, 3 s window; mutant with a
wrong secret fails) and the operator-supplied-client guard (mutant fails).
**Parity against Go `e87b88d`: 1,295 steps, 392 OK, 903 ACCEPTED, 0 DIFF,
0 ERROR, 253/253 + 103/103, no stale entries** — the new `router-config`
scenario and the role-listing shifts are allow-listed as Java-first with the
ruling, to retire when Go seeds the role and serves the route. The Go
working tree did not compile at the time (the owner's Go agent mid-edit in
`internal/platform/scheduler`), so the run used a clean `git archive` of
`e87b88d` plus the working tree's `frontend/dist`. **Java e2e 51/51**, with
fcdev's log showing the credentials bootstrapped and zero failed config-fetch
attempts.

Left for Go (from the spec): seed `platform:router`, serve the route, mirror
the election-after-listeners order; then retire the eighteen Java-first
allow-list entries. Left for the owner: the anchor auto-grant ruling
(`docs/backlog.md`).

## Deployed dispatch — §3 and §4 built in Java (2026-09-12)

`docs/spec/deployed-dispatch.md` is **done on the Java side**, six commits,
reactor green on an uncontended run at each. Every design question is ruled;
the rulings and the evidence behind each are in
`docs/go-mirror/2026-09-12-dispatch-rulings.md`, which is also the Go agent's
brief.

| Commit | Unit |
|---|---|
| `ecfff18` | §4 — `DISPATCH_SCHEDULER_PROCESSING_ENDPOINT` alias, the three OIDC TTLs |
| `107a433` | The four owner rulings + §3 spec, superseded statements marked inline |
| `92b6c9c` | A — `msg_subscriptions.queue` writable; `platform` identifier reserved |
| `391c5b8` | R7 — platform pool codes prefixed, R-16 superseded |
| `94c6e8d` | B — settings, queue naming, R7 resolver, the served document |
| `603a14f` | C — SQS FIFO publisher, per-attempt dedup id, group-aware chunking |
| `d9e2263` | D — the fixed single-queue branch removed; dev and prod share one path |

**Go already had §4** at `e87b88d` — committed 2026-09-12 09:31, five
commits *past* our last sync `466dc11` (the other four are SDK/fcdev version
bumps), not an ancestor of it as first written here. `docs/deployments.md`'s "Go doesn't read this either"
notes were stale and are corrected. Go has **not** started §3; it mirrors from
the spec now that Java has built it.

**Blocked on the owner (infrastructure, not code):**
- ~~The **Service Connect alias** for the platform's internal listener.~~
  **Withdrawn 2026-09-13 (R3′, `docs/spec/router-config-auth.md`):** the
  document is an authenticated API route and the router is an OAuth client
  with the built-in `platform:router` role, so no deployment-specific
  networking gates the feature. The router task needs
  `FC_ROUTER_CLIENT_ID` / `FC_ROUTER_CLIENT_SECRET` and
  `FC_ROUTER_PLATFORM_URL` instead; in this IaC that means the fc-router
  task gets a secret after all, by whatever mechanism the owner prefers.
- `FC_DISPATCH_QUEUE_PREFIX` into the IaC (proposed `FC-staging`); SQS startup
  now refuses without it.
- The single `inhance-fc-{env}-dispatch.fifo` queue is now dead — only its
  account and region are read. Delete or repurpose.
- Remove `FLOWCATALYST_JWT_PUBLIC_KEY`, `FC_WEBAUTHN_RP_NAME`, `FC_STATIC_DIR`
  (unread by both sides).

**Announce before cutover:** prod sessions shorten 24 h → 8 h and refresh
tokens lengthen 7 d → 30 d, both because the deployed `OIDC_*` values are now
honoured.

**Parity against Go `e87b88d` (2026-09-12 evening): 1,282 steps, 394 OK,
888 ACCEPTED, 0 DIFF, 0 ERROR, 253/253 + 102/102, no stale entries.** The
server suite ran green on the same reactor pass (3,961 tests). It came back
clean as expected, despite two Java-vs-Go behavioural changes — checked, not
assumed:
- R7's composed pool code is stamped on the wire `Message`, and **no HTTP
  response exposes it**; the corpus contains no `poolCode` reference at all.
- Java now persists `msg_subscriptions.queue` where Go still discards it, but
  **no corpus scenario sends that field**, so nothing exercises the
  difference. A scenario added later *would* DIFF until Go mirrors — that is
  the moment to add an `expected-diffs.json` entry, not before.

So a DIFF from either would have meant something unanticipated, not a known
deviation to allow-list; none appeared. Harness note: `PARITY_GO_SRC` must be
absolute — surefire runs in `parity/`, so a repo-root-relative path dies with
a misleading "Cannot run program go" (`parity/README.md` now says so).

**The Java e2e found a startup regression from unit D** (`d9e2263`): fcdev
now points the router's config URL at the platform's own internal listener,
but `Server.start()` bound both listeners only after `Router.start` returned,
and the router's first config fetch on leadership gain was synchronous with a
12×5 s retry window. fcdev stalled ~60 s, the fetch failed, the router ran
with no queues until the 5-minute poll, and the e2e's 60 s health wait
expired before any flow ran. Neither the fcdev integration test
(`--router=false`) nor the in-process parity server (router off) could see
it. Fixed in two units, both ruled by the owner the same evening:

- **Unit 1 `3048d6f` — the internal listener binds before the router.** It
  serves the document and needs nothing from the router.
  `RouterStartupOrderTest` boots the real server against its own internal
  port and pins that the `platform-DEFAULT` consumer exists within 3 s of
  start — a first attempt against an unbound port cannot meet that, its
  retry being 5 s away (mutant: bind after the router — fails in 5.5 s).
  Server suite green from clean; **Java e2e 51/51** on this unit alone.
- **Unit 2 (the commit after `3048d6f`) — R-A/R-B**
  (`docs/go-mirror/2026-09-12-router-first-fetch.md`): the first apply runs
  on its own virtual thread so listeners never wait on a config service (Go
  already does this in a goroutine; the router ECS service has a 0 s
  health-check grace period), and a source that has never succeeded is
  retried every 5 s until it does instead of waiting the 5-minute poll (Go
  does NOT do this — mirror item). The periodic poll skips while the
  initial apply is in flight. Four `RouterServerTest` tests, each with a
  killed mutant (sync apply → `@Timeout`; no loop → await; no interrupt on
  leadership loss → thread parked forever; no poll guard → double fetch).
  Server suite green from clean (3,966); **Java e2e 51/51**, and fcdev's
  log shows zero failed config-fetch attempts.

## Re-sync with Go `2783ff9`: portal apps (2026-09-11)

Go moved four functional commits past our last sync (`1215ad5`):
`373fe93` portal apps / per-app grants / derived portal-user state /
profile-only gate, `2fe6bf0` its normative reimplementation spec (and the
gate's platform envelope), `d3eac0d` the SPA client switch, and — from the
earlier merge, missed until the parity run showed it — `f0c3eae`
(`UNSUPPORTED_SECRET_SCHEME`). All ported on branch `portal-apps`. Spec:
`docs/spec/portal-apps.md` (Part A = Java decisions J1–J12, Part B = Go's
spec verbatim). Lockfile re-vendored at `2fe6bf0` (252 operations); embedded
SPA at Go frontend `373fe93`.

| Unit | What | Who |
|---|---|---|
| F | V9 = Go 053, jOOQ, `portalapp` aggregate, grants/invite dates/`state(now)` on `PortalIdentity`, prefix search, `OAuthClient.portalAppId`, Ensure with an app. Go schema fixture first hand-applied (no `pg_dump` in either embedded Postgres), **then re-dumped the same day** from a Go-migrated Postgres 18 in Docker (`pg_dump --schema-only --no-owner --no-privileges`): the fingerprint came out identical, so the hand edit had been right | Sonnet; 8 mutants |
| A | portal-users API: ensure with `portalAppCode`, grant/revoke, search + paging, `state` | Sonnet; 6 mutants (one test found decorative and fixed) |
| B | portal-apps API: create (one tx with its OAuth client, secret once), update, delete (deletes the linked OAuth clients); OAuth-client `portalAppId` | Sonnet; 9 mutants |
| C | login gate (password after verify, flow unconsumed; SSO JIT-grant on first login only; redemption re-check), portal id_token claims, `ProfileOnlyGate` (session contexts now `USER`-typed) | Sonnet; 10 mutants, incl. a real role-less cookie login |
| D | parity: `portal-apps` + `profile-only` scenarios, portal-users and portal extended (+113 steps); e2e: portal flows replace the dead invite flow | Sonnet; orchestrator triaged every DIFF |
| fixes | portal tokens `tier: ""` on the access token and id_token alike (ruling `44e5633` — Java stamped the placeholder `CLIENT`); portal id_token `updated_at` = the identity's, not the mint time; `UNSUPPORTED_SECRET_SCHEME`; the confinement parity step given a role (the gate had turned it into a gate step on both sides); the e2e mail parser reads logback `kvpList` (broken since `a9f7b7e` on 2026-09-09 — forgot-password had been red since) and the reset flow waits for its own subject (the outbox's 2 s poll lands it after the password-changed notice) | orchestrator; mutants on tier, scheme code, parser |

**Parity against Go `2783ff9`: 1,263 steps, 391 OK, 872 ACCEPTED, 0 DIFF,
0 ERROR, 252/252 + 102/102, no stale entries.** Java e2e 49 passed + 2
`fixme` (Go SPA defects P1/P2). Go's e2e column not re-run (the machine ran
out of memory on `e2e:both`). Server + fcdev suites green.

**Then Go `d6b215b` fixed all five (P1–P5, its spec's §11 errata):** SPA
re-synced at `d6b215b`, both e2e `fixme`s lifted, the P3/P5 allow-list
entries deleted. **Java e2e 51/51; parity against `d6b215b` 1,263 steps,
393 OK, 870 ACCEPTED, 0 DIFF, 0 ERROR, no stale entries.** The one kept
difference: Java prefixes the secret-scheme message with the field name.

**Then Go `13e80c9`/`466dc11` (same day):** assign-unassigned
(`POST /api/portal-apps/{id}/assign-unassigned`, the `unassigned` filter,
`unassignedUsers`) and erratum P6 — persist deleted grants not in the loaded
copy, losing a concurrent grant; **Java had the same defect** (J13) and now
deletes only revoked grants. Lockfile 253 operations; SPA at `13e80c9`.
Parity against `466dc11`: 1,282 steps, 0 DIFF, 0 ERROR; Java e2e 51/51. The
harness's Go side now gets an ephemeral metrics port, and a JWT `updated_at`
is masked as a time (rule 3).

Originally, for the owner: `docs/go-mirror/2026-09-11-portal-apps-fix-list.md` —
P1 the "New Portal App" button never renders (the permissions store is never
filled), P2 a cold page load skips the SPA route guard (a role-less user is
not bounced to `/profile`; the server still refuses every call), P3 portal
access token without `azp`, P4 the `"ref"://` message (fixed in Go since; Java now matches its `aws-sm://` list, field-name prefix kept), P5 portal id_token
`updated_at` = mint time. Not built: the SDK portal-claim accessors (J7 — our
SDK has no ID-token principal).

## Vert.x listener cutover — reverted (2026-09-08)

The Vert.x listener work (`docs/vertx-plan.md` Phases 0–3) landed on branch
`vertx-listener` and was merged, replacing Javalin/Jetty with a Vert.x
listener as the sole HTTP implementation. The owner reverted the cutover
the same day: **Javalin (Jetty) is the only HTTP listener again.** Reasons
and the full account are in `docs/vertx-plan.md`'s closing section — in
short, MCP's servlet-based transport and the general servlet-ecosystem
dependency were judged not worth losing for a listener-choice difference
that was within 2% on throughput at the 2-CPU-and-up scale the product
ships at, even though dropping the framework altogether was worth about a
fifth of the one-core gap on its own (`bench/real/RESULTS.md` Round 15) —
that gain turned out to be about class count/metaspace pressure on one
core, not about Vert.x vs. Javalin as libraries.

Mechanically: `git revert -m 1` of the cutover merge (one commit), then a
second commit that re-trimmed the restored state — HTTP/3 (QUIC) stays
dropped (`FC_HTTP3_ENABLED=true` is now a startup error, never a silent
no-op), and `io.flowcatalyst.http.vertx` no longer contains a listener,
only the router's outbound h2c mediation client (`VertxTransport`/
`VertxMediationClient`, `docs/spec/router-h2.md` §5 — `vertx-core` stays a
dependency, `vertx-web` does not). Everything listener-independent that the
Vert.x work also contributed survived: the pool gate (`GatedDataSource`),
the four derived tier-2 admission bulkheads (`docs/spec/admission.md`), the
router's `MediationTransport`/h2c work, `InFlightTracker`'s queue-scoped
broker key, `CapacityGate`/`ConsumerLoop`/`ConsumerSupervisor`, the
client-secret `hashed:v1:` work, and `RequestWorkers` (kept as a class with
its own unit tests, currently without a production caller since Javalin's
thread-per-request model does not go through it).

Full reactor green after the revert: server 3645 (0 failures), fcdev 87 (0
failures); parity corpus unchanged at 1,149 steps (349 OK, 800 ACCEPTED,
0 DIFF, 0 ERROR) against Go. The exec jar is 65.6 MB (was 56.1 MB Vert.x-
only) — restoring Javalin/Jetty/servlet costs about 9.5 MB net of dropping
HTTP/3/QUIC and `vertx-web` again.

## HTTP/2 and HTTP/3 transport (2026-09-06)

**HTTP/3 was dropped 2026-09-08** (see the section above) — this entry is
kept as the design record; `Http3`, `Http3Test` and the quiche dependencies
described below no longer exist. HTTP/2 is unaffected.

`docs/spec/http-transport.md` landed: h2c (cleartext HTTP/2) is now always
on for the API listener (`FC_API_PORT`), and TLS+ALPN (h2, http/1.1) turns
on when TLS material (`FC_TLS_KEYSTORE_PATH`+`FC_TLS_KEYSTORE_PASSWORD` or
`FC_TLS_CERT_PATH`+`FC_TLS_KEY_PATH`) is configured on `FC_TLS_PORT`
(default 8443). HTTP/3 (QUIC, `FC_HTTP3_PORT`) turns on additionally with
`FC_HTTP3_ENABLED=true`, guarded by a native-library probe
(`Http3#quicheLoadFailure`) so a missing quiche binary never takes the
plain/TLS listeners down with it. All Java-only — Go's inbound server is
HTTP/1.1 only, so this is not a parity item.

**With the ALB in front, the production win is h2c to targets** (target
group protocol version `HTTP2`, a terraform/console change) — end-to-end
HTTP/3 to the browser is the ALB's feature, not this process's; the
server's own h3 listener is for topologies where the process terminates
TLS itself (fcdev, a bare host, a future NLB). **Nobody should expect h3
through the ALB from this change.**

Surprise found along the way: Jetty 12.1 auto-installs its own bare
`Alt-Svc: h3=":<port>"` (no `ma` parameter) on every HTTP/2-capable
connector — TLS *and* the plain h2c one — the moment a QUIC connector joins
the same `Server`, which beats an `HttpConfiguration.Customizer` added at
connector-build time (Jetty's own injection runs later, at the HTTP/3
connector's startup). Fixed with a `Handler.Wrapper` installed as the
outermost `Server` handler instead — it runs after Jetty's entire
`customize()` phase finishes, so it reliably has the last word: `put`s the
full value (with `ma=86400`) on secure requests, strips whatever Jetty put
there on plain ones. See `Http3#altSvcHandler`'s javadoc.

quiche (the QUIC/HTTP-3 engine) actually **does** load via the FFM binding
on this dev machine (macOS arm64) — `jetty-quic-quiche-foreign` pulled in
via Maven Central resolved and initialized without error. The end-to-end
h3 client fetch in `Http3Test` still could not be gotten working within the
brief's one-hour HTTP/3 budget (an `SSLHandshakeException` inside Jetty's
own HTTP/3 test client, isolated with `Assumptions.abort` so it reads as
"unverified", not "broken" — every server-side assertion, connector
construction included, passes). Native-image support for the quiche
FFM binding was not investigated in this unit (out of scope per the brief);
treat HTTP/3 as jar/jlink-only until someone checks `-Pnative`.

## Overnight run 2026-09-05 — Phases 0, 1 and 2 done; Phase 3 gated on rulings (handover)

Owner asleep; orchestrator ran `docs/port-plan.md` Phases 0, 1 and 2 to
completion (eleven Sonnet ports merged, every Phase 2 spec written first),
wrote the auth rulings batches that gate Phase 3, and stopped there — no
auth Java without Batch A. Every unit below was reviewed by the orchestrator (code
read, not the report), mutation-checked on its security-bearing assertion,
and merged only after the unit's tests plus the lockfile check were green
in its worktree; main's full suite is re-run after each merge.

**Landed on `main`, in order:**

| Commit | Unit | Notes |
|---|---|---|
| `931d5a7` | Backoff ruling `3b64775` (`lastSuccessAt` bounded to 400 d) + PoolTest flake fix | orchestrator |
| `c6d7e36` | fcdev downloads its Postgres archive on first run — jar 181 → 47 MB | Sonnet; orchestrator added HTTP timeouts. Found zonky's own POM drags four archives in transitively |
| `dd1874b` | Flyway V2–V7 = Go 046–052 (secret grace, dispatch-mode default, **login-attempts partitioned**, X-06 CHECK constraints); Go schema re-captured at HEAD | Sonnet; two Go HEAD defects found → `backlog.md` (seeder writes `'JSON'` against its own CHECK; the login-attempt partition note was later corrected — Go's purger maintains them) |
| `22bbffc` | **X-06 strict stored-enum reads across twelve modules** | Sonnet sweep + orchestrator merge fix-up (CHECK constraints landed underneath it). `AttemptOutcome` no longer reads a corrupt row as a login SUCCESS; `ScopeType` no longer defaults to ANCHOR. Shared `CorruptRowException` → 500 `CORRUPT_ROW` |
| `9a4e6fc` | **authadmin**: anchor domains, client auth configs, IdP role mappings (11 ops) | spec `auth-admin-config.md` by orchestrator; Sonnet port; coverage **203/245** |
| `(merge)` | **serviceaccount** (14 ops), RS256 mint under the platform key, CAS plaintext upgrade, OAuth marker | Sonnet port; orchestrator replaced an HS256-under-app-key minter and a fake OAuth pair in review; coverage **206/245** |
| `(merge)` | **SDK ingest** (5 routes: events, dispatch jobs, audit logs) | Sonnet port; found Go's cross-request event dedup never fires (index includes `created_at`); coverage **208/245** |
| `(merge)` | **principal 404 oracle (PR-3/PR-4), X-02 sync containment, X-08 per-app rollup groups, five residual X-06 readers** | Sonnet; orchestrator mutation-checked the 404 (seven assertions) |
| `(merge)` | **stream processor** (Phase 2 unit 1): fan-out, projections, partition manager, health | spec `stream.md` by orchestrator; Sonnet port; orchestrator mutation-checked the claim transaction |
| `(merge)` | **outbox processor** (Phase 2 unit 2) | spec `outbox.md` by orchestrator; Sonnet port; orchestrator replaced a racy exclusivity test with a held-transaction one that kills the no-lock mutant |
| `7391dbe` | **scheduled-job scheduler + purger** (Phase 2 unit 3): poller, HMAC-signed dispatcher with credential cache, login-attempt partition maintenance | spec `scheduled-job-scheduler.md` by orchestrator; Sonnet port (five mutants killed); orchestrator killed a sixth (signing with the token instead of the secret) |
| `5b88313` | **BFF + `/api/me`** (Phase 1 last unit): dashboard, filter options, developer, event types, roles, scheduled jobs, `/bff/*` aggregate mounts, `/api/me*` | spec `bff.md` by orchestrator; Sonnet port (eight mutants); orchestrator admin-gated the dashboard (spec draft was wrong, agent flagged it) and killed a ninth mutant |
| `(merge)` | **MCP server** (Phase 2 unit 4): 12 tools, 9 resources, streamable HTTP on its own listener, client-credentials token manager + interim static bearer | spec `mcp.md` by orchestrator; Sonnet port (the agent stalled twice waiting on its own suite and never wrote a report — the orchestrator read the code, added the bearer assertion, killed two mutants); coverage unchanged |
| `c55d6dd` | **AWS Secrets Manager DB mode + rotation** (Phase 2 unit 5, last) | spec `db-secret.md` by orchestrator; Sonnet port — the cleanest of the night: ten mutants incl. the disabled timer, a clear report; orchestrator killed an eleventh (credentials clobbered on a failed refresh) |
| `(merge)` | **CORS filter** (Phase 4): allowlist-driven headers, preflight answered ahead of the authenticator, 30 s cache + invalidation | contract `cors.md` §9 by orchestrator; Sonnet port (five mutants); orchestrator added the preflight headers its worktree's spec lacked (specs must be committed before worktrees are cut) and a scope test, two more mutants |
| `(merge)` | **JFR events** for the five Phase 2 loops (Phase 4) | spec `jfr-events.md` by orchestrator; Sonnet (seven mutants, a strong report — it found the spec in the main checkout when its worktree lacked it); orchestrator added the outbox `persisted=false` case and its mutant |
| `(merge)` | **fcdev `mcp`, `outbox` + `create-table`, `upgrade`** (Phase 4) | spec `fcdev-commands.md` §2–§4 by orchestrator; Sonnet (five mutants; found that worktree agents' `mvn install` into the shared `~/.m2` clobber each other — now in `CLAUDE.md`); orchestrator added two tests + mutants |
| `(merge)` | **fcdev `init`** (Phase 4, last stub) | spec `fcdev-commands.md` §1; Sonnet (four mutants; two judgement calls reported, both sound); orchestrator resolved the stub-file conflict, wrote the §4 docs, killed the skipped-admin mutant |
| `a9e583f` | **Phase 3 A1 — token issuance core + `DbClaimsResolver`** | orchestrator; six mutants |
| `181630a` | **Phase 3 A2 — session surface** (`/auth/check-domain` ×2, `/auth/login`, `/auth/logout`, `/auth/me`, `/auth/login-history`; backoff as a real lock, fail-closed store) | orchestrator; five mutants; Go lock-anchor deviation recorded |
| `6b26f29` | **Phase 3 A3 — OAuth-client aggregate + admin API** (12 routes; `acceptsSecret` both-compares; empty grant list ⇒ none, C-Q20) | Sonnet in a worktree, strong; six mutants (five agent, one orchestrator on the null-vs-empty junction split); coverage 229/245 |
| `4643de0` | **Phase 3 A4a — grant store, refresh rotation, rate-limit store + governor** | orchestrator; mutants; JSONB/precision test pitfalls documented in the tests |
| `0d98358` | **Phase 3 A4b — the OAuth / OIDC provider** (`/oauth/authorize`, `/oauth/token` ×3 grants + developer branch, `/oauth/introspect`, `/oauth/revoke`, `/oauth/userinfo`, discovery, JWKS, `/auth/refresh`; per-IP and per-client throttles; A-22 previous-secret signal) | orchestrator; 42 HTTP tests over embedded Postgres, six mutants killed (state ≤116, code↔client binding, previous-secret stamp, apiAccess ceiling narrowing, refresh client binding, introspection `client_id` = azp); wired in `Platform` |
| `fa3a8a9` | **Phase 3 A5 core — the second factor** (TOTP RFC 6238 + QR, e-mail PIN, recovery codes, trusted devices, the HS256 mfa token, the §6.2 login gate, domain policy with the I-Q11 internal term) | orchestrator; 50 tests; seven mutants incl. the two-halved TOTP replay guard; Sonnet unit for the 14 routes + change-password briefed (`docs/process/briefs/2026-09-05-a5-mfa-routes.md`) |
| `15a8bfb` | **Purger sweeps + readiness + alarm** — the ten-step purger (Go's order: payloads, OIDC states, portal flows, rate-limit events at MaxWindow+10 min, lapsed OAuth previous secrets, MFA PINs/devices, reset tokens, approvals marked `EXPIRED`, partitions); `/health` readiness check for the login-attempt partitions (C-Q23) with 503 `DOWN`; `fc_auth_backoff_store_errors_total` alarm counter | orchestrator; five mutants; expired auth rows keep a 24 h grace before removal (I-Q17 "expiry + grace") |
| `2e4fbfd` | **Phase 3 B1 — the OIDC bridge** (`/auth/oidc/login`, `/auth/oidc/callback`, `/auth/oidc/session/end`; discovery + JWKS via nimbus, PKCE, single-use state, nonce/domain/tenant binding, JIT via `CreateUser`/`CreatePortalUser`, best-effort IdP role sync through `SyncIdpRoles`, the per-IP bucket on `/auth/oidc/*` + `/portal/*`; rulings Q1 cache invalidation hook, Q3 fixed `OIDC_VERIFY`, Q5 envelope, Q22 `system` actor) | orchestrator; `OidcBridgeTest` drives a fake IdP served by a second Javalin (real discovery, JWKS, exchange, signed id_tokens); seven mutants (nonce, domain binding, expired state, issuer pattern, allow-list, post-logout URI, protocol-relative return_url). Portal sink (§5.6) is a seam until the portal unit; Platform wiring follows the A5-routes merge |
| `1b093a7` | **Phase 3 C1 — mail transport + notification catalogue** (`platform.mail`: RFC 5322 MIME with `Date`, `Message-ID` and RFC 2047 subjects per I-Q15, a minimal SMTP client — implicit TLS or STARTTLS, `AUTH PLAIN`, dot-stuffing — `FC_SMTP_*` over `SMTP_*`, logging transport when unset; `platform.notify.Notifications`: the §10 catalogue with the `FlowCatalyst` fallback per I-Q16, best-effort, HTML-escaped labels) | orchestrator; the SMTP test scripts an in-process server and pins the dialogue; four mutants (Date header, dot-stuffing, the fallback spelling, label escaping). Wiring (Platform, the MFA `MailSender` seam, `principal.Notifier`) lands with the A5-routes merge |
| `6770386` | **Phase 3 C2 — password reset core** (`platform.passwordreset`: hashed 15-min reset / 72-h invite tokens, one live token per subject, the §8.1 link mailer for both planes through the branding theme, `/auth/password-reset/{request,validate,confirm}` with the five-attempt TOTP gate, `ResetPassword` as the `system` actor, post-reset revocation + notices + enrolment demand, the portal confirm behind a `PortalPasswords` seam, the approval queue behind a seam idle per I-Q19; I-Q14: admin links never ask for the factor, `reset2fa` clears it) | orchestrator; five mutants (factor gate, expired burn, one-live-token, refresh revocation, reset_2fa). Wiring + the principal admin routes' emailer follow the merges |
| `25c5a1f` | **Phase 3 A5 routes — the 14 `/auth/2fa/*` routes + change-password** | Sonnet in a worktree, strong (28 tests, six mutants, honest flag on the SSO gate); orchestrator review added three fixes + three tests: the verify backoff 503 counts the alarm, LAST_FACTOR only for the one confirmed factor being removed (404 otherwise), SSO_MANAGED = the login route's domain rule ∪ federated; full suite 3356 green in the worktree |
| `3175698` | **Platform wiring of the deferred auth units** — SMTP/logging mail transport, the notification catalogue behind `principal.Notifier` + `TwoFactorNotifier`, `ResetLinks` as the principal admin routes' emailers, `/auth/password-reset/*`, the OIDC bridge + its per-IP bucket, the identity-provider change hook invalidating the bridge's client cache (Q1); MFA PINs now go through the real transport | orchestrator; one edit site after the A5 merge; ServerTest/LockfileCoverageTest/PrincipalApiTest/IdentityProviderApiTest green |
| `fa3bd57` | **Phase 3 B2 — the portal plane** (portal identities + `/api/portal-users`, `/portal/authorize`, `/portal/auth/{check-domain,login,password-reset}`) | Sonnet in a worktree, strong (34 tests, six mutants; a random 32-byte flow id kept over a TSID; caught its own event-shadowing bug); orchestrator review: shared grant store, the SSO reset guard's mutant survived until the test gave the SSO address an identity; coverage 234/245; full suite 3404 green in the worktree |
| `6c3a004` | **Phase 3 C3 — passkeys** (`platform.passkey`: Go-shaped `passkey_data`, legacy rows skipped, ceremonies in `oauth_oidc_payloads`, the relying party over yubico `webauthn-server-core` 2.9.0, the six lockfile routes: session-gated registration and list/revoke, public authentication with the decoy challenge, the shared backoff budget in the platform 429 envelope (I-Q24), the sign counter persisted and a non-increasing one refused (I-Q13), events under `platform:iam` (I-Q25)) | orchestrator; `PasskeyApiTest` drives real ceremonies with a software authenticator (ES256 + CBOR); five mutants + one equivalent (the library refuses the counter first); `GrantStore.deleteExpired` now sweeps every expired payload row |
| `77790e0` | **Portal SSO + the last portal seams** — `GET /portal/auth/oidc/login` (flow consumed at start, Q10) and the bridge's portal sink (JIT identity as `system`, `access_denied` for a suspended one, the `ptu_` code, never an `fc_session`); `/oauth/token` redeems `ptu_` codes (identity token, roleless id_token, no refresh) via a `PortalSubjects` seam; the reset confirm's `PortalPasswords` seam over the identity repository | orchestrator; `PortalSsoTest` drives the whole chain through a fake IdP; three mutants (suspended identity signed in, token branch ignoring status, flow left live) |
| `a674149` | **Branding fallback `FlowCatalyst`** (I-Q16 applied to `Branding.DEFAULT_PLATFORM_NAME` too — owner to confirm the public endpoint's spelling, `docs/backlog.md`) | orchestrator |
| `1fd26e7` | **Admin 2FA reset audit row** (`MfaService.resetAllByAdmin`; the last `TODO(port)` in `PrincipalApi`) | orchestrator; pinned in `MfaServiceTest` |
| `c4b4a14` | **Client selection `/auth/client/{accessible,switch,current}`** — the last Go route group not in Java (spec `auth-core.md` §6.5 written from Go): reachable tenants per scope, a switch that mints the full-authority API token after the access and active checks, the current client | orchestrator; two HTTP tests; one mutant (the non-anchor access check) |
| `37a6288` | **Request schema validation in huma's shape** (`shared/openapi/{SchemaValidation,SchemaValidator,ValidationMessages,GoNumbers}`): a before-filter after the authenticator validates every lockfile operation's body and query/path parameters against the lockfile schemas and answers `VALIDATION` with per-field `details.errors` the SPA renders; the startup keyword gate refuses an unimplemented schema keyword; 17 `*ApiTest`s moved from absent-field to blank-field for their domain codes. Three spec corrections proven against huma's source (one alphabetical pass, the query-parameter message, `additionalProperties` as the lockfile has it). **The parity corpus has no VALIDATION diff left and the seven message texts match Go** | Sonnet (strong: read huma rather than trusting my spec); orchestrator mutant on parameter validation killed |
| `916549d` | **CI workflow** (`.github/workflows/ci.yml`, the `port-plan.md` CI item): reactor tests + `tools/jooq-verify.sh` on Temurin 25; the Dockerfile's jlink image built and started router-only until its HEALTHCHECK passes; `-Pnative` on `ubuntu-latest`, `ubuntu-24.04-arm` and `macos-latest` with a `/health` probe on each binary; the parity corpus against `flowcatalyst/flowcatalyst@main` (report artifact; fails on any DIFF/ERROR); the Playwright suite on Java with the Go column behind `E2E_GO_SIDE`. The parity module keeps zonky's linux-amd64 binary (it had excluded it — no amd64 runner could have run the corpus). Unproven on GitHub: no remote yet | orchestrator; router-only start of the jar and the Docker image both probed locally |
| `58187c8` | **HTTP/2 and HTTP/3 on the API listener** (owner requirement 2026-09-06; `docs/spec/http-transport.md`): h2c always on the plain `FC_API_PORT` (the ALB's h2-to-target path), TLS+ALPN → h2/http1.1 on `FC_TLS_PORT` from a PKCS#12 or a PEM pair (`FC_TLS_*`), QUIC → h3 on `FC_HTTP3_PORT` with `FC_HTTP3_ENABLED=true` (quiche FFM binding, probed before install; `Alt-Svc` only with the connector). **Proven with an independent client**: Homebrew curl answers `3 200` over `--http3-only`, `2 200` over ALPN and by h2c prior knowledge. Known limitation (backlog): after an h3 exchange the graceful stop waits the whole grace period. Launch commands carry `--enable-native-access=ALL-UNNAMED` | Sonnet (strong on h2/TLS and the `Alt-Svc` handler finding — Jetty auto-injects its own customizer; stalled twice on quiet long builds); orchestrator added the QUIC stream preset, the curl proof, tied `Alt-Svc` to the connector, pinned the `jetty-quic-quiche-server` dependency, and ran the worktree suite (3533 + transport) green after merging main |
| `6128603` | **Native fcdev** (`fcdev/pom.xml` `-Pnative`, owner ruling #20 — before cutover): picocli's reflection generated by `picocli-codegen` at compile time, `NativeReflectConfig` reused over fcdev + server + usecase classes, zonky/mysql reachability captured into `fcdev/native-config/`; a 116 MB arm64 binary (41 MB gzipped) that inits and starts a fresh embedded database and answers `/health` in ~4 s; CI `native` job builds and probes it on all three platforms. Known gap: the published docs pages are not served from the image (backlog) | Sonnet (strong: found and fixed the incremental-compile trap that silently skipped the annotation processor, and scoped it off test sources under `-Werror`); orchestrator re-ran start/health/SPA/stop with the binary; fcdev tests green in the worktree after merging main |
| `c048ade` | **Re-sync with Go `b3c75cd` + the first Java work of the rulings** — the owner's Go agent had landed five fixes overnight (seeder literal, dispatch permission, `oidcMultiTenant` optional, `clientScoped` on `/api` create/update, `hasLoginClient`, event dedup, 400 `unauthorized_client`, `/api/me` name, `NO_MFA`, trusted-device cookie); the lockfile is re-vendored at `3c22690` (246 operations), the embedded SPA refreshed to `642f5da`, eleven stale allow-list entries deleted. Java: rulings #7 (`clientScoped` on create/update/response, `/api` and BFF), #11 (400 `unauthorized_client` + the attempt row, Go's texts), #16 (`app:` namespace, `RESERVED_CODE`), #19 (strict wire enums: `INVALID_TYPE`, `INVALID_VALUE_TYPE`, `INVALID_STATUS`), #6 (BFF scheduled-job list confines non-anchors to their clients, `total`/`totalPages` agree). Then, as the owner's Go agent kept landing rulings (`ece54fe` #10a/#10b, `b422466` #16/#18), Java followed the same night: events batch ingest is partial success with honest per-item `BAD_REQUEST` slots, audit items without `principalId` are refused per slot (never defaulted), the harness refuses an empty capture instead of masking the run with it. **Corpus against Go `b422466`: 1,149 steps, 0 DIFF, 0 ERROR, 246/246 + 102/102** (revoke-previous-secret joined the contract and got its steps). **Frontend e2e ran on both sides for the first time**: Go 44/49 (the 2FA card is blank on Go — `devices: null`, fix list G8; `clientScoped` dropped by Go's BFF create, G1), Java 49/49 with no pins left | orchestrator; the reactor green; owner items G1–G8 in `docs/go-mirror/2026-09-06-go-fix-list.md` |
| `9132495` | **e2e runner: Go built against the fresh SPA in a scratch copy; byte-exact SPA gate; `E2E_TEST_TIMEOUT_MS` / `E2E_RETRIES`** — the Go tree's `frontend/dist` was two weeks stale and the hash-blanking gate passed it | orchestrator |
| `6167502` | **Frontend e2e re-pinned after the schema filter** (the 2FA fixture and a new API-side identity-provider helper send `oidcMultiTenant: false`; the IdP UI flow is a `test.fail` on the SPA/contract mismatch, backlog) — Java 49/49 (47 + 2 expected failures) | orchestrator |
| `a2aa48f` | **Frontend e2e — 2fa, passkeys, tenancy, authorization, identity** (the confinement flow verified non-vacuous; a real passkey ceremony via CDP; TOTP with computed codes) — **the whole e2e suite is 49 flows on the Java side, all green**; the Go column waits on Go's seeder fix | Sonnet (strong; six SPA behaviours documented, none skipped); orchestrator ran all groups together |
| `0453596` | **Frontend e2e — catalogue, authentication admin, platform** (29 screens, 36 flows incl. the auth group, all on reloaded state; Java 36/36; one expected failure pinning the `clientScoped` drop on both sides) | Sonnet (strong: six SPA traps documented, two product defects found); orchestrator reran the suite |
| `095291e` | **SDK on Jackson 3 only** (owner ruling): the generator emits models only, a nine-line `sdk.generated.ApiClient` serves the two helpers the models call, the Jackson 2 databind/jsr310 dependencies are gone; the SDK's tree is `tools.jackson` + the `jackson-annotations` jar Jackson 3 itself uses. Also ruled: yubico stays for WebAuthn (the server's one runtime-scope Jackson 2 jar), no hand-rolled verifier | orchestrator; `GeneratedModelsOnJackson3Test` round-trips models incl. an `OffsetDateTime`; sdk 47 tests green, fcdev compiles |
| `32bda56` | **Phase 5 — frontend e2e runner + auth group** (`e2e/`, Playwright; spec `frontend-e2e.md`): both fcdevs started on fresh embedded databases, mail-from-log, the SPA gate over Vite's per-build hashes, seven auth flows on reloaded state; Java 7/7; the Go column blocked by Go's own fresh-database seeder defect (backlog) | Sonnet (strong: six runner defects found and fixed by running it); orchestrator ran the Java side and the 17 unit tests |
| `82280ac` | **Phase 5 — BFF findings from S3 closed**: `/bff/roles/filters/applications` lists every active application (Go's rule; bff.md corrected), `/bff/roles/permissions` assembles Go's catalogue (built-ins, then role-granted codes, then the persistent catalogue); platform-scoped scheduled jobs for a client caller are an owner question. **Full corpus now: 0 ERROR, and every remaining diff belongs to the request-schema-validation unit in flight** (30 VALIDATION-envelope steps + 7 message texts) | orchestrator |
| `ddab766` | **Phase 5 — S3 corpus (the 102 routes outside the lockfile) merged and triaged**: surface 102/102. Java aligned: OAuth errors outside the token endpoint carry no cache headers (Go's rule), `/api/me/applications` `clientId` is Go's `""`, the BFF's `specVersions[].schema` renders in jsonb's own text form (`PgJsonb`, keys shorter-first) as Go echoes it. Rulings allow-listed by id (I-Q21, defect 10, PR-3 class on `/api/me/clients/{id}`, I-Q16 on `platformName`); Go defects backlogged (BFF scheduled-job list leaks across clients, `/api/me` name = email, NO_EMAIL_2FA ordering); owner question: the OpenAPI documents (serve the lockfile verbatim is the recommendation). Open: Go's role/permission facets list rows Java's do not — a diagnostic step is in the bff scenario | orchestrator; Sonnet S3 strong |
| `b871c60` | **Service-account OAuth client** — create mints a real `CONFIDENTIAL` client bound to the SERVICE principal in the same transaction; the `unavailable:auth-not-ported` stub is gone; `principalId` presence follows Go | Sonnet (strong; a live `client_credentials` exchange in the test); orchestrator mutant on the grant types killed; worktree suite 3464 green |
| `ece8cee` | **Phase 5 — S1 corpus merged and triaged** (three Sonnet agents, 28 lockfile groups, 245/245 operations hit by scenarios alone). Java defects fixed from the reports: the auth-config OIDC secret stored in plaintext (now sealed like the identity provider's), the portal admin API's invite link still coming from the logging stub in production (a real `ptu_` set-password token now), `/roles/by-source` leniency (Go's 400), the platform-scoped scheduled-job refusal, `PortalUserListItem.name`, `twoFactorMethods` omitted when empty, the service-account token's applications wildcard, passkey parse/attestation messages, assertion options carrying transports, the WebAuthn timeouts, Platform reading five subsystem knobs from the process environment instead of its Env (fcdev and the harness were silently ignored), and the OAuth-client audit `operation` names (Go's `CreateOAuthClientCommand` etc.). Rulings allow-listed by id (PR-3, cron shape, D1, D2, Q7, I-Q16, nil-slice lists, WebAuthn library defaults); Go defects backlogged (batch ingest, audit-log principal default, hasLoginClient). The one systemic gap — huma's schema validation before every handler, with the per-field envelope the SPA displays — is `docs/spec/request-schema-validation.md`, in build by Sonnet; the service-account OAuth-client stub is the other Sonnet unit in flight | orchestrator; harness gained run-wide and automatic id masking, prefix/scenario wildcards, the passkey ceremony |
| `468157a` | **Phase 5 — S2 auth scenarios + the first triage** (`parity/scenarios/auth/{session,oauth-code-flow,mfa}.json`): 30 diffs on the first run, closed as — Java defects fixed: the login surface's `code` envelope (Go's `login` package vs `httperror`; spec §5 row corrected), `typ: JWT` on every minted token, no `scope` claim on full-authority mints (Go `GenerateAccessToken`), the anchor `clients` wildcard kept through a bearer context, logout as `Max-Age=0`, `/oauth/userinfo` on the public path (Go `wire_public.go`), `/auth/client/current` always carrying `client`, bodiless responses without `Content-Type` (`/oauth/revoke`); harness rules added: 3xx body/Content-Type not compared, numeric `exp/iat` as times, stale check only on a full run; rulings allow-listed with their ids (C-Q23 `checks`, C-Q24 `/auth/me` status, trusted-device cookie cleared on password change); owner questions (backlog): introspection `client_id` = azp vs Go's tenant, `/api/me` `name` for a service principal, `client_credentials` 500 on an unbound client (both sides) | orchestrator; S2 session + OAuth = 60 steps OK/ACCEPTED, exit 0 |
| `0abc08d` | **Phase 5 — the parity harness is real** (`parity/` module; first Go-vs-Java run: Go's seeder defect worked around without touching Go, the JDK cookie jar replaced, two normalisation gaps closed, one Java defect fixed — `text/plain` on every 204 — and C-Q23's `checks` allow-listed with its ruling; S0 = 0 DIFF/ERROR) | Sonnet (strong: 44 mutation-checked tests, found and explained every diff itself); orchestrator read every class, ran the S0 twice, wrote the fixes; worktree suite 3460 green |
| `ec55164` | **Application provisioning — the last two lockfile operations** (`ProvisionServiceAccount` TxOperation over four aggregates; `provision-login-client` over `CreateOAuthClient`; `hasLoginClient` computed) — **lockfile coverage 245/245, threshold 1.0** | Sonnet (strong; four mutants; widened two helpers to public and said so); orchestrator mutant on the client→principal link killed; worktree suite 3460 green |
| `fe83fc5` | **Phase 3 C4 — reset approvals** (`platform.resetapproval`: the guarded-UPDATE decision, the real `ApprovalQueue` behind `/auth/password-reset` notifying `platform:client-admin` holders, `GET /api/reset-approvals` + approve/deny with the reviewer's note, 400 `ALREADY_DECIDED`) | Sonnet (strong: five mutants, the decision-outside-the-Plan trade-off argued and recorded); orchestrator mutant on the expiry guard killed; worktree suite 3453 green; coverage 243/245 — the two `provision-*` routes are the last gap (brief `2026-09-05-application-provisioning.md`, Sonnet) |
| `f66f7b1` | **`FC_JWT_ACCESS_TOKEN_TTL_SECS` read; `MigrationsAreAdditiveTest`** — the one server knob the env-parity check found unread now reaches `TokenIssuer.Config` (exp + `expires_in`); the guard cutover.md §1 asks for rejects DROP/RENAME/retype in any non-mirrored migration after V1 (predicate unit-tested; scan vacuous today) | orchestrator; EnvTest/OAuthProviderTest/ServerTest green; Platform wiring line unpinned until parity S2 |
| `4fdc802` | **Phase 5 — cutover + rollback rehearsal design** (`docs/spec/cutover.md`: why the shared database makes rollback "start Go again", seven gates, the nine timed steps incl. cross-side token continuity and a rollback drill every rehearsal, env parity re-derived — 152/160 Go variables read by Java, 7 SDK-only, 1 missing: the access-token TTL, backlogged) | orchestrator |
| `a6f840f` | **Phase 5 — frontend e2e design + embedded SPA refresh** (`docs/spec/frontend-e2e.md`: Playwright in `e2e/`, the same flows against Go and Java started through each side's `fcdev`, index.html equality gate, mail links read from the servers' logs, confinement flow mandatory; `tools/sync-frontend.sh` rebuilds the SPA out of tree from the Go repo and syncs it — the embedded copy dated from the bootstrap commit and is now at frontend source `89b195e`) | orchestrator; `FrontendTest` green on the refreshed copy |
| `7e63fbd` | **Phase 5 — platform parity harness design** (`docs/spec/parity-harness.md`): Go-seeded template database cloned for each side, Go as a subprocess, Java in-process through the adoption path, JSON scenarios with per-side captures, seven fixed normalisation rules (tokens decoded and compared as claim sets), a named allow-list that fails when stale, lockfile + outside-lockfile coverage as a gate; corpus in four phases S0–S3; brief for the harness + S0 smoke | orchestrator; Sonnet builds the harness from the brief |
| `69dbf9e`, `3b924ea` | Specs written: `auth-admin-config.md`, `sdk-ingest.md` | orchestrator. `sdk-ingest.md` §5 D1: Go's dispatch-job ingest checks a permission no role grants |

**Phase 4 (2026-09-05, on the owner's go-ahead): CORS filter, JFR events
for the Phase 2 loops, and all four fcdev stubs landed** — rows above.
Left in Phase 4: the pagination envelope (owner decision, wire change) and
the optional native fcdev build.

**Phase 3 (auth) started 2026-09-05 after every ruling was given.** Landed:
A1 token issuance + store-backed claims resolver (`a9e583f`), A2 the
session surface with the enforced backoff lock (`181630a`), A3 the
OAuth-client aggregate (`6b26f29`, Sonnet), A4a the grant store, refresh
rotation and rate limiting (`4643de0`), A4b the whole OAuth / OIDC provider
(row below). Found while porting A2: Go anchors the enforced lock to the
oldest failure of the ceiling set, not the last failure the spec names —
`docs/backlog.md`. A5's core is in (`fa3a8a9`); its 14 routes and
change-password are a Sonnet unit in flight. The purger's ten sweeps, the
C-Q23 readiness check and the backoff alarm counter followed (row below).
**Next:** merge the A5 routes, then Batch B (OIDC bridge, portal) and
Batch C (WebAuthn, password reset, approvals, mail; the I-Q16
`FlowCatalyst` default spelling lands with branding).
Until the portal unit lands, `/oauth/token` refuses a `ptu_` code with
`invalid_grant "Portal subjects are not supported"`.

Final whole-reactor `mvn clean test` on main at the end of the overnight run:
**usecase 30 · sdk 44 · server 2983 · fcdev 47, zero failures** (server was
2772 when the night started).

**Where to resume (2026-09-06, ~07:00):** Phase 5b is complete — every
2026-09-06 ruling with Java work is in, the native fcdev is built
(`6128603`), and HTTP/2 + HTTP/3 are on the API listener (`58187c8`,
curl-proven). No worktrees are open. What is left is the owner's: the
staging rehearsal (`docs/spec/cutover.md`), the first CI run on a GitHub
remote, and the Go hand-off (`docs/go-mirror/2026-09-06-go-fix-list.md`
§G — G1 `clientScoped` via the BFF create and `EventTypeResponse`, G2 the
random `added` order, G3, G6, G8 the `devices: null` that blanks the 2FA
card on Go). The Go tree is edited concurrently by the owner's own agent:
before any corpus run check `git -C ../flowcatalyst-go log`, re-vendor
`api/openapi.lock.json` when it changed, and re-sync the SPA
(`tools/sync-frontend.sh`) when `frontend/src` moved. Earlier state of the
same day follows.

**Where to resume (2026-09-06, evening):** Phase 3 complete; lockfile
245/245 at threshold 1.0. **Phase 5's verification is in place and clean.**
The parity harness (`parity/`, spec `parity-harness.md`) runs 1,149 steps
across every lockfile operation and every route outside it against a
Go-created database and reports **0 DIFF, 0 ERROR** (against Go `b422466`,
night of 2026-09-06; the Go tree moves, so a run names its Go commit); every
deliberate difference sits in `parity/expected-diffs.json` with its ruling
id, every Go defect in `docs/backlog.md`. The frontend e2e suite (`e2e/`,
Playwright, spec `frontend-e2e.md`) is 49 flows across nine groups, all
green on Java — 47 passes and two `test.fail` pins on SPA defects that
predate the port (`clientScoped` dropped on event-type create; the
identity-provider drawer omitting the lockfile-required `oidcMultiTenant`,
which the schema filter now refuses exactly as Go does); its Go column waits
on Go's one-literal seeder fix (backlog). Run them with
`PARITY_GO_SRC=/Users/andrewgraaff/Developer/flowcatalyst-go mvn -q -pl
parity -am test -Dtest=ParityRunTest -Dsurefire.failIfNoSpecifiedTests=false`
(~12 min) and `cd e2e && pnpm e2e:java`. `.github/workflows/ci.yml` runs
all of it (reactor + jOOQ drift, the jlink image, native-image on three
platforms, the parity corpus against the public Go repo, the Java e2e) —
written against GitHub's runners but unproven, since this repo has no
remote yet; the first push is the owner's. **What is left of Phase 5 is
`docs/spec/cutover.md`**: the staging rehearsal, which needs an environment
only the owner can provide.
Owner items: the twenty questions of 2026-09-06 are ruled
(`docs/rulings-2026-09-06.md`); what is still the owner's is the staging
rehearsal, the first CI run on a GitHub remote, the Go hand-off
(`docs/go-mirror/2026-09-06-go-fix-list.md` §G), and the two shared
defects in `docs/backlog.md` tail (an over-long audit `entityId` is a 500
on both sides; TypeBox and pagination wait for after cutover).

**Sonnet, honestly, across eleven ports:** reliable when the brief names
the template class, the exact routes and the mutants to run; two agents
produced the best work of the night on exactly that shape (outbox
concurrency aside, db-secret). Unreliable on unbriefed judgment — it
invented an HS256 minter under the encryption key and a fake OAuth pair
(serviceaccount), wrote a barrier-based "exclusivity" test that could not
fail (outbox), followed a wrong line in my own spec into an admin gate
that was open to every user (BFF, flagged by the agent, my error), and
one agent stalled twice waiting on its own test run and never wrote a
report (MCP). Nothing it wrote reached main unread.

**Phase 3 gate cleared (owner, 2026-09-05):** every question in
`docs/auth-rulings.md` was asked one by one and ruled; the rulings are
recorded there ("Rulings — Batch A/B/C"), in the Rust ledger, and as a Go
mirror list in `docs/backlog.md` with a verified patch for the mechanical
part in `docs/go-mirror/`. Auth (Phase 3) can start with the first cut:
JWT/RS256 issuance, PKCE, sessions, `/auth/login`, MFA.

**For the owner, collected in `docs/backlog.md`:** three Go HEAD defects
(seed `'JSON'`, unextended partitions, dispatch-ingest permission); the
wire-side leniency the X-06 sweep preserved under `parseWire` (role
`/by-source`, identity-provider create, platform-config value type,
connection update status) — Go's X-06 rejects unknown wire values too, so
this is a yes/no; and the questions in the two new specs' §8/§5.

## fc-server packaging and the default-broker gate (2026-09-04)

The owner restated the two deliverables, the same split as the Go repo:
**`fcdev`** is the developer monolith (fc-server + embedded Postgres + the
built-in Postgres broker + `start|stop|fresh|db upgrade`); **`fc-server`** is
the production server with every subsystem behind `FC_*_ENABLED` and **no
bundled broker** unless `FC_DEFAULT_BROKER=postgres`. Neither is a native
binary: both are executable jars, and JBang is optional for `fcdev` (the
owner does not want to register with JBang yet).

- `server/pom.xml` now shades an attached `flowcatalyst-server-<v>-exec.jar`
  (main class `io.flowcatalyst.server.Main`, `Implementation-Version` stamped
  so `/health` reports the build). The thin jar stays the main artifact, so
  `fcdev`'s own shade is unchanged. `Dockerfile` + `.dockerignore` mirror the
  Go image: Temurin 25 JRE on Alpine, uid 10001, ports 8080/9090, the same
  `wget /health` check. README has a "Run" section.
  **2026-09-05: the image ships a jlink runtime, not a stock JRE** — jdeps
  picks the 13 modules the jar needs, jlink adds the reflection-only ones
  (EC crypto, Unsafe users, JNDI, JMX, zipfs), stripped and compressed, on
  bare Alpine. Image **121 MB** (the `eclipse-temurin:25-jre-alpine` base
  alone is 225 MB); verified router-only in the container: health, router
  health, healthcheck, uid 10001. Still HotSpot with the full JIT.
- **Defect fixed (Java-only):** `Router.configSource` synthesised the Postgres
  broker queue whenever `FLOWCATALYST_CONFIG_URL` was blank, ignoring
  `FC_DEFAULT_BROKER`. Go (`server/run.go:346`) and spec §8.4 only do so when
  the broker is `postgres`; otherwise "no pools will start". A production
  router with neither would have built a queue from the database URL. Now
  gated; the default path also runs `PostgresQueue.initSchema` when a data
  source exists (Go does this in the router bootstrap, Java only did it in the
  scheduler publisher), and a blank database URL falls back to Go's
  `postgresql://postgres@localhost:5432/flowcatalyst`.
  `RouterConfigSourceTest` pins all five branches; removing the gate fails
  two of them (mutation-checked).
- Smoke-verified from the jar: `FC_PLATFORM_ENABLED=false FC_ROUTER_ENABLED=true`
  starts with no database, `/ready` shows only the router, `/router/health`
  is HEALTHY, log says "no pools will start".
- Still open for a router-only default-broker instance: `QueueFactory` needs
  a `DataSource`, but `Main` only opens one for database-backed subsystems,
  so `FC_DEFAULT_BROKER=postgres` on a router-only fc-server logs "needs
  postgres but no database is configured" and starts nothing. Go opens its
  own pgxpool from the URL. Owner question, not fixed here.

## GraalVM native-image trial (2026-09-04/05) — it works, 89 MB

Owner asked "just to see if it would work". It does: `server/target/fc-server`
is an **89 MB** arm64 Mach-O built in ~56 s by `mvn -DskipTests -pl server -am
-Pnative package` under `mise install java@oracle-graalvm-25.0.4.1` (the
project default JDK stays Temurin; the profile is opt-in). Verified with the
binary, not the jar: router-only with no database; platform + router +
default broker against a migrated database; and against an **empty**
database, which Flyway migrated and the seeder populated. Every surface
answered — `/health` with the stamped version, `/ready`, `/router/health`,
the `/api/*` list routes, an event-type create (201), the embedded SPA,
`/openapi.json`, `/docs`, `/metrics`. RSS: 46 MB router-only, ~105 MB full
platform; the same jar is 181 MB router-only.

**The first working image was 183 MB.** The build report (`--emit
build-report`) and analysis call tree found three causes, all self-inflicted:

1. `-H:IncludeResources=(…|io)/.*` swept **every `.class` file under `io/`**
   (netty, prometheus, nats, javalin, ours) into the image heap as bytes —
   24 MB of bytecode the image already contained as code. The pattern now
   names exactly our runtime resources (9 MB, mostly the SPA).
2. The blanket reflection config made **15,000 of our methods entry points**
   (every jOOQ generated method included), defeating dead-code elimination
   and, via `org.jooq.tools.reflect.Compile`, pulling `jdk.compiler` in.
   `io.flowcatalyst.tools.NativeReflectConfig` (test scope, uses the JDK
   class-file API) now registers only records, enums, Jackson-annotated
   classes and jOOQ record types: 906 entries instead of 1,399, and far
   narrower ones.
3. `netty-nio-client` came with the AWS SQS/ELBv2 artifacts as a runtime
   dependency though only the sync clients (apache5) are used. Excluded in
   `server/pom.xml`; the jar lost ~3 MB too. `-Os` added.

Residual: `jdk.compiler` is still reachable (3.5 MB) because jOOQ's SQL
parser (`DefaultParseContext.parseDataTypeEnum` → `Reflect.compile` →
`ToolProvider.getSystemJavaCompiler`) is reachable from jOOQ-internal paths
(`Convert$ConvertAll.from`, `TableImpl.accept`, `MetaImpl`), not from our
code. Cutting it needs a GraalVM substitution and an SDK dependency in the
production module; not worth 3.5 MB.

Four earlier build iterations each fixed one thing: Jackson could not see
record components (reflection config); jOOQ `SQLDataType.<clinit>` NPE on
unregistered array classes (agent-captured metadata in
`server/native-config/`, README there says how to re-capture); `/health`
said `dev` (`-Dfc.version` + `--initialize-at-build-time` for `Version`);
and **Flyway found no migrations** in an image ("unsupported protocol:
resource") — fixed in production code, gated to images: `IndexedMigrations`
is a Flyway `ResourceProvider` over the committed `db/migration.index`,
installed by `Migrator` only when `org.graalvm.nativeimage.imagecode` is
set. `IndexedMigrationsTest` pins index == directory listing **and** that an
indexed Flyway migrates a fresh database; an emptied index fails all three.
**Adding a migration now needs an index line** — the test tells you.

Not done, deliberately: no native tests run in the image (the JVM suite is
the authority), no Linux/Docker native stage (the Dockerfile ships the jar),
no PGO, and the agent metadata covers only the routes exercised above — an
unexercised reflective path (MCP, SQS, NATS, outbox, the auth surface once
ported) surfaces as a runtime "not registered" error, not at build time.

**Suite flake to fix:** `PoolTest.rateLimitWarnsOnceForARun` failed in two
of three full `mvn clean test` runs on 2026-09-04/05 (the DIAG line shows the
RATE_LIMIT warning *was* raised but the counter read 0) and passed alone
every time. Order- or load-dependent, not caused by today's changes; commit
`9e172f3` added the diagnostics for exactly this.

**fcdev size (owner, 2026-09-05):** the 181 MB fcdev jar is 129.5 MB of six
per-platform Postgres archives, of which any machine uses one. The Go fcdev
(fergusstrange/embedded-postgres) downloads the matching zonky archive from
Maven Central on first run and caches it. Zonky's `PgBinaryResolver` hook
makes the same change ~100 lines here and would put fcdev near 50 MB.
Not done; owner's call.

## Router completion drive (2026-09-02)

The owner asked for the full router port to be completed against the
implementation-neutral contract `../flowcatalyst-rust/docs/router-specification.md`
and its ruling ledger `../flowcatalyst-rust/docs/owner-questions.md` (the
authority order is in the spec's §0; `docs/spec/router.md` is pre-ruling).
Go absorbed every ruling in `2e2e466..7ae5acd`, so it is once again an
accurate reference for shape, never for correctness.

The gap audit and unit plan are `docs/spec/router-completion.md`; the platform
half was spec-extracted first into `docs/spec/dispatch-seam.md` (1105 lines,
11 owner questions in §14). Orchestration: Fable 5.1 planned, specced,
reviewed and merged; Sonnet 5 agents at medium effort wrote the code in
isolated git worktrees (builds must not share `target/`), one squash commit
per unit on `main`, full suite re-run on `main` after each merge.

| Unit | Commit | What landed |
|---|---|---|
| 5 observability | `4d2afce` | X-04 notifier floor env-tunable, INFO 1h TTL, `cleanup()` scheduled (A-08), R-52 group-flush list + clear, R-53 series, R-56 instance id |
| 1 delivery contract | `f2402b0` | R-57 5xx boundary (REJECTED is an explicit component, terminal on first attempt), R-12 origin+path breaker key, corpus `metric` column asserted, CIRCUIT_BREAKER/RATE_LIMIT warnings once per transition |
| 4a config lifecycle | `8a41635` | A-10 five-minute re-poll, R-30 last-known-good per source, R-33 gated real reload, R-36 consumer liveness → readiness, CONNECTION + QUEUE_HEALTH warnings |
| 2 A-01 gate | `dffe9b6` | BLOCK_ON_ERROR siblings released unless `FC_ROUTER_PLATFORM_URL` is set; settled reporter (ACK first, fire-and-forget, 1000/chunk, 5s) |
| 6a platform half | `2ea284f` | Cancel/Complete verbs (+ lockfile), one GroupHolding SQL fragment, `/api/dispatch/settled`, reaper, X-06 strict status parse, X-01 subscription default |
| 3 routing | `1dffd24` | `FC_ROUTER_STRICT_ROUTING` gate (off), R-59 synthesised-pool eviction, layer-2 dedup wired, drainer resurrection, per-consumer backpressure |
| 6c processing endpoint | `95929a3` | `/api/dispatch/process` with the §5 outcome table, delivery-time hold-back spending no budget, 5/15/30/60/120s ladder |
| 6b scheduler | `23d4ce1` | claim → mark QUEUED → commit → publish; poolCode composed at publish time; per-job HMAC bearer; stale recovery; scheduler-suffixed election; Postgres publisher |
| 4b lifecycle | `8b632da` | removed pools drain, replaced consumers linger until unreferenced, stall supervisor wired without aborting deliveries, `/monitoring/blocked-groups` (R-04) |

**Three step-3 audits** (fresh Sonnet readers, read-only) found five real
defects the coders' own mutation checks had not: `RouterServer` held the
leadership monitor across a config fetch of up to minutes (a leadership loss
mid-fetch kept the old leader polling); `Pool.submit` racing `close()`
swallowed the rejected task so an IMMEDIATE message was neither acked nor
nacked; the reaper was started and never stopped, sweeping the shared test
database; the dispatch-job GET routes still answered 403 for an out-of-scope
id while PR-3 requires a byte-identical 404; the subscriber response was read
unbounded before the 64 KiB cap. All are fixed or in the pending branches.
The audits also asked for a cross-implementation HMAC vector and pins for the
endpoint's three 500 paths.

The drive closed with the X-01 enum merge (one
`platform.shared.dispatch.DispatchMode`, `Subscription.DEFAULT_MODE` no
longer `IMMEDIATE`), the audit-fix commits, and two full-run flakes fixed at
the root (the throttle metric is one act; the test HTTP readiness probe has
a per-attempt timeout). Final uncontended run: **server 2356 tests green**,
lockfile 192/245 covered, zero drift.

**Open after this drive:** SQS/NATS dispatch publishers, signed subscriber
deliveries (needs `serviceaccount`), the owner questions in
`dispatch-seam.md` §14, the ledger's deferred R-items, and the two backlog
notes on the load-sensitive rate-limit test and leaked test threads.

## Where we are (2026-08-24, evening)

Reactor green on a clean uncontended build, 2026-08-27: **2270 tests** —
usecase 30 · sdk 44 · **server 2156** · fcdev 40, 0 failures. Coverage
**190/243 lockfile operations (78%)**, zero drift. Commits on `main`; one commit
per landed/audited unit.

**Orchestration model** — see `Claude.md` and `docs/process/agent-prompts.md`
§0: Opus 5 orchestrates (specs, scope, verification, debugging, commits),
`sonnet` at medium effort writes the code.

**DIRECTION CHANGE (owner, 2026-08-24): the message router comes next.**
Remaining platform work — the `principal` audit, `sdksync`, the remaining
CRUD aggregates and auth — is **deferred**, not cancelled. It is all still
listed under "Platform work, deferred" below and none of it is blocked.

### Router progress — data plane COMPLETE (2026-08-25)

Spec gate cleared (`docs/spec/router.md` §0, current against Go `eff2a29`).
**565 router tests**, all in the default `mvn test`, no profiles or tags.

| Package | What it holds |
|---|---|
| `router.wire` | `Message` (both Go `omitempty` semantics), `DispatchMode`, sealed `MediationType`, sealed `MediationOutcome`, response parse order, HMAC golden vector |
| `router.policy` | `RetryPolicy` (the **Q3 collapse**), `GroupFlushRegistry`, `CircuitBreaker` + registry, `RateLimiter` |
| `router.pool` | `OrderedGroups` (the **Q1 ruling**), `Pool`, `HttpMediator`, `QueuedMessage` |
| `router.queue` | `Consumer` contract + Postgres, SQS, NATS backends |
| `router.inflight` | `InFlightTracker` — new / redelivery / external-requeue |
| `router.manager` | routing, `ConsumerLoop`, reconfigure, `ConsumerSupervisor`, `RouterShutdown`, `RouterServer` |
| `router.config` | `RouterConfig`, `PoolSpec` (wire) vs `Pool.Config` (runtime), merge |
| `router.standby` | `LeaderElection` + `RedisLockStore` |
| `router.observability` / `.prometheus` / `.api` | metrics collector, warning store, exposition, §9.1 monitoring API |

**Rulings taken while building** (all recorded in `docs/spec/router.md`):

| Q | Ruling |
|---|---|
| Q3 | Two nested retry layers collapse to one flattened schedule; breaker accounting stays **per burst** |
| Q16 | Java scheduler propagates `dispatchMode` and `poolCode` — Go publishes neither, so its ordered path is dead code. Go: mode half done (`7414bc5`), pool half correctly reverted (`7ed2dba`) |
| — | Pool codes namespaced `{clientIdentifier}-{code}`, resolved at publish time; router synthesises `*-DEFAULT-POOL` on demand |
| Q17 | A malformed Postgres row **moves to `queue_messages_failed`** — one bad row used to stop the queue permanently |
| Q28 | **Every** restart attempt counts, not only successful ones — Go's version meant a consumer that could never be rebuilt never escalated |
| Q51 | Carry the real 2xx status (Java done; Go fix in `router-fixes.md`) |
| Q54 | Honour `flushGroup` from any target; revisit logged in `improvements.md` |
| — | 3xx is a **permanent** error: ACK with an error notice, never retried |
| — | Ordered-head failure split by kind: 502/503/504 and transport NACK the group back to the broker; 500 retries 3× then ACKs |

**Open, worth a ruling:** Q56 (`/monitoring/standby-status` reports the lock
key as `instance_id`, so every instance reports the same value — useless for
the one question it answers). Plus Q4–Q15, Q18–Q50 in `router.md` §13, where
"keep" is the standing default.

**Watch items recorded, not solved:** the unavailable path retries at the
*broker's* cadence (nack delay is advisory), so the breaker is what actually
protects a downed target; and ACK-on-500 assumes the target re-drives what
it rejected — true of the platform's dispatch endpoint, not of a third-party
ordered target.

### Hardening pass (2026-08-25)

Four commits after the data plane landed, prompted by an architecture
review. Three confirmed message-loss defects, all sharing a shape worth
remembering: **the loss was invisible from the broker.** The message left,
which is the normal thing to happen, so no counter, log or alert could
distinguish it from a delivery — and in two of the three, a test existed
that asserted the wrong thing and passed.

| Defect | Why it was invisible |
|---|---|
| `MediationOutcome.targetUnavailable()` was a *defaulted* boolean and only two of seven outcomes overrode it, so `CircuitOpen`/`RateLimited`/`Deferred` inherited "the message is at fault" — an ordered group whose head met an open breaker was ACK-deleted, siblings and all | An ACK is what success looks like |
| A worker interrupted mid-backoff returned without releasing in-flight ownership; the redelivery it relied on was then classified as a duplicate and dropped | No broker call at all, so nothing to observe |
| `NatsQueue` and `SqsQueue` each opened an expensive resource and then did more work that can throw before anything owned it — and `QueueFactory` turns the throw into an empty `Optional`, so the reconfigure loop re-leaked on **every config poll** | A failed queue build is logged; the strand is not |

Design consequences kept:

- **No defaulted answers on `MediationOutcome`.** `disposition()` and
  `statusCode()` are both abstract, so all seven records must answer and a
  new outcome cannot inherit a wrong one. `OrderedGroups` switches on the
  disposition rather than on a boolean.
- **`Broker.release(message)`** is a third verb beside ack and nack: give up
  ownership, say nothing to the broker. Nacking would race the broker's own
  redelivery.
- **JFR events at the choke points** (`observability.jfr`) — `MessageSettled`
  on every message that leaves, carrying *who decided* as well as what was
  done; `GroupDecision` with its blast radius; `Dispatch` as a duration
  event. Tests read them back out of a real dumped recording, because a
  `commit()` that runs proves nothing about what JFR persists.
- **`Concurrently`** moved to its own package and now bounds `Pool.handBack`,
  which fanned out with no deadline on the shutdown path.

`StructuredTaskScope` for `Pool` was assessed and **rejected**: unbounded
lifetime, work arriving from consumer poll threads, no join point, and
`fork()` must be called by the scope owner. It belongs where the fan-out is
bounded and joined, which is where it already is.

### Correctness over conformance (2026-08-25)

Owner: *"You have been helping with correctness. I don't just want blind
conformance."* Go is **evidence of what Go does, not of what is correct**.
The port is the one chance to fix what Go shipped, so a harness that freezes
Go's behaviour would make Java inherit those defects and then fail Java for
being right.

`conformance/mediation-outcomes.json` is the §6 outcome table made executable
— 28 cases, language-neutral, stated as HTTP responses so both
implementations run the same file. Where they differ the row asserts the
better behaviour: `correct` names the side, `basis` argues it from the
behaviour itself. **Enforced in code** — a divergence missing either field
fails the build, because a row that does not say which side is right has in
practice picked Go.

Standing divergences (verified against Go `819b390`, not assumed):

| Case | Correct | State |
|---|---|---|
| real 2xx status | java | open — `common.Success()` hard-codes 200 |
| 3xx as permanent | java | open — falls to Go's `default` arm, retried for ever at status 0 |
| 1xx | both | benign client-library difference; every field deciding the message's fate agrees |
| 501 | both | **agreed** — Go fixed it in `4f2d52c`, the corpus caught Java still wrong |

Two defects found while building it, both Java: 501 falling into the generic
`>= 500` branch, and `RateLimited.statusCode()` returning 0 when the outcome
is produced only from a 429.

### Build and tooling notes (2026-08-25)

- **`--enable-preview` is now genuinely enabled** — compiler args *and*
  surefire `argLine`. CONVENTIONS §8 had claimed it was when it was not.
  This **pins the runtime to the Java 25 feature release**: 25.0.1 → 25.0.2
  is fine, 25 → 26 needs a recompile.
- Docs now use `$(mise where graalvm)` instead of a hardcoded JDK path —
  `agent-prompts.md` is pasted into subagent prompts, so a point-release
  bump used to break every delegated agent.
- `timeout(1)` is **not** on macOS. Use surefire's `-Dsurefire.timeout=<s>`
  to bound a test that may hang; `timeout ... mvn` silently exits 127 and
  looks like a passing mutation check.
- **Concurrent Maven runs share `server/target/` and clobber each other.**
  Several "flaky" failures today were this, not real. An agent's completion
  notification does **not** mean its build has stopped — check for live
  Maven processes before trusting a result, and prefer `mvn clean test`
  after any interface change.

### Router work remaining (2026-08-25)

Mounting into the platform server is **done** — `Server.java` starts the
router before the listeners bind and drains it after they stop.

Ordered by what unblocks the most:

1. ~~**Java warning service.**~~ **DONE 2026-08-25**, in two halves. `HttpMediator` takes a
   `Warnings` collaborator and every permanent ACK-drop now raises one; the
   corpus asserts a `warning` column on all 28 cases. `Warnings` moved from
   `manager` to `observability` beside its implementation — the raisers are
   spread across three packages and the contract should not sit inside one
   caller's. **Still open:** the `WarningStore.AUTO_ACKNOWLEDGE_AGE` question
   (constant 45) — deliberately left, it needs an owner ruling, not a silent
   fix.
2. ~~**ELBv2 `TargetGroup`**~~ **DONE 2026-08-25.** `Elbv2TargetGroup` wires
   the three calls behind `AlbTraffic`'s already-tested policy, and `Traffic`
   is now `AutoCloseable` so the SDK client is released on shutdown. **The
   router has no `TODO(port)` left.**
3. ~~**Pool gaps found against Go.**~~ **DONE 2026-08-25.** `markRetrying`
   had no production caller, so two guards that read `attempts` were
   unreachable; `runImmediate` never read `disposition`, so nothing went back
   to the broker and no in-place retry was bounded; the live mediating view
   was missing. Bounding was then applied to the ordered path too. An
   unspecified `dispatchMode` now defaults to **`NEXT_ON_ERROR`**, matching
   Go — Java defaulted to `IMMEDIATE`, which silently gave no ordering to a
   producer that needed it.

4. ~~**Four monitoring routes.**~~ **DONE 2026-08-26** — all five, including
   the whole of `GET /monitoring/in-flight-messages/detail`, which turned out
   to be unported rather than merely missing its `MEDIATING` branch. Outcome
   and every decision in `docs/spec/monitoring-routes.md` "Outcome". The
   router's §9.1 surface now has nothing left that a live data source exists
   for.

   Two claims the plan inherited from the class doc were wrong on re-reading
   the code: the **30-minute window was already kept** (`BrokerStatsCache`
   has `HISTORY` + `windowed`), and **`totalDeferred` is not missing data** —
   Go's `Defer` verb has no production caller, so the field is structurally
   zero on both sides (`router-fixes.md` Fix 10 asks the owner what to do
   about it).

   Found and fixed on the way: `ForceAckResponse.wasMediating` was hard-coded
   `false`, telling every operator force-acking a wedged message that no
   attempt was running. `BrokerStatsCache.refresh` now samples **outside**
   its lock — with an operator-triggered refresh added, holding the monitor
   across broker I/O would let one unreachable broker hang every read of the
   cache during exactly the outage someone is looking at it for.

   Twelve mutation checks, all killed. One (`ageSeconds`' clamp) survived
   first time because it was unreachable after a successful refresh; it is
   now pinned by a backwards clock step, which is the only way it fires.

5. **Go runner Phase 1** (`conformance/go-runner.md`) — Go repo, not this one.
   Needs no Go changes and asserts six of seven fields.
6. **Go runner Phase 2** — extract Go's inline `switch outcome.Result`
   (`pool.go:901`) into a pure function so `disposition` becomes assertable.
7. **Drop-in verification** — side-by-side replay against the Go binary, then
   a cutover rehearsal.

Smaller, tracked in place: `Q41` metrics contract
(`RouterPrometheusCollector.java:54`). **`Q19` is closed** — see below.

### Go drift check, 2026-08-27

Ran against Go `426ac85`. Two live Java defects found and fixed, three auth
changes recorded for the unported side, and several places where Java was
already right.

**Fixed — `Q19`, NATS at-least-once was silently at-most-once.** The broker
id was `<streamSeq>:<consumerSeq>`, and the **consumer** sequence counts
deliveries, so it changes on every redelivery. The tracker read a changed
broker id under a known app id as "a rival copy exists — an external process
requeued work we still own" and ACK-deleted the arrival, so JetStream
destroyed its own copy on every ack-wait lapse; a later release or pool flush
then lost the message with only a "no pending message for receipt" warning.
Both identities now derive from the **stream** sequence, which every delivery
shares. `consumerSeq` was removed from `classify` entirely rather than left
unused, so the mistake is unavailable. Go ruled by fixing it the same way
(`20e9fe7`) with the loss demonstrated, which turns a parked question into a
defect. **The existing test asserted the bug** (`isNotEqualTo` on a
redelivery's broker id) and passed; it now asserts the same id.

**Fixed — TSID string order was noise below the millisecond.** Layout was
`ms | random | seq`; ids sort as strings and Crockford Base32 is
order-preserving, so the bit order **is** the sort order, and the counter that
guarantees uniqueness contributed nothing to ordering. Two ids minted in one
millisecond came out backwards about half the time — and these ids are the
keyset-pagination cursor. Now `ms | seq | random`, matching Go `17e737a`.
**The test documented the defect instead of catching it**: it decoded
`(ms, seq)` and compared that, with a comment explaining that the random bits
sat between them. It now compares the raw strings, which is what actually
sorts in an index.

**Already correct in Java, confirmed against Go's fixes:** redirects are not
followed (`Redirect.NEVER`, with the same reasoning Go reached in `2468140` —
301/302/303 downgrade POST to GET and drop the body, delivering nothing and
reporting success); `Pool.mediating` is keyed by worker `Thread`, not message
id, so `activeWorkers()` cannot under-report or let a loser's exit delete a
winner's entry; there is no `ExtendVisibility`; the Postgres quarantine is
`queue_messages_failed` keeping the latest failure. `89b195e` shows Go
adopting our `NEXT_ON_ERROR` ruling including logging an unrecognised mode —
full convergence on the router's enum.

**Recorded, not fixed:**

- `backlog.md`: **two `DispatchMode` enums with opposite defaults**. The
  router's takes `NEXT_ON_ERROR` per the ruling; `platform.subscription`'s
  still silently takes `IMMEDIATE`. Go applied the ruling at every layer.
  Needs one line from the owner because it changes how existing rows read.
- `dispatchjob.md`: Go `5762aa1` — `BLOCK_ON_ERROR` must hold a group while an
  **earlier** job is `FAILED`/`ERROR` **or backed-off**, compared
  **positionally**. A backed-off job is `PENDING` with a future
  `scheduled_for`, so nothing treated it as holding anything and its
  successors overtook it. The Java scheduler is unported: a note to
  implement, not a defect to fix.
- `auth-core.md` §0 (new): `de868dd` (`FindByServiceAccount` hydrates roles
  only, so an app-scoped SA's token carried an empty `applications` claim),
  `304338a` (the `scope` claim must be bounded by the role ceiling at every
  tier; an explicit request intersecting to nothing is now `invalid_scope`),
  `8d7ddbc` (per-client narrowing must emit canonical `{app}:{role}` names,
  not short names). Auth is unported, so these are corrections the port must
  reproduce rather than defects to fix — `de868dd` also lands on the
  `serviceaccount` unit still on the platform queue.

### Two cross-cutting changes, 2026-08-26

**Jackson 3 (`tools.jackson`)** — owner ruling, reversing the earlier "stay on
2.x": the migration cost is paid once either way, and paying it now avoids
paying it on someone else's schedule. `jackson-annotations` keeps its
`com.fasterxml.jackson.core` coordinate, which Jackson 3 never renamed.

The trap, because it will be hit again: **do not add `jackson-datatype-jsr310`
or `jackson-datatype-jdk8`.** Jackson 3 folded both into databind —
`java.time` lives in `tools.jackson.databind.ext.javatime`. The
`tools.jackson.datatype` jsr310 artifact is *retired*, which is why the BOM
looks like it points at an unpublished version. That is not a broken pointer
to work around, and pinning `3.0.0-rc2` to satisfy it puts a pre-GA
dependency in the build to get behaviour databind already has. Verified: with
no module registered, databind renders an `Instant` as
`2024-03-05T07:08:09.123456789Z` by itself. The fixed six-digit RFC 3339
layout comes from the `micro` `SimpleModule` in `platform/shared/json/Json.java`,
which must stay registered — `JsonTest` pins it, and removing `micro` fails 6
of its 10 assertions. The one remaining jsr310 dependency, in `sdk`, is real:
openapi-generator's templates hardcode Jackson 2.

**`RouterApi` split** — 1337 lines into 11 files, none over 241, `RouterApi`
itself 169. Grouped by resource, not by verb, and each group registers its own
routes so a path and its handler stay adjacent (what Go gets from
`huma.Register`). `Wire` is the `dto.go` counterpart; `Http` holds the shared
query reading and the two §9.1 error shapes. A pure move — no handler body
changed. Checked as one: 55 routes before and after, identical set, each still
bound to the **same** handler, compared as path→handler pairs rather than
paths alone.

### The `DashboardHandlerTest` "flake" was not a flake (2026-08-26)

It failed 3 of 4 in one full-suite run and passed standalone and on three
clean re-runs. First written up here as the Jetty first-connection race
`RouterApiTest.warmUp` absorbs. **That was wrong**, and the giveaway was in
the line already captured: `Failures: 3, Errors: 0` in 0.044s. A dropped
connection surfaces as an `UncheckedIOException` — an **Error**. Three
*assertion* failures, with no time spent, means the requests all succeeded
and returned the wrong body.

The reconstruction that fits every detail: `DashboardHandler` reads
`dashboard.html` from `target/classes` **once, at construction**, and
`readAllBytes` returns whatever has been copied so far without complaint. A
second Maven run over the same `target/` re-copies that resource; catch it
mid-copy and the handler renders an empty page and serves it as `200
text/html`. The three tests sharing the `@BeforeAll` instance then fail their
body assertions, while `rootMountSubstitutesEmptyPrefix` — the only one that
constructs its own handler, later, once the copy has finished — passes. Three
of four, and exactly those three.

So this is the **concurrent-Maven hazard `Claude.md` already documents**,
caught in the act, not a test to stabilise. A `warmUp` retry would not have
prevented it and would have been a fix for a failure mode that was not
occurring.

What was worth changing:

- **`DashboardHandler` now refuses an incomplete template** — it must contain
  the `__FC_API_BASE__` token *and* end in `</html>`. Both are needed: the
  token sits at byte 845 of ~91 KB, so it survives almost any truncation. The
  rules live in a package-private `validated(String)` so a test can state a
  partial document rather than contrive one on a classpath. This matters
  beyond the test — a bad build would otherwise ship a blank dashboard that
  answers 200.
- **`TestHttp.close()` now closes its `HttpClient`.** It never did: 1200
  create/close cycles left 1401 live threads, and closing it brings that to
  1203. The residual ~1 per instance is Javalin's own non-daemon helper
  (`JettyServer.kt:41`), not reclaimed by `app.stop()` and not fixable from
  the harness — recorded in `TestHttp` so nobody re-hunts it there.

Neither is the cause; the cause was running two builds over one `target/`.

### SDK drift picked up from Go (2026-08-26)

Go `7db14b7` / `c7dcb4a` / `2d10924` touched the SDKs' handling of the
application code. Ported and recorded in `docs/spec/sdksync.md` §6:

- `DefinitionSet.defineFromEnv()` + `APP_CODE_ENV` added to the Java SDK, an
  explicit factory rather than a fallback inside `define`. Blank/unset throws
  **at the call site** instead of surfacing later as
  `POST /api/applications/null/…`.
  Java's version splits out `defineFrom(String)` so both branches are
  assertable: Go's test can only exercise whichever branch the machine's
  environment happens to give it, which leaves the rejection path — the one
  that matters — untested wherever the variable is set.
- **No per-definition application override** in the Java SDK, deliberately;
  the Laravel one exists only because its definitions are found by scanning
  the filesystem. Recorded so nobody "fixes" the absence.
- `CreateDispatchJobDto` documented `IMMEDIATE` as the platform default. It
  is `NEXT_ON_ERROR` (owner ruling, below). Corrected here; Go fixed the
  Laravel and TypeScript SDKs in `2d10924` and **missed its own java-sdk** —
  `router-fixes.md` Fix 9.
- `docs/spec/router.md` §2's `dispatchMode` wire row still said "`IMMEDIATE`
  (default when absent/unknown)". Now records the ruling, the deviation from
  Go, and that an *unknown* mode is logged rather than folded into the
  default.

## Next wave

**Superseded 2026-09-05 by [`docs/port-plan.md`](port-plan.md)** — the router
half of the old plan is done (drive closed 2026-09-02); the platform half is
re-sequenced there with the Sonnet/orchestrator split. Short form: Phase 0
housekeeping (auth ruling `3b64775`, the PoolTest flake, fcdev download-on-
first-run) → Phase 1 remaining aggregates + SDK batch + BFF → Phase 2 stream,
outbox, scheduled-job scheduler, purger, MCP, Secrets Manager → Phase 3 auth
(gated on rulings, surfaced in three batches) → Phase 4 cross-cutting →
Phase 5 drop-in verification and CI.

## Owner rulings taken 2026-08-25

| Question | Ruling |
|---|---|
| `BLOCK_ON_ERROR`, untried siblings | **Keep Java's**: ACK them. Go's nack returns them on the *broker's* timer, by which point the head is gone, so the first sibling becomes the new head and is delivered past the failure — breaking the guarantee the mode is named for. Residual gap recorded: nothing marks those jobs `FAILED` for review (platform work). |
| Postgres quarantine | **`queue_messages_failed`, keep the LATEST failure.** Java already matches; Go-side change is Fix 2. |
| `AUTO_ACKNOWLEDGE_AGE` | **1 hour.** |
| Unspecified `dispatchMode` | **`NEXT_ON_ERROR`.** The failure modes are asymmetric: wanting concurrency and getting ordering is visible and cheap to fix; needing ordering and silently getting none is invisible and lands in the target's data. |

**Still needing a ruling:** the webhook's minimum severity (set to `WARNING`,
so `INFO` is dropped — a channel-noise judgement, one line to change).

## Owner rulings outstanding

See `docs/backlog.md` "Owner questions". Rule = no ruling → behaviour kept
as Go has it; a ruling becomes a spec line + conformance test (+ a
"deliberate deviation" note if behaviour changes).

## How to resume

- Build: `JAVA_HOME=$(mise where graalvm) mvn -q test`
  (first run downloads embedded PG 18).
- Per-aggregate pipeline: `docs/process/agent-prompts.md`.
- Reference Go repo: `../flowcatalyst-go` (read-only; never modified).
- Commit per landed+audited unit.
