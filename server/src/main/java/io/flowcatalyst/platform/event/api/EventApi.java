package io.flowcatalyst.platform.event.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;
import io.flowcatalyst.platform.event.Event;
import io.flowcatalyst.platform.event.EventRepository;
import io.flowcatalyst.platform.event.EventRepository.Facet;
import io.flowcatalyst.platform.event.EventRepository.ListFilter;
import io.flowcatalyst.platform.shared.apicommon.QueryParams;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Checks;
import io.flowcatalyst.platform.shared.auth.Visibility;
import io.flowcatalyst.platform.shared.auth.Permission;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Routes;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.flowcatalyst.platform.shared.auth.Permission.EVENT_VIEW;
import static io.flowcatalyst.platform.shared.auth.Permission.EVENT_VIEW_RAW;

/// The `/api/events` read surface (spec §2) — read-only. Every handler does
/// exactly: coarse permission → repository read → response; there are no use
/// cases on this aggregate. Every handler runs inside [Auth#scoped]. Every
/// route reads the projected `msg_events_read` table.
///
/// | Method | Path | Gate | Status |
/// |---|---|---|---|
/// | GET | `/api/events` | `event:view` | 200 bare array of [EventRead] |
/// | GET | `/api/events/list-raw` | `event:view-raw` | 200 bare array of [EventRead] |
/// | GET | `/api/events/raw` | `event:view-raw` | 200 bare array of [EventRead] (SDK alias) |
/// | GET | `/api/events/filter-options` | `event:view` | 200 [EventFilterOptionsResponse] |
/// | GET | `/api/events/{id}` | `event:view` + client scope | 200 [EventResponse] |
///
/// [#registerAt] dual-mounts `list` / `list-raw` / `filter-options` / `{id}`
/// under `/bff/events` (bff spec §8, Go `registerBFF`) — `Platform` adds
/// `POST /bff/events/batch` alongside it, delegating to
/// [io.flowcatalyst.platform.ingest.api.IngestApi].
public final class EventApi {

    /// The window of each facet of `/filter-options` (spec §4).
    static final int FACET_LIMIT = 200;

    private EventApi() {
    }

    /// The handlers' dependencies — a repository only; nothing here writes.
    public record State(EventRepository repo) {
        public State {
            Objects.requireNonNull(repo, "repo");
        }
    }

    /// Mounts the endpoints; paths, methods and status codes are the lockfile's.
    /// The literal segments are registered before `{id}` so they win.
    public static void register(Routes routes, State s) {
        // Registered BEFORE registerAt so this literal segment wins over registerAt's `{id}`.
        routes.get("/api/events/raw", Auth.scoped(ctx -> list(ctx, s, EVENT_VIEW_RAW))); // SDK alias of /list-raw, same handler
        registerAt(routes, "/api/events", s);
    }

    /// Mounts `list` / `list-raw` / `filter-options` / `{id}` under `prefix`
    /// (`/api/events` for the SDK surface, `/bff/events` for the SPA — spec
    /// §8, Go `registerBFF`). The `/raw` SDK alias and the batch-ingest mount
    /// are the callers' business: [#register] adds the former, `Platform`
    /// wires the latter onto [io.flowcatalyst.platform.ingest.api.IngestApi].
    public static void registerAt(Routes routes, String prefix, State s) {
        routes.get(prefix, Auth.scoped(ctx -> list(ctx, s, EVENT_VIEW)));
        routes.get(prefix + "/filter-options", Auth.scoped(ctx -> filterOptions(ctx, s)));
        routes.get(prefix + "/list-raw", Auth.scoped(ctx -> list(ctx, s, EVENT_VIEW_RAW)));
        routes.get(prefix + "/{id}", Auth.scoped(ctx -> getById(ctx, s)));
    }

    // ── Handlers ───────────────────────────────────────────────────────────

    /// One handler for the three list routes; only the gate differs (spec §3, §8).
    private static void list(Exchange ctx, State s, Permission gate) {
        var ac = Auth.current();
        Checks.require(ac, gate);
        var page = Page.from(ctx);
        ctx.json(s.repo().findWithFilters(listFilter(ctx, ac), page.effectiveLimit(), page.offset()).stream().map(EventRead::from).toList());
    }

    private static void getById(Exchange ctx, State s) {
        var ac = Auth.current();
        Checks.require(ac, EVENT_VIEW);
        String id = ctx.pathParam("id");
        Event e = visible(ac, s.repo().findById(id).orElseThrow(() -> HttpError.notFound("Event", id)));
        // The projection has no context column; the write table has it (bug 22).
        if (e.context().isEmpty()) e = e.withContext(s.repo().contextById(e.id()));
        ctx.json(EventResponse.from(e));
    }

    private static void filterOptions(Exchange ctx, State s) {
        Checks.require(Auth.current(), EVENT_VIEW);
        // Scoped as the list is (bug 18): platform events plus the caller's own tenants.
        Visibility visibility = Auth.current().visibility();
        ctx.json(new EventFilterOptionsResponse(
                options(s.repo().distinctValues(Facet.APPLICATION, FACET_LIMIT, visibility)),
                options(s.repo().distinctValues(Facet.SUBDOMAIN, FACET_LIMIT, visibility)),
                options(s.repo().distinctValues(Facet.TYPE, FACET_LIMIT, visibility))));
    }

    // ── Read-side helpers ──────────────────────────────────────────────────

    /// Query params → filter (spec §3). Absent/empty → no filter; the CSV
    /// lists are trimmed, blanks dropped; `principalId` is accepted and
    /// ignored (no backing column); the caller's visibility is part of the
    /// filter so its own client filters can only narrow within it (spec §8).
    private static ListFilter listFilter(Exchange ctx, AuthContext ac) {
        return new ListFilter(
                queryParam(ctx, "type"),
                queryParam(ctx, "source"),
                queryParam(ctx, "subject"),
                queryParam(ctx, "clientId"),
                queryParam(ctx, "correlationId"),
                timestamp(queryParam(ctx, "since")),
                timestamp(queryParam(ctx, "until")),
                csv(queryParam(ctx, "types")),
                csv(queryParam(ctx, "clientIds")),
                csv(queryParam(ctx, "applications")),
                csv(queryParam(ctx, "subdomains")),
                csv(queryParam(ctx, "aggregates")),
                ac.visibility());
    }

    /// The one-row form of [AuthContext#visibility()] (spec §5): a client-scoped event
    /// outside the caller's clients is 403, not 404.
    private static Event visible(AuthContext ac, Event e) {
        if (e.isPlatformScoped() || ac.canAccessClient(e.clientId())) return e;
        throw HttpError.forbidden("No access to this event");
    }

    /// `limit` / `size` / `offset` as sent (0 = absent): `size` wins when
    /// positive; the repository's guard supplies the default and the
    /// over-max fallback (spec §3, open question 5). A non-integer value is
    /// the [QueryParams] 400 `VALIDATION` envelope listing every bad
    /// parameter, in `limit, offset, size` order.
    record Page(int limit, int offset, int size) {
        static Page from(Exchange ctx) {
            var errors = new ArrayList<Map<String, Object>>();
            int limit = QueryParams.intParam(ctx, "limit", errors).orElse(0);
            int offset = QueryParams.intParam(ctx, "offset", errors).orElse(0);
            int size = QueryParams.intParam(ctx, "size", errors).orElse(0);
            if (!errors.isEmpty()) throw QueryParams.validation(errors);
            return new Page(limit, offset, size);
        }

        /// The row cap handed to the repository: `size` when positive, else `limit`.
        int effectiveLimit() {
            return size > 0 ? size : limit;
        }
    }

    /// RFC 3339 with any offset → instant; `null` or unparseable → `null` (spec §3, open question 4).
    private static Instant timestamp(String raw) {
        if (raw == null) return null;
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeParseException _) {
            return null;
        }
    }

    /// Absent or empty query parameter → `null`.
    private static String queryParam(Exchange ctx, String name) {
        String v = ctx.queryParam(name);
        return v == null || v.isEmpty() ? null : v;
    }

    /// Comma-separated → trimmed, non-blank parts; `null` → empty list (no filter).
    private static List<String> csv(String value) {
        if (value == null) return List.of();
        return Arrays.stream(value.split(",")).map(String::trim).filter(p -> !p.isEmpty()).toList();
    }

    private static List<EventFilterOption> options(List<String> values) {
        return values.stream().map(v -> new EventFilterOption(v, v)).toList();
    }

    // ── Wire DTOs (lockfile components) ────────────────────────────────────

    /// The slim list row (spec §2): optional fields omitted when absent;
    /// `projectedAt` always present. `dataSize` and `dataOffloaded` as
    /// [EventDataFields] say (the row carries no data).
    public record EventRead(
            String id,
            String type,
            String source,
            String subject,
            Instant time,
            String application,
            String subdomain,
            String aggregate,
            String messageGroup,
            String correlationId,
            String clientId,
            Instant projectedAt,
            Integer dataSize,
            Boolean dataOffloaded) {

        public static EventRead from(Event e) {
            var p = e.projection();
            return new EventRead(e.id(), e.type(), e.source(), e.subject(), e.time(),
                    p == null ? null : p.application(), p == null ? null : p.subdomain(), p == null ? null : p.aggregate(),
                    e.messageGroup(), e.correlationId(), e.clientId(),
                    p == null ? e.createdAt() : p.projectedAt(),
                    EventDataFields.dataSize(e), EventDataFields.dataOffloaded(e));
        }
    }

    /// The payload-table fields of the event DTOs (payload-store spec, "Readers"; Go
    /// `event/api/dto.go`), each omitted when it says nothing:
    ///
    /// | Field | Value | On |
    /// |---|---|---|
    /// | `dataSize` | the data's length in bytes, held in the database or in the payload store; absent when there is none (or it is not known) | every event DTO |
    /// | `dataOffloaded` | `true` when a list left the data out because it is in the payload store | the list row [EventRead], the debug [io.flowcatalyst.platform.bff.api.DebugBff.RawEventResponse] |
    /// | `dataUnavailable` | `true` when a read of one event could not produce the data | [EventResponse], the debug raw event |
    public static final class EventDataFields {

        private EventDataFields() {
        }

        /// `dataSize`: the state's size, `null` (omitted) when it is 0.
        public static Integer dataSize(Event e) {
            int size = e.dataState().size();
            return size > 0 ? size : null;
        }

        /// `dataOffloaded`: `true` for [Event.DataState.LeftOut], else `null` (omitted).
        public static Boolean dataOffloaded(Event e) {
            return switch (e.dataState()) {
                case Event.DataState.LeftOut _ -> Boolean.TRUE;
                case Event.DataState.Present _, Event.DataState.Absent _, Event.DataState.Unavailable _ -> null;
            };
        }

        /// `dataUnavailable`: `true` for [Event.DataState.Unavailable], else `null` (omitted).
        public static Boolean dataUnavailable(Event e) {
            return switch (e.dataState()) {
                case Event.DataState.Unavailable _ -> Boolean.TRUE;
                case Event.DataState.Present _, Event.DataState.Absent _, Event.DataState.LeftOut _ -> null;
            };
        }
    }

    /// The full envelope (spec §2). `specVersion`, `subject` and
    /// `deduplicationId` are required on the wire and emitted as `""` for a
    /// `NULL` column (open question 2); `data` omitted when absent;
    /// `contextData` omitted when empty; `dataSize` and `dataUnavailable` as
    /// [EventDataFields] say.
    public record EventResponse(
            String id,
            String specVersion,
            String type,
            String source,
            String subject,
            Instant time,
            JsonNode data,
            Integer dataSize,
            Boolean dataUnavailable,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ContextEntryDTO> contextData,
            String deduplicationId,
            String clientId,
            String messageGroup,
            String correlationId,
            String causationId,
            String application,
            String subdomain,
            String aggregate,
            Instant projectedAt,
            Instant createdAt) {

        public EventResponse {
            contextData = contextData == null ? List.of() : List.copyOf(contextData);
        }

        public static EventResponse from(Event e) {
            var p = e.projection();
            return new EventResponse(e.id(), orEmpty(e.specVersion()), e.type(), e.source(), orEmpty(e.subject()), e.time(),
                    e.data(), EventDataFields.dataSize(e), EventDataFields.dataUnavailable(e),
                    e.context().stream().map(ContextEntryDTO::from).toList(),
                    orEmpty(e.deduplicationId()), e.clientId(), e.messageGroup(), e.correlationId(), e.causationId(),
                    p == null ? null : p.application(), p == null ? null : p.subdomain(), p == null ? null : p.aggregate(),
                    p == null ? null : p.projectedAt(), e.createdAt());
        }

        /// The wire's `""` for a `NULL` column — the DTO is the one place the mapping lives.
        private static String orEmpty(String v) {
            return v == null ? "" : v;
        }
    }

    /// `{key, value}`.
    public record ContextEntryDTO(String key, String value) {
        static ContextEntryDTO from(Event.ContextEntry c) {
            return new ContextEntryDTO(c.key(), c.value());
        }
    }

    /// `{value, label}` — both the facet value.
    public record EventFilterOption(String value, String label) {
    }

    /// `{applications, subdomains, eventTypes}` — arrays never `null`.
    public record EventFilterOptionsResponse(
            List<EventFilterOption> applications,
            List<EventFilterOption> subdomains,
            List<EventFilterOption> eventTypes) {

        public EventFilterOptionsResponse {
            applications = applications == null ? List.of() : List.copyOf(applications);
            subdomains = subdomains == null ? List.of() : List.copyOf(subdomains);
            eventTypes = eventTypes == null ? List.of() : List.copyOf(eventTypes);
        }
    }
}
