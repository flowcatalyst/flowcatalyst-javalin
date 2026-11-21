package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.platform.shared.auth.PrincipalType;
import io.flowcatalyst.sdk.usecase.UseCaseException;

import java.util.ArrayList;
import java.util.List;

/// Who may save a definition, beyond the coarse create or update permission
/// (`docs/spec/ingestion.md` §8.5; owner rulings R2, R4a, R4d and 2026-10-25).
/// [#checkAuthor] is called by every operation that saves or makes live a
/// definition, on the effective definitions; the facts it judges are
/// [SecretSteering]'s.
public final class IngestionAuthoring {

    private IngestionAuthoring() {
    }

    /// The permission a runtime extension's kind declares (an ingestion of it
    /// needs the permission to be made or changed); `""` for none.
    /// [IngestionRuntimeKinds#requiredPermission] is the platform's.
    @FunctionalInterface
    public interface KindRequirements {
        String requiredPermission(String kind);
    }

    /// Refuses a caller who may not save the change (403):
    ///
    /// - a kind's declared permission, for the stored definition's kind and
    ///   the new one's ([#requireKindPermission]);
    /// - `platform:ingestion:ingestion:runtime-identity` for an SQS or S3 source
    ///   without a credential that is new or differs from the live one
    ///   (`INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED`);
    /// - `platform:ingestion:ingestion:bind-secrets` for accepting any sftp host
    ///   key when the live one did not, and for a definition that names secrets
    ///   it does not supply and is new or steers them somewhere new
    ///   (`INGESTION_BIND_SECRETS_PERMISSION_REQUIRED`).
    public static void checkAuthor(AuthContext ac, SecretSteering.Change c, KindRequirements kinds) {
        List<Source> sources = new ArrayList<>();
        if (c.current() != null) sources.add(c.current().source());
        sources.add(c.next().source());
        for (Source src : sources) {
            if (src == null) continue;
            String kind = SourceKinds.runKind(src);
            if (kind.equals(src.kind().wire())) continue; // a built-in kind declares no permission
            requireKindPermission(ac, kind, kinds.requiredPermission(kind));
        }
        Source next = c.next().source();
        Definition live = c.live();
        if (SecretSteering.usesRuntimeIdentity(next) && (live == null || !sameSource(live.source(), next))) {
            if (!holds(ac, Permission.INGESTION_RUNTIME_IDENTITY)) {
                throw UseCaseException.authorization("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED",
                        "an " + next.kind().wire() + " source without a credential is read with the runtime fleet's own AWS identity, which needs "
                                + Permission.INGESTION_RUNTIME_IDENTITY.code() + "; name an access key in source.credential instead");
            }
        }
        // Accepting any sftp host key sends the credential to whoever answers at
        // the address: as much a widening of where a secret goes as a new host.
        if (SecretSteering.acceptsAnyHostKey(next) && (live == null || !SecretSteering.acceptsAnyHostKey(live.source()))) {
            if (!holds(ac, Permission.INGESTION_BIND_SECRETS)) {
                throw UseCaseException.authorization("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED",
                        "accepting any sftp host key sends the credential to whoever answers at the address, which needs "
                                + Permission.INGESTION_BIND_SECRETS.code() + "; give the server's known_hosts line instead");
            }
        }
        List<String> unsupplied = SecretSlots.secretNames(next).stream().filter(n -> !c.supplied().contains(n)).toList();
        if (!unsupplied.isEmpty() && (live == null || SecretSteering.steersSecretsExcept(live, c.next(), c.supplied()))) {
            if (!holds(ac, Permission.INGESTION_BIND_SECRETS)) {
                throw UseCaseException.authorization("INGESTION_BIND_SECRETS_PERMISSION_REQUIRED",
                        "the definition names secrets and points them at a new address or names other secrets than the live version, which needs "
                                + Permission.INGESTION_BIND_SECRETS.code());
            }
        }
    }

    /// Refuses a caller who lacks `perm`, the permission the source kind `kind`
    /// declares (`""` for none: nothing to refuse).
    ///
    /// The route permission (camel-route's) counts only for an anchor-tier
    /// caller (R2), and only for a pipeline or an ingestion administrator
    /// (2026-10-25): a SERVICE principal, or a holder of
    /// `platform:ingestion:ingestion:delete`, which among the ingestion roles
    /// only the administrator holds. The role assignment cannot keep the
    /// route-author role off users, so the rule is enforced here, at use.
    ///
    /// @throws UseCaseException authorization `INGESTION_KIND_PERMISSION_REQUIRED`,
    ///                          `INGESTION_ROUTE_ANCHOR_REQUIRED` or `INGESTION_ROUTE_PIPELINE_REQUIRED`
    public static void requireKindPermission(AuthContext ac, String kind, String perm) {
        var refused = kindRefusal(ac, kind, perm);
        if (refused != null) throw refused;
    }

    /// Whether the caller may write an ingestion of a kind that declares `perm`.
    public static boolean holdsKindPermission(AuthContext ac, String perm) {
        return kindRefusal(ac, "", perm) == null;
    }

    /// The refusal [#requireKindPermission] throws; `null` when the caller may.
    private static UseCaseException kindRefusal(AuthContext ac, String kind, String perm) {
        if (perm == null || perm.isEmpty()) return null;
        if (ac == null || !ac.hasPermission(perm)) {
            return UseCaseException.authorization("INGESTION_KIND_PERMISSION_REQUIRED",
                    "permission required for source kind " + kind + ": " + perm);
        }
        if (!perm.equals(Permission.INGESTION_ROUTE.code())) return null;
        if (!ac.isAnchor()) {
            return UseCaseException.authorization("INGESTION_ROUTE_ANCHOR_REQUIRED",
                    "a " + kind + " ingestion runs a route with the runtime's network and identity, so only an anchor-tier caller may write one, "
                            + perm + " or not");
        }
        if (ac.principalType() != PrincipalType.SERVICE && !ac.hasPermission(Permission.INGESTION_DELETE)) {
            return UseCaseException.authorization("INGESTION_ROUTE_PIPELINE_REQUIRED",
                    "a " + kind + " ingestion is written by a pipeline's service account that holds " + perm
                            + ", or by an ingestion administrator; a person who holds only " + perm + " may not write one");
        }
        return null;
    }

    private static boolean holds(AuthContext ac, Permission p) {
        return ac != null && ac.hasPermission(p);
    }

    /// The two sources say the same thing as Go writes them.
    private static boolean sameSource(Source a, Source b) {
        return GoJson.write(DefinitionCodec.encodeNullable(a)).equals(GoJson.write(DefinitionCodec.encodeNullable(b)));
    }
}
