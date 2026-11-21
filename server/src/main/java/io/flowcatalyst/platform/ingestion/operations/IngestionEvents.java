package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionFailure;
import io.flowcatalyst.sdk.usecase.DomainEvent;
import io.flowcatalyst.sdk.usecase.EventMetadata;
import io.flowcatalyst.sdk.usecase.ExecutionContext;

/// The ingestion aggregate's domain events (`docs/spec/ingestion.md` §8.3), as
/// Go names and shapes them: source `platform:ingestion`, subject
/// `platform.ingestion.<id>` (so every event reads in the ingestion's history,
/// a failure's dismissal included), message group `platform:ingestion:<id>`.
/// The `data()` records are the wire payloads, field names verbatim.
public final class IngestionEvents {

    public static final String SOURCE = "platform:ingestion";

    public static final String CREATED = "platform:ingestion:ingestion:created";
    public static final String UPDATED = "platform:ingestion:ingestion:updated";
    public static final String DELETED = "platform:ingestion:ingestion:deleted";
    public static final String PAUSED = "platform:ingestion:ingestion:paused";
    public static final String RESUMED = "platform:ingestion:ingestion:resumed";
    public static final String VERSION_SAVED = "platform:ingestion:ingestion:version-saved";
    public static final String VERSION_LIVE = "platform:ingestion:ingestion:version-live";
    public static final String FAILURE_DISMISSED = "platform:ingestion:ingestion:failure-dismissed";
    public static final String MANAGED = "platform:ingestion:ingestion:managed";
    public static final String CONFIG_SET = "platform:ingestion:ingestion:config-set";
    public static final String CONFIG_DELETED = "platform:ingestion:ingestion:config-deleted";
    public static final String SET_APPLIED = "platform:ingestion:set:applied";
    public static final String SET_RELEASED = "platform:ingestion:set:released";
    /// Ingestion traces (Go `docs/ingestion-trace-design.md` decision 9).
    public static final String TRACE_ENABLED = "platform:ingestion:trace:enabled";
    public static final String TRACE_DISABLED = "platform:ingestion:trace:disabled";

    private IngestionEvents() {
    }

    /// `platform.ingestion.<id>`.
    public static String subjectFor(String ingestionId) {
        return "platform.ingestion." + ingestionId;
    }

    /// `platform:ingestion:<id>`.
    public static String groupFor(String ingestionId) {
        return "platform:ingestion:" + ingestionId;
    }

    private static EventMetadata metadataFor(ExecutionContext ec, String type, String ingestionId) {
        return EventMetadata.of(ec, type, SOURCE, subjectFor(ingestionId)).withMessageGroup(groupFor(ingestionId));
    }

    /// An ingestion was created with its first version (live or waiting); `version` is the live one (0 for a draft).
    public record IngestionCreated(EventMetadata metadata, String ingestionId, String applicationId, String clientId,
                                   String code, int version) implements DomainEvent {

        public static IngestionCreated of(ExecutionContext ec, Ingestion i) {
            return new IngestionCreated(metadataFor(ec, CREATED, i.id()), i.id(), i.applicationId(), i.clientId(), i.code(), i.version());
        }

        @Override
        public Object data() {
            return new Data(ingestionId, applicationId, clientId, code, version);
        }

        private record Data(String ingestionId, String applicationId, String clientId, String code, int version) {
        }
    }

    /// An update saved a new version and made it live; `version` is that version.
    public record IngestionUpdated(EventMetadata metadata, String ingestionId, String code, int version) implements DomainEvent {

        public static IngestionUpdated of(ExecutionContext ec, Ingestion i) {
            return new IngestionUpdated(metadataFor(ec, UPDATED, i.id()), i.id(), i.code(), i.version());
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, version);
        }

        private record Data(String ingestionId, String code, int version) {
        }
    }

    /// An ingestion was deleted.
    public record IngestionDeleted(EventMetadata metadata, String ingestionId, String code) implements DomainEvent {

        public static IngestionDeleted of(ExecutionContext ec, Ingestion i) {
            return new IngestionDeleted(metadataFor(ec, DELETED, i.id()), i.id(), i.code());
        }

        @Override
        public Object data() {
            return new IdAndCode(ingestionId, code);
        }
    }

    /// An ingestion was paused.
    public record IngestionPaused(EventMetadata metadata, String ingestionId, String code) implements DomainEvent {

        public static IngestionPaused of(ExecutionContext ec, Ingestion i) {
            return new IngestionPaused(metadataFor(ec, PAUSED, i.id()), i.id(), i.code());
        }

        @Override
        public Object data() {
            return new IdAndCode(ingestionId, code);
        }
    }

    /// A paused ingestion was resumed.
    public record IngestionResumed(EventMetadata metadata, String ingestionId, String code) implements DomainEvent {

        public static IngestionResumed of(ExecutionContext ec, Ingestion i) {
            return new IngestionResumed(metadataFor(ec, RESUMED, i.id()), i.id(), i.code());
        }

        @Override
        public Object data() {
            return new IdAndCode(ingestionId, code);
        }
    }

    private record IdAndCode(String ingestionId, String code) {
    }

    /// A definition was saved as the next version; `live` says whether it was also made live.
    public record IngestionVersionSaved(EventMetadata metadata, String ingestionId, String code, int version, boolean live)
            implements DomainEvent {

        public static IngestionVersionSaved of(ExecutionContext ec, Ingestion i, int version, boolean live) {
            return new IngestionVersionSaved(metadataFor(ec, VERSION_SAVED, i.id()), i.id(), i.code(), version, live);
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, version, live);
        }

        private record Data(String ingestionId, String code, int version, boolean live) {
        }
    }

    /// A saved version was made the one runtimes receive.
    public record IngestionVersionLive(EventMetadata metadata, String ingestionId, String code, int version) implements DomainEvent {

        public static IngestionVersionLive of(ExecutionContext ec, Ingestion i, int version) {
            return new IngestionVersionLive(metadataFor(ec, VERSION_LIVE, i.id()), i.id(), i.code(), version);
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, version);
        }

        private record Data(String ingestionId, String code, int version) {
        }
    }

    /// Someone dismissed a failure a runtime reported, a notice included.
    public record IngestionFailureDismissed(EventMetadata metadata, String ingestionId, String code, String failureId,
                                            String category) implements DomainEvent {

        public static IngestionFailureDismissed of(ExecutionContext ec, Ingestion i, IngestionFailure f) {
            return new IngestionFailureDismissed(metadataFor(ec, FAILURE_DISMISSED, i.id()), i.id(), i.code(), f.id(),
                    f.category().wire());
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, failureId, category);
        }

        private record Data(String ingestionId, String code, String failureId, String category) {
        }
    }

    /// An ingestion changed owner without its definition changing: taken into a
    /// set, or let go of by it. `managedBy` is the owning set's id, absent once
    /// released (Go writes `null`; this port leaves a null out, as for every
    /// event, and the catalogued schema admits both).
    public record IngestionManaged(EventMetadata metadata, String ingestionId, String code, String managedBy) implements DomainEvent {

        public static IngestionManaged of(ExecutionContext ec, Ingestion i) {
            return new IngestionManaged(metadataFor(ec, MANAGED, i.id()), i.id(), i.code(), i.managedBy());
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, managedBy);
        }

        private record Data(String ingestionId, String code, String managedBy) {
        }
    }

    /// `platform.ingestion-set.<id>`: a set's events read in its own history.
    public static String setSubjectFor(String setId) {
        return "platform.ingestion-set." + setId;
    }

    private static EventMetadata setMetadataFor(ExecutionContext ec, String type, String setId) {
        return EventMetadata.of(ec, type, SOURCE, setSubjectFor(setId)).withMessageGroup("platform:ingestion-set:" + setId);
    }

    /// Emitted once for an apply that changed something, after the events of
    /// the ingestions it created, changed and removed.
    public record IngestionSetApplied(EventMetadata metadata, String setId, String name, String applyId, String goingBackTo,
                                      int created, int changed, int adopted, int removed) implements DomainEvent {

        public static IngestionSetApplied of(ExecutionContext ec, String setId, String name, String applyId, String goingBackTo,
                                             int created, int changed, int adopted, int removed) {
            return new IngestionSetApplied(setMetadataFor(ec, SET_APPLIED, setId), setId, name, applyId, goingBackTo,
                    created, changed, adopted, removed);
        }

        @Override
        public Object data() {
            return new Data(setId, name, applyId, goingBackTo, created, changed, adopted, removed);
        }

        private record Data(String setId, String name, String applyId, String goingBackTo, int created, int changed,
                            int adopted, int removed) {
        }
    }

    /// Emitted when a set lets go of its ingestions.
    public record IngestionSetReleased(EventMetadata metadata, String setId, String name, int released) implements DomainEvent {

        public static IngestionSetReleased of(ExecutionContext ec, String setId, String name, int released) {
            return new IngestionSetReleased(setMetadataFor(ec, SET_RELEASED, setId), setId, name, released);
        }

        @Override
        public Object data() {
            return new Data(setId, name, released);
        }

        private record Data(String setId, String name, int released) {
        }
    }
    // ── The config entry an ingestion names (spec §11.8) ───────────────────
    // The ingestion's events, on its subject, so the change reads in its
    // history; they name the settings the entry holds, never a value.

    /// The entry the ingestion names was written. `ingestions` are the codes of
    /// every ingestion of the application and client that names it, all of
    /// which the value was checked against. `secretsSet` (the secrets the same
    /// write set) and `warnings` are for the caller, not the event: Go's
    /// `config-set` carries `secretsSet`, which its own catalogued schema does
    /// not admit, so this port leaves it out of the data; each secret written
    /// has its own `platform-config:property-set` event naming it.
    public record IngestionConfigSet(EventMetadata metadata, String ingestionId, String code, String key,
                                     java.util.List<String> settings, java.util.List<String> secretsSet,
                                     java.util.List<String> ingestions, java.util.List<String> warnings) implements DomainEvent {

        public IngestionConfigSet {
            settings = java.util.List.copyOf(settings);
            secretsSet = java.util.List.copyOf(secretsSet);
            ingestions = java.util.List.copyOf(ingestions);
            warnings = java.util.List.copyOf(warnings);
        }

        public static IngestionConfigSet of(ExecutionContext ec, Ingestion i, String key, java.util.List<String> settings,
                                            java.util.List<String> secretsSet, java.util.List<String> ingestions,
                                            java.util.List<String> warnings) {
            return new IngestionConfigSet(metadataFor(ec, CONFIG_SET, i.id()), i.id(), i.code(), key, settings, secretsSet,
                    ingestions, warnings);
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, key, settings, ingestions);
        }

        private record Data(String ingestionId, String code, String key, java.util.List<String> settings,
                            java.util.List<String> ingestions) {
        }
    }

    /// The entry the ingestion names was deleted; every ingestion in
    /// `ingestions` now waits for it (MISSING).
    public record IngestionConfigDeleted(EventMetadata metadata, String ingestionId, String code, String key,
                                         java.util.List<String> ingestions) implements DomainEvent {

        public IngestionConfigDeleted {
            ingestions = java.util.List.copyOf(ingestions);
        }

        public static IngestionConfigDeleted of(ExecutionContext ec, Ingestion i, String key, java.util.List<String> ingestions) {
            return new IngestionConfigDeleted(metadataFor(ec, CONFIG_DELETED, i.id()), i.id(), i.code(), key, ingestions);
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, key, ingestions);
        }

        private record Data(String ingestionId, String code, String key, java.util.List<String> ingestions) {
        }
    }

    // ── traces ─────────────────────────────────────────────────────────────

    /// Tracing was switched on for the ingestion: a new window, its length, how
    /// often a runtime starts a capture, and when no runtime captures any more.
    public record TraceEnabled(EventMetadata metadata, String ingestionId, String code, String windowId, int windowSecs,
                               int sampleEverySecs, java.time.Instant hardStop) implements DomainEvent {

        public static TraceEnabled of(ExecutionContext ec, Ingestion i, io.flowcatalyst.platform.ingestion.IngestionTrace.Window w) {
            return new TraceEnabled(metadataFor(ec, TRACE_ENABLED, i.id()), i.id(), i.code(), w.windowId(), w.windowSecs(),
                    w.sampleEverySecs(), w.hardStop());
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, windowId, windowSecs, sampleEverySecs, hardStop);
        }

        private record Data(String ingestionId, String code, String windowId, int windowSecs, int sampleEverySecs,
                            java.time.Instant hardStop) {
        }
    }

    /// A trace window that was open was switched off.
    public record TraceDisabled(EventMetadata metadata, String ingestionId, String code, String windowId) implements DomainEvent {

        public static TraceDisabled of(ExecutionContext ec, Ingestion i, String windowId) {
            return new TraceDisabled(metadataFor(ec, TRACE_DISABLED, i.id()), i.id(), i.code(), windowId);
        }

        @Override
        public Object data() {
            return new Data(ingestionId, code, windowId);
        }

        private record Data(String ingestionId, String code, String windowId) {
        }
    }
}
