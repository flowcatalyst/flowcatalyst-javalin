package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Definition;

/// Create an ingestion with its first version (`docs/spec/ingestion.md` §8.11).
///
/// @param application the owning application's code; it must be of type `INTEGRATION`
/// @param clientId    the client's id: the route turns the request's id or identifier into it
/// @param live        makes the first version the one runtimes receive, otherwise it is a draft;
///                    a route asks for it through [Access#liveIfPermitted], so a create without
///                    promote is a draft rather than a refusal (owner ruling 2026-10-25), and the
///                    audit row records the draft
/// @param note        `null` for none
public record CreateCommand(String application, String clientId, String code, Definition definition, boolean live,
                            String note) {
}
