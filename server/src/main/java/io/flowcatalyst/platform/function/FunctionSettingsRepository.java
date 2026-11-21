package io.flowcatalyst.platform.function;

import io.flowcatalyst.db.generated.tables.FnConfig;
import io.flowcatalyst.db.generated.tables.FnSecrets;
import io.flowcatalyst.platform.shared.encryption.Decryption;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.secretref.ResolvedSecret;
import io.flowcatalyst.platform.shared.secretref.SecretOwner;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceError;
import io.flowcatalyst.platform.shared.secretref.SecretReferences;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static io.flowcatalyst.db.generated.Tables.FN_CONFIG;
import static io.flowcatalyst.db.generated.Tables.FN_SECRETS;

/// `fn_config` + `fn_secrets` via jOOQ (spec `function-context.md` §1, D4a).
/// Per-function, per-key settings that outlive a deploy — written by the
/// `SetFunctionConfig`/`SetFunctionSecret`/`DeleteFunctionSecret` TxOperations
/// on their own open transaction ([DbTx]), not through
/// [io.flowcatalyst.sdk.usecase.jdbc.Persist]: there is no single aggregate
/// here, just per-key rows a use case writes alongside its event.
///
/// **Encryption at rest (spec §1):** `fn_secrets.value_ref` holds
/// [Encryption]'s `encrypted:` form, exactly as `ServiceAccountRepository`
/// stores webhook credentials — never plaintext. Encryption is `Optional` at
/// construction; [#putSecret] fails loudly (`SECRET`) rather than ever
/// writing plaintext when no app key is configured. `FunctionApi`'s own 503
/// `ENCRYPTION_UNCONFIGURED` gate is what a caller actually sees for a
/// write; this repository's guard is the second line of defence, and
/// [#decryptSecrets] simply omits anything it cannot decrypt (spec §1: "no
/// app key ⇒ desired state carries no secrets" — the missing entry then
/// shows up as `missingSettings`, not a 500).
///
/// **External secret references** (`docs/spec/secret-references.md`): a
/// secret written as `aws-sm://…` or `aws-ps://…` is stored verbatim (it is
/// not a secret), listed as the reference ([SecretInfo#reference]), and
/// resolved through [SecretReferences] when the desired document is built
/// ([#resolveSecrets]); one that does not resolve is left out and reported.
public final class FunctionSettingsRepository {

    private static final FnConfig C = FN_CONFIG;
    private static final FnSecrets S = FN_SECRETS;

    private final DSLContext dsl;
    private final Optional<Encryption> encryption;
    private final SecretReferences references;

    /// With secret references off ([SecretReferences#disabled]): a stored
    /// reference never resolves, and a write of one is refused.
    public FunctionSettingsRepository(DataSource dataSource, Optional<Encryption> encryption) {
        this(dataSource, encryption, SecretReferences.disabled());
    }

    public FunctionSettingsRepository(DataSource dataSource, Optional<Encryption> encryption,
                                      SecretReferences references) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES);
        this.encryption = Objects.requireNonNull(encryption, "encryption");
        this.references = Objects.requireNonNull(references, "references");
    }

    /// The resolver this repository resolves through, which the secret writes
    /// are checked against too (`SetFunctionSecret`).
    public SecretReferences secretReferences() {
        return references;
    }

    // ── config ────────────────────────────────────────────────────────────

    /// Every `(key, value)` for `functionId`, key order — the GET response's
    /// `values` map.
    public Map<String, String> configMap(String functionId) {
        Objects.requireNonNull(functionId, "functionId");
        Map<String, String> out = new TreeMap<>();
        dsl.select(C.KEY, C.VALUE).from(C).where(C.FUNCTION_ID.eq(functionId))
                .fetch().forEach(r -> out.put(r.value1(), r.value2()));
        return out;
    }

    /// Full replacement of `functionId`'s config (spec §1's `PUT`): every key
    /// not in `values` is deleted, every key in `values` is upserted — on the
    /// caller's open transaction.
    public void replaceConfig(String functionId, Map<String, String> values, String updatedBy, DbTx tx) {
        Objects.requireNonNull(functionId, "functionId");
        Objects.requireNonNull(values, "values");
        Objects.requireNonNull(updatedBy, "updatedBy");
        Objects.requireNonNull(tx, "tx");
        DSLContext txDsl = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        OffsetDateTime now = utc(Instant.now());
        if (values.isEmpty()) {
            txDsl.deleteFrom(C).where(C.FUNCTION_ID.eq(functionId)).execute();
            return;
        }
        txDsl.deleteFrom(C).where(C.FUNCTION_ID.eq(functionId)).and(C.KEY.notIn(values.keySet())).execute();
        for (var e : values.entrySet()) {
            txDsl.insertInto(C)
                    .set(C.FUNCTION_ID, functionId)
                    .set(C.KEY, e.getKey())
                    .set(C.VALUE, e.getValue())
                    .set(C.UPDATED_BY, updatedBy)
                    .set(C.UPDATED_AT, now)
                    .onConflict(C.FUNCTION_ID, C.KEY).doUpdate()
                    .set(C.VALUE, e.getValue())
                    .set(C.UPDATED_BY, updatedBy)
                    .set(C.UPDATED_AT, now)
                    .execute();
        }
    }

    // ── secrets ───────────────────────────────────────────────────────────

    /// One entry of `GET .../secrets` (spec §1) — key, `updatedAt`,
    /// `updatedBy`, **never a value**. `reference` is the stored value when it
    /// is an `aws-sm://` / `aws-ps://` reference (a reference is not a secret:
    /// it is shown, so a person can see what the setting points at), `null`
    /// for every other secret.
    public record SecretInfo(String key, Instant updatedAt, String updatedBy, String reference) {
    }

    /// Every secret's metadata for `functionId`, key order — never a value
    /// (spec §1: "never a value, in any response"); a reference is shown.
    public List<SecretInfo> listSecrets(String functionId) {
        Objects.requireNonNull(functionId, "functionId");
        return dsl.select(S.KEY, S.UPDATED_AT, S.UPDATED_BY, S.VALUE_REF).from(S)
                .where(S.FUNCTION_ID.eq(functionId))
                .orderBy(S.KEY.asc())
                .fetch(r -> new SecretInfo(r.value1(), r.value2().toInstant(), r.value3(),
                        SecretReferences.isReference(r.value4()) ? r.value4() : null));
    }

    /// Every secret KEY set for `functionId` — the `declared`/`missing`
    /// computation, never a value.
    public Set<String> secretKeySet(String functionId) {
        Objects.requireNonNull(functionId, "functionId");
        return Set.copyOf(dsl.select(S.KEY).from(S).where(S.FUNCTION_ID.eq(functionId)).fetchSet(S.KEY));
    }

    /// `true` when `functionId` has a secret named `key` — the DELETE
    /// route's 404 check.
    public boolean hasSecret(String functionId, String key) {
        Objects.requireNonNull(functionId, "functionId");
        Objects.requireNonNull(key, "key");
        return dsl.fetchExists(dsl.selectOne().from(S).where(S.FUNCTION_ID.eq(functionId)).and(S.KEY.eq(key)));
    }

    /// Encrypts `value` and upserts one row, on the caller's open transaction.
    ///
    /// @throws UseCaseException internal `SECRET` when no app key is
    ///                          configured — `FunctionApi`'s 503 gate keeps
    ///                          this from firing on production traffic, but
    ///                          the repository never trusts that and refuses
    ///                          to write plaintext regardless.
    public void putSecret(String functionId, String key, SecretValue value, String updatedBy, DbTx tx) {
        Objects.requireNonNull(functionId, "functionId");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        Objects.requireNonNull(updatedBy, "updatedBy");
        Objects.requireNonNull(tx, "tx");
        String ref = encryptedRef(value.value());
        DSLContext txDsl = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        OffsetDateTime now = utc(Instant.now());
        txDsl.insertInto(S)
                .set(S.FUNCTION_ID, functionId)
                .set(S.KEY, key)
                .set(S.VALUE_REF, ref)
                .set(S.UPDATED_BY, updatedBy)
                .set(S.UPDATED_AT, now)
                .onConflict(S.FUNCTION_ID, S.KEY).doUpdate()
                .set(S.VALUE_REF, ref)
                .set(S.UPDATED_BY, updatedBy)
                .set(S.UPDATED_AT, now)
                .execute();
    }

    /// Deletes one secret row; `true` when a row was actually removed (the
    /// API's 404-vs-204 decision), on the caller's open transaction.
    public boolean deleteSecret(String functionId, String key, DbTx tx) {
        Objects.requireNonNull(functionId, "functionId");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(tx, "tx");
        DSLContext txDsl = DSL.using(tx.connection(), SQLDialect.POSTGRES);
        int deleted = txDsl.deleteFrom(S).where(S.FUNCTION_ID.eq(functionId)).and(S.KEY.eq(key)).execute();
        return deleted > 0;
    }

    /// A stored secret whose reference did not resolve: left out of the
    /// document and reported (`docs/spec/secret-references.md` §3). Names the
    /// reference (not a secret) and the code, never a value.
    public record UnresolvedSecret(String key, String reference, String code) {
        public UnresolvedSecret {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(reference, "reference");
            Objects.requireNonNull(code, "code");
        }
    }

    /// The secrets of one function as the desired document carries them:
    /// `values` by key (sorted), and the references that did not resolve.
    /// `toString` names the keys, never a value.
    public record ResolvedSecrets(Map<String, String> values, List<UnresolvedSecret> unresolved) {
        public ResolvedSecrets {
            values = Collections.unmodifiableMap(new TreeMap<>(values));
            unresolved = List.copyOf(unresolved);
        }

        @Override
        public String toString() {
            return "ResolvedSecrets[keys=" + values.keySet() + " (values redacted), unresolved=" + unresolved + "]";
        }
    }

    /// The plaintext of every stored secret of `functionId` whose key is in
    /// `keys` (spec §1's desired-state restriction: "restricted to the keys
    /// that entry's own manifest declares") — [DesiredState]'s one caller.
    ///
    /// A value that is an `aws-sm://` / `aws-ps://` reference is resolved for
    /// `owner` through [SecretReferences] (cached: this runs on every
    /// control-plane poll) and **never** goes through decryption; one that does
    /// not resolve is left out and listed in [ResolvedSecrets#unresolved].
    /// Anything else is decrypted; a key with no row, or whose `value_ref` fails
    /// to decrypt (a legacy row under another external scheme included), is
    /// simply absent (it surfaces as `missingSettings`, never a 500). Empty
    /// `keys`, or no app key configured, reads nothing.
    public ResolvedSecrets resolveSecrets(String functionId, Set<String> keys, SecretOwner owner) {
        Objects.requireNonNull(functionId, "functionId");
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(owner, "owner");
        if (keys.isEmpty() || encryption.isEmpty()) {
            return new ResolvedSecrets(Map.of(), List.of());
        }
        Encryption enc = encryption.get();
        Map<String, String> out = new TreeMap<>();
        List<UnresolvedSecret> unresolved = new ArrayList<>();
        dsl.select(S.KEY, S.VALUE_REF).from(S)
                .where(S.FUNCTION_ID.eq(functionId)).and(S.KEY.in(keys))
                .orderBy(S.KEY.asc())
                .fetch().forEach(r -> {
                    String key = r.value1();
                    String stored = r.value2();
                    if (SecretReferences.isReference(stored)) {
                        switch (references.resolve(stored, owner)) {
                            case Result.Ok<ResolvedSecret, SecretReferenceError>(var secret) -> out.put(key, secret.value());
                            case Result.Err<ResolvedSecret, SecretReferenceError>(var e) ->
                                    unresolved.add(new UnresolvedSecret(key, stored, e.code()));
                        }
                        return;
                    }
                    switch (enc.decrypt(stored)) {
                        case Decryption.Plaintext(var pt) -> out.put(key, pt);
                        case Decryption.External _, Decryption.Failed _ -> {
                            // dropped: surfaces as missingSettings, never a 500 (spec §1)
                        }
                    }
                });
        return new ResolvedSecrets(out, unresolved);
    }

    private String encryptedRef(String plaintext) {
        if (encryption.isEmpty()) {
            throw UseCaseException.internal("SECRET",
                    "FLOWCATALYST_APP_KEY not configured; cannot encrypt function secret", null);
        }
        try {
            return encryption.get().encryptSecretRef(plaintext);
        } catch (IllegalArgumentException e) {
            throw UseCaseException.validation("INVALID_SECRET_REF", e.getMessage());
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
