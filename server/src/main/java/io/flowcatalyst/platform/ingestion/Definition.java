package io.flowcatalyst.platform.ingestion;

import com.fasterxml.jackson.annotation.JsonValue;
import io.flowcatalyst.sdk.result.Result;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Objects;

/// The editable part of an ingestion, and what one version keeps
/// (`docs/spec/ingestion.md` §2.1): everything but the identity (application,
/// client, code) and the paused flag. It holds what was written; whether that
/// is a definition the platform will save is [#validate]'s answer.
///
/// @param name               1 to 200 characters
/// @param keepFailedPayloads a failure may keep the first 2 KB of the payload it failed on (off unless the client agreed)
/// @param source             `null` when not given (validation refuses it)
/// @param split              `null` when not given (validation refuses it)
/// @param target             never `null`; [Target#empty()] when not given
public record Definition(String name, boolean keepFailedPayloads, Source source, Split split, Target target) {

    public Definition {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(target, "target");
    }

    /// Why a text is not a definition.
    public sealed interface ParseError {

        String message();

        /// Not JSON, or JSON followed by more.
        record NotJson(String message) implements ParseError {
        }

        /// JSON, but not a definition: an unknown field, a value of the wrong
        /// type, a union without a known kind, a duration that does not read.
        record NotADefinition(String message) implements ParseError {
        }
    }

    /// Reads the JSON form of a definition strictly, as the API takes it
    /// ([DefinitionCodec]).
    public static Result<Definition, ParseError> parse(String json) {
        return DefinitionCodec.parse(json);
    }

    /// Reads a definition from a JSON value already parsed (a stored version).
    public static Result<Definition, ParseError> fromJson(JsonNode node) {
        try {
            return Result.ok(DefinitionCodec.definition(node));
        } catch (DefinitionCodec.Failure f) {
            return Result.err(new ParseError.NotADefinition(f.getMessage()));
        }
    }

    /// The JSON value, as the Go platform writes the same definition. Also how
    /// Jackson writes one (a command's audit row carries Go's form).
    @JsonValue
    public ObjectNode toJson() {
        return DefinitionCodec.encode(this);
    }

    /// [#toJson] as text, byte for byte what Go writes ([GoJson]).
    public String toJsonText() {
        return GoJson.write(toJson());
    }

    /// Whether the two say the same thing, so an update that changes nothing
    /// writes nothing: their JSON is equal once what is the default is written
    /// as absent (a target kind of `DISPATCH_JOB`, an http `accept` that
    /// checks and restricts nothing, an accept body of `NONE`).
    public boolean sameAs(Definition other) {
        return normalised().toJsonText().equals(other.normalised().toJsonText());
    }

    /// What differs between this definition and `other`, named in the order
    /// the fields are listed in a file (`name`, `keepFailedPayloads`,
    /// `source`, `split`, `target`): a set apply records it for a change or an
    /// adoption. Source, split and target differ when their JSON differs, so a
    /// default written out (a target kind of `DISPATCH_JOB`) is a difference
    /// here though [#sameAs] calls the two the same, as in Go.
    public List<String> changedFields(Definition other) {
        List<String> changed = new java.util.ArrayList<>();
        if (!name.equals(other.name)) changed.add("name");
        if (keepFailedPayloads != other.keepFailedPayloads) changed.add("keepFailedPayloads");
        if (!GoJson.write(DefinitionCodec.encodeNullable(source)).equals(GoJson.write(DefinitionCodec.encodeNullable(other.source)))) {
            changed.add("source");
        }
        if (!GoJson.write(DefinitionCodec.encodeNullable(split)).equals(GoJson.write(DefinitionCodec.encodeNullable(other.split)))) {
            changed.add("split");
        }
        if (!GoJson.write(DefinitionCodec.encode(target)).equals(GoJson.write(DefinitionCodec.encode(other.target)))) {
            changed.add("target");
        }
        return List.copyOf(changed);
    }

    private Definition normalised() {
        Target t = target;
        if (t.kind().equals(Target.Kind.DISPATCH_JOB.name())) {
            t = new Target("", t.code(), t.targetUrl(), t.pool(), t.connection(), t.serviceAccount(), t.mode(),
                    t.batchSize(), t.dataOnly(), t.wrapNonJson());
        }
        Source s = source;
        if (s instanceof Source.Http h && h.accept() != null) {
            Source.Accept a = h.accept();
            boolean noBody = a.body().isEmpty() || a.body().equals(Source.Accept.Body.NONE.name());
            if (a.contentTypes().isEmpty() && noBody) {
                s = new Source.Http(h.auth(), h.rateLimit(), null);
            } else if (a.body().equals(Source.Accept.Body.NONE.name())) {
                s = new Source.Http(h.auth(), h.rateLimit(), new Source.Accept(a.contentTypes(), ""));
            }
        }
        return new Definition(name, keepFailedPayloads, s, split, t);
    }

    /// Every problem with the definition at once, by field
    /// (`docs/spec/ingestion.md` §4), the source address guard included.
    /// Whether the pool, connection, service account or event type exists, and
    /// whether the delivery address is allowed, is the resolver's to say.
    public Problems validate() {
        return DefinitionValidator.validate(this);
    }

    /// What saves but will not run as meant: today an sftp source that neither
    /// names the server's host key nor accepts any, which the runtime refuses
    /// to start.
    public List<String> warnings() {
        if (source instanceof Source.Sftp s && s.knownHosts() == null && !s.acceptAnyHostKey()) {
            return List.of("source.knownHosts is empty and source.acceptAnyHostKey is off: the runtime refuses to start an "
                    + "sftp source that does not check the server's host key; give its known_hosts line, or accept any host key");
        }
        return List.of();
    }
}
