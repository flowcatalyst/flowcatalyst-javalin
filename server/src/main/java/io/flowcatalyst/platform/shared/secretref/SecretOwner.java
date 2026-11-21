package io.flowcatalyst.platform.shared.secretref;

/// The row a secret belongs to: the coordinates a scoped allow-list entry
/// (`{app}`, `{client}`, `docs/spec/secret-references.md` §2) is matched
/// against. Checked with the same owner at the write and at every resolve,
/// so a reference stored on one row does not resolve for another.
///
/// @param application the owning application's **code**; `null` when the
///                    caller does not supply one (an entry naming `{app}`
///                    then never matches)
/// @param client      the owning client's **id** (`clt_…`, not its
///                    identifier: every caller holds the id, where the
///                    identifier would be a lookup on a path that runs every
///                    few seconds); `null` for an application-wide value or a
///                    platform-owned function (an entry naming `{client}`
///                    then never matches)
public record SecretOwner(String application, String client) {

    /// No owner: only a plain (placeholder-free) entry can admit a reference.
    public static SecretOwner none() {
        return new SecretOwner(null, null);
    }
}
