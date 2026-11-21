package io.flowcatalyst.platform.ingestion;

import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.HasId;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/// The ingestion aggregate (`docs/spec/ingestion.md` §2.10): an
/// (application, client, code) and the definition it runs. Every definition
/// ever saved is an [IngestionVersion]; [#version] is the number of the live
/// one (0 while nothing is live), [#latestVersion] the highest number saved.
/// A saved version runs only once it is made live.
///
/// Immutable: each transition returns a copy. The copy remembers what was
/// read ([Origin]) and the versions saved since ([#pending]), which
/// [IngestionRepository#persist] writes with the row; an update is guarded on
/// what was read, so a concurrent save or promote is a conflict, not a lost
/// update.
///
/// @param id            `ing_…` TSID
/// @param active        false while the ingestion is paused
/// @param definition    the live version's, or the latest saved one while nothing is live
/// @param managedBy     the set that owns the ingestion; `null` when it is edited by hand
/// @param origin        whether the row is new or what it held when read
/// @param pending       versions saved since the read, oldest first
public record Ingestion(String id, String applicationId, String clientId, String code, boolean active,
                        int version, int latestVersion, Definition definition, String managedBy,
                        Instant createdAt, Instant updatedAt, Origin origin, List<IngestionVersion> pending) implements HasId {

    public Ingestion {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(applicationId, "applicationId");
        Objects.requireNonNull(clientId, "clientId");
        Objects.requireNonNull(code, "code");
        if (version < 0 || version > latestVersion) {
            throw new IllegalArgumentException("version " + version + " is not 0.." + latestVersion);
        }
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        Objects.requireNonNull(origin, "origin");
        pending = List.copyOf(pending);
    }

    /// Whether the row is new, or what it held when it was read.
    public sealed interface Origin {

        /// Not stored yet: the repository inserts it.
        record New() implements Origin {
        }

        /// Read with these pointers: the repository updates it only if both still hold.
        record Read(int version, int latestVersion) implements Origin {
        }
    }

    /// The code of an ingestion: lowercase letters, digits and `-`, not at
    /// either end, at most 64.
    public static Problems validateCode(String code) {
        return DefinitionValidator.validateCode(code);
    }

    /// A new ingestion with its first version saved; `live` makes that version
    /// the one runtimes receive, otherwise it waits to be made live. Active.
    public static Ingestion create(String applicationId, String clientId, String code, Definition definition,
                                   boolean live, String note, String createdBy, Instant now) {
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        Ingestion fresh = new Ingestion(EntityType.INGESTION.generate(), applicationId, clientId, code, true, 0, 0,
                definition, null, at, at, new Origin.New(), List.of());
        return fresh.saveVersion(definition, live, note, createdBy, now).ingestion();
    }

    /// The result of [#saveVersion]: the changed ingestion and the version saved.
    public record VersionSaved(Ingestion ingestion, IngestionVersion version) {
    }

    /// Records `def` as the next version. When `live` it also becomes what the
    /// ingestion runs; otherwise it is kept for later, except while nothing is
    /// live, when it is the draft the row shows.
    public VersionSaved saveVersion(Definition def, boolean live, String note, String createdBy, Instant now) {
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        int number = latestVersion + 1;
        IngestionVersion v = new IngestionVersion(EntityType.INGESTION_VERSION.generate(), id, number, def, null, note,
                null, createdBy, at);
        List<IngestionVersion> saved = new ArrayList<>(pending);
        saved.add(v);
        int liveNumber = live ? number : version;
        Definition shown = live || version == 0 ? def : definition;
        return new VersionSaved(new Ingestion(id, applicationId, clientId, code, active, liveNumber, number, shown, managedBy,
                createdAt, at, origin, saved), v);
    }

    /// Why a version cannot be made live.
    public sealed interface NotSaved {

        /// The version is not one this ingestion saved.
        record NoSuchVersion(String ingestionId, int number) implements NotSaved {
        }
    }

    /// Moves the live pointer to `v`, a saved version of this ingestion (rolling
    /// back is making an older one live again).
    public Result<Ingestion, NotSaved> makeLive(IngestionVersion v, Instant now) {
        if (!v.ingestionId().equals(id) || v.number() < 1 || v.number() > latestVersion) {
            return Result.err(new NotSaved.NoSuchVersion(id, v.number()));
        }
        return Result.ok(new Ingestion(id, applicationId, clientId, code, active, v.number(), latestVersion, v.definition(),
                managedBy, createdAt, now.truncatedTo(ChronoUnit.MICROS), origin, pending));
    }

    /// Makes the set the ingestion's owner, and records the versions saved
    /// since the read as produced by the set apply.
    public Ingestion takeInto(String setId, String applyId, Instant now) {
        Objects.requireNonNull(setId, "setId");
        Objects.requireNonNull(applyId, "applyId");
        return new Ingestion(id, applicationId, clientId, code, active, version, latestVersion, definition, setId,
                createdAt, now.truncatedTo(ChronoUnit.MICROS), origin, pending.stream().map(p -> p.appliedFrom(applyId)).toList());
    }

    /// Ends the set's ownership; the definition stays as it is.
    public Ingestion release(Instant now) {
        return new Ingestion(id, applicationId, clientId, code, active, version, latestVersion, definition, null,
                createdAt, now.truncatedTo(ChronoUnit.MICROS), origin, pending);
    }

    /// Stops the ingestion running without changing its definition.
    public Ingestion pause(Instant now) {
        return withActive(false, now);
    }

    /// Undoes [#pause].
    public Ingestion resume(Instant now) {
        return withActive(true, now);
    }

    private Ingestion withActive(boolean on, Instant now) {
        return new Ingestion(id, applicationId, clientId, code, on, version, latestVersion, definition, managedBy,
                createdAt, now.truncatedTo(ChronoUnit.MICROS), origin, pending);
    }

    /// Whether runtimes receive the ingestion: active, with a live version.
    public boolean isLive() {
        return active && version > 0;
    }
}
