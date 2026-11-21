package io.flowcatalyst.platform.function;

import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.sdk.result.Result;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/// A manifest's `dispatches[]` (spec `function-context.md` §3a; Go `abi.Describe.Validate`
/// and `abi_test.go`'s dispatch cases): the strict reader's rules and messages, the
/// declaration lookup the control route uses, and the stored reader's tolerance.
class ManifestDispatchesTest {

    private static final FunctionLimits DEFAULTS = FunctionLimits.defaults();
    private static final ClientCeilings UNRESTRICTED = ClientCeilings.of(DEFAULTS);

    private static String withDispatches(String dispatches) {
        return "{\"runtime\":\"jvm\",\"entrypoint\":\"com.acme.Fn\",\"dispatches\":" + dispatches + "}";
    }

    private static Result<Manifest, Manifest.ManifestRejected> check(String json) {
        return Manifest.check(Json.MAPPER.readTree(json), Runtime.JVM, DEFAULTS, UNRESTRICTED);
    }

    private static Manifest ok(String json) {
        return switch (check(json)) {
            case Result.Ok<Manifest, Manifest.ManifestRejected>(Manifest m) -> m;
            case Result.Err<Manifest, Manifest.ManifestRejected>(Manifest.ManifestRejected r) ->
                    throw new AssertionError("refused: " + r.problems());
        };
    }

    private static List<Manifest.ManifestProblem> problems(String json) {
        return switch (check(json)) {
            case Result.Ok<Manifest, Manifest.ManifestRejected> ok -> throw new AssertionError("accepted: " + json);
            case Result.Err<Manifest, Manifest.ManifestRejected>(Manifest.ManifestRejected r) -> r.problems();
        };
    }

    /// A declaration is parsed into its parts; `pool` absent is `null` (the client's default pool),
    /// and the lookup matches `(target, path)` exactly, whatever the pool and connection.
    @Test
    void aDeclarationParsesAndIsFoundByItsTargetAndPathOnly() {
        Manifest m = ok(withDispatches("""
                [{"target":"acme.svc.logger","path":"/deliver","connection":"acme-conn"},
                 {"target":"acme.svc.logger","path":"/other","connection":"acme-conn","pool":"fast_pool-1"}]"""));

        assertThat(m.dispatches()).containsExactly(
                new Manifest.DispatchSpec(FunctionAddress.parse("acme.svc.logger"), "/deliver", "acme-conn", null),
                new Manifest.DispatchSpec(FunctionAddress.parse("acme.svc.logger"), "/other", "acme-conn", "fast_pool-1"));
        assertThat(m.dispatchFor("acme.svc.logger", "/other").map(Manifest.DispatchSpec::pool)).contains("fast_pool-1");
        assertThat(m.dispatchFor("acme.svc.logger", "/deliver")).isPresent().get()
                .extracting(Manifest.DispatchSpec::pool).isNull();
        assertThat(m.dispatchFor("acme.svc.logger", "/deliver/")).isEmpty();
        assertThat(m.dispatchFor("acme.svc.other", "/deliver")).isEmpty();
        assertThat(m.dispatchFor("https://evil.example", "/deliver")).isEmpty();
        assertThat(ok("{\"runtime\":\"jvm\",\"entrypoint\":\"com.acme.Fn\"}").dispatches()).isEmpty();
    }

    /// Go's rule, its message naming the entry: every declaration names the connection its jobs go
    /// through, so pausing that connection holds them. Mutant: make `connection` optional.
    @Test
    void aDeclarationWithoutAConnectionIsRefusedNamingIt() {
        var p = problems(withDispatches("""
                [{"target":"acme.svc.logger","path":"/ok","connection":"c"},
                 {"target":"acme.svc.logger","path":"/deliver"}]"""));
        assertThat(p).extracting(Manifest.ManifestProblem::code).containsExactly("DISPATCH_INVALID");
        assertThat(p.getFirst().message()).isEqualTo("dispatches[1]: acme.svc.logger/deliver declares no connection; "
                + "a dispatch must name the connection its jobs go through (so pausing it holds them)");
        assertThat(p.getFirst().pointer()).isEqualTo("/dispatches/1/connection");
        assertThat(problems(withDispatches("[{\"target\":\"acme.svc.logger\",\"path\":\"/d\",\"connection\":\"\"}]")))
                .extracting(Manifest.ManifestProblem::code).containsExactly("DISPATCH_INVALID");
    }

    /// Each shape rule, with Go's wording (the target is this port's three-label address). Every
    /// problem of the document is reported, each with its own pointer.
    @Test
    void everyShapeProblemIsReportedWithItsPointer() {
        var p = problems(withDispatches("""
                [{"target":"acme.logger","path":"/a","connection":"c"},
                 {"target":"acme.svc.logger","path":"deliver","connection":"c"},
                 {"target":"acme.svc.logger","path":"/x/{id}","connection":"c"},
                 {"target":"acme.svc.logger","path":"/a/../b","connection":"c"},
                 {"target":"acme.svc.logger","path":"/b","connection":"c","pool":"Fast"},
                 {"target":"acme.svc.logger","path":"/c","connection":"Bad_Conn"},
                 {"target":"acme.svc.logger","path":"/d","connection":"c","extra":1},
                 "not an object"]"""));
        assertThat(p).extracting(Manifest.ManifestProblem::pointer).containsExactly(
                "/dispatches/0/target", "/dispatches/1/path", "/dispatches/2/path", "/dispatches/3/path",
                "/dispatches/4/pool", "/dispatches/5/connection", "/dispatches/6/extra", "/dispatches/7");
        assertThat(p).extracting(Manifest.ManifestProblem::message).containsExactly(
                "dispatches[0]: target \"acme.logger\" is not a function address (app.service.name)",
                "dispatches[1]: path \"deliver\" must start with /",
                "dispatches[2]: path \"/x/{id}\" must be a literal path (no pattern, query, fragment, escape or empty segment)",
                "dispatches[3]: path \"/a/../b\" must not contain dot segments",
                "dispatches[4]: pool \"Fast\" is not a dispatch pool code (lowercase letter first, then lowercase "
                        + "letters, digits, - or _; at most 100 characters)",
                "dispatches[5]: connection \"Bad_Conn\" is not a connection code (lowercase letter first, then "
                        + "lowercase letters, digits or -; at most 100 characters)",
                "dispatches[6].extra is not a recognised manifest field",
                "dispatches[7] must be an object");
        assertThat(p).extracting(Manifest.ManifestProblem::code).containsExactly("DISPATCH_INVALID", "DISPATCH_INVALID",
                "DISPATCH_INVALID", "DISPATCH_INVALID", "DISPATCH_INVALID", "DISPATCH_INVALID", "MANIFEST_UNKNOWN_FIELD",
                "DISPATCH_INVALID");
        assertThat(problems(withDispatches("{}"))).extracting(Manifest.ManifestProblem::message)
                .containsExactly("dispatches must be an array");
    }

    /// Go `DispatchPathProblem`'s cases one by one: no query, fragment, escape, whitespace, empty
    /// segment or pattern, and no dot segment; a plain literal path passes. Mutant: drop any one
    /// character from the refused set.
    @Test
    void thePathMustBeALiteralAbsolutePath() {
        for (String bad : List.of("/a?b", "/a#b", "/a\\b", "/a b", "/a\tb", "/a\nb", "/a%20b", "/a//b", "/a/*", "/{x}",
                "/a/}")) {
            assertThat(Manifest.DispatchSpec.pathProblem(bad)).as(bad)
                    .contains("path \"" + bad + "\" must be a literal path (no pattern, query, fragment, escape or empty segment)");
        }
        assertThat(Manifest.DispatchSpec.pathProblem("/a/.")).contains("path \"/a/.\" must not contain dot segments");
        assertThat(Manifest.DispatchSpec.pathProblem("/..")).contains("path \"/..\" must not contain dot segments");
        assertThat(Manifest.DispatchSpec.pathProblem("")).contains("path \"\" must start with /");
        for (String good : List.of("/", "/deliver", "/a/b-c_d.e/f", "/a/.hidden")) {
            assertThat(Manifest.DispatchSpec.pathProblem(good)).as(good).isEmpty();
        }
    }

    /// A pool and a connection are not part of a declaration's identity, so two entries for one
    /// `(target, path)` are ambiguous and refused. Mutant: key the duplicate check on the pool too.
    @Test
    void aTargetAndPathMayBeDeclaredOnce() {
        var p = problems(withDispatches("""
                [{"target":"acme.svc.logger","path":"/deliver","connection":"c"},
                 {"target":"acme.svc.logger","path":"/deliver","connection":"d","pool":"other"}]"""));
        assertThat(p).extracting(Manifest.ManifestProblem::code).containsExactly("DISPATCH_DUPLICATE");
        assertThat(p.getFirst().message()).isEqualTo("dispatches[1]: acme.svc.logger/deliver is declared twice");
    }

    /// `toJson` writes what `readStored` reads back to an equal manifest, the pool omitted when
    /// none is declared. Mutant: forget `dispatches` in either.
    @Test
    void theStoredShapeRoundTrips() {
        Manifest m = ok(withDispatches("""
                [{"target":"acme.svc.logger","path":"/deliver","connection":"acme-conn"},
                 {"target":"acme.svc.logger","path":"/other","connection":"acme-conn","pool":"fast"}]"""));
        JsonNode json = m.toJson();
        assertThat(json.path("dispatches").get(0).has("pool")).isFalse();
        assertThat(json.path("dispatches").get(1).path("pool").asString()).isEqualTo("fast");
        assertThat(Manifest.readStored(json)).isEqualTo(m);
        assertThat(Manifest.readStored(json).dispatches()).hasSize(2);
    }

    /// The stored reader never fails a version for a part it cannot read: an entry with no
    /// connection, or one that no longer parses, is dropped (so a call naming it is not declared),
    /// and of two entries for one `(target, path)` the first stays.
    @Test
    void theStoredReaderDropsWhatItCannotRead() {
        Manifest.resetDroppedLogForTest();
        JsonNode stored = Json.MAPPER.readTree("""
                {"runtime":"jvm","entrypoint":"com.acme.Fn","dispatches":[
                  {"target":"acme.svc.logger","path":"/no-connection"},
                  {"target":"acme.logger","path":"/two-labels","connection":"c"},
                  {"target":"acme.svc.logger","path":"/x?y","connection":"c"},
                  {"target":"acme.svc.logger","path":"/bad-pool","connection":"c","pool":"Bad"},
                  {"target":"acme.svc.logger","path":"/kept","connection":"first","pool":"p","unknown":true},
                  {"target":"acme.svc.logger","path":"/kept","connection":"second"},
                  7]}""");
        Manifest m = Manifest.readStored(stored);
        assertThat(m.dispatches()).containsExactly(
                new Manifest.DispatchSpec(FunctionAddress.parse("acme.svc.logger"), "/kept", "first", "p"));
        assertThat(m.dispatchFor("acme.svc.logger", "/no-connection")).isEqualTo(Optional.empty());
        assertThat(Manifest.readStored(Json.MAPPER.readTree("{\"runtime\":\"jvm\",\"entrypoint\":\"x\",\"dispatches\":{}}"))
                .dispatches()).isEmpty();
    }
}
