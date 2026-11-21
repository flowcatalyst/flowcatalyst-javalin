package io.flowcatalyst.platform.ingestion;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.flowcatalyst.platform.ingestion.IngestionFixtures.SOURCE_CASES;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.parse;
import static io.flowcatalyst.platform.ingestion.IngestionFixtures.withoutUrl;
import static org.assertj.core.api.Assertions.assertThat;

/// Which kind a runtime must carry, and which kinds a runtime carries
/// (`docs/spec/ingestion.md` §2.2; Go `TestCarriedKinds`).
class SourceKindsTest {

    private static List<RuntimeKind> kinds(String... names) {
        List<RuntimeKind> out = new ArrayList<>();
        for (String n : names) out.add(RuntimeKind.named(n));
        return out;
    }

    @Test
    void aRuntimeCarriesWhatItDeclaresOrTheBaseline() {
        List<RuntimeKind> ext = kinds("mix", "camel-route");
        List<String> baselinePlus = new ArrayList<>(List.of("mix", "camel-route"));
        baselinePlus.addAll(SourceKinds.baselineBuiltInKinds());
        assertThat(SourceKinds.carriedKinds(ext, null)).containsExactlyInAnyOrderElementsOf(baselinePlus);
        assertThat(SourceKinds.carriedKinds(ext, List.of("sqs", "http", "custom", "ftp")))
                .as("declared built-ins only; custom and unknown names carry nothing")
                .containsExactlyInAnyOrder("mix", "camel-route", "sqs", "http");
        assertThat(SourceKinds.carriedKinds(ext, List.of())).as("an empty declaration: extensions only").containsExactlyInAnyOrder("mix", "camel-route");
        assertThat(SourceKinds.carriedKinds(kinds("sqs", "mix"), null)).as("v2: naming built-ins narrows").containsExactlyInAnyOrder("mix", "sqs");
        assertThat(SourceKinds.carriedKinds(kinds("sqs", "mix"), List.of("sftp")))
                .as("a declaration wins over built-ins named among the kinds").containsExactlyInAnyOrder("mix", "sftp");
        assertThat(SourceKinds.carriedKinds(kinds("mix", "mix", ""), List.of())).as("once each, no blank").containsExactly("mix");
        assertThat(SourceKinds.baselineBuiltInKinds()).doesNotContain("custom").hasSize(7);
        assertThat(SourceKinds.carries(kinds("mix"), "mix")).isTrue();
        assertThat(SourceKinds.carries(kinds("mix"), "custom")).isFalse();
        assertThat(SourceKinds.carries(kinds("mix"), "sftp")).isTrue();
    }

    /// Go `TestCarries`.
    @Test
    void aRuntimeNamingNoBuiltInCarriesThemAllAndNamingSomeNarrowsToThose() {
        for (String kind : List.of("http", "sftp", "s3", "sqs", "rabbitmq", "database-poll", "api-poll")) {
            assertThat(SourceKinds.carries(List.of(), kind)).as(kind).isTrue();
        }
        assertThat(SourceKinds.carries(List.of(), "mix")).as("an extension kind is carried only when reported").isFalse();
        assertThat(SourceKinds.carries(List.of(), "custom")).as("a custom source is run by its type, never as custom").isFalse();
        List<RuntimeKind> ext = List.of(RuntimeKind.named("mix"), new RuntimeKind("camel-route", "", "x", null));
        assertThat(SourceKinds.carries(ext, "mix")).isTrue();
        assertThat(SourceKinds.carries(ext, "camel-route")).isTrue();
        assertThat(SourceKinds.carries(ext, "sftp")).as("extensions alone leave the built-ins carried").isTrue();
        assertThat(SourceKinds.carries(ext, "webiq")).isFalse();
        List<RuntimeKind> limited = kinds("sqs", "mix");
        assertThat(SourceKinds.carries(limited, "sqs")).isTrue();
        assertThat(SourceKinds.carries(limited, "mix")).isTrue();
        assertThat(SourceKinds.carries(limited, "sftp")).isFalse();
        assertThat(SourceKinds.carries(limited, "http")).isFalse();
    }

    @Test
    void aSourceIsRunByItsKindOrItsExtensionsType() {
        for (var c : SOURCE_CASES) {
            Source s = c.definition().source();
            String want = s instanceof Source.Custom custom ? custom.type() : s.kind().wire();
            assertThat(SourceKinds.runKind(s)).as(c.name()).isEqualTo(want);
        }
        assertThat(SourceKinds.runKind(parse(withoutUrl("{\"kind\":\"custom\",\"type\":\"acme\",\"config\":true}")).source())).isEqualTo("acme");
        assertThat(SourceKinds.runKind(parse(withoutUrl("{\"kind\":\"sftp\",\"config\":true}")).source())).isEqualTo("sftp");
    }

    @Test
    void camelRouteNeedsTheRoutePermissionWhateverARuntimeSays() {
        assertThat(SourceKinds.builtInRequirement("camel-route")).contains("platform:ingestion:ingestion:route");
        assertThat(SourceKinds.builtInRequirement("mix")).isEmpty();
    }
}
