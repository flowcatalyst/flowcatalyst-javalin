package io.flowcatalyst.platform.shared.payloadstore;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.http.Group;
import io.flowcatalyst.http.Routes;
import io.flowcatalyst.platform.shared.json.Json;

import java.util.Objects;

/// `GET /health/payload-store` (Go hand-off section 13, Go `docs/wire-contract.md` "The
/// payload store's health"): the payload store's [PayloadHealth.Report] as JSON, on the
/// API listener of a process that runs the platform API, beside `/health`.
///
/// No credentials, like `/health`, and always `200`: a store that is down is a warning,
/// not a reason to take the instance out of service, because ingest keeps payloads that
/// fit in the database. The answer is derived from the outcomes of the store's operations
/// and costs no store call and no database connection ([Group#NO_DB]). Not in the OpenAPI
/// document, as `/health` is not.
public final class PayloadHealthRoute {

    /// Where the API listener reports the payload store's health.
    public static final String PATH = "/health/payload-store";

    private PayloadHealthRoute() {
    }

    /// Mounts [#PATH] on `routes`, reporting `payloads`.
    public static void register(Routes routes, PayloadService payloads) {
        Objects.requireNonNull(payloads, "payloads");
        routes.in(Group.NO_DB).get(PATH, ctx -> answer(ctx, payloads));
    }

    private static void answer(Exchange ctx, PayloadService payloads) {
        ctx.status(200)
                .header("Cache-Control", "no-store")
                .contentType("application/json")
                .result(Json.writeLine(payloads.health()));
    }
}
