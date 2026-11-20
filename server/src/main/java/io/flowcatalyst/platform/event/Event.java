package io.flowcatalyst.platform.event;

import tools.jackson.databind.JsonNode;
import io.flowcatalyst.sdk.usecase.HasId;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/// One stored event — the CloudEvents 1.0 envelope (spec §1). Rows are
/// written only by the unit-of-work sink and projected by the stream
/// processor; this aggregate is read-only, so it has no transitions — just
/// the row shape of either table.
///
/// `projection` is the read-side columns (`msg_events_read`) and is `null`
/// when the row was read from the write-side `msg_events`; `context` is the
/// write-side `context_data` and is **empty on every read-side row**, because
/// the projection drops it. `data` is `null` when the column is `NULL`,
/// empty or the JSON literal `null`. The other optional strings are `null` when the column is `NULL`.
///
/// `dataState` is what a read says about the data besides the data itself (payload-store
/// spec, "Readers"): an event of the new shape (a `payload_id`) has its data in a
/// `msg_payloads` row, which a list never reads from the payload store and a read of one
/// event may fail to produce. An event built in memory (ingest) carries
/// [DataState#inMemory].
public record Event(
        String id,
        String specVersion,
        String type,
        String source,
        String subject,
        Instant time,
        JsonNode data,
        List<ContextEntry> context,
        String deduplicationId,
        String clientId,
        String messageGroup,
        String correlationId,
        String causationId,
        Instant createdAt,
        Projection projection,
        DataState dataState) implements HasId {

    public Event {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(createdAt, "createdAt");
        context = context == null ? List.of() : List.copyOf(context);
        if (data != null && data.isNull()) data = null;
        Objects.requireNonNull(dataState, "dataState");
        boolean held = switch (dataState) {
            case DataState.Present _ -> true;
            case DataState.Absent _, DataState.LeftOut _, DataState.Unavailable _ -> false;
        };
        if (held != (data != null)) {
            throw new IllegalArgumentException("event " + id + ": data " + (data == null ? "absent" : "present")
                    + " but the data state is " + dataState);
        }
    }

    /// An event as every caller built one before the payload table: its data state is
    /// [DataState#inMemory] of `data`.
    public Event(String id, String specVersion, String type, String source, String subject, Instant time,
                 JsonNode data, List<ContextEntry> context, String deduplicationId, String clientId,
                 String messageGroup, String correlationId, String causationId, Instant createdAt,
                 Projection projection) {
        this(id, specVersion, type, source, subject, time, data, context, deduplicationId, clientId, messageGroup,
                correlationId, causationId, createdAt, projection, DataState.inMemory(data));
    }

    /// This event with `newContext` — the detail view's context, read from the
    /// write side after the projection (bug 22).
    public Event withContext(List<ContextEntry> newContext) {
        return new Event(id, specVersion, type, source, subject, time, data, newContext, deduplicationId, clientId,
                messageGroup, correlationId, causationId, createdAt, projection, dataState);
    }

    /// This event with its data as a read of one event produced it from the payload
    /// store: the data and [DataState.Present], or no data and [DataState.Unavailable].
    public Event withData(JsonNode newData, DataState newState) {
        return new Event(id, specVersion, type, source, subject, time, newData, context, deduplicationId, clientId,
                messageGroup, correlationId, causationId, createdAt, projection, newState);
    }

    /// What a read says about an event's data besides the data itself. Exactly one holds;
    /// [DataState.Present] if and only if [Event#data] is not `null`. `size` is the data's
    /// length in bytes (the payload row's `size` for the new shape, the stored text's for
    /// the legacy shape); 0 when it is not known, which the wire omits.
    public sealed interface DataState {

        int size();

        /// The data is in [Event#data].
        record Present(int size) implements DataState {
        }

        /// The event has no data, or a list met a payload id whose row is gone (a read of
        /// one event reports that as [Unavailable]).
        record Absent() implements DataState {
            @Override
            public int size() {
                return 0;
            }
        }

        /// A list left the data out because it is held in the payload store (lists never
        /// read the store): `dataOffloaded` on the wire. The read of the one event returns it.
        record LeftOut(int size) implements DataState {
        }

        /// A read of one event could not produce the data (the store failed, is not
        /// configured, or the payload is missing): `dataUnavailable` on the wire. The event is
        /// still returned.
        record Unavailable(int size) implements DataState {
        }

        /// The state of an event built in memory rather than read: [Present] with no
        /// measured size when it has data, [Absent] otherwise.
        static DataState inMemory(JsonNode data) {
            return data == null || data.isNull() ? new Absent() : new Present(0);
        }
    }

    /// One `{key, value}` pair of the write-side `context_data` array.
    public record ContextEntry(String key, String value) {
        public ContextEntry {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }
    }

    /// The read-side columns the stream processor derives from the type
    /// (`application:subdomain:aggregate:verb`, spec §9): `application` is the
    /// first segment and never `null`; `subdomain` / `aggregate` are `null`
    /// when the type has fewer segments; `projectedAt` is when the row landed.
    public record Projection(String application, String subdomain, String aggregate, Instant projectedAt) {
        public Projection {
            Objects.requireNonNull(application, "application");
            Objects.requireNonNull(projectedAt, "projectedAt");
        }
    }

    /// Platform-scoped: no client dimension (spec §8) — visible to any viewer.
    public boolean isPlatformScoped() {
        return clientId == null;
    }
}
