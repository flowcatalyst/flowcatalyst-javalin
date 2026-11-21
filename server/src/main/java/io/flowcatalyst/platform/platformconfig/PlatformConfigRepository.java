package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.db.generated.tables.AppPlatformConfigs;
import io.flowcatalyst.db.generated.tables.records.AppPlatformConfigsRecord;
import io.flowcatalyst.platform.shared.encryption.BoundDecryption;
import io.flowcatalyst.platform.shared.encryption.Decryption;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.sdk.usecase.jdbc.Persist;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.APP_APPLICATIONS;
import static io.flowcatalyst.db.generated.Tables.APP_CLIENT_CONFIGS;
import static io.flowcatalyst.db.generated.Tables.APP_PLATFORM_CONFIGS;
import static io.flowcatalyst.db.generated.Tables.IAM_PRINCIPALS;
import static io.flowcatalyst.db.generated.Tables.IAM_SERVICE_ACCOUNTS;

/// `app_platform_configs` via jOOQ — the [PlatformConfig] store, and the
/// storage of a `SECRET` value at rest (`docs/spec/platformconfig.md` §1.2).
/// Reads go through the pool; writes only on the unit of work's
/// transaction ([Persist]), except the storage repair ([#rebind]), which
/// rewrites how a secret is stored and never what it is.
///
/// A `SECRET` is stored as [PlatformConfig#ENCRYPTED_PREFIX] plus a v2
/// envelope ([Encryption#encryptBound]) bound to the row's coordinate
/// ([#secretAad]), in the form Go's platform writes, so either platform reads
/// what the other stored. Without an [Encryption] (no `FLOWCATALYST_APP_KEY`)
/// a `SECRET` is neither written nor read: [#persist] refuses it and
/// [#readSecret] answers [SecretRead.NoKey], legacy plaintext included.
///
/// [#findByCoordinate] is also the read the pre-login public endpoints and
/// branding need (spec §10): `findByCoordinate(ConfigCoordinate.global("platform", "login", "theme"))`.
public final class PlatformConfigRepository implements Persist<PlatformConfig> {

    private static final Logger LOG = LoggerFactory.getLogger(PlatformConfigRepository.class);
    private static final AppPlatformConfigs T = APP_PLATFORM_CONFIGS;
    private static final String SECRET = ConfigValueType.SECRET.name();
    /// jOOQ's execute logging off for every statement of this repository: at DEBUG it prints
    /// bind values and fetched rows, which for a legacy `SECRET` (and the compare-and-set that
    /// converts it) are the plaintext. Nothing here is ever logged by jOOQ, whatever the level.
    private static final Settings SETTINGS = new Settings().withExecuteLogging(false);

    /// Reads: jOOQ acquires and releases a pooled connection per query.
    private final DSLContext dsl;
    private final Optional<Encryption> encryption;

    /// A repository that cannot store or read a `SECRET` — for the readers of
    /// plain values only (branding, the public login theme).
    public PlatformConfigRepository(DataSource dataSource) {
        this(dataSource, Optional.empty());
    }

    /// `encryption` empty: `FLOWCATALYST_APP_KEY` is not configured, and every
    /// `SECRET` write and read fails closed.
    public PlatformConfigRepository(DataSource dataSource, Optional<Encryption> encryption) {
        this.dsl = DSL.using(Objects.requireNonNull(dataSource, "dataSource"), SQLDialect.POSTGRES, SETTINGS);
        this.encryption = Objects.requireNonNull(encryption, "encryption");
    }

    /// Whether a `SECRET` can be stored (a key is configured).
    public boolean storesSecrets() {
        return encryption.isPresent();
    }

    // ── Reads ──────────────────────────────────────────────────────────────

    public Optional<PlatformConfig> findById(String id) {
        return findOne(T.ID.eq(id));
    }

    /// The value at `coordinate`: scope derived from the coordinate, a
    /// `GLOBAL` lookup matching `client_id IS NULL` (spec §1.1).
    public Optional<PlatformConfig> findByCoordinate(ConfigCoordinate c) {
        Condition client = c.clientId() == null ? T.CLIENT_ID.isNull() : T.CLIENT_ID.eq(c.clientId());
        return findOne(T.APPLICATION_CODE.eq(c.applicationCode())
                .and(T.SECTION.eq(c.section()))
                .and(T.PROPERTY.eq(c.property()))
                .and(T.SCOPE.eq(c.scope().name()))
                .and(client));
    }

    /// Every value of one application, by `section, property`.
    public List<PlatformConfig> findByApplication(String applicationCode) {
        return findMany(T.APPLICATION_CODE.eq(applicationCode));
    }

    /// The id of the application with `code`; empty when there is none
    /// (config rows are keyed by code without a foreign key).
    public Optional<String> applicationIdByCode(String code) {
        return dsl.select(APP_APPLICATIONS.ID).from(APP_APPLICATIONS).where(APP_APPLICATIONS.CODE.eq(code))
                .fetchOptional(APP_APPLICATIONS.ID);
    }

    /// The explicit client ids of the service account behind `principalId`;
    /// empty when the principal fronts no service account (spec §3.3).
    public Optional<List<String>> serviceAccountClients(String principalId) {
        return dsl.select(IAM_SERVICE_ACCOUNTS.CLIENT_IDS)
                .from(IAM_PRINCIPALS)
                .join(IAM_SERVICE_ACCOUNTS).on(IAM_SERVICE_ACCOUNTS.ID.eq(IAM_PRINCIPALS.SERVICE_ACCOUNT_ID))
                .where(IAM_PRINCIPALS.ID.eq(principalId))
                .fetchOptional()
                .map(r -> {
                    String[] ids = r.value1();
                    return ids == null ? List.<String>of() : List.copyOf(Arrays.asList(ids));
                });
    }

    /// The clients the application `applicationId` is enabled for (`app_client_configs.enabled`).
    public List<String> applicationEnabledClients(String applicationId) {
        return List.copyOf(dsl.select(APP_CLIENT_CONFIGS.CLIENT_ID).from(APP_CLIENT_CONFIGS)
                .where(APP_CLIENT_CONFIGS.APPLICATION_ID.eq(applicationId).and(APP_CLIENT_CONFIGS.ENABLED.isTrue()))
                .orderBy(APP_CLIENT_CONFIGS.CLIENT_ID)
                .fetch(APP_CLIENT_CONFIGS.CLIENT_ID));
    }

    private Optional<PlatformConfig> findOne(Condition where) {
        return dsl.selectFrom(T).where(where).fetchOptional().map(PlatformConfigRepository::toEntity);
    }

    private List<PlatformConfig> findMany(Condition where) {
        return List.copyOf(dsl.selectFrom(T).where(where).orderBy(T.SECTION.asc(), T.PROPERTY.asc()).fetch()
                .map(PlatformConfigRepository::toEntity));
    }

    // ── Secrets at rest ────────────────────────────────────────────────────

    /// The additional authenticated data a `SECRET`'s ciphertext is bound to
    /// (Go `secretAAD`, byte for byte): a fixed label, then the application,
    /// section, property and client (empty for the application-wide value),
    /// NUL-separated. A ciphertext copied to another row does not open there.
    static byte[] secretAad(String applicationCode, String section, String property, String clientId) {
        return ("fc:platform-config:v1\u0000" + applicationCode + "\u0000" + section + "\u0000" + property + "\u0000"
                + (clientId == null ? "" : clientId)).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] secretAad(PlatformConfig c) {
        return secretAad(c.applicationCode(), c.section(), c.property(), c.clientId());
    }

    /// What reading a `SECRET`'s plaintext came to. An outcome, not an
    /// exception: no key and a value no key opens are routine after a
    /// misconfiguration or a rotation. Not a `Result<String, …>`: its `Ok`
    /// would print the plaintext in `toString`; [Plaintext] does not.
    public sealed interface SecretRead permits SecretRead.Plaintext, SecretRead.NoKey, SecretRead.Unreadable {

        /// The plaintext. `current` is false for a value still stored as
        /// legacy plaintext or sealed without its row binding — readable, and
        /// due to be re-sealed.
        record Plaintext(String value, boolean current) implements SecretRead {
            public Plaintext {
                Objects.requireNonNull(value, "value");
            }

            @Override
            public String toString() {
                return "Plaintext[***, current=" + current + "]";
            }
        }

        /// `FLOWCATALYST_APP_KEY` is not configured: no `SECRET` is read.
        record NoKey() implements SecretRead {
        }

        /// The stored form is marked encrypted and nothing opened it.
        record Unreadable(Decryption.Reason reason) implements SecretRead {
            public Unreadable {
                Objects.requireNonNull(reason, "reason");
            }
        }
    }

    /// The plaintext of `c`, a `SECRET` read from this repository (so
    /// `c.value()` is the stored form). Never writes: [#reveal] is this plus
    /// the read repair. A row without the marker is a legacy plaintext secret
    /// and is answered as it is ([#encryptLegacySecrets] removes them).
    public SecretRead readSecret(PlatformConfig c) {
        if (!c.isSecret()) throw new IllegalArgumentException("not a SECRET: " + c.id());
        if (encryption.isEmpty()) return new SecretRead.NoKey();
        if (!c.value().startsWith(PlatformConfig.ENCRYPTED_PREFIX)) return new SecretRead.Plaintext(c.value(), false);
        return switch (encryption.get().decryptBound(c.value(), secretAad(c))) {
            case BoundDecryption.Bound(var pt) -> new SecretRead.Plaintext(pt, true);
            case BoundDecryption.Unbound(var pt) -> new SecretRead.Plaintext(pt, false);
            case BoundDecryption.Failed(var reason) -> new SecretRead.Unreadable(reason);
        };
    }

    /// [#readSecret] with read repair: a secret still stored as plaintext or
    /// sealed without its row binding is re-sealed bound, by a compare-and-set
    /// on the value that was read (a value changed meanwhile is left alone).
    /// A failed repair is logged, never the read's failure.
    public SecretRead reveal(PlatformConfig c) {
        var read = readSecret(c);
        if (read instanceof SecretRead.Plaintext(var pt, var current) && !current) {
            try {
                rebind(c.id(), c.applicationCode(), c.section(), c.property(), c.clientId(), c.value(), pt);
            } catch (RuntimeException e) {
                LOG.atWarn().setMessage("platform config: secret read repair failed")
                        .addKeyValue("id", c.id()).addKeyValue("error", e.getClass().getSimpleName()).log();
            }
        }
        return read;
    }

    /// Brings every `SECRET` row to the current storage, once, at start-up:
    /// rows still stored as plaintext are encrypted, rows sealed before the
    /// ciphertext was bound to its row are re-sealed bound. Answers how many
    /// rows it changed. Each row is replaced by a compare-and-set on the value
    /// it read, so a conversion at one replica's start-up cannot undo a value
    /// set meanwhile. Idempotent.
    ///
    /// Without a key nothing can be converted: the rows are counted and
    /// logged, and the platform still starts (every `SECRET` read and write
    /// fails closed until a key is configured). A row no configured key opens
    /// is counted, logged and left as it is.
    public int encryptLegacySecrets() {
        var rows = dsl.select(T.ID, T.APPLICATION_CODE, T.SECTION, T.PROPERTY, T.CLIENT_ID, T.VALUE)
                .from(T).where(T.VALUE_TYPE.eq(SECRET)).orderBy(T.ID).fetch();
        if (encryption.isEmpty()) {
            if (!rows.isEmpty()) {
                LOG.atError().setMessage("platform config: FLOWCATALYST_APP_KEY is not set; SECRET values cannot be read or written until it is")
                        .addKeyValue("secrets", rows.size()).log();
            }
            return 0;
        }
        int changed = 0;
        int unreadable = 0;
        for (var row : rows) {
            String id = row.get(T.ID);
            String app = row.get(T.APPLICATION_CODE);
            String section = row.get(T.SECTION);
            String property = row.get(T.PROPERTY);
            String client = row.get(T.CLIENT_ID);
            String stored = row.get(T.VALUE);
            if (!stored.startsWith(PlatformConfig.ENCRYPTED_PREFIX)) {
                if (rebind(id, app, section, property, client, stored, stored)) changed++;
                continue;
            }
            switch (encryption.get().decryptBound(stored, secretAad(app, section, property, client))) {
                case BoundDecryption.Bound _ -> {
                    // already in the current form: nothing to do
                }
                case BoundDecryption.Unbound(var pt) -> {
                    if (rebind(id, app, section, property, client, stored, pt)) changed++;
                }
                case BoundDecryption.Failed _ -> unreadable++;
            }
        }
        if (unreadable > 0) {
            LOG.atWarn().setMessage("platform config: SECRET values that no configured key opens were left as they are "
                            + "(after a key rotation, set FLOWCATALYST_APP_KEY_PREVIOUS)")
                    .addKeyValue("count", unreadable).log();
        }
        return changed;
    }

    /// Stores `plaintext` sealed and bound to its row, replacing `old` only
    /// while it is still the stored value (compare-and-set). No `updated_at`
    /// bump: the value did not change, only how it is stored. Answers
    /// whether the row was changed.
    boolean rebind(String id, String applicationCode, String section, String property, String clientId,
                   String old, String plaintext) {
        Encryption enc = encryption.orElseThrow(NoEncryptionKeyException::new);
        String sealed = PlatformConfig.ENCRYPTED_PREFIX
                + enc.encryptBound(plaintext, secretAad(applicationCode, section, property, clientId));
        return dsl.update(T).set(T.VALUE, sealed)
                .where(T.ID.eq(id).and(T.VALUE_TYPE.eq(SECRET)).and(T.VALUE.eq(old)))
                .execute() == 1;
    }

    /// The form `c` is written in: a `SECRET`'s value (plaintext, since `c`
    /// is about to be written) sealed and bound to its row; anything else
    /// as it is.
    private String storedValue(PlatformConfig c) {
        if (!c.isSecret()) return c.value();
        Encryption enc = encryption.orElseThrow(NoEncryptionKeyException::new);
        return PlatformConfig.ENCRYPTED_PREFIX + enc.encryptBound(c.value(), secretAad(c));
    }

    /// A `SECRET` was about to be written with no key configured. The use
    /// case refuses that earlier (`ENCRYPTION_NOT_CONFIGURED`); this is the
    /// last line, so plaintext is never stored. Names no value.
    public static final class NoEncryptionKeyException extends IllegalStateException {
        NoEncryptionKeyException() {
            super("platform config: no encryption key configured (FLOWCATALYST_APP_KEY); a SECRET is not stored in plaintext");
        }
    }

    // ── Writes (inside the unit of work's transaction only) ────────────────

    /// Upserts `ON CONFLICT (id)`: only `value_type`, `value`, `description`
    /// and `updated_at` change on an existing row; the coordinate and
    /// `created_at` are insert-only; `updated_at` is stamped `now()` here (spec §9).
    /// A `SECRET`'s value is written sealed (see the class doc).
    ///
    /// @throws NoEncryptionKeyException a `SECRET` with no key configured
    @Override
    public void persist(PlatformConfig c, DbTx tx) {
        String value = storedValue(c);
        DSLContext txDsl = DSL.using(tx.connection(), SQLDialect.POSTGRES, SETTINGS);

        var row = new LinkedHashMap<Field<?>, Object>();
        row.put(T.VALUE_TYPE, c.valueType().name());
        row.put(T.VALUE, value);
        row.put(T.DESCRIPTION, c.description());
        row.put(T.UPDATED_AT, utc(Instant.now()));
        txDsl.insertInto(T)
                .set(T.ID, c.id())
                .set(T.APPLICATION_CODE, c.applicationCode())
                .set(T.SECTION, c.section())
                .set(T.PROPERTY, c.property())
                .set(T.SCOPE, c.scope().name())
                .set(T.CLIENT_ID, c.clientId())
                .set(T.CREATED_AT, utc(c.createdAt()))
                .set(row)
                .onConflict(T.ID).doUpdate().set(row)
                .execute();
    }

    @Override
    public void delete(PlatformConfig c, DbTx tx) {
        DSL.using(tx.connection(), SQLDialect.POSTGRES, SETTINGS).deleteFrom(T).where(T.ID.eq(c.id())).execute();
    }

    // ── Row ↔ entity ───────────────────────────────────────────────────────

    private static PlatformConfig toEntity(AppPlatformConfigsRecord row) {
        return new PlatformConfig(
                row.getId(),
                row.getApplicationCode(),
                row.getSection(),
                row.getProperty(),
                scope(row.getId(), row.getScope()),
                row.getClientId(),
                valueType(row.getId(), row.getValueType()),
                row.getValue(),
                row.getDescription(),
                row.getCreatedAt().toInstant(),
                row.getUpdatedAt().toInstant());
    }

    /// [ConfigScope#parse], wrapped so a corrupt stored value fails loudly
    /// with the offending row's id (X-06).
    private static ConfigScope scope(String rowId, String stored) {
        try {
            return ConfigScope.parse(stored);
        } catch (ConfigScope.UnrecognisedConfigScopeException e) {
            throw new CorruptPlatformConfigException(rowId, e);
        }
    }

    /// [ConfigValueType#parse], wrapped so a corrupt stored value fails
    /// loudly with the offending row's id (X-06).
    private static ConfigValueType valueType(String rowId, String stored) {
        try {
            return ConfigValueType.parse(stored);
        } catch (ConfigValueType.UnrecognisedConfigValueTypeException e) {
            throw new CorruptPlatformConfigException(rowId, e);
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
