package io.flowcatalyst.platform.ingestion.operations;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.Definition;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.operations.SaveResult.Outcome;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.auth.Scope;
import io.flowcatalyst.sdk.result.Result;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.UOW;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.client;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.find;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.integration;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.pool;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.sql;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The ingestion operations through the use-case envelope on the embedded
/// Postgres (`docs/spec/ingestion.md` §8.11): every state an ingestion and its
/// versions can be in, every transition a save makes from each, and each
/// refusal, with the rows, events and audit rows each writes (Go `operations`
/// and `api/hardening_pg_test.go`'s `TestSavesAreDeduplicatedByDigest`,
/// `TestWithoutPromoteASaveIsADraft`).
class IngestionOperationsTest {

    private static final String P = "platform:ingestion:ingestion:";
    /// Everything a save of these definitions needs, promote aside.
    private static final List<String> AUTHOR = List.of(P + "view", P + "create", P + "update", P + "delete",
            P + "runtime-identity", P + "bind-secrets");
    private static final IngestionServices S = IngestionTestKit.services();

    private static AuthContext anchor(List<String> perms) {
        return new AuthContext("prn_ops000000001", null, Scope.ANCHOR, null, null, List.of(), List.of(), List.of(), true, perms, null);
    }

    private static List<String> with(List<String> perms, String... more) {
        var out = new ArrayList<>(perms);
        out.addAll(List.of(more));
        return out;
    }

    private static final AuthContext PROMOTER = anchor(with(AUTHOR, P + "promote"));
    private static final AuthContext DRAFTER = anchor(AUTHOR);

    private static <T> T as(AuthContext ac, Supplier<T> body) {
        return Auth.runAs(ac, body::get);
    }

    private static String refusal(AuthContext ac, Runnable body) {
        try {
            Auth.runAs(ac, () -> {
                body.run();
                return null;
            });
        } catch (UseCaseException e) {
            return e.code();
        }
        throw new AssertionError("not refused");
    }

    private record Env(Application app, Client client, String pool) {
        Definition def(String queue) {
            String json = "{\"name\":\"Orders\",\"source\":{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"" + queue + "\"},"
                    + "\"split\":{\"kind\":\"none\"},\"target\":{\"code\":\"" + app.code() + ":orders:order:received\","
                    + "\"targetUrl\":\"https://hooks.example.com/orders\",\"pool\":\"" + pool + "\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}}";
            return switch (Definition.parse(json)) {
                case Result.Ok<Definition, Definition.ParseError>(Definition d) -> d;
                case Result.Err<Definition, Definition.ParseError>(Definition.ParseError e) -> throw new AssertionError(e.message());
            };
        }

        String create(String code, Definition def, boolean live) {
            AuthContext ac = live ? PROMOTER : DRAFTER;
            return as(ac, () -> CreateIngestion.of(S).run(UOW, new CreateCommand(app.code(), client.id(), code, def, live, null),
                    Auth.executionContext())).ingestionId();
        }

        SaveResult update(AuthContext ac, String id, int expected, Definition def) {
            return as(ac, () -> UpdateIngestion.of(S).run(UOW, new UpdateCommand(id, expected, def, null), Auth.executionContext()));
        }

        SaveResult saveVersion(AuthContext ac, String id, Definition def, boolean live) {
            return as(ac, () -> SaveVersion.of(S).run(UOW, new SaveVersionCommand(id, def, live, null), Auth.executionContext()));
        }
    }

    private static Env env() {
        Application app = integration("ops");
        Client c = client("Acme");
        String p = "pool-" + unique();
        pool(p, null);
        return new Env(app, c, p);
    }

    private static long versions(String id) {
        return count("SELECT count(*) FROM ing_versions WHERE ingestion_id = ?", id);
    }

    private static long events(String id, String type) {
        return count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = ?", IngestionEvents.subjectFor(id), type);
    }

    private static long audits(String id, String operation) {
        return count("SELECT count(*) FROM aud_logs WHERE entity_type = 'Ingestion' AND entity_id = ? AND operation = ?", id, operation);
    }

    private static long audits(String id) {
        return count("SELECT count(*) FROM aud_logs WHERE entity_type = 'Ingestion' AND entity_id = ?", id);
    }

    // ── create ─────────────────────────────────────────────────────────────

    /// A create saves version 1, live or a draft, active, and is one event
    /// and one audit row; the audit row records what was asked.
    @Test
    void createIsLiveOrADraft() {
        Env e = env();
        String live = e.create("live-" + unique(), e.def("q"), true);
        Ingestion i = find(live);
        assertThat(i).extracting(Ingestion::version, Ingestion::latestVersion, Ingestion::active).containsExactly(1, 1, true);
        assertThat(events(live, IngestionEvents.CREATED)).isEqualTo(1);
        assertThat(audits(live, "CreateCommand")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND message_group = ? AND source = 'platform:ingestion'",
                IngestionEvents.subjectFor(live), "platform:ingestion:" + live)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND (data->>'version')::int = 1", IngestionEvents.subjectFor(live))).isEqualTo(1);

        String draft = e.create("draft-" + unique(), e.def("q"), false);
        assertThat(find(draft)).extracting(Ingestion::version, Ingestion::latestVersion).containsExactly(0, 1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND (data->>'version')::int = 0", IngestionEvents.subjectFor(draft))).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND (operation_json->>'live')::boolean = false", draft)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation_json->'definition'->'source'->>'queue' = 'q'", draft))
                .as("the audit row carries the definition in Go's form").isEqualTo(1);
    }

    /// Create's refusals, in their phases: shape (400 `INGESTION_INVALID`, every
    /// problem at once), promote for a live first version, the client's reach,
    /// the application, its reach, the target, and the code taken.
    @Test
    void createsRefusals() {
        Env e = env();
        Definition def = e.def("q");
        assertThatThrownBy(() -> as(PROMOTER, () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand("", e.client().id(), "Not Valid", def, true, null), Auth.executionContext())))
                .isInstanceOfSatisfying(UseCaseException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("INGESTION_INVALID");
                    assertThat(ex.error().message()).contains("code ").contains("application is required");
                });
        assertThat(refusal(DRAFTER, () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand(e.app().code(), e.client().id(), "c-" + unique(), def, true, null), Auth.executionContext())))
                .isEqualTo("INGESTION_PROMOTE_REQUIRED");
        AuthContext otherClient = new AuthContext("prn_ops000000002", null, Scope.CLIENT, null, null, List.of("clt_other"), List.of(),
                List.of(), true, with(AUTHOR, P + "promote"), null);
        assertThat(refusal(otherClient, () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand(e.app().code(), e.client().id(), "c-" + unique(), def, true, null), Auth.executionContext())))
                .isEqualTo("SCOPE_FORBIDDEN");
        assertThat(refusal(PROMOTER, () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand("no-such-" + unique(), e.client().id(), "c-" + unique(), def, true, null), Auth.executionContext())))
                .isEqualTo("INGESTION_APPLICATION_INVALID");
        AuthContext otherApp = new AuthContext("prn_ops000000003", null, Scope.ANCHOR, null, null, List.of(), List.of(),
                List.of("app_other"), false, with(AUTHOR, P + "promote"), null);
        assertThat(refusal(otherApp, () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand(e.app().code(), e.client().id(), "c-" + unique(), def, true, null), Auth.executionContext())))
                .isEqualTo("SCOPE_FORBIDDEN");
        Env elsewhere = env();
        assertThat(refusal(PROMOTER, () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand(e.app().code(), e.client().id(), "c-" + unique(), elsewhere.def("q"), true, null), Auth.executionContext())))
                .as("the job code names another application").isEqualTo("INGESTION_TARGET_INVALID");
        String code = "dup-" + unique();
        e.create(code, def, true);
        assertThat(refusal(PROMOTER, () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand(e.app().code(), e.client().id(), code, def, true, null), Auth.executionContext())))
                .isEqualTo("INGESTION_CODE_EXISTS");
        assertThat(refusal(anchor(List.of(P + "create", P + "promote")), () -> CreateIngestion.of(S).run(UOW,
                new CreateCommand(e.app().code(), e.client().id(), "c-" + unique(), def, true, null), Auth.executionContext())))
                .as("the authoring checks run on create").isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");
    }

    // ── the save table ─────────────────────────────────────────────────────

    /// What one save does, from one state.
    private record Row(String state, String call, AuthContext who, String queue, Outcome outcome, int version,
                       int liveAfter, int latestAfter, String audit, String event) {
    }

    /// Every outcome of an update and of a saved version, from a live
    /// ingestion and from one with only a draft, with and without promote: the
    /// live pointer and latest number after, the version the outcome names,
    /// and the one audit row and event written (none for the outcomes that
    /// write nothing).
    @Test
    void everySaveFromEveryState() {
        List<Row> rows = List.of(
                // live v1 says "a"
                new Row("live", "update", PROMOTER, "a", Outcome.UNCHANGED, 1, 1, 1, null, null),
                new Row("live", "update", DRAFTER, "a", Outcome.UNCHANGED, 1, 1, 1, null, null),
                new Row("live", "update", PROMOTER, "b", Outcome.SAVED, 2, 2, 2, "UpdateCommand", IngestionEvents.UPDATED),
                new Row("live", "update", DRAFTER, "b", Outcome.DRAFT, 2, 1, 2, "SaveVersionCommand", IngestionEvents.VERSION_SAVED),
                new Row("live", "version", PROMOTER, "a", Outcome.UNCHANGED, 1, 1, 1, null, null),
                new Row("live", "version", DRAFTER, "b", Outcome.DRAFT, 2, 1, 2, "SaveVersionCommand", IngestionEvents.VERSION_SAVED),
                new Row("live", "version live", PROMOTER, "b", Outcome.SAVED, 2, 2, 2, "SaveVersionCommand", IngestionEvents.VERSION_SAVED),
                // live v1 says "a", draft v2 says "b"
                new Row("live+draft", "update", PROMOTER, "b", Outcome.MADE_LIVE, 2, 2, 2, "MakeVersionLiveCommand", IngestionEvents.VERSION_LIVE),
                new Row("live+draft", "update", DRAFTER, "b", Outcome.DRAFT_EXISTS, 2, 1, 2, null, null),
                new Row("live+draft", "update", PROMOTER, "a", Outcome.UNCHANGED, 1, 1, 2, null, null),
                new Row("live+draft", "update", DRAFTER, "c", Outcome.DRAFT, 3, 1, 3, "SaveVersionCommand", IngestionEvents.VERSION_SAVED),
                new Row("live+draft", "version", DRAFTER, "b", Outcome.DRAFT_EXISTS, 2, 1, 2, null, null),
                new Row("live+draft", "version", PROMOTER, "b", Outcome.DRAFT_EXISTS, 2, 1, 2, null, null),
                new Row("live+draft", "version live", PROMOTER, "b", Outcome.MADE_LIVE, 2, 2, 2, "MakeVersionLiveCommand", IngestionEvents.VERSION_LIVE),
                // only a draft: v1 says "a", nothing live
                new Row("draft", "update", DRAFTER, "a", Outcome.DRAFT_EXISTS, 1, 0, 1, null, null),
                new Row("draft", "update", PROMOTER, "a", Outcome.MADE_LIVE, 1, 1, 1, "MakeVersionLiveCommand", IngestionEvents.VERSION_LIVE),
                new Row("draft", "update", DRAFTER, "b", Outcome.DRAFT, 2, 0, 2, "SaveVersionCommand", IngestionEvents.VERSION_SAVED),
                new Row("draft", "update", PROMOTER, "b", Outcome.SAVED, 2, 2, 2, "UpdateCommand", IngestionEvents.UPDATED),
                new Row("draft", "version", DRAFTER, "a", Outcome.DRAFT_EXISTS, 1, 0, 1, null, null),
                new Row("draft", "version live", PROMOTER, "a", Outcome.MADE_LIVE, 1, 1, 1, "MakeVersionLiveCommand", IngestionEvents.VERSION_LIVE),
                new Row("draft", "version live", PROMOTER, "b", Outcome.SAVED, 2, 2, 2, "SaveVersionCommand", IngestionEvents.VERSION_SAVED));
        for (Row r : rows) {
            Env e = env();
            String id = switch (r.state()) {
                case "live" -> e.create("t-" + unique(), e.def("a"), true);
                case "live+draft" -> {
                    String made = e.create("t-" + unique(), e.def("a"), true);
                    e.saveVersion(DRAFTER, made, e.def("b"), false);
                    yield made;
                }
                case "draft" -> e.create("t-" + unique(), e.def("a"), false);
                default -> throw new AssertionError(r.state());
            };
            Ingestion before = find(id);
            long auditsBefore = audits(id);
            SaveResult res = switch (r.call()) {
                case "update" -> e.update(r.who(), id, before.version(), e.def(r.queue()));
                case "version" -> e.saveVersion(r.who(), id, e.def(r.queue()), false);
                case "version live" -> e.saveVersion(r.who(), id, e.def(r.queue()), true);
                default -> throw new AssertionError(r.call());
            };
            String what = r.state() + " / " + r.call() + " / " + r.queue() + " / " + (r.who() == PROMOTER ? "promote" : "no promote");
            assertThat(res.outcome()).as(what).isEqualTo(r.outcome());
            assertThat(res.version()).as(what + ": the version named").isEqualTo(r.version());
            assertThat(res.awaitingPromote()).as(what).isEqualTo(r.outcome() == Outcome.DRAFT || r.outcome() == Outcome.DRAFT_EXISTS);
            Ingestion after = find(id);
            assertThat(after.version()).as(what + ": live after").isEqualTo(r.liveAfter());
            assertThat(after.latestVersion()).as(what + ": latest after").isEqualTo(r.latestAfter());
            assertThat(versions(id)).as(what + ": versions stored").isEqualTo(r.latestAfter());
            assertThat(res.ingestion().version()).as(what + ": the answer's ingestion").isEqualTo(r.liveAfter());
            if (r.audit() == null) {
                assertThat(audits(id)).as(what + ": nothing written").isEqualTo(auditsBefore);
            } else {
                assertThat(audits(id)).as(what + ": one audit row").isEqualTo(auditsBefore + 1);
                assertThat(audits(id, r.audit())).as(what + ": audited as what was written").isGreaterThanOrEqualTo(1);
                assertThat(events(id, r.event())).as(what + ": its event").isGreaterThanOrEqualTo(1);
            }
            if (r.liveAfter() > 0) {
                assertThat(after.definition().sameAs(e.def(r.liveAfter() == before.version() ? queueOf(before) : r.queue())))
                        .as(what + ": the row shows the live definition").isTrue();
            }
        }
    }

    private static String queueOf(Ingestion i) {
        return ((io.flowcatalyst.platform.ingestion.Source.Sqs) i.definition().source()).queue();
    }

    /// The version-saved event says whether the version went live.
    @Test
    void theVersionSavedEventSaysWhetherItWentLive() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        e.saveVersion(DRAFTER, id, e.def("b"), false);
        e.saveVersion(PROMOTER, id, e.def("c"), true);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = ? AND (data->>'live')::boolean = false AND (data->>'version')::int = 2",
                IngestionEvents.subjectFor(id), IngestionEvents.VERSION_SAVED)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND type = ? AND (data->>'live')::boolean = true AND (data->>'version')::int = 3",
                IngestionEvents.subjectFor(id), IngestionEvents.VERSION_SAVED)).isEqualTo(1);
    }

    /// The refusals of a save: the live version moved on (409, nothing
    /// written), promote for a version saved live, a shape problem, a
    /// definition the caller may not author, an id that names nothing.
    @Test
    void savesRefusals() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        e.update(PROMOTER, id, 1, e.def("b"));
        long before = audits(id);
        assertThatThrownBy(() -> e.update(PROMOTER, id, 1, e.def("c"))).isInstanceOfSatisfying(UseCaseException.class, ex -> {
            assertThat(ex.code()).isEqualTo("INGESTION_VERSION_CONFLICT");
            assertThat(ex.error().message()).isEqualTo("expected live version 1 but it is 2; read the ingestion again and retry");
        });
        assertThat(audits(id)).isEqualTo(before);
        assertThat(refusal(DRAFTER, () -> e.saveVersion(DRAFTER, id, e.def("c"), true))).isEqualTo("INGESTION_PROMOTE_REQUIRED");
        Definition broken = new Definition("", false, e.def("c").source(), e.def("c").split(), e.def("c").target());
        assertThat(refusal(PROMOTER, () -> e.update(PROMOTER, id, 2, broken))).isEqualTo("INGESTION_INVALID");
        AuthContext noIdentity = anchor(List.of(P + "update", P + "promote"));
        assertThat(refusal(noIdentity, () -> e.update(noIdentity, id, 2, e.def("d"))))
                .isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");
        assertThat(refusal(PROMOTER, () -> e.update(PROMOTER, "ing_nosuchid00000", 0, e.def("d")))).isEqualTo("INGESTION_NOT_FOUND");
        assertThat(audits(id)).isEqualTo(before);
    }

    /// A write that loses to a concurrent one is 409 `INGESTION_VERSION_CONFLICT`
    /// through the envelope, not a 500, and writes nothing: the repository's guard
    /// refuses it and the unit of work passes its refusal on (Go `storeFailure`).
    @Test
    void aWriteThatLosesToAConcurrentOneIsAConflict() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        Ingestion stale = find(id);
        e.update(PROMOTER, id, 1, e.def("b"));
        long before = audits(id);
        Ingestion paused = stale.pause(Instant.now());
        assertThatThrownBy(() -> as(PROMOTER, () -> UOW.commit(paused, IngestionTestKit.REPO,
                IngestionEvents.IngestionPaused.of(Auth.executionContext(), paused), new PauseCommand(id))))
                .isInstanceOfSatisfying(UseCaseException.class, ex -> {
                    assertThat(ex.error()).isInstanceOf(UseCaseError.Conflict.class);
                    assertThat(ex.code()).isEqualTo("INGESTION_VERSION_CONFLICT");
                });
        assertThat(audits(id)).isEqualTo(before);
        assertThat(find(id).active()).isTrue();
    }

    // ── make live, pause, resume, delete ───────────────────────────────────

    /// The live pointer moves forwards and back to any saved version; one not
    /// saved is 404 `INGESTION_VERSION_NOT_FOUND`; the version is judged
    /// against the version live now.
    @Test
    void makeVersionLive() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        e.saveVersion(DRAFTER, id, e.def("b"), false);
        as(PROMOTER, () -> MakeVersionLive.of(S).run(UOW, new MakeVersionLiveCommand(id, 2), Auth.executionContext()));
        assertThat(find(id).version()).isEqualTo(2);
        assertThat(queueOf(find(id))).isEqualTo("b");
        as(PROMOTER, () -> MakeVersionLive.of(S).run(UOW, new MakeVersionLiveCommand(id, 1), Auth.executionContext()));
        assertThat(find(id).version()).as("the pointer moves back").isEqualTo(1);
        assertThat(queueOf(find(id))).isEqualTo("a");
        assertThat(events(id, IngestionEvents.VERSION_LIVE)).isEqualTo(2);
        assertThat(audits(id, "MakeVersionLiveCommand")).isEqualTo(2);
        assertThatThrownBy(() -> as(PROMOTER, () -> MakeVersionLive.of(S).run(UOW, new MakeVersionLiveCommand(id, 9), Auth.executionContext())))
                .isInstanceOfSatisfying(UseCaseException.class, ex -> {
                    assertThat(ex.error()).isInstanceOf(UseCaseError.NotFound.class);
                    assertThat(ex.code()).isEqualTo("INGESTION_VERSION_NOT_FOUND");
                    assertThat(ex.error().message()).isEqualTo("Ingestion " + find(id).code() + " has no version 9");
                });
        assertThat(refusal(anchor(List.of(P + "promote")), () -> MakeVersionLive.of(S).run(UOW, new MakeVersionLiveCommand(id, 2),
                Auth.executionContext()))).as("steering the identity to another queue").isEqualTo("INGESTION_RUNTIME_IDENTITY_PERMISSION_REQUIRED");
    }

    /// Pause and resume flip `active` and nothing else, each with its event
    /// and an audit row named `PauseCommand` (Go's `ResumeCommand` is an
    /// alias). A source that names a config entry is not resumed while the
    /// entry is not set (409 `INGESTION_CONFIG_NOT_SET`).
    @Test
    void pauseAndResume() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        as(PROMOTER, () -> PauseIngestion.of(S).run(UOW, new PauseCommand(id), Auth.executionContext()));
        assertThat(find(id)).extracting(Ingestion::active, Ingestion::version).containsExactly(false, 1);
        as(PROMOTER, () -> PauseIngestion.of(S).run(UOW, new PauseCommand(id), Auth.executionContext()));
        assertThat(find(id).active()).as("pausing a paused one keeps it paused").isFalse();
        as(PROMOTER, () -> ResumeIngestion.of(S).run(UOW, new PauseCommand(id), Auth.executionContext()));
        assertThat(find(id).active()).isTrue();
        assertThat(events(id, IngestionEvents.PAUSED)).isEqualTo(2);
        assertThat(events(id, IngestionEvents.RESUMED)).isEqualTo(1);
        assertThat(audits(id, "PauseCommand")).isEqualTo(3);

        String code = "ref-" + unique();
        Definition reference = switch (Definition.parse("{\"name\":\"Feed\",\"source\":{\"kind\":\"sftp\",\"config\":true},"
                + "\"split\":{\"kind\":\"none\"},\"target\":{\"code\":\"" + e.app().code() + ":orders:order:received\",\"pool\":\""
                + e.pool() + "\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}}")) {
            case Result.Ok<Definition, Definition.ParseError>(Definition d) -> d;
            case Result.Err<Definition, Definition.ParseError>(Definition.ParseError why) -> throw new AssertionError(why.message());
        };
        String ref = e.create(code, reference, true);
        as(PROMOTER, () -> PauseIngestion.of(S).run(UOW, new PauseCommand(ref), Auth.executionContext()));
        assertThatThrownBy(() -> as(PROMOTER, () -> ResumeIngestion.of(S).run(UOW, new PauseCommand(ref), Auth.executionContext())))
                .isInstanceOfSatisfying(UseCaseException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("INGESTION_CONFIG_NOT_SET");
                    assertThat(ex.error().message()).isEqualTo("the config entry " + code + " is not set for client " + e.client().id()
                            + "; set it before resuming");
                });
        assertThat(find(ref).active()).isFalse();
    }

    /// A delete takes the ingestion and its versions with one event.
    @Test
    void delete() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        e.saveVersion(DRAFTER, id, e.def("b"), false);
        as(PROMOTER, () -> DeleteIngestion.of(S).run(UOW, new DeleteCommand(id), Auth.executionContext()));
        assertThat(IngestionTestKit.REPO.findById(id)).isEmpty();
        assertThat(versions(id)).isZero();
        assertThat(events(id, IngestionEvents.DELETED)).isEqualTo(1);
        assertThat(audits(id, "DeleteCommand")).isEqualTo(1);
        assertThat(refusal(PROMOTER, () -> DeleteIngestion.of(S).run(UOW, new DeleteCommand(id), Auth.executionContext())))
                .isEqualTo("INGESTION_NOT_FOUND");
    }

    /// A set owns its ingestions: their definitions are read-only (409
    /// `INGESTION_SET_OWNED`) for update, a saved version, make live and
    /// delete; pausing, resuming and dismissing a failure are not editing.
    @Test
    void aSetOwnedIngestionIsReadOnly() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        String setId = "ins_" + unique();
        sql("INSERT INTO ing_sets (id, name, created_at, updated_at) VALUES (?, ?, now(), now())", setId, "set-" + unique());
        sql("UPDATE ing_ingestions SET managed_by = ? WHERE id = ?", setId, id);
        assertThat(refusal(PROMOTER, () -> e.update(PROMOTER, id, 1, e.def("b")))).isEqualTo("INGESTION_SET_OWNED");
        assertThat(refusal(PROMOTER, () -> e.saveVersion(PROMOTER, id, e.def("b"), false))).isEqualTo("INGESTION_SET_OWNED");
        assertThat(refusal(PROMOTER, () -> MakeVersionLive.of(S).run(UOW, new MakeVersionLiveCommand(id, 1), Auth.executionContext())))
                .isEqualTo("INGESTION_SET_OWNED");
        assertThat(refusal(PROMOTER, () -> DeleteIngestion.of(S).run(UOW, new DeleteCommand(id), Auth.executionContext())))
                .isEqualTo("INGESTION_SET_OWNED");
        as(PROMOTER, () -> PauseIngestion.of(S).run(UOW, new PauseCommand(id), Auth.executionContext()));
        as(PROMOTER, () -> ResumeIngestion.of(S).run(UOW, new PauseCommand(id), Auth.executionContext()));
        String f = IngestionTestKit.failure(id, "rejected", "refused", Instant.now());
        var res = as(PROMOTER, () -> DismissFailure.of(S).run(UOW, new DismissFailureCommand(id, f), Auth.executionContext()));
        assertThat(res).isInstanceOf(DismissFailure.Dismissal.Dismissed.class);
    }

    // ── dismiss ────────────────────────────────────────────────────────────

    /// A dismissal is once: the first writes the time and the principal with an
    /// event and an audit row; the next answers it as it is and writes nothing;
    /// one dismissed meanwhile by someone else is a conflict.
    @Test
    void dismissIsOnce() {
        Env e = env();
        String id = e.create("t-" + unique(), e.def("a"), true);
        String f = IngestionTestKit.failure(id, "rejected", "target pool suspended", Instant.now());
        var first = as(PROMOTER, () -> DismissFailure.of(S).run(UOW, new DismissFailureCommand(id, f), Auth.executionContext()));
        assertThat(first).isInstanceOf(DismissFailure.Dismissal.Dismissed.class);
        assertThat(first.failure().dismissedBy()).isEqualTo("prn_ops000000001");
        assertThat(first.failure().dismissedAt()).isNotNull();
        assertThat(events(id, IngestionEvents.FAILURE_DISMISSED)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE subject = ? AND data->>'failureId' = ? AND data->>'category' = 'rejected'",
                IngestionEvents.subjectFor(id), f)).isEqualTo(1);
        assertThat(audits(id, "DismissFailureCommand")).isEqualTo(1);
        var second = as(PROMOTER, () -> DismissFailure.of(S).run(UOW, new DismissFailureCommand(id, f), Auth.executionContext()));
        assertThat(second).isInstanceOf(DismissFailure.Dismissal.AlreadyDismissed.class);
        assertThat(events(id, IngestionEvents.FAILURE_DISMISSED)).isEqualTo(1);
        assertThat(audits(id, "DismissFailureCommand")).isEqualTo(1);

        String g = IngestionTestKit.failure(id, "payload", "one record", Instant.now());
        var read = IngestionTestKit.FAILURES.find(id, g).orElseThrow();
        sql("UPDATE ing_failures SET dismissed_at = now(), dismissed_by = 'prn_someoneelse1' WHERE id = ?", g);
        assertThatThrownBy(() -> IngestionTestKit.tx(t -> IngestionTestKit.FAILURES.persist(read.dismiss("prn_ops000000001", Instant.now()), t)))
                .isInstanceOfSatisfying(UseCaseException.class, ex -> assertThat(ex.code()).isEqualTo("INGESTION_FAILURE_DISMISSED"));

        assertThat(refusal(PROMOTER, () -> DismissFailure.of(S).run(UOW, new DismissFailureCommand(id, "ifl_nosuchfail001"),
                Auth.executionContext()))).isEqualTo("INGESTION_FAILURE_NOT_FOUND");
        String other = e.create("o-" + unique(), e.def("a"), true);
        assertThat(refusal(PROMOTER, () -> DismissFailure.of(S).run(UOW, new DismissFailureCommand(other, f), Auth.executionContext())))
                .as("a failure is dismissed through its own ingestion").isEqualTo("INGESTION_FAILURE_NOT_FOUND");
        assertThat(refusal(PROMOTER, () -> DismissFailure.of(S).run(UOW, new DismissFailureCommand(id, " "), Auth.executionContext())))
                .isEqualTo("FAILURE_ID_REQUIRED");
    }
}
