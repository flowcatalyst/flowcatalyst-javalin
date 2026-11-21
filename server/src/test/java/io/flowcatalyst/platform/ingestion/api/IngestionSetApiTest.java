package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.audit.AuditLogRepository;
import io.flowcatalyst.platform.client.Client;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionSet;
import io.flowcatalyst.platform.ingestion.IngestionSetRepository;
import io.flowcatalyst.platform.ingestion.IngestionTestKit;
import io.flowcatalyst.platform.ingestion.SetArchiveStore;
import io.flowcatalyst.platform.ingestion.Source;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.openapi.Lockfile;
import io.flowcatalyst.platform.shared.openapi.SchemaValidation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import static io.flowcatalyst.platform.ingestion.IngestionTestKit.count;
import static io.flowcatalyst.platform.ingestion.IngestionTestKit.unique;
import static org.assertj.core.api.Assertions.assertThat;

/// The set routes end to end (`docs/spec/ingestion.md` §10.7): Go
/// `api/sets_pg_test.go` test for test, behind the lockfile's request
/// validation as the server mounts it, with the ingestion routes beside them
/// and every answer checked field for field against the lockfile's schema.
class IngestionSetApiTest {

    private static final String P = "platform:ingestion:ingestion:";
    private static final String VIEW = P + "view";
    private static final String SET_APPLY = "platform:ingestion:set:apply";
    /// Everything on ingestions (Go `ingestionPerms`), route and test aside.
    private static final List<String> INGESTION = List.of(VIEW, P + "create", P + "update", P + "delete", P + "promote",
            P + "runtime-identity", P + "bind-secrets");
    private static final List<String> SET_ADMIN = plus(INGESTION, SET_APPLY);
    private static final String PRINCIPAL = "prn_settester0001";

    private static final Lockfile LOCK = Lockfile.load(Json.MAPPER);
    private static final IngestionSetRepository SETS = new IngestionSetRepository(IngestionTestKit.DS);
    private static final MemoryArchive ARCHIVE = new MemoryArchive();
    private static TestHttp http;

    /// The set archive in memory; `failPuts` makes it keep nothing.
    static final class MemoryArchive implements SetArchiveStore {
        final Map<String, byte[]> kept = new ConcurrentHashMap<>();
        volatile boolean failPuts;

        @Override
        public void put(String digest, byte[] data) {
            if (failPuts) throw new Unavailable("store is down", null);
            kept.put(digest, data.clone());
        }

        @Override
        public Optional<byte[]> open(String digest) {
            // As the artifact stores do: a digest is 64 lowercase hex characters.
            if (!digest.matches("[0-9a-f]{64}")) throw new Unavailable("not a digest: " + digest, null);
            return Optional.ofNullable(kept.get(digest));
        }

        @Override
        public boolean exists(String digest) {
            return kept.containsKey(digest);
        }

        @Override
        public void delete(String digest) {
            kept.remove(digest);
        }
    }

    @BeforeAll
    static void start() {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var services = IngestionTestKit.services();
        var ingestions = new IngestionApi.State(services, IngestionTestKit.RUNTIME_KINDS, IngestionTestKit.APPS, IngestionTestKit.CLIENTS,
                new AuditLogRepository(IngestionTestKit.DS), IngestionTestKit.UOW);
        var sets = new IngestionSetApi.State(services, SETS, ARCHIVE, IngestionTestKit.UOW);
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before(SchemaValidation.build(LOCK));
            IngestionApi.register(routes, ingestions);
            IngestionSetApi.register(routes, sets);
        });
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    // ── principals ─────────────────────────────────────────────────────────

    private record Who(String scope, List<String> clients, List<String> apps, List<String> perms) {
        String[] headers() {
            List<String> h = new ArrayList<>(List.of(Authenticator.TEST_PRINCIPAL, PRINCIPAL, Authenticator.TEST_SCOPE, scope,
                    Authenticator.TEST_PERMISSIONS, String.join(",", perms)));
            if (!clients.isEmpty()) h.addAll(List.of(Authenticator.TEST_CLIENTS, String.join(",", clients)));
            if (apps == null) {
                h.addAll(List.of(Authenticator.TEST_ALL_APPLICATIONS, "true"));
            } else {
                h.addAll(List.of(Authenticator.TEST_ALL_APPLICATIONS, "false", Authenticator.TEST_PRINCIPAL_TYPE, "SERVICE"));
                if (!apps.isEmpty()) h.addAll(List.of(Authenticator.TEST_APPLICATIONS, String.join(",", apps)));
            }
            return h.toArray(String[]::new);
        }
    }

    private static Who anchor(List<String> perms) {
        return new Who("ANCHOR", List.of(), null, perms);
    }

    private static Who anchor(String... perms) {
        return anchor(List.of(perms));
    }

    private static Who clientTier(List<String> clients, List<String> perms) {
        return new Who("CLIENT", clients, null, perms);
    }

    private static List<String> plus(List<String> perms, String... more) {
        var out = new ArrayList<>(perms);
        out.addAll(List.of(more));
        return List.copyOf(out);
    }

    // ── the environment ────────────────────────────────────────────────────

    private record Env(Application appA, Application appB, Client clientA, Client clientB, String pool) {

        /// A create body (and a set item) for an SQS ingestion of the application and client.
        ObjectNode body(Application app, String clientRef, String code) {
            ObjectNode b = Json.MAPPER.createObjectNode();
            b.put("application", app.code()).put("client", clientRef).put("code", code).put("name", "Orders " + code);
            b.set("source", obj("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"q-" + code + "\"}"));
            b.set("split", obj("{\"kind\":\"none\"}"));
            b.set("target", obj("{\"code\":\"" + app.code() + ":orders:order:received\",\"targetUrl\":\"https://hooks.example.com/orders\","
                    + "\"pool\":\"" + pool + "\",\"mode\":\"IMMEDIATE\",\"batchSize\":100}"));
            return b;
        }

        /// A set item of application A and client A reading `queue`.
        ObjectNode item(String code, String queue) {
            ObjectNode b = body(appA, clientA.identifier(), code);
            b.set("source", obj("{\"kind\":\"sqs\",\"region\":\"eu-west-1\",\"queue\":\"" + queue + "\"}"));
            return b;
        }

        ObjectNode definitionOf(String code, String queue) {
            ObjectNode b = item(code, queue);
            b.remove(List.of("application", "client", "code"));
            return b;
        }

        Ingestion byCode(Application app, Client c, String code) {
            return IngestionTestKit.REPO.findByCode(app.id(), c.id(), code).orElse(null);
        }

        Ingestion byCode(String code) {
            return byCode(appA, clientA, code);
        }
    }

    private static Env env() {
        String pool = "pool-" + unique();
        IngestionTestKit.pool(pool, null);
        return new Env(IngestionTestKit.integration("seta"), IngestionTestKit.integration("setb"),
                IngestionTestKit.client("Acme"), IngestionTestKit.client("Beta"), pool);
    }

    private static String setName() {
        return "set-" + unique();
    }

    private static ObjectNode obj(String json) {
        return (ObjectNode) Json.MAPPER.readTree(json);
    }

    private static HttpResponse<String> get(String path, Who who) {
        return http.get(path, who.headers());
    }

    private static HttpResponse<String> post(String path, JsonNode body, Who who) {
        return http.post(path, body == null ? null : Json.write(body), who.headers());
    }

    private static HttpResponse<String> send(String method, String path, JsonNode body, Who who) {
        return http.send(method, path, body == null ? null : Json.write(body), who.headers());
    }

    private static HttpResponse<String> putSet(String name, Who who, String query, ObjectNode... items) {
        ObjectNode body = Json.MAPPER.createObjectNode();
        ArrayNode list = body.putArray("items");
        for (ObjectNode i : items) list.add(i);
        return http.put("/api/ingestion-sets/" + name + (query.isEmpty() ? "" : "?" + query), Json.write(body), who.headers());
    }

    private static HttpResponse<String> putSet(String name, ObjectNode... items) {
        return putSet(name, anchor(SET_ADMIN), "", items);
    }

    private static JsonNode json(HttpResponse<String> r) {
        return Json.MAPPER.readTree(r.body());
    }

    private static String error(HttpResponse<String> r) {
        JsonNode e = json(r).get("error");
        return e == null ? null : e.asString();
    }

    /// The action of each change, by code.
    private static Map<String, String> actions(HttpResponse<String> r) {
        Map<String, String> out = new LinkedHashMap<>();
        json(r).path("changes").forEach(c -> out.put(c.get("code").asString(), c.get("action").asString()));
        return out;
    }

    private static long auditRows(String id) {
        return count("SELECT count(*) FROM aud_logs WHERE entity_type = 'Ingestion' AND entity_id = ?", id);
    }

    private static long sets(String name) {
        return count("SELECT count(*) FROM ing_sets WHERE name = ?", name);
    }

    private static void conforms(JsonNode body, String name) {
        conformsTo(body, LOCK.json().path("components").path("schemas").path(name), name);
    }

    private static void conformsTo(JsonNode value, JsonNode schema, String where) {
        if (schema.has("$ref")) schema = LOCK.resolveRef(schema);
        if (value.isNull()) return;
        if (value.isArray() && schema.has("items")) {
            for (JsonNode item : value) conformsTo(item, schema.get("items"), where + "[]");
            return;
        }
        if (!value.isObject() || !schema.has("properties")) return;
        JsonNode props = schema.get("properties");
        Set<String> allowed = new TreeSet<>();
        props.propertyNames().forEach(allowed::add);
        for (Iterator<String> it = value.propertyNames().iterator(); it.hasNext(); ) {
            String k = it.next();
            if (!allowed.contains(k)) {
                if (schema.path("additionalProperties").asBoolean(false)) continue;
                throw new AssertionError(where + ": field " + k + " is not in the lockfile's schema " + allowed);
            }
            conformsTo(value.get(k), props.get(k), where + "." + k);
        }
        for (JsonNode req : schema.path("required")) {
            assertThat(value.has(req.asString())).as(where + " requires " + req.asString()).isTrue();
        }
    }

    // ── Go TestSetApplyCreateChangeUnchangedRemove ─────────────────────────

    /// An apply creates what is new, leaves what is the same, saves a changed
    /// definition as the next live version, and deletes what it no longer lists.
    @Test
    void applyCreatesChangesLeavesAndRemoves() {
        Env e = env();
        String name = setName();
        String a = "a-" + unique(), b = "b-" + unique(), c = "c-" + unique();

        var r = putSet(name, e.item(a, "q-a"), e.item(b, "q-b"), e.item(c, "q-c"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r)).containsExactly(Map.entry(a, "CREATE"), Map.entry(b, "CREATE"), Map.entry(c, "CREATE"));
        conforms(json(r), "IngestionSetPlanResponse");
        String first = json(r).get("applyId").asString();
        assertThat(first).startsWith("isa_");
        assertThat(json(r).get("dryRun").asBoolean()).isFalse();

        Ingestion ing = e.byCode(a);
        assertThat(ing.managedBy()).isNotNull().startsWith("ins_");
        assertThat(ing.version()).isEqualTo(1);
        assertThat(ing.active()).as("a source with its settings inline is created running").isTrue();
        var versions = get("/api/ingestions/" + ing.id() + "/versions", anchor(SET_ADMIN));
        assertThat(json(versions).get("versions")).hasSize(1);
        assertThat(json(versions).get("versions").get(0).get("appliedFrom").asString()).as("a version records the apply that produced it")
                .isEqualTo(first);
        assertThat(auditRows(ing.id())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM aud_logs WHERE entity_id = ? AND operation = 'setAuditCommand'", ing.id()))
                .as("the audit row names Go's command").isEqualTo(1);

        // The same items: nothing is written, nothing is recorded.
        r = putSet(name, e.item(a, "q-a"), e.item(b, "q-b"), e.item(c, "q-c"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r).values()).containsOnly("UNCHANGED");
        assertThat(json(r).has("applyId")).isFalse();
        assertThat(auditRows(ing.id())).isEqualTo(1);

        // a changes, b stays, c is no longer listed.
        r = putSet(name, e.item(a, "q-a2"), e.item(b, "q-b"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r)).containsExactly(Map.entry(a, "CHANGE"), Map.entry(b, "UNCHANGED"), Map.entry(c, "REMOVE"));
        JsonNode change = json(r).get("changes").get(0);
        assertThat(change.get("changed").toString()).isEqualTo("[\"source\"]");
        assertThat(json(r).get("changes").get(1).get("changed").toString()).as("changed is always there").isEqualTo("[]");
        String second = json(r).get("applyId").asString();
        assertThat(second).isNotEqualTo(first);

        ing = e.byCode(a);
        assertThat(ing.version()).isEqualTo(2);
        assertThat(ing.latestVersion()).isEqualTo(2);
        assertThat(ing.managedBy()).isNotNull();
        assertThat(e.byCode(c)).as("an ingestion the set no longer lists is deleted").isNull();
        assertThat(e.byCode(b).version()).as("an unchanged ingestion keeps its version").isEqualTo(1);

        var applies = get("/api/ingestion-sets/" + name + "/applies", anchor(VIEW));
        assertThat(applies.statusCode()).as(applies.body()).isEqualTo(200);
        conforms(json(applies), "IngestionSetApplyListResponse");
        JsonNode list = json(applies).get("applies");
        assertThat(list).hasSize(2);
        assertThat(list.get(0).get("id").asString()).as("newest first").isEqualTo(second);
        assertThat(list.get(0).get("items").asInt()).isEqualTo(2);
        assertThat(list.get(0).get("set").asString()).isEqualTo(name);
        assertThat(list.get(0).get("appliedBy").asString()).isEqualTo(PRINCIPAL);
        assertThat(list.get(0).get("changes")).hasSize(3);

        var all = get("/api/ingestion-sets", anchor(VIEW));
        assertThat(all.statusCode()).as(all.body()).isEqualTo(200);
        conforms(json(all), "IngestionSetListResponse");
        int owned = -1;
        List<String> names = new ArrayList<>();
        for (JsonNode s : json(all).get("sets")) {
            names.add(s.get("name").asString());
            if (s.get("name").asString().equals(name)) owned = s.get("ingestions").asInt();
        }
        assertThat(owned).isEqualTo(2);
        assertThat(names).as("by name").isSorted();

        // Made in the other order than their names sort: listed by name, not by when.
        String u = unique();
        assertThat(putSet("zz-" + u, e.item("zz-" + u, "q")).statusCode()).isEqualTo(200);
        assertThat(putSet("aa-" + u, e.item("aa-" + u, "q")).statusCode()).isEqualTo(200);
        List<String> listed = new ArrayList<>();
        json(get("/api/ingestion-sets", anchor(VIEW))).get("sets").forEach(x -> listed.add(x.get("name").asString()));
        assertThat(listed.indexOf("aa-" + u)).isLessThan(listed.indexOf("zz-" + u));
    }

    // ── Go TestSetDryRunWritesNothing ──────────────────────────────────────

    @Test
    void aDryRunWritesNothing() {
        Env e = env();
        String name = setName();
        String code = "dry-" + unique();
        long events = count("SELECT count(*) FROM msg_events WHERE type LIKE 'platform:ingestion:%'");
        int archived = ARCHIVE.kept.size();

        var r = putSet(name, anchor(SET_ADMIN), "dryRun=true", e.item(code, "q-dry"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("dryRun").asBoolean()).isTrue();
        assertThat(actions(r)).containsExactly(Map.entry(code, "CREATE"));
        assertThat(json(r).get("changes").get(0).has("ingestionId")).as("nothing to name yet").isFalse();
        assertThat(json(r).has("applyId")).isFalse();
        assertThat(e.byCode(code)).isNull();
        assertThat(sets(name)).isZero();
        assertThat(count("SELECT count(*) FROM msg_events WHERE type LIKE 'platform:ingestion:%'")).isEqualTo(events);
        assertThat(ARCHIVE.kept.size()).as("no archive").isEqualTo(archived);
        assertThat(get("/api/ingestion-sets/" + name + "/applies", anchor(VIEW)).statusCode()).isEqualTo(404);

        // Over a real set: it says what it would change and changes none of it.
        assertThat(putSet(name, e.item(code, "q-dry")).statusCode()).isEqualTo(200);
        String other = "dry2-" + unique();
        r = putSet(name, anchor(SET_ADMIN), "dryRun=true", e.item(other, "q-other"));
        assertThat(actions(r)).containsExactly(Map.entry(other, "CREATE"), Map.entry(code, "REMOVE"));
        assertThat(e.byCode(code)).as("the removal was not done").isNotNull();
        assertThat(e.byCode(other)).isNull();
        assertThat(json(get("/api/ingestion-sets/" + name + "/applies", anchor(VIEW))).get("applies")).hasSize(1);

        // A dry run fails on a bad reference, as the apply would.
        ObjectNode bad = e.item("bad-" + unique(), "q-bad");
        ((ObjectNode) bad.get("target")).put("pool", "no-such-pool");
        assertThat(putSet(name, anchor(SET_ADMIN), "dryRun=true", bad).statusCode()).isEqualTo(400);
    }

    // ── Go TestSetOwnedByAnotherSet ────────────────────────────────────────

    @Test
    void oneIngestionOwnedByAnotherSetStopsTheWholeApply() {
        Env e = env();
        String one = setName(), two = setName();
        String shared = "shared-" + unique(), fresh = "fresh-" + unique();

        assertThat(putSet(one, e.item(shared, "q-1")).statusCode()).isEqualTo(200);
        var r = putSet(two, e.item(fresh, "q-f"), e.item(shared, "q-1"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(error(r)).isEqualTo("INGESTION_SET_OWNED");
        assertThat(json(r).get("message").asString()).as("the message names the owning set and the item")
                .isEqualTo("items[1]: ingestion " + shared + " is owned by set " + one + "; release that set first");
        assertThat(e.byCode(fresh)).as("nothing of the refused apply was written").isNull();
        assertThat(sets(two)).isZero();

        // After the first set lets go, the second may take it in.
        assertThat(post("/api/ingestion-sets/" + one + "/release", null, anchor(SET_ADMIN)).statusCode()).isEqualTo(200);
        r = putSet(two, e.item(fresh, "q-f"), e.item(shared, "q-1"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r)).containsExactly(Map.entry(fresh, "CREATE"), Map.entry(shared, "ADOPT"));
    }

    // ── Go TestSetAdoptsHandMadeIngestions ─────────────────────────────────

    /// An ingestion made by hand is taken into the set: its definition kept
    /// when it already says the same (a `managed` event, no version), changed
    /// when it does not (an `updated` event, the next version).
    @Test
    void handMadeIngestionsAreTakenIn() {
        Env e = env();
        String same = "same-" + unique(), differs = "differs-" + unique();
        for (String code : List.of(same, differs)) {
            var r = post("/api/ingestions", e.item(code, "q-" + code), anchor(SET_ADMIN));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        }
        String name = setName();
        var r = putSet(name, e.item(same, "q-" + same), e.item(differs, "q-new"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r)).containsExactly(Map.entry(same, "ADOPT"), Map.entry(differs, "ADOPT"));
        assertThat(json(r).get("changes").get(0).get("changed")).isEmpty();
        assertThat(json(r).get("changes").get(1).get("changed").toString()).isEqualTo("[\"source\"]");

        Ingestion a = e.byCode(same);
        assertThat(a.managedBy()).isNotNull();
        assertThat(a.version()).as("an adopted ingestion that is the same keeps its version, so runtimes keep the route").isEqualTo(1);
        Ingestion b = e.byCode(differs);
        assertThat(b.managedBy()).isNotNull();
        assertThat(b.version()).isEqualTo(2);

        JsonNode managed = lastEvent(a.id());
        assertThat(managed.get("type").asString()).isEqualTo("platform:ingestion:ingestion:managed");
        assertThat(managed.get("data").get("managedBy").asString()).isEqualTo(a.managedBy());
        assertThat(lastEvent(b.id()).get("type").asString()).isEqualTo("platform:ingestion:ingestion:updated");
        JsonNode applied = lastSetEvent(a.managedBy());
        assertThat(applied.get("type").asString()).isEqualTo("platform:ingestion:set:applied");
        assertThat(applied.get("data")).as("jsonb keeps no key order: compared as values").isEqualTo(obj("{\"setId\":\"" + a.managedBy()
                + "\",\"name\":\"" + name + "\",\"applyId\":\"" + json(r).get("applyId").asString()
                + "\",\"created\":0,\"changed\":0,\"adopted\":2,\"removed\":0}"));
    }

    /// A draft made by hand (nothing live) is not what the file says even when
    /// it reads the same: adopted with `changed: [live]`, made live, `updated`.
    @Test
    void aDraftIsAdoptedAndMadeLive() {
        Env e = env();
        String code = "draft-" + unique();
        ObjectNode draft = e.item(code, "q-d");
        draft.put("live", false);
        assertThat(post("/api/ingestions", draft, anchor(SET_ADMIN)).statusCode()).isEqualTo(201);
        assertThat(e.byCode(code).version()).isZero();
        var r = putSet(setName(), e.item(code, "q-d"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r)).containsExactly(Map.entry(code, "ADOPT"));
        assertThat(json(r).get("changes").get(0).get("changed").toString()).isEqualTo("[\"live\"]");
        Ingestion after = e.byCode(code);
        assertThat(after.version()).as("made live").isEqualTo(2);
        assertThat(lastEvent(after.id()).get("type").asString()).isEqualTo("platform:ingestion:ingestion:updated");
    }

    private static JsonNode lastEvent(String ingestionId) {
        return event("platform.ingestion." + ingestionId);
    }

    private static JsonNode lastSetEvent(String setId) {
        return event("platform.ingestion-set." + setId);
    }

    private static JsonNode event(String subject) {
        try (var c = IngestionTestKit.DS.getConnection();
             var ps = c.prepareStatement("SELECT type, data::text FROM msg_events WHERE subject = ? ORDER BY id DESC LIMIT 1")) {
            ps.setString(1, subject);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next()).as("an event of " + subject).isTrue();
                ObjectNode o = Json.MAPPER.createObjectNode();
                o.put("type", rs.getString(1));
                o.set("data", Json.MAPPER.readTree(rs.getString(2)));
                return o;
            }
        } catch (java.sql.SQLException ex) {
            throw new RuntimeException(ex);
        }
    }

    // ── Go TestSetReapply ──────────────────────────────────────────────────

    @Test
    void goingBackAppliesWhatAnEarlierApplyWasGivenAsANewApply() {
        Env e = env();
        String name = setName();
        String a = "a-" + unique(), b = "b-" + unique();

        var first = putSet(name, e.item(a, "q-1"), e.item(b, "q-b"));
        assertThat(first.statusCode()).as(first.body()).isEqualTo(200);
        var second = putSet(name, e.item(a, "q-2"));
        assertThat(second.statusCode()).as(second.body()).isEqualTo(200);
        assertThat(e.byCode(b)).isNull();
        assertThat(e.byCode(a).version()).isEqualTo(2);

        String firstId = json(first).get("applyId").asString();
        String path = "/api/ingestion-sets/" + name + "/applies/" + firstId + "/reapply";
        var dry = post(path + "?dryRun=true", null, anchor(SET_ADMIN));
        assertThat(dry.statusCode()).as(dry.body()).isEqualTo(200);
        assertThat(actions(dry)).containsExactly(Map.entry(a, "CHANGE"), Map.entry(b, "CREATE"));
        assertThat(e.byCode(b)).as("a dry run reapplies nothing").isNull();

        var r = post(path, null, anchor(SET_ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r)).containsExactly(Map.entry(a, "CHANGE"), Map.entry(b, "CREATE"));
        String third = json(r).get("applyId").asString();
        Ingestion got = e.byCode(a);
        assertThat(got.version()).as("going back is a new version, not a rewrite of history").isEqualTo(3);
        assertThat(((Source.Sqs) got.definition().source()).queue()).isEqualTo("q-1");
        assertThat(e.byCode(b)).isNotNull();

        JsonNode applies = json(get("/api/ingestion-sets/" + name + "/applies", anchor(VIEW))).get("applies");
        assertThat(applies).hasSize(3);
        assertThat(applies.get(0).get("id").asString()).isEqualTo(third);
        assertThat(applies.get(0).get("goingBackTo").asString()).isEqualTo(firstId);
        assertThat(lastSetEvent(got.managedBy()).get("data").get("goingBackTo").asString()).isEqualTo(firstId);

        var gone = post("/api/ingestion-sets/" + name + "/applies/isa_missing0000/reapply", null, anchor(SET_ADMIN));
        assertThat(gone.statusCode()).as(gone.body()).isEqualTo(404);
        assertThat(error(gone)).isEqualTo("INGESTION_SET_APPLY_NOT_FOUND");
        assertThat(json(gone).get("message").asString()).isEqualTo("the set does not keep apply isa_missing0000");
        var noSet = post("/api/ingestion-sets/" + setName() + "/applies/" + firstId + "/reapply", null, anchor(SET_ADMIN));
        assertThat(error(noSet)).isEqualTo("INGESTION_SET_NOT_FOUND");
    }

    // ── Go TestSetArchive ──────────────────────────────────────────────────

    /// What an apply was given is kept in the archive, content-addressed, and read back.
    @Test
    void whatAnApplyWasGivenIsKeptAndReadBack() throws Exception {
        Env e = env();
        String name = setName();
        String code = "arch-" + unique();
        ObjectNode body = Json.MAPPER.createObjectNode();
        ObjectNode item = e.item(code, "q-arch");
        item.put("active", false);
        body.putArray("items").add(item);
        body.putArray("files").addObject().put("path", "acme/ingest/" + code + ".yaml").put("content", "code: " + code + "\n");
        var r = http.put("/api/ingestion-sets/" + name, Json.write(body), anchor(SET_ADMIN).headers());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        String applyId = json(r).get("applyId").asString();
        assertThat(e.byCode(code).active()).as("a file that says active: false is created paused").isFalse();

        var got = get("/api/ingestion-sets/" + name + "/applies/" + applyId, anchor(VIEW));
        assertThat(got.statusCode()).as(got.body()).isEqualTo(200);
        conforms(json(got), "IngestionSetArchiveResponse");
        assertThat(json(got).get("set").asString()).isEqualTo(name);
        assertThat(json(got).get("applyId").asString()).isEqualTo(applyId);
        assertThat(json(got).get("appliedBy").asString()).isEqualTo(PRINCIPAL);
        JsonNode items = json(got).get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("code").asString()).isEqualTo(code);
        assertThat(items.get(0).get("client").asString()).as("the client is kept as it was given").isEqualTo(e.clientA().identifier());
        assertThat(items.get(0).get("active").asBoolean()).isFalse();
        assertThat(json(got).get("files").get(0).get("content").asString()).isEqualTo("code: " + code + "\n");

        IngestionSet set = SETS.findByName(name).orElseThrow();
        IngestionSet.Apply apply = SETS.findApply(set.id(), applyId).orElseThrow();
        byte[] kept = ARCHIVE.kept.get(apply.archiveDigest());
        assertThat(kept).isNotNull();
        assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(kept)))
                .as("stored under the sha256 of what it holds").isEqualTo(apply.archiveDigest());
        assertThat(new String(kept, StandardCharsets.UTF_8)).startsWith("{\"set\":\"" + name + "\",\"applyId\":\"" + applyId + "\",\"appliedAt\":\"");

        // Lost from the store, the apply cannot be read or gone back to.
        ARCHIVE.delete(apply.archiveDigest());
        assertThat(get("/api/ingestion-sets/" + name + "/applies/" + applyId, anchor(VIEW)).statusCode()).isEqualTo(404);
        assertThat(post("/api/ingestion-sets/" + name + "/applies/" + applyId + "/reapply", null, anchor(SET_ADMIN)).statusCode())
                .isEqualTo(404);
    }

    /// An apply recorded without an archive (Go's column is nullable) cannot be read or gone back to.
    @Test
    void anApplyWithoutAnArchiveIsNotKept() {
        Env e = env();
        String name = setName();
        assertThat(putSet(name, e.item("noarch-" + unique(), "q")).statusCode()).isEqualTo(200);
        String setId = SETS.findByName(name).orElseThrow().id();
        String applyId = "isa_" + unique();
        IngestionTestKit.sql("INSERT INTO ing_set_applies (id, set_id, archive_uri, summary, applied_at) VALUES (?, ?, NULL, '{}'::jsonb, now())",
                applyId, setId);
        var r = get("/api/ingestion-sets/" + name + "/applies/" + applyId, anchor(VIEW));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(404);
        assertThat(error(r)).isEqualTo("INGESTION_SET_APPLY_NOT_FOUND");
        assertThat(json(get("/api/ingestion-sets/" + name + "/applies", anchor(VIEW))).get("applies"))
                .as("a summary of {} reads as an empty one").anySatisfy(a -> assertThat(a.get("changes")).isEmpty());
    }

    // ── Go TestSetArchiveUnavailableAppliesNothing ─────────────────────────

    /// An apply that cannot keep its archive is not applied: every create,
    /// change and removal it had already written is rolled back.
    @Test
    void anApplyThatCannotKeepItsArchiveAppliesNothing() {
        Env e = env();
        String name = setName();
        String kept = "kept-" + unique(), dropped = "dropped-" + unique(), fresh = "fresh-" + unique();
        assertThat(putSet(name, e.item(kept, "q-k"), e.item(dropped, "q-d")).statusCode()).isEqualTo(200);
        long events = count("SELECT count(*) FROM msg_events WHERE type LIKE 'platform:ingestion:%'");
        ARCHIVE.failPuts = true;
        try {
            var r = putSet(name, e.item(kept, "q-k2"), e.item(fresh, "q-f"));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(500);
            assertThat(error(r)).isEqualTo("INGESTION_SET_ARCHIVE_UNAVAILABLE");
            assertThat(json(r).get("message").asString())
                    .isEqualTo("what the apply was given could not be kept in the set archive; nothing was applied");
            var first = putSet(setName(), e.item("noarch-" + unique(), "q-x"));
            assertThat(first.statusCode()).as("a first apply too").isEqualTo(500);
        } finally {
            ARCHIVE.failPuts = false;
        }
        assertThat(e.byCode(fresh)).as("the create was rolled back").isNull();
        assertThat(e.byCode(dropped)).as("the removal was rolled back").isNotNull();
        assertThat(e.byCode(kept).version()).as("the change was rolled back").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM msg_events WHERE type LIKE 'platform:ingestion:%'")).as("no event").isEqualTo(events);
        assertThat(json(get("/api/ingestion-sets/" + name + "/applies", anchor(VIEW))).get("applies")).hasSize(1);
    }

    // ── Go TestSetKeepsTenApplies ──────────────────────────────────────────

    @Test
    void onlyTheNewestTenAppliesAreKeptAndAnOlderOnesArchiveGoes() {
        Env e = env();
        String name = setName(), code = "ten-" + unique();
        List<String> ids = new ArrayList<>();
        for (int n = 0; n < IngestionSet.MAX_APPLIES + 2; n++) {
            var r = putSet(name, e.item(code, "q-" + n));
            assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
            ids.add(json(r).get("applyId").asString());
        }
        JsonNode applies = json(get("/api/ingestion-sets/" + name + "/applies", anchor(VIEW))).get("applies");
        assertThat(applies).hasSize(IngestionSet.MAX_APPLIES);
        assertThat(applies.get(0).get("id").asString()).isEqualTo(ids.getLast());
        assertThat(get("/api/ingestion-sets/" + name + "/applies/" + ids.get(0), anchor(VIEW)).statusCode()).isEqualTo(404);
        assertThat(get("/api/ingestion-sets/" + name + "/applies/" + ids.get(2), anchor(VIEW)).statusCode()).isEqualTo(200);
        String setId = SETS.findByName(name).orElseThrow().id();
        Set<String> digests = new TreeSet<>();
        SETS.listApplies(setId).forEach(a -> digests.add(a.archiveDigest()));
        assertThat(digests).hasSize(IngestionSet.MAX_APPLIES);
        assertThat(digests).allMatch(ARCHIVE.kept::containsKey);
        assertThat(count("SELECT count(*) FROM ing_set_applies WHERE set_id = ?", setId)).isEqualTo(IngestionSet.MAX_APPLIES);
    }

    /// The forgotten applies' archives leave the store once the apply commits.
    @Test
    void aForgottenApplysArchiveIsRemovedFromTheStore() {
        Env e = env();
        String name = setName(), code = "forget-" + unique();
        List<String> digests = new ArrayList<>();
        for (int n = 0; n < IngestionSet.MAX_APPLIES + 1; n++) {
            assertThat(putSet(name, e.item(code, "q-f" + n)).statusCode()).isEqualTo(200);
            String setId = SETS.findByName(name).orElseThrow().id();
            digests.add(SETS.listApplies(setId).getFirst().archiveDigest());
        }
        assertThat(ARCHIVE.kept).as("the oldest apply's archive is gone").doesNotContainKey(digests.getFirst());
        assertThat(ARCHIVE.kept).containsKeys(digests.subList(1, digests.size()).toArray(String[]::new));
    }

    // ── Go TestSetRelease ──────────────────────────────────────────────────

    @Test
    void releasingLeavesTheIngestionsAsTheyAreAndEditableByHand() {
        Env e = env();
        String name = setName(), code = "rel-" + unique();
        assertThat(putSet(name, e.item(code, "q-r")).statusCode()).isEqualTo(200);
        Ingestion ing = e.byCode(code);
        assertThat(ing.managedBy()).isNotNull();
        String setId = ing.managedBy();

        ObjectNode upd = e.definitionOf(code, "q-edit");
        upd.put("expectedVersion", 1);
        var r = http.put("/api/ingestions/" + ing.id(), Json.write(upd), anchor(SET_ADMIN).headers());
        assertThat(error(r)).as("owned: read-only").isEqualTo("INGESTION_SET_OWNED");

        r = post("/api/ingestion-sets/" + name + "/release", null, anchor(SET_ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        conforms(json(r), "IngestionSetReleaseResponse");
        assertThat(json(r).get("name").asString()).isEqualTo(name);
        assertThat(json(r).get("released").asInt()).isEqualTo(1);
        Ingestion after = e.byCode(code);
        assertThat(after.managedBy()).isNull();
        assertThat(after.version()).as("release changes the owner and nothing else").isEqualTo(1);
        assertThat(after.definition().sameAs(ing.definition())).isTrue();
        JsonNode managed = lastEvent(ing.id());
        assertThat(managed.get("type").asString()).isEqualTo("platform:ingestion:ingestion:managed");
        assertThat(managed.get("data").has("managedBy")).as("released: no owner").isFalse();
        assertThat(lastSetEvent(setId).get("data"))
                .isEqualTo(obj("{\"setId\":\"" + setId + "\",\"name\":\"" + name + "\",\"released\":1}"));

        r = http.put("/api/ingestions/" + ing.id(), Json.write(upd), anchor(SET_ADMIN).headers());
        assertThat(r.statusCode()).as("released: editable by hand again: " + r.body()).isEqualTo(200);

        // Releasing a set that was never applied, or twice.
        var never = post("/api/ingestion-sets/" + setName() + "/release", null, anchor(SET_ADMIN));
        assertThat(never.statusCode()).isEqualTo(404);
        assertThat(error(never)).isEqualTo("INGESTION_SET_NOT_FOUND");
        r = post("/api/ingestion-sets/" + name + "/release", null, anchor(SET_ADMIN));
        assertThat(json(r).get("released").asInt()).isZero();
        var bad = post("/api/ingestion-sets/Bad_Name/release", null, anchor(SET_ADMIN));
        assertThat(bad.statusCode()).isEqualTo(400);
        assertThat(error(bad)).isEqualTo("INGESTION_SET_NAME_INVALID");
    }

    // ── Go TestSetOwnedIngestionsAreReadOnly ───────────────────────────────

    @Test
    void aSetsIngestionsAreReadOnlyButPauseAndResume() {
        Env e = env();
        String code = "ro-" + unique();
        assertThat(putSet(setName(), e.item(code, "q-ro")).statusCode()).isEqualTo(200);
        String id = e.byCode(code).id();
        ObjectNode upd = e.definitionOf(code, "q-new");
        upd.put("expectedVersion", 1);
        for (Object[] c : new Object[][] {
                {"PUT", "/api/ingestions/" + id, upd}, {"POST", "/api/ingestions/" + id + "/versions", e.definitionOf(code, "q-v")},
                {"POST", "/api/ingestions/" + id + "/versions/1/live", null}, {"DELETE", "/api/ingestions/" + id, null}}) {
            var r = send((String) c[0], (String) c[1], (JsonNode) c[2], anchor(SET_ADMIN));
            assertThat(r.statusCode()).as(c[0] + " " + c[1] + ": " + r.body()).isEqualTo(409);
            assertThat(error(r)).isEqualTo("INGESTION_SET_OWNED");
        }
        assertThat(json(post("/api/ingestions/" + id + "/pause", null, anchor(SET_ADMIN))).get("status").asString()).isEqualTo("PAUSED");
        assertThat(json(post("/api/ingestions/" + id + "/resume", null, anchor(SET_ADMIN))).get("status").asString()).isEqualTo("ACTIVE");
        assertThat(e.byCode(code)).as("still there").isNotNull();
    }

    // ── the config entry an item names (slice 4) ───────────────────────────

    /// An apply judges an item on its effective definition: an entry that is
    /// there but invalid refuses the item (and the apply) with the entry's
    /// problems; once the entry is valid the item applies with no warning, and
    /// is still created paused while its active is not said.
    @Test
    void anItemNamingAnInvalidEntryIsRefused() {
        Env e = env();
        String name = setName(), code = "ent-" + unique(), key = "key-" + unique();
        ObjectNode configured = e.item(code, "q");
        configured.set("source", obj("{\"kind\":\"sqs\",\"config\":\"" + key + "\"}"));
        IngestionTestKit.entry(e.appA().code(), e.clientA().id(), key, "{\"region\":\"eu-west-1\",\"queu\":\"q\"}");
        var r = putSet(name, configured);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(json(r).get("message").asString()).contains("(config entry " + key + ") settings has an unknown field \"queu\"");
        assertThat(e.byCode(code)).as("nothing was created").isNull();

        IngestionTestKit.entry(e.appA().code(), e.clientA().id(), key, "{\"region\":\"eu-west-1\",\"queue\":\"q\"}");
        r = putSet(name, configured);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("changes").get(0).has("warnings")).as("the entry is set: no CONFIG_MISSING").isFalse();
        assertThat(e.byCode(code).active()).as("a referencing source is created paused").isFalse();
    }

    // ── active, and what a file that does not say leaves ───────────────────

    /// A file that does not say keeps a pause made since; one that says
    /// enforces it; a source naming a config entry is created paused.
    @Test
    void activeIsEnforcedOnlyWhenTheFileSaysIt() {
        Env e = env();
        String name = setName(), code = "act-" + unique(), ref = "ref-" + unique();
        ObjectNode configured = e.item(ref, "q");
        configured.set("source", obj("{\"kind\":\"sqs\",\"config\":true}"));
        var r = putSet(name, e.item(code, "q-a"), configured);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(e.byCode(ref).active()).as("its settings are set after the apply: created paused").isFalse();
        assertThat(json(r).get("changes").get(1).get("warnings").get(0).asString()).contains("CONFIG_MISSING");
        String id = e.byCode(code).id();
        assertThat(post("/api/ingestions/" + id + "/pause", null, anchor(SET_ADMIN)).statusCode()).isEqualTo(200);

        r = putSet(name, e.item(code, "q-a"), configured);
        assertThat(actions(r).get(code)).as("a pause made since stays").isEqualTo("UNCHANGED");
        assertThat(e.byCode(code).active()).isFalse();

        ObjectNode says = e.item(code, "q-a");
        says.put("active", true);
        r = putSet(name, says, configured);
        assertThat(actions(r).get(code)).isEqualTo("CHANGE");
        assertThat(json(r).get("changes").get(0).get("changed").toString()).isEqualTo("[\"active\"]");
        Ingestion after = e.byCode(code);
        assertThat(after.active()).isTrue();
        assertThat(after.version()).as("a flag alone saves no version").isEqualTo(1);
    }

    // ── Go TestSetLargeApply ───────────────────────────────────────────────

    @Test
    void twoHundredItemsGoInOneTransaction() {
        Env e = env();
        String name = setName();
        List<ObjectNode> items = new ArrayList<>();
        for (int n = 0; n < 200; n++) items.add(e.item(String.format("big-%03d-%s", n, unique()), "q-" + n));
        var r = putSet(name, items.toArray(ObjectNode[]::new));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("changes")).hasSize(200);
        assertThat(count("SELECT count(*) FROM ing_ingestions i JOIN ing_sets s ON s.id = i.managed_by WHERE s.name = ?", name)).isEqualTo(200);
        assertThat(count("SELECT count(*) FROM ing_set_applies a JOIN ing_sets s ON s.id = a.set_id WHERE s.name = ?", name)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM ing_versions v JOIN ing_set_applies a ON a.id = v.applied_from "
                + "JOIN ing_sets s ON s.id = a.set_id WHERE s.name = ?", name)).isEqualTo(200);
    }

    // ── Go TestSetUnknownReferenceFailsAtomically ──────────────────────────

    @Test
    void aReferenceThatDoesNotResolveFailsTheWholeApply() {
        Env e = env();
        String good = "good-" + unique(), bad = "bad-" + unique();
        Map<String, java.util.function.Consumer<ObjectNode>> cases = new LinkedHashMap<>();
        cases.put("pool", b -> ((ObjectNode) b.get("target")).put("pool", "no-such-pool"));
        cases.put("connection", b -> ((ObjectNode) b.get("target")).put("connection", "no-such-connection"));
        cases.put("client", b -> b.put("client", "no-such-client"));
        cases.put("application", b -> b.put("application", "no-such-app"));
        for (var c : cases.entrySet()) {
            String set = setName();
            ObjectNode broken = e.item(bad, "q-bad");
            c.getValue().accept(broken);
            var r = putSet(set, e.item(good, "q-good"), broken);
            assertThat(r.statusCode()).as(c.getKey() + ": " + r.body()).isEqualTo(400);
            assertThat(e.byCode(good)).as(c.getKey() + ": the good item was not kept").isNull();
            assertThat(sets(set)).as(c.getKey()).isZero();
            assertThat(json(r).get("message").asString()).as(c.getKey() + ": the error says which item").startsWith("items[1]: ");
        }
    }

    // ── Go TestSetClientIDOrIdentifier ─────────────────────────────────────

    @Test
    void anItemsClientIsAnIdOrAnIdentifierAndTheSameIngestionTwiceIsRefused() {
        Env e = env();
        String byId = "byid-" + unique(), byIdent = "byident-" + unique();
        var r = putSet(setName(), e.body(e.appA(), e.clientA().id(), byId), e.body(e.appA(), "  " + e.clientB().identifier().toUpperCase() + " ", byIdent));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(e.byCode(e.appA(), e.clientA(), byId)).isNotNull();
        assertThat(e.byCode(e.appA(), e.clientB(), byIdent)).isNotNull();
        assertThat(json(r).get("changes").get(0).get("client").asString()).as("a change names the client by identifier")
                .isEqualTo(e.clientA().identifier());

        String dup = "dup-" + unique();
        r = putSet(setName(), e.body(e.appA(), e.clientA().id(), dup), e.body(e.appA(), e.clientA().identifier(), dup));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(json(r).get("message").asString()).isEqualTo("items[1]: items[1].code is also item 0's, for the same application and client");
    }

    // ── Go TestSetPermissions ──────────────────────────────────────────────

    /// Applying and releasing need the set permission; reading needs the view
    /// permission and a caller that reaches everything.
    @Test
    void permissions() {
        Env e = env();
        String name = setName(), code = "perm-" + unique();
        var applied = putSet(name, e.item(code, "q-p"));
        assertThat(applied.statusCode()).as(applied.body()).isEqualTo(200);
        String applyId = json(applied).get("applyId").asString();
        String base = "/api/ingestion-sets/" + name;

        for (String[] c : new String[][] {{"PUT", base}, {"POST", base + "/release"}, {"POST", base + "/applies/" + applyId + "/reapply"}}) {
            JsonNode body = c[0].equals("PUT") ? obj("{\"items\":[]}") : null;
            var r = send(c[0], c[1], body, anchor(INGESTION));
            assertThat(r.statusCode()).as(c[0] + " " + c[1] + ": " + r.body()).isEqualTo(403);
            assertThat(error(r)).isEqualTo("PERMISSION_REQUIRED");
            assertThat(json(r).get("message").asString()).isEqualTo("permission required: " + SET_APPLY);
            assertThat(send(c[0], c[1], body, anchor()).statusCode()).as("an anchor holding no permission is refused").isEqualTo(403);
        }
        assertThat(e.byCode(code)).as("a refused apply removed nothing").isNotNull();

        for (String p : List.of("/api/ingestion-sets", base + "/applies", base + "/applies/" + applyId)) {
            var r = get(p, anchor(SET_APPLY));
            assertThat(r.statusCode()).as("reading " + p + " needs view").isEqualTo(403);
            assertThat(json(r).get("message").asString()).isEqualTo("permission required: " + VIEW);
        }
        assertThat(putSet(name, anchor(SET_APPLY), "dryRun=true", e.item(code, "q-p")).statusCode()).as("apply alone may dry-run").isEqualTo(200);
        for (String p : List.of("/api/ingestion-sets", base + "/applies", base + "/applies/" + applyId)) {
            assertThat(get(p, anchor(VIEW)).statusCode()).as(p).isEqualTo(200);
        }
    }

    // ── Go TestSetClientTierReach, and the application axis ────────────────

    /// Below anchor tier a caller applies only items of its own clients, and
    /// cannot read sets, which span clients.
    @Test
    void clientTierReach() {
        Env e = env();
        String name = setName();
        Who tier = clientTier(List.of(e.clientA().id()), SET_ADMIN);
        String foreign = "foreign-" + unique();
        var r = putSet(name, tier, "", e.item("own-" + unique(), "q-o"), e.body(e.appA(), e.clientB().identifier(), foreign));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("SCOPE_FORBIDDEN");
        assertThat(e.byCode(e.appA(), e.clientB(), foreign)).isNull();
        assertThat(sets(name)).as("nothing of the refused apply was kept").isZero();

        String own = "own-" + unique();
        assertThat(putSet(name, tier, "", e.item(own, "q-o")).statusCode()).isEqualTo(200);
        r = get("/api/ingestion-sets", tier);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("INGESTION_SET_ANCHOR_ONLY");

        // It cannot remove, by omission, what it does not reach.
        String foreignOwned = "fo-" + unique();
        assertThat(putSet(name, e.item(own, "q-o"), e.body(e.appA(), e.clientB().identifier(), foreignOwned)).statusCode()).isEqualTo(200);
        r = putSet(name, clientTier(List.of(e.clientA().id()), List.of(SET_APPLY)), "", e.item(own, "q-o"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(e.byCode(e.appA(), e.clientB(), foreignOwned)).isNotNull();
        r = post("/api/ingestion-sets/" + name + "/release", null, clientTier(List.of(e.clientA().id()), List.of(SET_APPLY)));
        assertThat(r.statusCode()).as("nor release what it does not reach: " + r.body()).isEqualTo(403);
        assertThat(e.byCode(e.appA(), e.clientB(), foreignOwned).managedBy()).isNotNull();
    }

    /// An application's service account applies only its application's
    /// items, and reads no set: sets span applications.
    @Test
    void applicationScopedReach() {
        Env e = env();
        Who app = new Who("ANCHOR", List.of(), List.of(e.appA().id()), SET_ADMIN);
        var r = putSet(setName(), app, "", e.body(e.appB(), e.clientA().identifier(), "other-" + unique()));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(json(r).get("message").asString()).isEqualTo("items[0]: no access to this ingestion's application");
        assertThat(putSet(setName(), app, "", e.item("mine-" + unique(), "q")).statusCode()).isEqualTo(200);
        assertThat(error(get("/api/ingestion-sets", app))).isEqualTo("INGESTION_SET_ANCHOR_ONLY");
        assertThat(error(get("/api/ingestion-sets", new Who("ANCHOR", List.of(), List.of(e.appA().id()), List.of(VIEW)))))
                .as("bound to an application, even at anchor tier").isEqualTo("INGESTION_SET_ANCHOR_ONLY");
    }

    private static final String ALL = "*";

    // ── Go TestSetValidation ───────────────────────────────────────────────

    @Test
    void shapeErrorsNameTheItemAndTheField() {
        Env e = env();
        var r = putSet(setName(), e.item("Bad_Code", "q-v"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(json(r).path("details").path("fields").get(0).get("field").asString()).isEqualTo("items[0].code");

        ObjectNode blank = e.item("blank-" + unique(), "q");
        blank.put("application", " ").put("client", "");
        r = putSet(setName(), blank);
        assertThat(error(r)).as("required before anything is resolved").isEqualTo("INGESTION_INVALID");
        assertThat(json(r).path("details").path("fields").findValuesAsString("field"))
                .containsExactly("items[0].application", "items[0].client");

        r = putSet("Bad_Name", e.item("ok-" + unique(), "q"));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(json(r).path("details").path("fields").get(0).get("field").asString()).isEqualTo("name");
        assertThat(json(r).path("details").path("fields").get(0).get("message").asString())
                .isEqualTo("must be lowercase letters, digits and '-', at most 64");

        ObjectNode unknown = e.item("u-" + unique(), "q");
        ((ObjectNode) unknown.get("source")).put("bogus", 1);
        r = putSet(setName(), unknown);
        assertThat(error(r)).isEqualTo("INGESTION_INVALID");
        assertThat(json(r).get("message").asString()).startsWith("items[0]: ").contains("unknown field \"bogus\"");

        ObjectNode files = Json.MAPPER.createObjectNode();
        files.putArray("items");
        files.putArray("files").addObject().put("path", " ").put("content", "x");
        r = http.put("/api/ingestion-sets/" + setName(), Json.write(files), anchor(SET_ADMIN).headers());
        assertThat(error(r)).isEqualTo("INGESTION_SET_FILES_INVALID");
        assertThat(json(r).get("message").asString()).isEqualTo("files[0].path: must be 1 to 300 characters");
        ((ObjectNode) files.get("files").get(0)).put("path", "é".repeat(151));
        assertThat(error(http.put("/api/ingestion-sets/" + setName(), Json.write(files), anchor(SET_ADMIN).headers())))
                .as("300 is bytes, as Go counts").isEqualTo("INGESTION_SET_FILES_INVALID");
        ArrayNode many = Json.MAPPER.createArrayNode();
        for (int n = 0; n <= IngestionSetApi.MAX_FILES; n++) many.addObject().put("path", "f" + n).put("content", "");
        files.set("files", many);
        assertThat(error(http.put("/api/ingestion-sets/" + setName(), Json.write(files), anchor(SET_ADMIN).headers())))
                .as("the lockfile's maxItems").isEqualTo("VALIDATION");

        // An empty set is valid: it removes what the set owns.
        String name = setName(), code = "empty-" + unique();
        assertThat(putSet(name, e.item(code, "q-e")).statusCode()).isEqualTo(200);
        r = putSet(name);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(actions(r)).containsExactly(Map.entry(code, "REMOVE"));
        assertThat(e.byCode(code)).isNull();
        JsonNode applied = lastSetEvent(SETS.findByName(name).orElseThrow().id());
        assertThat(applied.get("data").get("removed").asInt()).isEqualTo(1);
    }

    // ── the sets' lock ─────────────────────────────────────────────────────

    /// An apply and a release wait for the lock every apply takes (Go's own:
    /// `pg_advisory_xact_lock(hashtext('ingestion-sets'))`, so a Go and a Java
    /// server on one database wait for each other); a dry run does not.
    @Test
    void anApplyWaitsForTheSetsLockAndADryRunDoesNot() throws Exception {
        Env e = env();
        String name = setName();
        try (var held = IngestionTestKit.DS.getConnection()) {
            held.setAutoCommit(false);
            try (var st = held.createStatement()) {
                st.execute("SELECT pg_advisory_xact_lock(hashtext('ingestion-sets'))");
            }
            assertThat(putSet(name, anchor(SET_ADMIN), "dryRun=true", e.item("lock-" + unique(), "q")).statusCode())
                    .as("a dry run takes no lock").isEqualTo(200);
            var apply = java.util.concurrent.CompletableFuture.supplyAsync(() -> putSet(name, e.item("lock-" + unique(), "q")));
            Thread.sleep(700);
            assertThat(apply).as("the apply waits while another holds the lock").isNotDone();
            held.commit();
            assertThat(apply.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            st(held);
            var release = java.util.concurrent.CompletableFuture.supplyAsync(() -> post("/api/ingestion-sets/" + name + "/release", null, anchor(SET_ADMIN)));
            Thread.sleep(700);
            assertThat(release).as("so does a release").isNotDone();
            held.commit();
            assertThat(release.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        }
    }

    private static void st(java.sql.Connection held) throws java.sql.SQLException {
        try (var st = held.createStatement()) {
            st.execute("SELECT pg_advisory_xact_lock(hashtext('ingestion-sets'))");
        }
    }

    // ── Go TestSetEveryClient ──────────────────────────────────────────────

    /// An item for every client (`*`) is applied once per client there is; a
    /// client made since gets its ingestion at the next apply, a re-apply
    /// included. It takes a caller that reaches every client, and may not be
    /// given beside an item of the same code for one of those clients.
    @Test
    void anItemForEveryClient() {
        Env e = env();
        String name = setName(), code = "every-" + unique();
        long clients = count("SELECT count(*) FROM tnt_clients");
        var r = putSet(name, e.body(e.appA(), ALL, code));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        String first = json(r).get("applyId").asString();
        Map<String, String> got = everyClient(r, code);
        assertThat((long) got.size()).as("one ingestion per client").isEqualTo(clients);
        assertThat(got.values()).containsOnly("CREATE");
        for (Client c : List.of(e.clientA(), e.clientB())) assertThat(e.byCode(e.appA(), c, code).managedBy()).isNotNull();

        Client later = IngestionTestKit.client("Later");
        r = putSet(name, anchor(SET_ADMIN), "dryRun=true", e.body(e.appA(), ALL, code));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        got = everyClient(r, code);
        assertThat(got.get(later.identifier())).as("a client made since the apply").isEqualTo("CREATE");
        assertThat(got.get(e.clientA().identifier())).isEqualTo("UNCHANGED");
        r = post("/api/ingestion-sets/" + name + "/applies/" + first + "/reapply", null, anchor(SET_ADMIN));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(everyClient(r, code).get(later.identifier())).as("a re-apply resolves * again").isEqualTo("CREATE");
        assertThat(e.byCode(e.appA(), later, code)).isNotNull();

        r = putSet(name, e.body(e.appA(), ALL, code), e.body(e.appA(), e.clientA().identifier(), code));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(400);
        assertThat(json(r).get("message").asString()).contains("items[1].code is also item 0's");

        r = putSet(setName(), clientTier(List.of(e.clientA().id()), SET_ADMIN), "", e.body(e.appA(), ALL, "tier-" + unique()));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(403);
        assertThat(error(r)).isEqualTo("SCOPE_FORBIDDEN");
        assertThat(json(r).get("message").asString())
                .isEqualTo("items[0]: client \"*\" is every client, which needs a caller that reaches every client (anchor tier)");

        // Leave no ingestions behind for other tests' clients.
        assertThat(putSet(name).statusCode()).isEqualTo(200);
        assertThat(e.byCode(e.appA(), e.clientB(), code)).isNull();
    }

    private static Map<String, String> everyClient(HttpResponse<String> r, String code) {
        Map<String, String> out = new LinkedHashMap<>();
        json(r).path("changes").forEach(c -> {
            if (c.get("code").asString().equals(code)) out.put(c.get("client").asString(), c.get("action").asString());
        });
        return out;
    }
}
