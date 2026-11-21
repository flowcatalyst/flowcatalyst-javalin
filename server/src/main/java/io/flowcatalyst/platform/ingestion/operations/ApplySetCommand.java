package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.IngestionFile;
import io.flowcatalyst.platform.ingestion.IngestionSet;

import java.util.List;
import java.util.Objects;

/// An apply of a set (`docs/spec/ingestion.md` §10.5; Go `ApplySetCommand`).
///
/// @param name        the set's name; the set is created by its first apply that changes something
/// @param items       every ingestion the set should own, each with its application's code and its
///                    client's id or identifier (or `*`); an empty list removes every ingestion it owns
/// @param files       the files the items were read from, kept with the apply
/// @param dryRun      make all the checks and report what would be done, writing nothing
/// @param goingBackTo the earlier apply whose archived items these are; `null` for a new apply
public record ApplySetCommand(String name, List<IngestionFile> items, List<IngestionSet.SetFile> files, boolean dryRun,
                              String goingBackTo) {
    public ApplySetCommand {
        Objects.requireNonNull(name, "name");
        items = List.copyOf(items);
        files = List.copyOf(files);
    }
}
