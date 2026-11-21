# Spec — external secret references (`aws-sm://`, `aws-ps://`) (`io.flowcatalyst.platform.shared.secretref`)

Mirrored from Go on 2026-11-21 (Go `98ade61c`, `56c43d68`; Go spec
`docs/external-secret-references.md`, hand-off
`docs/java-handoff-2026-11-04-external-secret-references.md`; ledger
`docs/go-mirror/2026-11-21-external-secret-references.md`). Owner ruling in Go,
2026-11-04: **resolved by the platform, at read time.**

A secret value may be a reference to AWS instead of the secret. The platform
stores the reference, never the secret, and resolves it each time it hands the
secret to a consumer, through a short cache, so rotating the secret in AWS
reaches every consumer with nothing to change on the platform. A reference is
not a secret: it may be shown, logged and audited. The resolved value never is.

## 1. Syntax **[C]** shared with Go

| Form | Resolves to |
|---|---|
| `aws-sm://<name-or-arn>` | the secret's `SecretString` (stage `AWSCURRENT`) |
| `aws-sm://<name-or-arn>#<key>` | field `<key>` of the `SecretString` parsed as one JSON object: a string as is, a number or bool as its JSON text exactly as written (`1.50` stays `1.50`); a missing key, `null`, an object or an array is `KEY_MISSING`, and so is a secret that is not one JSON object; a key given twice is its last value |
| `aws-ps://<parameter>` | the parameter's value, `WithDecryption: true` (String and SecureString). The name is everything after `aws-ps://`, so a path parameter is `aws-ps:///inhance/np/x` |

`isReference(v)` is `v` starting with `aws-sm://` or `aws-ps://`, exactly (no
trimming; `null` is not one). A reference whose name is empty is `NOT_FOUND`.
Resolving anything else is `UNSUPPORTED`; nothing resolves `gcp-sm://`,
`vault://` or `env://`, and `env://` must never resolve (it would hand the
platform's own environment to a caller). The region is the ARN's when the name
is an ARN (`arn:partition:service:REGION:…`), else the default region chain's.

## 2. The allow-list and the write checks **[C]**

`FC_SECRET_REFERENCE_ALLOW`: comma-separated entries, each trimmed, empty ones
dropped. **Empty or unset: the feature is off** (every write of a reference is
refused, every stored one fails to resolve with `NOT_ALLOWED`).

- An entry **without** a placeholder is a raw text prefix of the whole
  reference. It admits sibling names (`aws-sm://prod/shared` admits
  `aws-sm://prod/shared-admin/x`); the platform logs one WARN per such entry
  that does not end in `/` when the list is loaded.
- An entry may contain `{app}` and `{client}`, each a whole path segment of the
  entry (after a `/`, before a `/` or the end). It admits a reference only when,
  at those segments, the reference has exactly one whole segment (up to the
  next `/` or `#`) equal to the **owner's** application code and client id
  (`clt_…`, not the identifier). A placeholder the owner does not have (`{client}`
  on an application-wide config, a platform-owned function) never matches; nor
  does an owner value containing `/`, nor a segment that is empty, `.` or `..`.
  A placeholder that is not a whole segment never matches and is logged (WARN)
  at load. Recommended form: `aws-sm://<env>/{app}/` or `…/{app}/{client}/`.
- An ARN reference matches on the ARN text: allowing by name does not allow by
  ARN.
- The owner: a platform-config row's application code and client id; a
  function's address application label (its application's code: codes are
  immutable and a function's must be a DNS label) and its client id.
- The matcher is pinned as a table in `AllowEntriesTest`.

Checked at the write **and** at every resolve, with the same owner, before the
cache: a list narrowed after the write stops the old reference, and a value
cached for one owner is not served to another.

**The write check** (`SecretReferences.checkWrite(value, owner)`; 400, from the
use cases, not the repositories), on function secret writes (`SetFunctionSecret`,
which covers a `db[].secretRef` DSN: in Java that is a secret too) and on
platform-config `SECRET` writes (`SetProperty.validSecretValue`):

| Value (trimmed) | Answer |
|---|---|
| starts `gcp-sm://`, `vault://` or `env://` | 400 `SECRET_REFERENCE_UNSUPPORTED`, naming the scheme and `aws-sm://`, `aws-ps://` |
| `aws-sm://…` / `aws-ps://…` the allow-list does not admit for the owner | 400 `SECRET_REFERENCE_NOT_ALLOWED`, naming the entries (with a sentence on `{app}`/`{client}` when one is scoped), or "the platform allows no secret references (FC_SECRET_REFERENCE_ALLOW is empty)" |
| anything else (`literal:`, `encrypted:`, a DSN, a password) | accepted; checked by nothing here |

`precheckWrite(value)` is the same for a caller that does not know the owner
yet (`SetFunctionSecret`'s validate phase): a placeholder meets any non-empty
segment that is not `.`/`..`. The owner-exact check still runs once the row is
known. A platform-config `PLAIN` value is never checked.

## 3. Where references are resolved

| Read point | When | On failure |
|---|---|---|
| Function secrets → the host's desired document (`FunctionSettingsRepository.resolveSecrets`, called by `DesiredState`) | the stored `value_ref` is tested with `isReference` **before** decryption (a reference is stored verbatim) | left out of `secrets` (so it is in `missingSettings`); the function stays; ERROR once per (function, key, code) per TTL: `address`, `key`, `reference`, `code` |
| Platform-config secret reveal (`PlatformConfigRules.reveal` → `handedOut`) | after decryption, on the plaintext (config secrets are sealed whatever their value), before the audit row | 409 with the code, or 503 `SECRET_REFERENCE_UNAVAILABLE`; no `SECRET_REVEALED` row |
| The ingestion runtime's secret fetch (`PlatformConfigRules.fetchBoundSecretForIngestionRuntime` → `handedOut`; `docs/spec/ingestion.md` §13.3) | after decryption, for the ingestion's own application and client | 409 with the code (audited as `SECRET_FETCH_REFUSED`, WARN), or 503 `SECRET_REFERENCE_UNAVAILABLE` (counted as an error, ERROR, not audited, as Go does) |

How a later read point calls it: `SecretReferences.isReference(plaintext)`; if
so `resolve(plaintext, new SecretOwner(applicationCode, clientId))` and switch
on the `Result`: `Ok(ResolvedSecret)` hands out `value()`, `Err(e)` throws
`e.toUseCase()`; the route catches a `UseCaseException` for which
`SecretReferenceError.isUnavailable(e)` and writes 503 with its code and message
(as `PlatformConfigApi.reveal` does); every other code is the 409 the envelope
already writes.

## 4. The cache **[C] semantics**

Keyed by the AWS object (Secrets Manager or Parameter Store, and the name): the
`#key` forms share their secret's one entry and one fetch.

| Rule | Value |
|---|---|
| fresh | `FC_SECRET_REFERENCE_TTL`, default `5m`: served without asking AWS while younger |
| shared fetch | concurrent misses of one object share one AWS call, which runs on a virtual thread of its own (a waiter's interruption does not end it; the waiter gets `UNAVAILABLE` and keeps its interrupt). Bounded by the client's 30 s call timeout; a waiter gives up after 35 s (`UNAVAILABLE`) |
| stale on error | a fetch that fails while a value is cached that was **fetched** at most `FC_SECRET_REFERENCE_MAX_STALE` ago (default `1h`) serves it and logs WARN `secret reference refresh failed; serving the last value` (`reference`, `code`, `age`, the cause); for any error, not only outages. Past that, the error, and the value is dropped |
| negative cache | a failed fetch (served stale or not) is remembered for 30 s (not configurable): until then the source is not asked again, and a caller gets the stale value or the remembered error naming its own reference |

`FC_SECRET_REFERENCE_TTL` and `_MAX_STALE` are Go durations (`90s`, `5m`,
`1h30m`, `1.5h`); unparseable or not positive is a WARN and the default (they
tune a cache; unlike the payload knobs they do not stop the server).

## 5. Error codes **[C]**

| Code | When |
|---|---|
| `SECRET_REFERENCE_NOT_FOUND` | `ResourceNotFoundException`, `ParameterNotFound`, `ParameterVersionNotFound`, a secret with no string value, a parameter with no value, a reference naming nothing |
| `SECRET_REFERENCE_DENIED` | `AccessDeniedException`, `AccessDenied`, `DecryptionFailure`, `InvalidKeyId`, `KMSAccessDeniedException` |
| `SECRET_REFERENCE_KEY_MISSING` | the `#key` rules of §1 |
| `SECRET_REFERENCE_UNAVAILABLE` | everything else: network, throttling, 5xx, credentials or a region that could not load, a client that could not be built, an interrupted or timed-out wait |
| `SECRET_REFERENCE_NOT_ALLOWED` | §2 |
| `SECRET_REFERENCE_UNSUPPORTED` | the write check; a resolve of a non-reference |

`SecretReferenceError` is a sealed interface, one record per code, each naming
the reference and a detail without a value (a JSON parser's message, which may
quote the secret, is not kept). Messages: `secret reference <ref>: <code>:
<detail>`; to a caller `the secret reference <ref> did not resolve: <detail>`.

## 6. Status mapping (the endpoints that hand a secret out)

`NOT_FOUND`, `DENIED`, `KEY_MISSING`, `NOT_ALLOWED`, `UNSUPPORTED` → 409 with
the code (`SecretReferenceError.toUseCase()` → `UseCaseException.conflict`);
`UNAVAILABLE` → an internal use-case error with that code, which the route
answers **503** `SECRET_REFERENCE_UNAVAILABLE` (retryable), logging WARN with
the code and the message (which names the reference).

## 7. Display

A stored reference is not masked: the platform-config list, get and PUT
answer show it where a `SECRET` shows `***` (the read decrypts each `SECRET`
to know; one that cannot be opened stays `***`); the function secrets list
carries it in `keys[].reference`. The reveal resolves it. (Go's console also
has an administrator's reveal that answers the reference; there is no such
page here.)

## 8. Metrics

On the shared Prometheus registry, Go's names:
`fc_secret_reference_resolve_total{outcome}` (`hit`, `miss`, `stale`) and
`fc_secret_reference_errors_total{code}` (the five resolve codes from the
start at 0; `UNSUPPORTED` when it first happens). A shared fetch counts once.
Labels never carry a reference or a value.

## 9. Configuration

| Variable | Default | Rule |
|---|---|---|
| `FC_SECRET_REFERENCE_ALLOW` | empty (off) | §2 |
| `FC_SECRET_REFERENCE_TTL` | `5m` | §4 |
| `FC_SECRET_REFERENCE_MAX_STALE` | `1h` | §4 |

Read once, in `Server`, for a process that runs the platform API
(`SecretReferenceConfig.fromEnv(env.reader())`). No AWS client is built until
a reference is resolved; then one Secrets Manager and one Parameter Store
client per region, from the default credential chain, each call bounded at
30 s. fcdev's local platform leaves the list unset (off).

**IAM** the platform's task role needs (not in this repository):
`secretsmanager:GetSecretValue` on the allowed secret ARNs, `ssm:GetParameter`
on the allowed parameter ARNs, `kms:Decrypt` on the keys that encrypt them;
scoped to the allowed prefixes.

## 10. Not here

Other schemes; references in other secret holders (IdP client secrets,
service-account credentials); a per-key `referenceError` on the function
settings read model (Go defers it too); the console; the SDKs; fcdev's help text and `--secrets-file`.
