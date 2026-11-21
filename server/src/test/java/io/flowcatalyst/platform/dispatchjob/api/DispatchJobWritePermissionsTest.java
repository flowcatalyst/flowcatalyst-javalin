package io.flowcatalyst.platform.dispatchjob.api;

import io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.Seed;
import io.flowcatalyst.platform.dispatchjob.DispatchJobRepository;
import io.flowcatalyst.platform.seed.PlatformRoles;
import io.flowcatalyst.platform.seed.RoleDefinition;
import io.flowcatalyst.platform.shared.TestHttp;
import io.flowcatalyst.platform.shared.auth.Authenticator;
import io.flowcatalyst.platform.shared.auth.ClaimsResolver;
import io.flowcatalyst.platform.shared.auth.JwtVerifier;
import io.flowcatalyst.platform.shared.auth.SigningKeys;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.platformsink.PlatformSink;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.jdbc.UnitOfWork;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DB;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.DS;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.code;
import static io.flowcatalyst.platform.dispatchjob.DispatchJobFixture.seedWriteRow;
import static org.assertj.core.api.Assertions.assertThat;

/// The dispatch-job write permissions (PENDING K1; Go `ad37de21`, `TestPermissionMatrix`):
/// each write is gated on its own permission and `view` only reads. Each of requeue,
/// cancel, complete and the payload edit is tried, on a fresh `FAILED` job, by a caller
/// holding one permission set: it is allowed (200) or refused 403 `PERMISSION_REQUIRED`
/// with the job untouched. `redrive-completed` alone allows none of them (nothing here
/// checks it; it is catalogued only), and neither does the built-in `platform:viewer`.
class DispatchJobWritePermissionsTest {

    private static final String REQUEUE = "platform:messaging:dispatch-job:requeue";
    private static final String CANCEL = "platform:messaging:dispatch-job:cancel";
    private static final String COMPLETE = "platform:messaging:dispatch-job:complete";
    private static final String EDIT = "platform:messaging:dispatch-job:edit-payload";
    private static final String REDRIVE = "platform:messaging:dispatch-job:redrive-completed";
    private static final String VIEW = "platform:messaging:dispatch-job:view";
    private static final String VIEW_RAW = "platform:messaging:dispatch-job:view-raw";

    /// The four writes, by the permission that opens each.
    private static final List<String> WRITES = List.of(REQUEUE, CANCEL, COMPLETE, EDIT);

    private static TestHttp http;

    @BeforeAll
    static void start() {
        var keys = SigningKeys.generateEphemeral();
        var verifier = new JwtVerifier(new JwtVerifier.Config("http://localhost:8080", new JwtVerifier.RsaKeys(keys.publicKey())));
        var auth = new Authenticator(verifier, ClaimsResolver.none(), Authenticator.Config.of(true));
        var state = new DispatchJobApi.State(new DispatchJobRepository(DS), new UnitOfWork(DS, new PlatformSink(Json.MAPPER)));
        http = TestHttp.routes(routes -> {
            HttpError.install(routes);
            routes.before("/api/*", auth);
            routes.before("/bff/*", auth);
            DispatchJobApi.register(routes, state);
            DispatchJobApi.registerAt(routes, "/bff/dispatch-jobs", state);
        });
    }

    @AfterAll
    static void stop() {
        http.close();
    }

    private static String[] caller(List<String> permissions) {
        return new String[] {
                Authenticator.TEST_PRINCIPAL, EntityType.PRINCIPAL.generate(),
                Authenticator.TEST_SCOPE, "ANCHOR",
                Authenticator.TEST_PERMISSIONS, String.join(",", permissions)};
    }

    private static String status(String id) {
        return DB.fetchOne("SELECT status FROM msg_dispatch_jobs WHERE id = ?", id).get(0, String.class);
    }

    private static String payload(String id) {
        return DB.fetchOne("SELECT payload FROM msg_dispatch_jobs WHERE id = ?", id).get(0, String.class);
    }

    /// Tries `write` (named by its permission) on a fresh `FAILED` job under `base` and
    /// reports whether it was allowed; a refusal must be 403 `PERMISSION_REQUIRED` with the
    /// job exactly as it was.
    private static boolean tryWrite(String base, String write, String[] caller) {
        String id = seedWriteRow(Seed.of(code("wperm")).withPayload("{}").failed(3, "boom"));
        HttpResponse<String> r = switch (write) {
            case REQUEUE -> http.post(base + "/requeue", "{\"ids\":[\"" + id + "\"]}", caller);
            case CANCEL -> http.post(base + "/" + id + "/cancel", "", caller);
            case COMPLETE -> http.post(base + "/" + id + "/complete", "", caller);
            case EDIT -> http.put(base + "/" + id + "/payload", Json.write(Map.of("payload", "{\"a\":1}")), caller);
            default -> throw new IllegalArgumentException(write);
        };
        if (r.statusCode() == 200) {
            String expected = switch (write) {
                case REQUEUE -> "PENDING";
                case CANCEL -> "CANCELLED";
                case COMPLETE -> "COMPLETED";
                default -> "FAILED";
            };
            assertThat(status(id)).as("%s %s took effect", base, write).isEqualTo(expected);
            if (write.equals(EDIT)) assertThat(payload(id)).isEqualTo("{\"a\":1}");
            return true;
        }
        assertThat(r.statusCode()).as("%s %s refused for a reason other than permission: %s", base, write, r.body())
                .isEqualTo(403);
        assertThat(Json.MAPPER.readTree(r.body()).get("error").asString()).isEqualTo("PERMISSION_REQUIRED");
        assertThat(status(id)).as("untouched").isEqualTo("FAILED");
        assertThat(payload(id)).as("untouched").isEqualTo("{}");
        return false;
    }

    /// Each permission held alone allows exactly its own write. Mutants: any of the four
    /// handlers gated on `view` again, or on another write's permission.
    @Test
    void eachWritePermissionAllowsExactlyItsOwnWrite() {
        for (String holds : WRITES) {
            for (String write : WRITES) {
                assertThat(tryWrite("/api/dispatch-jobs", write, caller(List.of(holds))))
                        .as("holding only %s, attempting %s", holds, write).isEqualTo(holds.equals(write));
            }
        }
        // the /bff mount: requeue, cancel and the edit (complete is /api only)
        for (String write : List.of(REQUEUE, CANCEL, EDIT)) {
            assertThat(tryWrite("/bff/dispatch-jobs", write, caller(List.of(write)))).as("/bff %s", write).isTrue();
            assertThat(tryWrite("/bff/dispatch-jobs", write, caller(List.of(VIEW)))).as("/bff %s with view", write).isFalse();
        }
    }

    /// `view` (with `view-raw`) reads and writes nothing; `redrive-completed` alone opens no
    /// write; the wildcard opens all four.
    @Test
    void viewAndRedriveAloneAllowNoWriteAndTheWildcardAllowsAll() {
        for (String write : WRITES) {
            assertThat(tryWrite("/api/dispatch-jobs", write, caller(List.of(VIEW, VIEW_RAW))))
                    .as("view alone must not allow %s", write).isFalse();
            assertThat(tryWrite("/api/dispatch-jobs", write, caller(List.of(REDRIVE))))
                    .as("redrive-completed alone must not allow %s", write).isFalse();
            assertThat(tryWrite("/api/dispatch-jobs", write, caller(List.of("platform:*:*:*"))))
                    .as("the wildcard allows %s", write).isTrue();
        }
    }

    /// The built-in roles as seeded: `platform:viewer` (read-only by intent) can do none of
    /// the writes, `platform:messaging-admin` all four. Mutant: the seed grants the viewer a
    /// write, or leaves one out of messaging-admin.
    @Test
    void theBuiltInRolesAsSeeded() {
        for (String write : WRITES) {
            assertThat(tryWrite("/api/dispatch-jobs", write, caller(role("platform:viewer"))))
                    .as("platform:viewer, %s", write).isFalse();
            assertThat(tryWrite("/api/dispatch-jobs", write, caller(role("platform:messaging-admin"))))
                    .as("platform:messaging-admin, %s", write).isTrue();
        }
    }

    private static List<String> role(String name) {
        return PlatformRoles.all().stream().filter(r -> r.name().equals(name)).findFirst()
                .map(RoleDefinition::permissions).orElseThrow();
    }
}
