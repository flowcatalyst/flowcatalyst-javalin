package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Definition;

/// Save a definition as an ingestion's next version, made live with promote
/// (`docs/spec/ingestion.md` §8.11).
///
/// @param expectedVersion the live version the caller read (0 while none is live); an ingestion
///                        that has moved on is a conflict, not a lost update
/// @param note            `null` for none
public record UpdateCommand(String id, int expectedVersion, Definition definition, String note) {
}
