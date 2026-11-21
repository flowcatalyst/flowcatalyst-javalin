package io.flowcatalyst.platform.ingestion;

import com.fasterxml.jackson.annotation.JsonValue;
import io.flowcatalyst.sdk.result.Result;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/// A named group of ingestions applied together from definition files
/// (`docs/spec/ingestion.md` §10; Go `ingestion.Set`). It owns the ingestions
/// it applied (`managedBy` on each) until it is released.
///
/// @param ingestions how many ingestions it owns; filled by the list only (0 elsewhere)
public record IngestionSet(String id, String name, Instant createdAt, Instant updatedAt, int ingestions) {

    /// How many applies of a set are kept, with their archives; older ones are
    /// forgotten when a newer one is recorded.
    public static final int MAX_APPLIES = 10;

    private static final Pattern NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?$");

    public IngestionSet {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    /// Whether `name` can name a set: lowercase letters, digits and `-`, not at
    /// either end, at most 64, as a code.
    public static boolean validName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /// What an apply did, or would do, to one ingestion.
    public enum Action {
        /// Not there yet; created and owned by the set.
        CREATE,
        /// Owned by the set and different; saved as a new live version.
        CHANGE,
        /// There, made by hand; taken into the set, and changed if it differs.
        ADOPT,
        /// Owned by the set and the same; left as it is.
        UNCHANGED,
        /// Owned by the set and no longer listed; deleted.
        REMOVE
    }

    /// What an apply did to one ingestion (Go `SetChange`), as the API and the
    /// stored summary write it.
    ///
    /// @param ingestionId absent for an ingestion a dry run would create
    /// @param changed     the fields an apply changed, for a change or an adoption (never absent)
    /// @param warnings    what the definition says that will not run as meant; absent when none
    public record Change(String application, String client, String code, Action action, String ingestionId,
                         List<String> changed, List<String> warnings) {
        public Change {
            Objects.requireNonNull(application, "application");
            Objects.requireNonNull(client, "client");
            Objects.requireNonNull(code, "code");
            changed = List.copyOf(changed);
            warnings = warnings == null || warnings.isEmpty() ? null : List.copyOf(warnings);
        }

        public Change withAction(Action a) {
            return new Change(application, client, code, a, ingestionId, changed, warnings);
        }

        public Change withIngestionId(String id) {
            return new Change(application, client, code, action, id, changed, warnings);
        }

        public Change withChanged(List<String> c) {
            return new Change(application, client, code, action, ingestionId, c, warnings);
        }

        /// Go's form: `ingestionId` and `warnings` left out when absent, `changed` always there.
        @JsonValue
        public ObjectNode toJson() {
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            o.put("application", application).put("client", client).put("code", code).put("action", action == null ? "" : action.name());
            if (ingestionId != null) o.put("ingestionId", ingestionId);
            ArrayNode c = o.putArray("changed");
            changed.forEach(c::add);
            if (warnings != null) {
                ArrayNode w = o.putArray("warnings");
                warnings.forEach(w::add);
            }
            return o;
        }

        static Change fromJson(JsonNode n) {
            List<String> changed = new ArrayList<>();
            n.path("changed").forEach(x -> changed.add(x.asString()));
            List<String> warnings = new ArrayList<>();
            n.path("warnings").forEach(x -> warnings.add(x.asString()));
            String action = n.path("action").asString("");
            return new Change(n.path("application").asString(""), n.path("client").asString(""), n.path("code").asString(""),
                    action.isEmpty() ? null : Action.valueOf(action), n.hasNonNull("ingestionId") ? n.get("ingestionId").asString() : null,
                    changed, warnings);
        }
    }

    /// What an apply records about itself, beside its archive (`summary`).
    ///
    /// @param items       how many definitions it was given
    /// @param files       how many files they were read from
    /// @param goingBackTo the earlier apply whose definitions this one applied again
    public record ApplySummary(int items, int files, String goingBackTo, List<Change> changes) {
        public ApplySummary {
            changes = List.copyOf(changes);
        }

        /// The stored form, as Go writes it.
        @JsonValue
        public ObjectNode toJson() {
            ObjectNode o = JsonNodeFactory.instance.objectNode();
            o.put("items", items).put("files", files);
            if (goingBackTo != null) o.put("goingBackTo", goingBackTo);
            ArrayNode c = o.putArray("changes");
            changes.forEach(x -> c.add(x.toJson()));
            return o;
        }

        /// The stored form read back; Go reads it leniently (`encoding/json`
        /// into the struct), so absent fields are zero.
        public static ApplySummary fromJson(JsonNode n) {
            List<Change> changes = new ArrayList<>();
            n.path("changes").forEach(c -> changes.add(Change.fromJson(c)));
            return new ApplySummary(n.path("items").asInt(0), n.path("files").asInt(0),
                    n.hasNonNull("goingBackTo") ? n.get("goingBackTo").asString() : null, changes);
        }
    }

    /// One recorded apply of a set. An apply that changes nothing is not recorded.
    ///
    /// @param archiveDigest the sha256 (hex) of its archive in the artifact store; empty when none was kept
    public record Apply(String id, String setId, String archiveDigest, ApplySummary summary, String appliedBy, Instant appliedAt) {
        public Apply {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(setId, "setId");
            Objects.requireNonNull(archiveDigest, "archiveDigest");
            Objects.requireNonNull(summary, "summary");
            Objects.requireNonNull(appliedAt, "appliedAt");
        }
    }

    /// A file the definitions were read from, as it is in the repository
    /// (before environment values are replaced), kept for people to read.
    public record SetFile(String path, String content) {
        public SetFile {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(content, "content");
        }
    }

    /// What one apply was given, kept in the artifact store so that an earlier
    /// apply can be applied again (Go `SetArchive`). Its JSON is Go's field
    /// for field, so the digest it is stored under is the one Go computes for
    /// the same archive.
    public record Archive(String set, String applyId, Instant appliedAt, String appliedBy, String goingBackTo,
                          List<IngestionFile> items, List<SetFile> files) {
        public Archive {
            Objects.requireNonNull(set, "set");
            Objects.requireNonNull(applyId, "applyId");
            Objects.requireNonNull(appliedAt, "appliedAt");
            Objects.requireNonNull(appliedBy, "appliedBy");
            items = List.copyOf(items);
            files = List.copyOf(files);
        }

        /// The archive as Go writes it (`json.Marshal(SetArchive)`).
        public String toJsonText() {
            JsonNodeFactory f = JsonNodeFactory.instance;
            ObjectNode o = f.objectNode();
            o.put("set", set).put("applyId", applyId).put("appliedAt", rfc3339Nano(appliedAt)).put("appliedBy", appliedBy);
            if (goingBackTo != null) o.put("goingBackTo", goingBackTo);
            ArrayNode i = o.putArray("items");
            items.forEach(x -> i.add(x.toJson()));
            ArrayNode fs = o.putArray("files");
            files.forEach(x -> fs.addObject().put("path", x.path()).put("content", x.content()));
            return GoJson.write(o);
        }

        /// The archive's bytes and the digest (sha256, lowercase hex) they are stored under.
        public Encoded encode() {
            byte[] data = toJsonText().getBytes(StandardCharsets.UTF_8);
            return new Encoded(sha256(data), data);
        }

        /// Reads an archive back; an error says why it does not.
        public static Result<Archive, String> decode(byte[] data) {
            JsonNode n;
            try {
                n = IngestionFile.DEEP_MAPPER.readTree(data);
            } catch (tools.jackson.core.JacksonException e) {
                return Result.err(e.getOriginalMessage());
            }
            if (n == null || !n.isObject()) return Result.err("an archive is an object");
            List<IngestionFile> items = new ArrayList<>();
            for (JsonNode item : n.path("items")) {
                switch (IngestionFile.fromJson(item)) {
                    case Result.Ok<IngestionFile, String>(IngestionFile file) -> items.add(file);
                    case Result.Err<IngestionFile, String>(String why) -> {
                        return Result.err(why);
                    }
                }
            }
            List<SetFile> files = new ArrayList<>();
            for (JsonNode file : n.path("files")) files.add(new SetFile(file.path("path").asString(""), file.path("content").asString("")));
            Instant at;
            try {
                at = Instant.parse(n.path("appliedAt").asString("0001-01-01T00:00:00Z"));
            } catch (java.time.format.DateTimeParseException e) {
                return Result.err("appliedAt: " + e.getMessage());
            }
            return Result.ok(new Archive(n.path("set").asString(""), n.path("applyId").asString(""), at,
                    n.path("appliedBy").asString(""), n.hasNonNull("goingBackTo") ? n.get("goingBackTo").asString() : null, items, files));
        }
    }

    public record Encoded(String digest, byte[] data) {
    }

    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    /// Go's `time.Time.MarshalJSON` of a UTC time: RFC 3339 with the
    /// nanoseconds' trailing zeros dropped.
    static String rfc3339Nano(Instant t) {
        StringBuilder b = new StringBuilder(SECONDS.format(t));
        if (t.getNano() != 0) b.append('.').append(String.format("%09d", t.getNano()).replaceAll("0+$", ""));
        return b.append('Z').toString();
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
