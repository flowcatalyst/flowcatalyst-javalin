package io.flowcatalyst.platform.ingestion;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.NONE;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.definition;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.withoutUrl;
import static org.assertj.core.api.Assertions.assertThat;

/// [Resolved] and [ConfigEntries] (`docs/spec/ingestion.md` §8.7; Go
/// `config.go`'s `Resolved`, `Runnable`, `Redacted`, `Warnings` and what
/// `Resolve` answers for an entry that is not there).
class ResolvedTest {

    private static final Definition INLINE = parse(definition("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"orders\"}", NONE));
    private static final Definition REFERENCE = parse(withoutUrl("{\"kind\":\"sftp\",\"config\":true}"));
    private static final Definition KEYED = parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"mix\",\"config\":\"shared-feed\"}"));
    private static final Definition SFTP_NO_KEY = parse(definition("{\"kind\":\"sftp\",\"host\":\"sftp.example.com\",\"port\":22,"
            + "\"directory\":\"/in\",\"username\":\"u\",\"credential\":{\"name\":\"pw\"},\"every\":\"PT5M\"}", NONE));

    /// Inline settings read nothing and are their own; a reference answers
    /// MISSING (no entry is read in this build) under the key it names.
    @Test
    void entriesAreNotReadYet() {
        var entries = new ConfigEntries();
        Resolved inline = entries.resolve("acme", "clt_1", "orders", INLINE);
        assertThat(inline.status()).isEqualTo(Resolved.ConfigStatus.INLINE);
        assertThat(inline.key()).isNull();
        assertThat(inline.definition()).isSameAs(INLINE);
        Resolved own = entries.resolve("acme", "clt_1", "orders", REFERENCE);
        assertThat(own.status()).isEqualTo(Resolved.ConfigStatus.MISSING);
        assertThat(own.key()).as("config: true is the ingestion's code").isEqualTo("orders");
        assertThat(own.definition()).isSameAs(REFERENCE);
        assertThat(entries.resolve("acme", "clt_1", "orders", KEYED).key()).isEqualTo("shared-feed");
    }

    /// Runnable: inline and set; not missing and invalid.
    @Test
    void runnable() {
        for (var s : Resolved.ConfigStatus.values()) {
            var r = new Resolved(s == Resolved.ConfigStatus.INLINE ? null : "k", s, INLINE, Problems.none(), null);
            assertThat(r.runnable()).as(s.name())
                    .isEqualTo(s == Resolved.ConfigStatus.INLINE || s == Resolved.ConfigStatus.SET);
        }
    }

    /// CONFIG_MISSING for an entry that is not set, then the runnable
    /// definition's own warnings; an entry not runnable adds none of its definition's.
    @Test
    void warnings() {
        assertThat(Resolved.missing("orders", REFERENCE).warnings()).containsExactly(
                "CONFIG_MISSING: the config entry is not set for this client in this environment; the ingestion does not run until it is (entry orders)");
        assertThat(Resolved.inline(SFTP_NO_KEY).warnings()).isEqualTo(SFTP_NO_KEY.warnings()).hasSize(1);
        assertThat(new Resolved("k", Resolved.ConfigStatus.INVALID, SFTP_NO_KEY, Problems.none(), null).warnings()).isEmpty();
        assertThat(new Resolved("k", Resolved.ConfigStatus.SET, SFTP_NO_KEY, Problems.none(), null).warnings()).hasSize(1);
        assertThat(Resolved.inline(INLINE).warnings()).isEmpty();
    }

    /// Redacted: the reference as given, the status, problems and time kept;
    /// inline settings unchanged.
    @Test
    void redacted() {
        Instant at = Instant.parse("2026-11-21T09:00:00Z");
        var problems = new Problems(List.of(new Problems.FieldError("config", Problems.Code.INVALID, "bad")));
        var set = new Resolved("k", Resolved.ConfigStatus.SET, SFTP_NO_KEY, problems, at);
        var shown = set.redacted(REFERENCE);
        assertThat(shown.definition()).isSameAs(REFERENCE);
        assertThat(shown).extracting(Resolved::key, Resolved::status, Resolved::problems, Resolved::updatedAt)
                .containsExactly("k", Resolved.ConfigStatus.SET, problems, at);
        assertThat(shown.warnings()).as("the warnings follow the reference, never quoting the entry").isEmpty();
        var inline = Resolved.inline(INLINE);
        assertThat(inline.redacted(REFERENCE)).isSameAs(inline);
    }
}
