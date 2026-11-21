package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Definition;

/// Save a definition as an ingestion's next version (`docs/spec/ingestion.md` §8.11).
///
/// @param live also makes the saved version the one runtimes receive; otherwise it is kept as a draft
/// @param note `null` for none
public record SaveVersionCommand(String id, Definition definition, boolean live, String note) {
}
