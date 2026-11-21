package io.flowcatalyst.platform.ingestion.api;

import io.flowcatalyst.http.Exchange;
import io.flowcatalyst.platform.application.Application;
import io.flowcatalyst.platform.audit.AuditLog;
import io.flowcatalyst.platform.ingestion.Ingestion;
import io.flowcatalyst.platform.ingestion.IngestionMetrics;
import io.flowcatalyst.platform.ingestion.IngestionMetrics.SecretFetchOutcome;
import io.flowcatalyst.platform.ingestion.Resolved;
import io.flowcatalyst.platform.ingestion.SecretSlots;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeApi.State;
import io.flowcatalyst.platform.ingestion.api.IngestionRuntimeDtos.SecretValue;
import io.flowcatalyst.platform.platformconfig.PlatformConfigRules.Revealed;
import io.flowcatalyst.platform.shared.auth.Auth;
import io.flowcatalyst.platform.shared.auth.AuthContext;
import io.flowcatalyst.platform.shared.httperror.HttpError;
import io.flowcatalyst.platform.shared.json.Json;
import io.flowcatalyst.platform.shared.secretref.SecretReferenceError;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.UseCaseError;
import io.flowcatalyst.sdk.usecase.UseCaseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/// The runtime's secret call (`docs/spec/ingestion.md` §13.3; Go
/// `runtimeapi/secrets.go`): `GET
/// /api/ingestion-runtime/v1/ingestions/{id}/secrets/{name}?runtimeId=`. It
/// answers a secret the ingestion's effective live source binds, from the
/// ingestion's application, section `secrets` and client, with no global
/// fallback (`PlatformConfigRules#fetchBoundSecretForIngestionRuntime`, the one
/// place besides the audited reveal a plaintext leaves platform config).
///
/// It is not a config reveal (owner ruling 2026-10-25): the runtime holds no
/// reveal permission and needs none, and a successful fetch writes no
/// `aud_logs` row (a runtime re-reads each secret about once a minute per
/// route). It is security telemetry instead: a `security.ingestion_secret_fetch`
/// log line at INFO, the `fc_ingestion_secret_fetch_total{outcome="success"}`
/// counter and the (ingestion, secret, runtime) last-fetched row
/// (`ing_secret_fetches`). A refused fetch (any 4xx: not a runtime, no such
/// ingestion, not live, the kind not carried, no lease, an inactive client, a
/// name the effective source does not bind, no value at the client, a
/// reference that does not resolve) is audited as `SECRET_FETCH_REFUSED` on the
/// ingestion, logged at WARN and counted `refused`; a failure of the platform
/// (any 5xx, the secret store being unreachable included) is logged at ERROR,
/// counted `error` and not audited. No value is in any of them.
final class RuntimeSecrets {

    private static final Logger LOG = LoggerFactory.getLogger(RuntimeSecrets.class);

    /// The message and `event` field of the security log line every fetch writes.
    static final String SECRET_FETCH_EVENT = "security.ingestion_secret_fetch";

    /// The `aud_logs` operation of a refused fetch.
    static final String SECRET_FETCH_REFUSED = "SECRET_FETCH_REFUSED";

    private RuntimeSecrets() {
    }

    /// What one fetch found, for the telemetry: as much as was known when it
    /// answered or was refused.
    private static final class Fetch {
        Ingestion ingestion;
        String applicationCode = "";
    }

    static void getSecret(Exchange ctx, State s) {
        // The plaintext is kept out of every shared or browser cache.
        ctx.header("Cache-Control", "no-store");
        AuthContext ac = Auth.currentOptional().orElse(null);
        String id = ctx.pathParam("id");
        String name = ctx.pathParam("name");
        String runtimeId = ctx.queryParam("runtimeId");
        Fetch f = new Fetch();
        Revealed r;
        try {
            r = fetch(s, id, name, runtimeId, f);
        } catch (UseCaseException e) {
            failed(s, ac, id, name, runtimeId, f, e);
            if (SecretReferenceError.isUnavailable(e)) {
                // The secret store could not be reached: retryable, not a refusal.
                HttpError.write(ctx, 503, e.error().code(), e.error().message(), Map.of());
                return;
            }
            throw e;
        } catch (RuntimeException e) {
            failed(s, ac, id, name, runtimeId, f, UseCaseException.internal("REPO", "secret fetch failed", e));
            throw e;
        }
        Ingestion i = f.ingestion;
        String principal = principalOf(ac);
        IngestionMetrics.countSecretFetch(SecretFetchOutcome.SUCCESS);
        line(LOG.atInfo(), SecretFetchOutcome.SUCCESS, i.id(), f.applicationCode, name, runtimeId, principal)
                .addKeyValue("clientId", i.clientId()).addKeyValue("version", i.version()).log();
        try {
            s.repo().recordSecretFetch(i.id(), name, runtimeId, i.version(), principal);
        } catch (RuntimeException e) {
            // The answer stands: the record is what the API shows of the fetch, which the log
            // line above has already recorded.
            LOG.atWarn().setMessage("ingestion secret fetch not recorded").addKeyValue("ingestionId", i.id())
                    .addKeyValue("secretName", name).addKeyValue("runtimeId", runtimeId).addKeyValue("err", e.toString()).log();
        }
        ctx.json(new SecretValue(r.value(), r.config().updatedAt()));
    }

    /// The checks, then the value. `f` carries what was found before a refusal.
    private static Revealed fetch(State s, String id, String name, String runtimeId, Fetch f) {
        Ingestion i = IngestionRuntimeApi.requireRuntimeIngestion(s, id, runtimeId, true, found -> f.ingestion = found);
        Application app = s.services().resolver().applicationById(i.applicationId()).orElseThrow(() ->
                UseCaseException.internal("REPO", "ingestion's application not found", null));
        f.applicationCode = app.code();
        // The names are those of the effective live source: when the settings are in a config
        // entry, the entry's value is what binds a secret. The cautious names (every text
        // setting of an extension's source), which can only count too many.
        Resolved effective = RuntimeJobs.effective(s, app.code(), i);
        if (!SecretSlots.secretNames(effective.definition().source()).contains(name)) {
            throw UseCaseException.notFound("SECRET_NOT_FOUND", "the ingestion's live definition binds no secret " + name);
        }
        return s.services().platformConfig()
                .fetchBoundSecretForIngestionRuntime(app.code(), SecretSlots.SECRETS_SECTION, name, i.clientId())
                .orElseThrow(() -> UseCaseException.notFound("SECRET_NOT_FOUND",
                        "the secret " + name + " has no value at the ingestion's client"));
    }

    /// Counts and logs a fetch that did not answer the value; a refusal (an error
    /// the caller is answered with, not a fault of the platform's) is also
    /// audited, on the ingestion. An audit row that cannot be written does not
    /// change the answer and is logged.
    private static void failed(State s, AuthContext ac, String id, String name, String runtimeId, Fetch f, UseCaseException e) {
        String principal = principalOf(ac);
        if (e.error() instanceof UseCaseError.Internal) {
            IngestionMetrics.countSecretFetch(SecretFetchOutcome.ERROR);
            withIngestion(line(LOG.atError(), SecretFetchOutcome.ERROR, id, f.applicationCode, name, runtimeId, principal), f)
                    .addKeyValue("reason", e.error().code()).addKeyValue("err", e.error().message()).log();
            return;
        }
        IngestionMetrics.countSecretFetch(SecretFetchOutcome.REFUSED);
        withIngestion(line(LOG.atWarn(), SecretFetchOutcome.REFUSED, id, f.applicationCode, name, runtimeId, principal), f)
                .addKeyValue("reason", e.error().code()).addKeyValue("message", e.error().message()).log();
        ObjectNode detail = Json.MAPPER.createObjectNode().put("secretName", name).put("runtimeId", runtimeId)
                .put("reason", e.error().code()).put("message", e.error().message());
        if (!f.applicationCode.isEmpty()) detail.put("applicationCode", f.applicationCode);
        try {
            s.audit().insertBatch(List.of(new AuditLog(EntityType.AUDIT_LOG.generate(), "Ingestion", id, SECRET_FETCH_REFUSED, detail,
                    principal.isEmpty() ? null : principal, null, f.ingestion == null ? null : f.ingestion.applicationId(),
                    f.ingestion == null ? null : f.ingestion.clientId(), s.services().clock().instant())));
        } catch (RuntimeException x) {
            LOG.atError().setMessage("ingestion secret fetch refusal not audited").addKeyValue("ingestionId", id)
                    .addKeyValue("secretName", name).addKeyValue("runtimeId", runtimeId).addKeyValue("reason", e.error().code())
                    .addKeyValue("err", x.toString()).log();
        }
    }

    /// The security line's fields, in Go's order; never the value.
    private static LoggingEventBuilder line(LoggingEventBuilder b, SecretFetchOutcome outcome, String ingestionId,
                                            String applicationCode, String name, String runtimeId, String principal) {
        return b.setMessage(SECRET_FETCH_EVENT).addKeyValue("event", SECRET_FETCH_EVENT).addKeyValue("outcome", outcome.label())
                .addKeyValue("ingestionId", ingestionId).addKeyValue("applicationCode", applicationCode)
                .addKeyValue("secretName", name).addKeyValue("runtimeId", runtimeId).addKeyValue("principalId", principal);
    }

    private static LoggingEventBuilder withIngestion(LoggingEventBuilder b, Fetch f) {
        return f.ingestion == null ? b : b.addKeyValue("clientId", f.ingestion.clientId()).addKeyValue("version", f.ingestion.version());
    }

    private static String principalOf(AuthContext ac) {
        return ac == null || ac.principalId() == null ? "" : ac.principalId();
    }
}
