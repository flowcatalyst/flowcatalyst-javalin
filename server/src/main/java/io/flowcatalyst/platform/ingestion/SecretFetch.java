package io.flowcatalyst.platform.ingestion;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

/// When a runtime last fetched one of the secrets an ingestion binds
/// (`docs/spec/ingestion.md` §11.7; Go `secretfetch.go`, owner ruling
/// 2026-10-25): a runtime fetching its ingestion's bound secrets is security
/// telemetry, not an audited config reveal, and this row is what the API shows
/// of it. The runtime API (a later slice) writes the rows; this port reads them.
///
/// @param version     the live version the last fetch was made under
/// @param principalId the runtime's service account that made it; `null` when unknown
public record SecretFetch(String ingestionId, String secretName, String runtimeId, int version, String principalId,
                          Instant lastFetchedAt, long fetchCount) {

    public SecretFetch {
        Objects.requireNonNull(ingestionId, "ingestionId");
        Objects.requireNonNull(secretName, "secretName");
        Objects.requireNonNull(runtimeId, "runtimeId");
        Objects.requireNonNull(lastFetchedAt, "lastFetchedAt");
    }

    /// One secret name an ingestion binds, or that a runtime fetched while an
    /// earlier live version bound it, with its fetches.
    ///
    /// @param bound the live definition names it: a runtime may fetch it now
    public record Bound(String name, boolean bound, List<SecretFetch> fetches) {
        public Bound {
            fetches = List.copyOf(fetches);
        }
    }

    /// The secrets the live definition binds (`names`), in name order, each
    /// with its fetch rows, then the names fetched that it no longer binds, in
    /// the order of `fetches` (Go `BoundSecrets`).
    public static List<Bound> bound(List<String> names, List<SecretFetch> fetches) {
        TreeSet<String> sorted = new TreeSet<>(SettingValue.GO_KEY_ORDER);
        sorted.addAll(names);
        List<String> order = new ArrayList<>(sorted);
        List<String> out = new ArrayList<>(order);
        List<Boolean> isBound = new ArrayList<>();
        order.forEach(n -> isBound.add(true));
        List<List<SecretFetch>> rows = new ArrayList<>();
        order.forEach(n -> rows.add(new ArrayList<>()));
        for (SecretFetch f : fetches) {
            int k = out.indexOf(f.secretName());
            if (k < 0) {
                out.add(f.secretName());
                isBound.add(false);
                rows.add(new ArrayList<>());
                k = out.size() - 1;
            }
            rows.get(k).add(f);
        }
        List<Bound> result = new ArrayList<>();
        for (int i = 0; i < out.size(); i++) result.add(new Bound(out.get(i), isBound.get(i), rows.get(i)));
        return List.copyOf(result);
    }
}
