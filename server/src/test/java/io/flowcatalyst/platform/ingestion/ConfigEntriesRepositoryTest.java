package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.CONFIGS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.RUNTIME_KINDS;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.find;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.save;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// The config entries of section `ingest` as the ingestion reads them (Go
/// `config_pg_test.go`: `TestSectionNameIsTheOneThePlatformConfigReserves`,
/// `TestResolveReadsTheEntryOfTheIngestionsClient`,
/// `TestNamingConfig_LiveOrLatestVersionOfTheSameApplicationAndClient`,
/// `TestConfigNamed_TheLiveVersionsKeyElseTheLatests`; the poll's resolution
/// of `TestPoll_*` without the poll, which is the runtime API's), and the
/// reads beside them: the secrets missing at a client, the kind's schema and
/// the secret names it declares, the secret fetches.
class ConfigEntriesRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-11-21T10:00:00Z");
    private static final String SFTP_VALUE = "{\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\",\"username\":\"feed\","
            + "\"credential\":{\"name\":\"sftp-password\"},\"every\":\"PT5M\",\"knownHosts\":\"sftp.example.com ssh-ed25519 AAAA\"}";
    private static final String SFTP_INLINE = "{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,\"directory\":\"/in\","
            + "\"username\":\"feed\",\"credential\":{\"name\":\"pw\"},\"every\":\"PT5M\",\"knownHosts\":\"k\"}";

    private record Env(Application app, Client client) {
        Ingestion live(String code, Definition def) {
            Ingestion i = Ingestion.create(app.id(), client.id(), code, def, true, null, null, NOW);
            save(i);
            return find(i.id());
        }
    }

    private static Env env() {
        return new Env(IngestionTestKit.integration("cfg"), IngestionTestKit.client("Cfg"));
    }

    /// A definition around a source whose target gives the URL (so an entry need not).
    private static Definition refDef(String source) {
        return parse(definition(source, NONE));
    }

    @Test
    void sectionNameIsTheOneThePlatformConfigReserves() {
        assertThat(ConfigEntries.SECTION).isEqualTo(PlatformConfigRules.RESERVED_SECTION);
    }

    @Test
    void resolveReadsTheEntryOfTheIngestionsClient() {
        Env e = env();
        Definition def = refDef("{\"kind\":\"sftp\",\"config\":true}");
        Resolved r = CONFIGS.resolve(e.app().code(), e.client().id(), "feed", def);
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.MISSING);
        assertThat(r.key()).isEqualTo("feed");

        IngestionTestKit.entry(e.app().code(), e.client().id(), "feed", SFTP_VALUE);
        r = CONFIGS.resolve(e.app().code(), e.client().id(), "feed", def);
        assertThat(r.status()).as(r.problems().toString()).isEqualTo(Resolved.ConfigStatus.SET);
        assertThat(r.updatedAt()).isNotNull();
        assertThat(SecretSlots.secretNames(r.definition().source())).containsExactly("sftp-password");

        // Another client's entry of the same key is not this one's.
        Client other = IngestionTestKit.client("Other");
        assertThat(CONFIGS.resolve(e.app().code(), other.id(), "feed", def).status()).isEqualTo(Resolved.ConfigStatus.MISSING);
        // Nor another application's.
        assertThat(CONFIGS.resolve("no-such-app", e.client().id(), "feed", def).status()).isEqualTo(Resolved.ConfigStatus.MISSING);

        // An inline definition reads nothing.
        r = CONFIGS.resolve("no-such-app", e.client().id(), "feed", refDef(SFTP_INLINE));
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.INLINE);

        // A row of the section that is a SECRET is not an entry.
        sql("INSERT INTO app_platform_configs (id, application_code, section, property, scope, client_id, value_type, value, created_at, updated_at) "
                + "VALUES (?, ?, 'ingest', 'sealed', 'CLIENT', ?, 'SECRET', 'encrypted:x', now(), now())",
                EntityType.PLATFORM_CONFIG.generate(), e.app().code(), e.client().id());
        r = CONFIGS.resolve(e.app().code(), e.client().id(), "x", refDef("{\"kind\":\"sftp\",\"config\":\"sealed\"}"));
        assertThat(r.status()).isEqualTo(Resolved.ConfigStatus.INVALID);
        assertThat(CONFIGS.entry(e.app().code(), e.client().id(), "sealed").orElseThrow().value()).as("its stored form is not kept").isEmpty();
        // The same key in the application-wide scope is not the client's entry.
        sql("INSERT INTO app_platform_configs (id, application_code, section, property, scope, client_id, value_type, value, created_at, updated_at) "
                + "VALUES (?, ?, 'ingest', 'global-only', 'GLOBAL', NULL, 'PLAIN', ?, now(), now())",
                EntityType.PLATFORM_CONFIG.generate(), e.app().code(), SFTP_VALUE);
        assertThat(CONFIGS.resolve(e.app().code(), e.client().id(), "x", refDef("{\"kind\":\"sftp\",\"config\":\"global-only\"}")).status())
                .isEqualTo(Resolved.ConfigStatus.MISSING);
    }

    @Test
    void namingConfigLiveOrLatestVersionOfTheSameApplicationAndClient() {
        Env e = env();
        Env other = env();
        Ingestion byKey = e.live("by-key", refDef("{\"kind\":\"sftp\",\"config\":\"vendor\"}"));
        Ingestion byCode = e.live("vendor", refDef("{\"kind\":\"sftp\",\"config\":true}"));
        Ingestion quoted = e.live("quoted", refDef("{\"kind\":\"sftp\",\"config\":\"true\"}"));
        e.live("inline", refDef(SFTP_INLINE));
        Ingestion elsewhere = other.live("elsewhere", refDef("{\"kind\":\"sftp\",\"config\":\"vendor\"}"));
        // The same application at another client.
        Ingestion otherClient = Ingestion.create(e.app().id(), other.client().id(), "vendor", refDef("{\"kind\":\"sftp\",\"config\":true}"),
                true, null, null, NOW);
        save(otherClient);

        // A draft names it, over a live version that is inline.
        Ingestion draft = e.live("draft-names", refDef(SFTP_INLINE));
        save(draft.saveVersion(refDef("{\"kind\":\"sftp\",\"config\":\"vendor\"}"), false, null, null, NOW).ingestion());

        // A version that is neither live nor the latest does not count.
        Ingestion old = e.live("old-names", refDef("{\"kind\":\"sftp\",\"config\":\"vendor\"}"));
        old = old.saveVersion(refDef(SFTP_INLINE), true, null, null, NOW).ingestion();
        old = old.saveVersion(refDef(SFTP_INLINE.replace("feed", "feed2")), true, null, null, NOW).ingestion();
        save(old);

        List<String> ids = CONFIGS.namingConfig(e.app().id(), e.client().id(), "vendor").stream().map(Ingestion::id).toList();
        assertThat(ids).as("by key, by its own code, and by a draft, in id order")
                .containsExactlyElementsOf(java.util.stream.Stream.of(byKey.id(), byCode.id(), draft.id()).sorted().toList());
        assertThat(ids).as("another application's").doesNotContain(elsewhere.id());
        assertThat(ids).as("another client's of the same application").doesNotContain(otherClient.id());
        assertThat(ids).doesNotContain(old.id());

        List<Ingestion> got = CONFIGS.namingConfig(e.app().id(), e.client().id(), "true");
        assertThat(got).as("the key \"true\" is not config: true").extracting(Ingestion::id).containsExactly(quoted.id());
    }

    @Test
    void configNamedTheLiveVersionsKeyElseTheLatests() {
        Env e = env();
        Ingestion i = e.live("ci", refDef("{\"kind\":\"sftp\",\"config\":\"live-key\"}"));
        save(i.saveVersion(refDef("{\"kind\":\"sftp\",\"config\":\"draft-key\"}"), false, null, null, NOW).ingestion());
        assertThat(CONFIGS.configNamed(find(i.id())).orElseThrow().key()).isEqualTo("live-key");

        Ingestion inline = e.live("ci-inline", refDef(SFTP_INLINE));
        save(inline.saveVersion(refDef("{\"kind\":\"sftp\",\"config\":true}"), false, null, null, NOW).ingestion());
        var named = CONFIGS.configNamed(find(inline.id())).orElseThrow();
        assertThat(named.key()).isEqualTo("ci-inline");
        assertThat(named.definition().source()).isInstanceOf(Source.Configured.class);

        assertThat(CONFIGS.configNamed(e.live("ci-plain", refDef(SFTP_INLINE)))).isEmpty();
    }

    /// The names that have no SECRET value at the client, in name order, each
    /// once: a PLAIN value, another client's and the application-wide value do not count.
    @Test
    void missingSecretsLookWhereTheRuntimesFetchLooks() {
        Env e = env();
        String app = e.app().code();
        IngestionTestKit.secret(app, e.client().id(), "present", "v");
        Client other = IngestionTestKit.client("Other");
        IngestionTestKit.secret(app, other.id(), "elsewhere", "v");
        sql("INSERT INTO app_platform_configs (id, application_code, section, property, scope, client_id, value_type, value, created_at, updated_at) "
                + "VALUES (?, ?, 'secrets', 'plain', 'CLIENT', ?, 'PLAIN', 'v', now(), now())",
                EntityType.PLATFORM_CONFIG.generate(), app, e.client().id());
        sql("INSERT INTO app_platform_configs (id, application_code, section, property, scope, client_id, value_type, value, created_at, updated_at) "
                + "VALUES (?, ?, 'secrets', 'global', 'GLOBAL', NULL, 'SECRET', 'encrypted:x', now(), now())",
                EntityType.PLATFORM_CONFIG.generate(), app);
        assertThat(CONFIGS.missingSecrets(app, e.client().id(), List.of("zeta", "present", "plain", "global", "elsewhere", "zeta")))
                .containsExactly("elsewhere", "global", "plain", "zeta");
        assertThat(CONFIGS.missingSecrets(app, e.client().id(), List.of())).isEmpty();
        assertThat(CONFIGS.missingSecrets(app, e.client().id(), List.of("present"))).isEmpty();
    }

    /// The poll's read of the entries (Go `resolveListed`): an ingestion that
    /// names an entry is given its effective definition and is left out while
    /// the entry is missing or invalid; the entries are per client.
    @Test
    void resolveListedGivesTheEffectiveDefinitionAndLeavesOutTheUnusable() {
        Env e = env();
        Client second = IngestionTestKit.client("Second");
        Ingestion missing = e.live("missing", refDef("{\"kind\":\"sftp\",\"config\":true}"));
        Ingestion set = e.live("set", refDef("{\"kind\":\"sftp\",\"config\":true}"));
        Ingestion invalid = e.live("invalid", refDef("{\"kind\":\"sftp\",\"config\":true}"));
        Ingestion inline = e.live("inline", refDef(SFTP_INLINE));
        Ingestion otherClient = Ingestion.create(e.app().id(), second.id(), "set", refDef("{\"kind\":\"sftp\",\"config\":true}"), true, null, null, NOW);
        IngestionTestKit.entry(e.app().code(), e.client().id(), "set", SFTP_VALUE);
        IngestionTestKit.entry(e.app().code(), e.client().id(), "invalid", "{\"host\":\"x\"}");
        String app = e.app().code();
        var listed = CONFIGS.resolveListed(List.of(new ConfigEntries.Listed(missing, app), new ConfigEntries.Listed(set, app),
                new ConfigEntries.Listed(invalid, app), new ConfigEntries.Listed(inline, app), new ConfigEntries.Listed(otherClient, app)));
        assertThat(listed).extracting(l -> l.ingestion().id()).containsExactly(set.id(), inline.id());
        assertThat(listed.getFirst().ingestion().definition().source()).as("a runtime never sees a reference").isInstanceOf(Source.Sftp.class);
        assertThat(listed.get(1).ingestion()).isSameAs(inline);
        var plain = List.of(new ConfigEntries.Listed(inline, app));
        assertThat(CONFIGS.resolveListed(plain)).as("no reference, no read").isSameAs(plain);
    }

    /// A kind's schema is the field list a live runtime reports for it; while
    /// none reports it, unchecked, and its secret names are every text setting.
    @Test
    void schemaAndSecretNamesOfAReportedKind() {
        String kind = "telem-" + unique();
        Source.Custom src = DefinitionCodec.entryCustom(kind, (tools.jackson.databind.node.ObjectNode)
                io.flowcatalyst.platform.shared.json.Json.MAPPER.readTree(
                        "{\"apiUrl\":\"https://api.example.com\",\"username\":\"someone\",\"every\":\"PT1M\",\"password\":\"telem-password\"}"));
        assertThat(RUNTIME_KINDS.schemaOf(kind).checked()).isFalse();
        assertThat(RUNTIME_KINDS.secretNamesOf(src)).as("cautious while no runtime reports the kind")
                .containsExactlyInAnyOrder("https://api.example.com", "someone", "PT1M", "telem-password");
        String rt = "rt-" + kind;
        try {
            IngestionTestKit.runtime(rt, "[{\"kind\":\"" + kind + "\",\"settings\":[{\"name\":\"apiUrl\",\"type\":\"URL\",\"required\":true},"
                    + "{\"name\":\"username\",\"type\":\"TEXT\"},{\"name\":\"every\",\"type\":\"DURATION\"},{\"name\":\"password\",\"type\":\"SECRET\"}]}]",
                    null, Instant.now(), null);
            var schema = RUNTIME_KINDS.schemaOf(kind);
            assertThat(schema.checked()).isTrue();
            assertThat(schema.fields()).extracting(SettingField::name).containsExactly("apiUrl", "username", "every", "password");
            assertThat(RUNTIME_KINDS.secretNamesOf(src)).as("only the settings typed SECRET").containsExactly("telem-password");
            // A runtime that reports the kind without fields gives no schema.
            IngestionTestKit.runtime(rt, "[{\"kind\":\"" + kind + "\"}]", null, Instant.now(), null);
            assertThat(RUNTIME_KINDS.schemaOf(kind).checked()).isFalse();
            // Nor does one that is no longer live.
            IngestionTestKit.runtime(rt, "[{\"kind\":\"" + kind + "\",\"settings\":[{\"name\":\"a\",\"type\":\"TEXT\"}]}]", null,
                    Instant.now().minusSeconds(3600), null);
            assertThat(RUNTIME_KINDS.schemaOf(kind).checked()).isFalse();
        } finally {
            IngestionTestKit.deleteRuntime(rt);
        }
    }

    /// The fetch rows by secret name, newest first; the bound names first in
    /// name order, then the names only fetched before.
    @Test
    void secretFetchesAndTheNamesBound() {
        Env e = env();
        Ingestion i = e.live("fetched", refDef(SFTP_INLINE));
        Instant t = Instant.parse("2026-11-20T10:00:00Z");
        for (Object[] row : new Object[][] {{"pw", "rt-a", t}, {"pw", "rt-b", t.plusSeconds(60)}, {"old", "rt-a", t}}) {
            sql("INSERT INTO ing_secret_fetches (ingestion_id, secret_name, runtime_id, version, principal_id, last_fetched_at, fetch_count) "
                    + "VALUES (?, ?, ?, 1, NULL, ?, 3)", i.id(), row[0], row[1], Timestamp.from((Instant) row[2]));
        }
        var fetches = IngestionTestKit.REPO.listSecretFetches(i.id());
        assertThat(fetches).extracting(SecretFetch::secretName, SecretFetch::runtimeId)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("old", "rt-a"), org.assertj.core.groups.Tuple.tuple("pw", "rt-b"),
                        org.assertj.core.groups.Tuple.tuple("pw", "rt-a"));
        var bound = SecretFetch.bound(List.of("zz", "pw", "pw"), fetches);
        assertThat(bound).extracting(SecretFetch.Bound::name, SecretFetch.Bound::bound).containsExactly(
                org.assertj.core.groups.Tuple.tuple("pw", true), org.assertj.core.groups.Tuple.tuple("zz", true),
                org.assertj.core.groups.Tuple.tuple("old", false));
        assertThat(bound.getFirst().fetches()).extracting(SecretFetch::runtimeId).containsExactly("rt-b", "rt-a");
        assertThat(bound.get(1).fetches()).isEmpty();
    }
}
