package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.ClientRepository;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.PrincipalType;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import io.flowcatalyst.testpg.TestPg;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

import javax.sql.DataSource;
import java.time.Clock;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import static io.flowcatalyst.db.generated.Tables.APP_CLIENT_CONFIGS;
import static io.flowcatalyst.db.generated.Tables.APP_PLATFORM_CONFIGS;
import static io.flowcatalyst.db.generated.Tables.IAM_PRINCIPALS;
import static io.flowcatalyst.db.generated.Tables.IAM_SERVICE_ACCOUNTS;
import static io.flowcatalyst.db.generated.Tables.TNT_CLIENTS;

/// Rows and principals the platform-config tests share. The fixture database
/// is never truncated, so every name is suffixed with a per-call run id.
public final class ConfigFixtures {

    public static final DataSource DS = TestPg.dataSource();
    public static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    public static final UnitOfWork UOW = new UnitOfWork(DS, new PlatformSink(Json.MAPPER));

    private ConfigFixtures() {
    }

    /// A fresh six-character lower-case suffix.
    public static String run() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
    }

    /// An encryption service under a freshly generated key.
    public static Encryption freshKey() {
        return Encryption.withKey(Encryption.generateKey());
    }

    /// The rules over the fixture database with `encryption` and the audit log wired.
    public static PlatformConfigRules rules(Optional<Encryption> encryption) {
        return rules(new PlatformConfigRepository(DS, encryption));
    }

    public static PlatformConfigRules rules(PlatformConfigRepository repo) {
        return new PlatformConfigRules(repo, new ClientRepository(DS), Optional.of(new AuditLogRepository(DS)),
                Clock.systemUTC());
    }

    /// Makes sure an application `code` exists; answers its id.
    public static String application(String code) {
        return TestPg.ensureApplication(DS, code);
    }

    /// A client with `identifier` (also its name); answers its id.
    public static String client(String identifier) {
        String id = EntityType.CLIENT.generate();
        DB.insertInto(TNT_CLIENTS).set(TNT_CLIENTS.ID, id).set(TNT_CLIENTS.NAME, identifier)
                .set(TNT_CLIENTS.IDENTIFIER, identifier).execute();
        return id;
    }

    /// `applicationId` enabled (or disabled) for `clientId`.
    public static void clientConfig(String applicationId, String clientId, boolean enabled) {
        DB.insertInto(APP_CLIENT_CONFIGS).set(APP_CLIENT_CONFIGS.ID, EntityType.APP_CLIENT_CONFIG.generate())
                .set(APP_CLIENT_CONFIGS.APPLICATION_ID, applicationId).set(APP_CLIENT_CONFIGS.CLIENT_ID, clientId)
                .set(APP_CLIENT_CONFIGS.ENABLED, enabled).execute();
    }

    /// A service account of `applicationId` with explicit `clientIds` (empty:
    /// none) and the SERVICE principal that fronts it; answers the principal id.
    public static String serviceAccountPrincipal(String applicationId, List<String> clientIds) {
        String sa = EntityType.SERVICE_ACCOUNT.generate();
        String prn = EntityType.PRINCIPAL.generate();
        DB.insertInto(IAM_SERVICE_ACCOUNTS).set(IAM_SERVICE_ACCOUNTS.ID, sa).set(IAM_SERVICE_ACCOUNTS.CODE, "sa-" + sa)
                .set(IAM_SERVICE_ACCOUNTS.NAME, "sa-" + sa).set(IAM_SERVICE_ACCOUNTS.CLIENT_IDS, clientIds.toArray(String[]::new))
                .set(IAM_SERVICE_ACCOUNTS.APPLICATION_ID, applicationId).execute();
        DB.insertInto(IAM_PRINCIPALS).set(IAM_PRINCIPALS.ID, prn).set(IAM_PRINCIPALS.TYPE, "SERVICE")
                .set(IAM_PRINCIPALS.SCOPE, "ANCHOR").set(IAM_PRINCIPALS.NAME, "sa-" + sa)
                .set(IAM_PRINCIPALS.SERVICE_ACCOUNT_ID, sa).execute();
        return prn;
    }

    /// A full platform administrator: anchor, all applications, the super-admin wildcard.
    public static AuthContext superAdmin() {
        return new AuthContext(EntityType.PRINCIPAL.generate(), PrincipalType.USER, Scope.ANCHOR, "admin@x.io", null,
                List.of("*"), List.of(), List.of(), true, List.of("platform:*:*:*"), null);
    }

    /// An anchor, all-applications principal holding exactly `permissions`.
    public static AuthContext anchor(String... permissions) {
        return new AuthContext(EntityType.PRINCIPAL.generate(), PrincipalType.USER, Scope.ANCHOR, "a@x.io", null,
                List.of("*"), List.of(), List.of(), true, List.of(permissions), null);
    }

    /// An application's service account: anchor tier, bound to `applicationIds`.
    public static AuthContext serviceAccount(String principalId, List<String> applicationIds, String... permissions) {
        return new AuthContext(principalId, PrincipalType.SERVICE, Scope.ANCHOR, null, null, List.of("*"), List.of(),
                applicationIds, false, List.of(permissions), null);
    }

    /// A client-tier principal with `clients` in its claim.
    public static AuthContext tenant(List<String> clients, List<String> applicationIds, boolean allApplications,
                                     String... permissions) {
        return new AuthContext(EntityType.PRINCIPAL.generate(), PrincipalType.USER, Scope.CLIENT, "t@x.io", null,
                clients, List.of(), applicationIds, allApplications, List.of(permissions), null);
    }

    /// The raw `value` column of row `id`.
    public static String storedValue(String id) {
        return DB.select(APP_PLATFORM_CONFIGS.VALUE).from(APP_PLATFORM_CONFIGS).where(APP_PLATFORM_CONFIGS.ID.eq(id))
                .fetchSingle(APP_PLATFORM_CONFIGS.VALUE);
    }

    /// A `SECRET` row written directly (a legacy or a copied value); answers its id.
    public static String insertSecretRow(String app, String section, String property, String clientId, String value) {
        String id = EntityType.PLATFORM_CONFIG.generate();
        DB.insertInto(APP_PLATFORM_CONFIGS).set(APP_PLATFORM_CONFIGS.ID, id)
                .set(APP_PLATFORM_CONFIGS.APPLICATION_CODE, app).set(APP_PLATFORM_CONFIGS.SECTION, section)
                .set(APP_PLATFORM_CONFIGS.PROPERTY, property)
                .set(APP_PLATFORM_CONFIGS.SCOPE, clientId == null ? "GLOBAL" : "CLIENT")
                .set(APP_PLATFORM_CONFIGS.CLIENT_ID, clientId)
                .set(APP_PLATFORM_CONFIGS.VALUE_TYPE, "SECRET").set(APP_PLATFORM_CONFIGS.VALUE, value).execute();
        return id;
    }
}
