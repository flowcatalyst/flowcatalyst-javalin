package io.flowcatalyst.platform.ingestion;

/// Reads a definition against the config entry its source names
/// (`docs/spec/ingestion.md` §8.7). This build reads no entry: the config slice
/// of the port brings the entries (platform config of the ingestion's
/// application, section `ingest`, at its client) and the effective definition.
/// Until then a source that names an entry answers what Go answers for an
/// entry that is not there, [Resolved.ConfigStatus#MISSING]: the save goes
/// through with the warning `CONFIG_MISSING`, and a resume is refused.
public final class ConfigEntries {

    /// Resolves `def`, the definition of the ingestion of this application,
    /// client and code. Inline settings read nothing.
    public Resolved resolve(String applicationCode, String clientId, String code, Definition def) {
        if (def.source() instanceof Source.Configured c) {
            return Resolved.missing(c.config().keyFor(code), def);
        }
        return Resolved.inline(def);
    }
}
