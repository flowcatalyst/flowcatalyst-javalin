package io.flowcatalyst.platform.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// Which kind a runtime must carry to run a source, and which kinds a runtime
/// carries (`docs/spec/ingestion.md` §2.2). The kinds the live runtimes report,
/// and the permissions they declare, are read by the runtime API (a later
/// slice); this is what is decided from them.
public final class SourceKinds {

    /// The permission `camel-route` needs whatever a runtime reports, so that a
    /// runtime that is down, or reports nothing, cannot make the kind open: a
    /// route runs with the runtime's network, identity and environment. The
    /// permission itself enters the catalogue with the routes (a later slice).
    public static final String ROUTE_PERMISSION = "platform:ingestion:ingestion:route";

    /// The camel-route kind's name.
    public static final String CAMEL_ROUTE = "camel-route";

    private static final Map<String, String> BUILT_IN_REQUIREMENTS = Map.of(CAMEL_ROUTE, ROUTE_PERMISSION);

    private SourceKinds() {
    }

    /// The kind a runtime must carry to run `src`: the built-in kind, or the
    /// type of a custom source (inline or by reference).
    public static String runKind(Source src) {
        return switch (src) {
            case Source.Custom c -> c.type();
            case Source.Configured c when c.base() == BuiltInKind.CUSTOM -> c.type();
            case Source.Configured c -> c.base().wire();
            case Source.Http _, Source.Sftp _, Source.S3 _, Source.Sqs _, Source.RabbitMq _, Source.DatabasePoll _,
                 Source.ApiPoll _ -> src.kind().wire();
        };
    }

    /// The built-in kinds a runtime carries when it declares none (a contract
    /// version 2 runtime from before `builtinKinds`): every built-in kind but
    /// custom, which a source is never run as.
    public static List<String> baselineBuiltInKinds() {
        return List.of("http", "sftp", "s3", "sqs", "rabbitmq", "database-poll", "api-poll");
    }

    /// The kinds a runtime runs, from what it reported: `builtin` is the
    /// built-in kinds it declared (`null` when it sent none), `reported` the
    /// kinds its extensions add. A runtime that declares built-in kinds carries
    /// exactly those (an empty list: none); one that does not carries the
    /// baseline, unless it names built-in kinds among `reported`, which narrows
    /// it to those. `custom` and names the platform does not know carry nothing.
    public static List<String> carriedKinds(List<RuntimeKind> reported, List<String> builtin) {
        List<String> names = new ArrayList<>();
        List<String> named = new ArrayList<>();
        for (RuntimeKind k : reported) {
            if (BuiltInKind.isBuiltIn(k.kind())) {
                named.add(k.kind());
                continue;
            }
            if (!k.kind().isEmpty() && !names.contains(k.kind())) {
                names.add(k.kind());
            }
        }
        List<String> declared = builtin != null ? builtin : named.isEmpty() ? baselineBuiltInKinds() : named;
        for (String k : declared) {
            // A source is run by its custom type, never as "custom".
            if (!k.equals(BuiltInKind.CUSTOM.wire()) && BuiltInKind.isBuiltIn(k) && !names.contains(k)) {
                names.add(k);
            }
        }
        return List.copyOf(names);
    }

    /// Whether a runtime that reported these kinds, and declared no built-in
    /// kinds, can run an ingestion of the kind ([#runKind]).
    public static boolean carries(List<RuntimeKind> reported, String kind) {
        return carriedKinds(reported, null).contains(kind);
    }

    /// The permission a kind needs whatever any runtime reports; empty for one
    /// that needs none of its own.
    public static Optional<String> builtInRequirement(String kind) {
        return Optional.ofNullable(BUILT_IN_REQUIREMENTS.get(kind));
    }
}
