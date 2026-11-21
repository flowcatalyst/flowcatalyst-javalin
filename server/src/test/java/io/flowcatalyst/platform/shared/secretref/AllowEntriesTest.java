package io.flowcatalyst.platform.shared.secretref;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.flowcatalyst.server.EnvReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// The `FC_SECRET_REFERENCE_ALLOW` matcher as a pinned table
/// (`docs/spec/secret-references.md` §2; Go `scope_test.go` `TestMatchEntry`),
/// grouped by rule. Owner columns: application code, client id; empty is
/// "not supplied".
class AllowEntriesTest {

    @ParameterizedTest(name = "[{0}] {1} vs {2} for ({3},{4}) -> {5}")
    @CsvSource(nullValues = "-", value = {
            // rule,                 entry,                              reference,                                app,       client,     admits
            // plain entry: a raw text prefix, whoever asks
            "plain,                  aws-sm://shared/,                   aws-sm://shared/x,                        -,         -,          true",
            "plain,                  aws-sm://shared/,                   aws-sm://shared/x,                        billing,   clt_acme,   true",
            "plain,                  aws-sm://shared/,                   aws-sm://other/x,                         billing,   clt_acme,   false",
            "plain,                  aws-sm://prod/shared,               aws-sm://prod/shared-admin/x,             -,         -,          true",
            "plain-arn,              aws-sm://prod/data/,                aws-sm://arn:aws:secretsmanager:eu-west-1:1:secret:prod/data/x, -, -, false",
            // {app}: exactly the owner's application at that segment
            "app,                    aws-sm://prod/{app}/,               aws-sm://prod/billing/db#password,        billing,   -,          true",
            "app,                    aws-sm://prod/{app}/,               aws-sm://prod/orders/db,                  billing,   -,          false",
            "app,                    aws-sm://prod/{app}/,               aws-sm://prod/billing-admin/db,           billing,   -,          false",
            "app,                    aws-sm://prod/{app}/,               aws-sm://prod/billing/db,                 -,         -,          false",
            "app,                    aws-sm://prod/{app}/,               aws-sm://prod/billing/db,                 -,         clt_acme,   false",
            "app-end,                aws-sm://prod/{app},                aws-sm://prod/billing,                    billing,   -,          true",
            "app-end,                aws-sm://prod/{app},                aws-sm://prod/billing#k,                  billing,   -,          true",
            "app-end,                aws-sm://prod/{app},                aws-sm://prod/billing2,                   billing,   -,          false",
            "app-ps,                 aws-ps:///env/{app}/,               aws-ps:///env/billing/key,                billing,   -,          true",
            "app-ps,                 aws-ps:///env/{app}/,               aws-ps:///env/orders/key,                 billing,   -,          false",
            // {client}: the owner's client id
            "client,                 aws-sm://prod/{app}/{client}/,      aws-sm://prod/billing/clt_acme/db,        billing,   clt_acme,   true",
            "client,                 aws-sm://prod/{app}/{client}/,      aws-sm://prod/billing/clt_acme/db,        billing,   -,          false",
            "client,                 aws-sm://prod/{app}/{client}/,      aws-sm://prod/billing/clt_other/db,       billing,   clt_acme,   false",
            "client,                 aws-sm://prod/{client}/,            aws-sm://prod/clt_acme/x,                 billing,   clt_acme,   true",
            // edges: never a match
            "edge-slash-value,       aws-sm://prod/{app}/,               aws-sm://prod/a/b/db,                     a/b,       -,          false",
            "edge-slash-value,       aws-sm://prod/{app}/,               aws-sm://prod/a/db,                       a/b,       -,          false",
            "edge-dot-dot,           aws-sm://prod/{app}/,               aws-sm://prod/../db,                      ..,        -,          false",
            "edge-dot,               aws-sm://prod/{app}/,               aws-sm://prod/./db,                       .,         -,          false",
            "edge-empty-segment,     aws-sm://prod/{app}/,               aws-sm://prod//db,                        '',        -,          false",
            "edge-not-whole-segment, aws-sm://prod/x{app}/,              aws-sm://prod/xbilling/db,                billing,   -,          false",
            "edge-not-whole-segment, aws-sm://prod/{app}-db/,            aws-sm://prod/billing-db/x,               billing,   -,          false",
    })
    void theMatcher(String rule, String entry, String ref, String app, String client, boolean admits) {
        assertThat(AllowEntries.matches(entry, ref, new SecretOwner(app, client), false)).as(rule).isEqualTo(admits);
    }

    @ParameterizedTest(name = "[{0}] {1} vs {2} -> {3}")
    @CsvSource({
            // rule,                 entry,                  reference,                admits
            "any-segment,            aws-sm://prod/{app}/,   aws-sm://prod/anyone/db,  true",
            "empty-segment,          aws-sm://prod/{app}/,   aws-sm://prod//db,        false",
            "dot-dot,                aws-sm://prod/{app}/,   aws-sm://prod/../db,      false",
            "prefix-miss,            aws-sm://prod/{app}/,   aws-sm://other/x/db,      false",
            "plain,                  aws-sm://shared/,       aws-sm://shared/x,        true",
    })
    void thePrecheckLetsAPlaceholderMeetAnySegment(String rule, String entry, String ref, boolean admits) {
        assertThat(AllowEntries.matches(entry, ref, SecretOwner.none(), true)).as(rule).isEqualTo(admits);
    }

    @Test
    void aNullNeverMatches() {
        assertThat(AllowEntries.matches(null, "aws-sm://x", SecretOwner.none(), false)).isFalse();
        assertThat(AllowEntries.matches("aws-sm://", null, SecretOwner.none(), false)).isFalse();
    }

    /// A plain entry that does not end in `/`, and a placeholder that is not a
    /// whole segment, are logged once each by name, at the allow-list's load;
    /// how they match does not change.
    @Test
    void looseEntriesAreLoggedOnceEach() {
        var logger = (Logger) LoggerFactory.getLogger(AllowEntries.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            AllowEntries.warnLoose(List.of("aws-sm://prod/shared", "aws-sm://ok/", "aws-sm://prod/{app}/",
                    "aws-sm://prod/x{app}/", "aws-ps:///env/{app}"));
            assertThat(appender.list).hasSize(2);
            assertThat(appender.list).extracting(e -> String.valueOf(e.getKeyValuePairs().getFirst().value))
                    .containsExactly("aws-sm://prod/shared", "aws-sm://prod/x{app}/");

            appender.list.clear();
            SecretReferenceConfig.fromEnv(new EnvReader(Map.of("FC_SECRET_REFERENCE_ALLOW", "aws-sm://loose, aws-sm://fine/")));
            assertThat(appender.list).as("the allow-list's load logs it").hasSize(1);
            assertThat(appender.list.getFirst().getKeyValuePairs().getFirst().value).isEqualTo("aws-sm://loose");
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(AllowEntries.matches("aws-sm://prod/shared", "aws-sm://prod/shared-admin/x", SecretOwner.none(), false))
                .as("still a raw prefix").isTrue();
    }
}
