package io.flowcatalyst.platform.platformconfig;

import io.flowcatalyst.platform.platformconfig.PlatformConfigRepository.SecretRead;
import io.flowcatalyst.platform.shared.encryption.BoundDecryption;
import io.flowcatalyst.platform.shared.encryption.Decryption;
import io.flowcatalyst.platform.shared.encryption.Encryption;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static io.flowcatalyst.db.generated.Tables.APP_PLATFORM_CONFIGS;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.DB;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.DS;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.insertSecretRow;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.run;
import static io.flowcatalyst.platform.platformconfig.ConfigFixtures.storedValue;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// How a `SECRET` is stored (`docs/spec/platformconfig.md` §1.2; Go
/// `storage_internal_pg_test.go`, `ops_pg_test.go`'s legacy conversion): sealed
/// and bound to its row in Go's form, a legacy row readable and repaired,
/// every rewrite a compare-and-set, and fail-closed without a key.
class PlatformConfigSecretStorageTest {

    private static PlatformConfigRepository keyed(Encryption enc) {
        return new PlatformConfigRepository(DS, Optional.of(enc));
    }

    private static PlatformConfig row(PlatformConfigRepository repo, String id) {
        return repo.findById(id).orElseThrow();
    }

    /// Go's AAD, byte for byte (the vector in `EncryptionTest` was sealed with it by Go's own code).
    @Test
    void theAadIsGosLabelThenTheCoordinateNulSeparated() {
        assertThat(PlatformConfigRepository.secretAad("orders", "sftp", "password", null))
                .isEqualTo("fc:platform-config:v1\0orders\0sftp\0password\0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(PlatformConfigRepository.secretAad("orders", "sftp", "password", "clt_1"))
                .isEqualTo("fc:platform-config:v1\0orders\0sftp\0password\0clt_1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /// A value Go stored (sealed by Go's `EncryptBound` under the golden key, the marker
    /// prepended) reads back here; a value Java stored has the same shape. Mutant: the
    /// repository builds its AAD in another order — the Go row no longer opens.
    @Test
    void aSecretGoStoredReadsBackAndJavaStoresTheSameShape() {
        String app = "orders" + run();
        // Go's row is bound to app "orders"; place it there.
        var enc = Encryption.withKey("AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA=");
        var repo = keyed(enc);
        String goRow = insertSecretRow("orders", "sftp", "password", null,
                "encrypted:Ahyolyp1LA9kUhoy0udJTeZpWN8Nx6UDtNxTz14Exg1eqndjjBMQ2JMGZJc=");
        try {
            assertThat(repo.readSecret(row(repo, goRow))).isEqualTo(new SecretRead.Plaintext("go-bound-golden", true));
        } finally {
            DB.deleteFrom(APP_PLATFORM_CONFIGS).where(APP_PLATFORM_CONFIGS.ID.eq(goRow)).execute();
        }
        var c = PlatformConfig.create(ConfigCoordinate.global(app, "sftp", "password"), "x")
                .set("java-secret", ConfigValueType.SECRET, null);
        ConfigFixtures.UOW.inTransaction(tx -> {
            repo.persist(c, tx.dbTx());
            return null;
        });
        String raw = storedValue(c.id());
        assertThat(raw).startsWith("encrypted:").doesNotContain("java-secret");
        assertThat(java.util.Base64.getDecoder().decode(raw.substring("encrypted:".length()))[0]).as("v2").isEqualTo((byte) 2);
        assertThat(enc.decryptBound(raw, PlatformConfigRepository.secretAad(app, "sftp", "password", null)))
                .isEqualTo(new BoundDecryption.Bound("java-secret"));
    }

    /// Go `TestSecretAAD_BoundToItsRow`: a ciphertext copied to another application's row does
    /// not open there. Mutant: the AAD dropped from the seal/open (both rows open).
    @Test
    void aCiphertextCopiedToAnotherRowDoesNotOpen() {
        var enc = ConfigFixtures.freshKey();
        var repo = keyed(enc);
        String a = "pcaad-a" + run();
        String b = "pcaad-b" + run();
        String sealed = "encrypted:" + enc.encryptBound("s3cr3t", PlatformConfigRepository.secretAad(a, "s", "p", null));
        String own = insertSecretRow(a, "s", "p", null, sealed);
        String copied = insertSecretRow(b, "s", "p", null, sealed);
        assertThat(repo.reveal(row(repo, own))).isEqualTo(new SecretRead.Plaintext("s3cr3t", true));
        assertThat(repo.reveal(row(repo, copied))).isEqualTo(new SecretRead.Unreadable(Decryption.Reason.NO_MATCHING_KEY));
        assertThat(storedValue(copied)).as("an unreadable row is left as it is").isEqualTo(sealed);
    }

    /// Go `TestSecretAAD_LegacyFallbackAndRepair` + `TestEncryptLegacySecrets_ConvertsPlaintextRowsOnce`:
    /// a secret sealed before binding is read and the read re-seals it bound; the start-up
    /// conversion does the same for every such row and for legacy plaintext, and a second run
    /// leaves converted rows alone. Mutants: the read repair skipped (the first row stays
    /// unbound); the conversion skipping plaintext rows; the conversion re-sealing bound rows
    /// (the second run changes the value).
    @Test
    void legacyRowsAreReadAndBroughtToTheBoundFormOnce() {
        var enc = ConfigFixtures.freshKey();
        var repo = keyed(enc);
        String app1 = "pclegacy1" + run();
        String app2 = "pclegacy2" + run();
        String app3 = "pclegacy3" + run();
        String unbound = "encrypted:" + enc.encrypt("old-sealed");
        String r1 = insertSecretRow(app1, "s", "p", null, unbound);
        String r2 = insertSecretRow(app2, "s", "p", null, unbound);
        String r3 = insertSecretRow(app3, "s", "p", "clt_legacy3", "old-plain");

        assertThat(repo.readSecret(row(repo, r3))).as("legacy plaintext is readable before conversion")
                .isEqualTo(new SecretRead.Plaintext("old-plain", false));
        assertThat(storedValue(r3)).as("readSecret never writes").isEqualTo("old-plain");

        assertThat(repo.reveal(row(repo, r1))).isEqualTo(new SecretRead.Plaintext("old-sealed", false));
        String repaired = storedValue(r1);
        assertThat(repaired).isNotEqualTo(unbound);
        assertThat(enc.decryptBound(repaired, PlatformConfigRepository.secretAad(app1, "s", "p", null)))
                .as("the read re-sealed it bound").isEqualTo(new BoundDecryption.Bound("old-sealed"));

        assertThat(repo.encryptLegacySecrets()).isGreaterThanOrEqualTo(2);
        assertThat(enc.decryptBound(storedValue(r2), PlatformConfigRepository.secretAad(app2, "s", "p", null)))
                .isEqualTo(new BoundDecryption.Bound("old-sealed"));
        String plainConverted = storedValue(r3);
        assertThat(plainConverted).startsWith("encrypted:").doesNotContain("old-plain");
        assertThat(enc.decryptBound(plainConverted, PlatformConfigRepository.secretAad(app3, "s", "p", "clt_legacy3")))
                .isEqualTo(new BoundDecryption.Bound("old-plain"));

        String r2Before = storedValue(r2);
        repo.encryptLegacySecrets();
        assertThat(storedValue(r2)).as("a converted row is left alone").isEqualTo(r2Before);
        assertThat(storedValue(r3)).isEqualTo(plainConverted);
        assertThat(storedValue(r1)).isEqualTo(repaired);
    }

    /// Go `TestRebind_CompareAndSet`: a value changed after the conversion read it is not
    /// overwritten. Mutant: the `value = old` condition dropped.
    @Test
    void aRebindIsACompareAndSetOnTheValueRead() {
        var repo = keyed(ConfigFixtures.freshKey());
        String app = "pccas" + run();
        String id = insertSecretRow(app, "s", "p", null, "read-by-the-conversion");
        DB.update(APP_PLATFORM_CONFIGS).set(APP_PLATFORM_CONFIGS.VALUE, "set-meanwhile").where(APP_PLATFORM_CONFIGS.ID.eq(id)).execute();
        assertThat(repo.rebind(id, app, "s", "p", null, "read-by-the-conversion", "read-by-the-conversion")).isFalse();
        assertThat(storedValue(id)).as("the newer value survives").isEqualTo("set-meanwhile");
        assertThat(repo.rebind(id, app, "s", "p", null, "set-meanwhile", "set-meanwhile")).isTrue();
    }

    /// Go `TestNoKey_StartsAndFailsClosed` and `TestSecret_NoKey_FailsClosed…`: without a key
    /// the conversion changes nothing and does not fail, every SECRET read is refused (legacy
    /// plaintext included), and a SECRET is never written. A PLAIN value still is.
    @Test
    void withoutAKeyNothingIsConvertedReadOrWritten() {
        var repo = new PlatformConfigRepository(DS, Optional.empty());
        String app = "pcnokey" + run();
        String id = insertSecretRow(app, "s", "p", null, "plain-legacy");
        assertThat(repo.encryptLegacySecrets()).isZero();
        assertThat(storedValue(id)).isEqualTo("plain-legacy");
        assertThat(repo.reveal(row(repo, id))).isEqualTo(new SecretRead.NoKey());
        assertThat(repo.storesSecrets()).isFalse();

        var secret = PlatformConfig.create(ConfigCoordinate.global(app, "s", "q"), "x").set("v", ConfigValueType.SECRET, null);
        assertThatThrownBy(() -> ConfigFixtures.UOW.inTransaction(tx -> {
            repo.persist(secret, tx.dbTx());
            return null;
        })).satisfiesAnyOf(
                e -> assertThat(e).isInstanceOf(PlatformConfigRepository.NoEncryptionKeyException.class),
                e -> assertThat(e).hasRootCauseInstanceOf(PlatformConfigRepository.NoEncryptionKeyException.class));
        assertThat(repo.findById(secret.id())).as("nothing was written").isEmpty();

        var plain = PlatformConfig.create(ConfigCoordinate.global(app, "s", "plain"), "visible");
        ConfigFixtures.UOW.inTransaction(tx -> {
            repo.persist(plain, tx.dbTx());
            return null;
        });
        assertThat(storedValue(plain.id())).as("PLAIN rows are untouched by encryption").isEqualTo("visible");
    }

    /// The conversion touches SECRET rows only. Mutant: the value_type filter dropped.
    @Test
    void theConversionLeavesPlainRowsAlone() {
        var repo = keyed(ConfigFixtures.freshKey());
        String app = "pcplain" + run();
        var plain = PlatformConfig.create(ConfigCoordinate.global(app, "s", "p"), "not-a-secret");
        ConfigFixtures.UOW.inTransaction(tx -> {
            repo.persist(plain, tx.dbTx());
            return null;
        });
        repo.encryptLegacySecrets();
        assertThat(storedValue(plain.id())).isEqualTo("not-a-secret");
    }

    /// The conversion and the read repair log no legacy plaintext, from any logger at any level:
    /// the compare-and-set binds the value it read and the scan fetches it, and jOOQ's DEBUG
    /// execute logger prints both. Mutant: the repository's `Settings` with execute logging off
    /// removed.
    @Test
    void neitherTheConversionNorTheRepairLogsALegacyPlaintext() {
        String legacy = "legacy-plaintext-" + run();
        String app = "pclog" + run();
        var repo = keyed(ConfigFixtures.freshKey());
        String converted = insertSecretRow(app, "s", "p", null, legacy);
        String repaired = insertSecretRow(app, "s", "q", null, legacy);
        var root = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        var level = root.getLevel();
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        root.addAppender(appender);
        root.setLevel(ch.qos.logback.classic.Level.TRACE);
        var jooq = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.jooq");
        var jooqLevel = jooq.getLevel();
        jooq.setLevel(ch.qos.logback.classic.Level.TRACE);
        try {
            assertThat(repo.reveal(row(repo, repaired))).isEqualTo(new SecretRead.Plaintext(legacy, false));
            repo.encryptLegacySecrets();
        } finally {
            root.detachAppender(appender);
            root.setLevel(level);
            jooq.setLevel(jooqLevel);
        }
        assertThat(storedValue(converted)).startsWith("encrypted:");
        assertThat(storedValue(repaired)).startsWith("encrypted:");
        for (var e : appender.list) {
            assertThat(e.getFormattedMessage()).doesNotContain(legacy);
            if (e.getKeyValuePairs() != null) {
                e.getKeyValuePairs().forEach(kv -> assertThat(String.valueOf(kv.value)).doesNotContain(legacy));
            }
        }
    }

    /// A previous key still opens a bound value after a rotation.
    @Test
    void aBoundValueOpensUnderAPreviousKey() {
        String oldKey = Encryption.generateKey();
        String app = "pcrot" + run();
        var old = keyed(Encryption.withKey(oldKey));
        var c = PlatformConfig.create(ConfigCoordinate.global(app, "s", "p"), "x").set("rotated", ConfigValueType.SECRET, null);
        ConfigFixtures.UOW.inTransaction(tx -> {
            old.persist(c, tx.dbTx());
            return null;
        });
        var rotated = keyed(Encryption.fromKeys(Encryption.generateKey(), oldKey).orElseThrow());
        assertThat(rotated.readSecret(row(rotated, c.id()))).isEqualTo(new SecretRead.Plaintext("rotated", true));
    }
}
