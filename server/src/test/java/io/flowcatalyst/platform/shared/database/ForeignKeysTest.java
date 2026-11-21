package io.flowcatalyst.platform.shared.database;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import io.flowcatalyst.testpg.TestPg;

/// Owner ruling 2026-11-10 (Go `docs/foreign-keys.md`): foreign keys live on master and
/// configuration data only; a table written per request or per message, pruned by expiry or
/// retention, or partitionable carries none; and none are added without a decision. This lists
/// every foreign key the fully migrated schema may hold ("table.constraint -> parent"); any other,
/// or a missing one, fails. Adding a key means adding it here, in the same change, and saying
/// why both ends are master data.
class ForeignKeysTest {

    /// Every key kept, all on master/configuration tables. The Go list minus the tables this
    /// schema lacks (field/push), plus the Java-only function and IdP tables. The six ing_* keys
    /// are Go's (V41 = Go 088): an ingestion and its versions, state and set are configuration.
    static final List<String> ALLOWED = List.of(
            "app_application_openapi_specs.app_application_openapi_specs_application_id_fkey -> app_applications",
            "app_applications.app_applications_service_account_fk -> iam_principals",
            "fn_aliases.fn_aliases_function_id_fkey -> fn_functions",
            "fn_aliases.fn_aliases_version_id_fkey -> fn_versions",
            "fn_config.fn_config_function_id_fkey -> fn_functions",
            "fn_routes.fn_routes_function_id_fkey -> fn_functions",
            "fn_secrets.fn_secrets_function_id_fkey -> fn_functions",
            "fn_trigger_objects.fn_trigger_objects_function_id_fkey -> fn_functions",
            "fn_versions.fn_versions_function_id_fkey -> fn_functions",
            "iam_principal_roles.iam_principal_roles_principal_id_fkey -> iam_principals",
            "iam_role_permissions.iam_role_permissions_role_id_fkey -> iam_roles",
            "iam_user_mfa_methods.iam_user_mfa_methods_principal_id_fkey -> iam_principals",
            "iam_user_mfa_recovery_codes.iam_user_mfa_recovery_codes_principal_id_fkey -> iam_principals",
            "ing_ingestions.ing_ingestions_application_id_fkey -> app_applications",
            "ing_ingestions.ing_ingestions_client_id_fkey -> tnt_clients",
            "ing_ingestions.ing_ingestions_managed_by_fkey -> ing_sets",
            "ing_set_applies.ing_set_applies_set_id_fkey -> ing_sets",
            "ing_state.ing_state_ingestion_id_fkey -> ing_ingestions",
            "ing_versions.ing_versions_ingestion_id_fkey -> ing_ingestions",
            "oauth_client_allowed_origins.oauth_client_allowed_origins_oauth_client_id_fkey -> oauth_clients",
            "oauth_client_application_ids.oauth_client_application_ids_oauth_client_id_fkey -> oauth_clients",
            "oauth_client_grant_types.oauth_client_grant_types_oauth_client_id_fkey -> oauth_clients",
            "oauth_client_post_logout_redirect_uris.fk_oauth_client_post_logout_redirect_uris_client -> oauth_clients",
            "oauth_client_redirect_uris.oauth_client_redirect_uris_oauth_client_id_fkey -> oauth_clients",
            "oauth_clients.oauth_clients_service_account_fk -> iam_principals",
            "oauth_identity_provider_allowed_tenants.oauth_identity_provider_allowed_tenan_identity_provider_id_fkey -> oauth_identity_providers",
            "portal_identity_apps.portal_identity_apps_identity_id_fkey -> portal_identities",
            "portal_identity_apps.portal_identity_apps_portal_app_id_fkey -> portal_apps",
            "webauthn_credentials.webauthn_credentials_principal_id_fkey -> iam_principals");

    /// What V36 (Go 114) dropped from this schema: all `ON DELETE CASCADE` from `iam_principals`,
    /// replaced by explicit deletes in `PrincipalRepository.delete`.
    static final List<String> DROPPED_BY_V36 = List.of(
            "iam_mfa_email_pins.iam_mfa_email_pins_principal_id_fkey",
            "iam_mfa_trusted_devices.iam_mfa_trusted_devices_principal_id_fkey",
            "iam_reset_approval_requests.iam_reset_approval_requests_principal_id_fkey");

    /// What V47 (Go 114, its ing_* statements) dropped: all `ON DELETE CASCADE` from
    /// `ing_ingestions`, replaced by explicit deletes in `IngestionRepository.delete`.
    static final List<String> DROPPED_BY_V47 = List.of(
            "ing_leases.ing_leases_ingestion_id_fkey",
            "ing_route_states.ing_route_states_ingestion_id_fkey",
            "ing_secret_fetches.ing_secret_fetches_ingestion_id_fkey");

    private static List<String> foreignKeys(DataSource ds) throws Exception {
        var out = new ArrayList<String>();
        try (Connection c = ds.getConnection(); var st = c.createStatement();
             var rs = st.executeQuery("""
                     SELECT c.conrelid::regclass::text, c.conname, c.confrelid::regclass::text
                       FROM pg_constraint c
                      WHERE c.contype = 'f' AND c.connamespace = current_schema()::regnamespace
                      ORDER BY 1, 2""")) {
            while (rs.next()) {
                out.add(rs.getString(1) + "." + rs.getString(2) + " -> " + rs.getString(3));
            }
        }
        return out;
    }

    @Test
    void onlyMasterDataKeysRemain() throws Exception {
        assertThat(foreignKeys(TestPg.dataSource()))
                .as("foreign keys differ from the allowed list: see this class and Go docs/foreign-keys.md")
                .containsExactlyInAnyOrderElementsOf(ALLOWED);
    }

    @Test
    void theTransactionalKeysAreGone() throws Exception {
        var present = foreignKeys(TestPg.dataSource());
        for (var dropped : java.util.stream.Stream.concat(DROPPED_BY_V36.stream(), DROPPED_BY_V47.stream()).toList()) {
            assertThat(present).as(dropped).noneMatch(fk -> fk.startsWith(dropped + " "));
        }
    }
}
