package io.flowcatalyst.platform.shared.database;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import io.flowcatalyst.testpg.TestPg;

/// The Java-migrated schema must be identical to the Go schema (rollback to
/// Go must stay possible). The Go side is a committed fixture generated from
/// the captured `pg_dump` (see [#regenerateFixture()]).
class SchemaFingerprintTest {

    static final String FIXTURE = "/db/go-schema-fingerprint.txt";
    static final Path FIXTURE_PATH = Path.of("src/test/resources/db/go-schema-fingerprint.txt");

    /// Tables that exist only on the Java side. Additive-only is the rule
    /// (`docs/database.md`; rollback to Go must stay possible), and a table Go
    /// never reads or writes leaves that rollback intact — so these are
    /// removed from the Java fingerprint before the byte-for-byte comparison
    /// instead of being pretended away. Each entry names its spec.
    static final java.util.Set<String> JAVA_ONLY_TABLES = java.util.Set.of(
            "mail_outbox",           // docs/spec/mail-outbox.md §2, V8
            "oauth_identity_provider_allowed_tenants", // backlog "Overnight review" item 3, V19
            "fn_functions",          // docs/spec/function-registry.md §2, V13
            "fn_versions",           // docs/spec/function-registry.md §2, V13
            "fn_aliases",            // docs/spec/function-registry.md §2, V13
            "fn_hosts",              // docs/spec/function-registry.md §2, V13
            "fn_client_policies",    // docs/spec/function-registry.md §2, V13
            "fn_domains",            // docs/spec/function-registry.md §2, V13
            "fn_routes",             // docs/spec/function-invocation.md §3, reshaping function-registry.md §2, V13
            "fn_trigger_objects",    // docs/spec/function-invocation.md §4, V13
            "fn_config",             // docs/spec/function-context.md §1 (D4a), V13
            "fn_secrets"             // docs/spec/function-context.md §1 (D4a), V13
    );

    /// The one line this suite permits to differ from Go on a table Go
    /// **shares** (`msg_subscriptions` is not in [#JAVA_ONLY_TABLES]) —
    /// `chk_msg_subscriptions_source`, widened in `V13` to admit the new
    /// `FUNCTION` source (`function-invocation.md` §4.1, ruling R6). Named
    /// and exact, not a blanket exclusion: every other line on
    /// `msg_subscriptions`, and every other table, is still compared
    /// byte-for-byte against Go.
    /// V18 (`aud_logs.entity_id` 17 -> 100 characters) as the fingerprint prints it,
    /// on Java and on Go.
    static final String WIDENED_COLUMN_JAVA = "COLUMN\taud_logs\tentity_id\t3\tcharacter varying\t100\t\tNO\t\tNO";
    static final String WIDENED_COLUMN_GO = "COLUMN\taud_logs\tentity_id\t3\tcharacter varying\t17\t\tNO\t\tNO";

    /// V20 (Go `065_dispatch_job_scheduler_indexes.sql`, adopted statement for
    /// statement) replaces three `msg_dispatch_jobs` indexes. The fixture is
    /// the Go schema captured at goose 57, before Go 065, so it still lists
    /// the three old ones: named and exact on both sides, like V18's column —
    /// any other index change on the table still fails. Drop both lists when
    /// the fixture is next re-captured from a Go database at 065 or later.
    static final List<String> SCHEDULER_INDEXES_GO_057 = List.of(
            "INDEX\tmsg_dispatch_jobs\tidx_dispatch_jobs_blocked_groups\tCREATE INDEX idx_dispatch_jobs_blocked_groups ON ONLY public.msg_dispatch_jobs USING btree (message_group, status) WHERE ((status) = ANY (ARRAY['FAILED', 'ERROR']))\ttrue",
            "INDEX\tmsg_dispatch_jobs\tidx_dispatch_jobs_pending_poll\tCREATE INDEX idx_dispatch_jobs_pending_poll ON ONLY public.msg_dispatch_jobs USING btree (message_group, sequence, created_at) WHERE ((status) = 'PENDING')\ttrue",
            "INDEX\tmsg_dispatch_jobs\tidx_dispatch_jobs_stale_queued\tCREATE INDEX idx_dispatch_jobs_stale_queued ON ONLY public.msg_dispatch_jobs USING btree (queued_at) WHERE ((status) = 'QUEUED')\ttrue");
    /// What V20 created and V22 (Go 067) dropped again: the Java schema must hold NONE of these.
    static final List<String> SCHEDULER_INDEXES_V20 = List.of(
            "INDEX\tmsg_dispatch_jobs\tidx_dispatch_jobs_group_holders\tCREATE INDEX idx_dispatch_jobs_group_holders ON ONLY public.msg_dispatch_jobs USING btree (message_group, sequence, created_at, id) WHERE ((message_group IS NOT NULL) AND (((status) = ANY (ARRAY['FAILED', 'ERROR'])) OR (((status) = 'PENDING') AND (scheduled_for IS NOT NULL))))\ttrue",
            "INDEX\tmsg_dispatch_jobs\tidx_dispatch_jobs_in_flight\tCREATE INDEX idx_dispatch_jobs_in_flight ON ONLY public.msg_dispatch_jobs USING btree (status, updated_at) WHERE ((status) = ANY (ARRAY['QUEUED', 'PROCESSING']))\ttrue",
            "INDEX\tmsg_dispatch_jobs\tidx_dispatch_jobs_pending_poll\tCREATE INDEX idx_dispatch_jobs_pending_poll ON ONLY public.msg_dispatch_jobs USING btree (message_group, sequence, created_at, id) WHERE ((status) = 'PENDING')\ttrue");

    /// V22 (Go `067_dispatch_queue_claim.sql`, dispatch-queue spec step 3) drops all of
    /// V20's partial indexes and adds one ordinary index. After it the Java table has
    /// exactly this one index line where the fixture (goose 57) has the three in
    /// [#SCHEDULER_INDEXES_GO_057]. Drop both lists when the fixture is next
    /// re-captured from a Go database at 067 or later.
    static final List<String> SCHEDULER_INDEXES_V22 = List.of(
            "INDEX\tmsg_dispatch_jobs\tidx_dispatch_jobs_status_group\tCREATE INDEX idx_dispatch_jobs_status_group ON ONLY public.msg_dispatch_jobs USING btree (status, message_group, sequence, created_at, id)\ttrue");

    /// V26 (Go `071_prune_unemitted_event_types.sql`, statement for statement)
    /// creates `msg_subscription_event_types_archive`. The fixture is the Go
    /// schema captured at goose 57, before Go 071, so it lacks the table. Not a
    /// Java-only table (Go creates and reads it too): its lines are named and
    /// exact, and the Java schema must hold exactly these for it. Drop the list
    /// when the fixture is next re-captured from a Go database at 071 or later.
    static final String ARCHIVE_TABLE_GO_071 = "msg_subscription_event_types_archive";
    static final List<String> ARCHIVE_TABLE_LINES_GO_071 = List.of(
            "COLUMN\tmsg_subscription_event_types_archive\tarchived_at\t7\ttimestamp with time zone\t\t\tNO\tnow()\tNO",
            "COLUMN\tmsg_subscription_event_types_archive\tarchived_reason\t6\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmsg_subscription_event_types_archive\tevent_type_code\t4\tcharacter varying\t255\t\tNO\t\tNO",
            "COLUMN\tmsg_subscription_event_types_archive\tevent_type_id\t3\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmsg_subscription_event_types_archive\tid\t1\tinteger\t\t32\tNO\t\tNO",
            "COLUMN\tmsg_subscription_event_types_archive\tspec_version\t5\tcharacter varying\t50\t\tYES\t\tNO",
            "COLUMN\tmsg_subscription_event_types_archive\tsubscription_id\t2\tcharacter varying\t17\t\tNO\t\tNO",
            "INDEX\tmsg_subscription_event_types_archive\tidx_msg_sub_event_types_archive_subscription\tCREATE INDEX idx_msg_sub_event_types_archive_subscription ON public.msg_subscription_event_types_archive USING btree (subscription_id)\ttrue",
            "TABLE\tmsg_subscription_event_types_archive\tr\t");

    /// V30 (Go `078_dispatch_pool_application_owner.sql`, statement for statement) adds
    /// `msg_dispatch_pools.application_id` and its index. The fixture is the Go schema
    /// captured at goose 57, before Go 078, so it lacks both: named and exact, and any other
    /// change to the table still fails. Drop the list when the fixture is next re-captured
    /// from a Go database at 078 or later.
    static final List<String> DISPATCH_POOL_OWNER_LINES_GO_078 = List.of(
            "COLUMN\tmsg_dispatch_pools\tapplication_id\t12\tcharacter varying\t17\t\tYES\t\tNO",
            "INDEX\tmsg_dispatch_pools\tidx_msg_dispatch_pools_application_id\tCREATE INDEX idx_msg_dispatch_pools_application_id ON public.msg_dispatch_pools USING btree (application_id)\ttrue");

    /// V34 (Go `082_dispatch_job_connection.sql`) adds `msg_dispatch_jobs.connection_id`, and V35 (Go
    /// `099_dispatch_job_keys.sql`) creates `msg_dispatch_job_keys`, both statement for statement. The
    /// fixture is the Go schema captured at goose 57, before either, so it lacks both: named and exact,
    /// and any other change to either table still fails. Drop the list when the fixture is next
    /// re-captured from a Go database at 099 or later.
    static final List<String> DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099 = List.of(
            "COLUMN\tmsg_dispatch_jobs\tconnection_id\t41\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmsg_dispatch_job_keys\tapplication_code\t1\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmsg_dispatch_job_keys\tclient_id\t2\tcharacter varying\t17\t\tNO\t''::character varying\tNO",
            "COLUMN\tmsg_dispatch_job_keys\tcreated_at\t5\ttimestamp with time zone\t\t\tNO\tnow()\tNO",
            "COLUMN\tmsg_dispatch_job_keys\tidempotency_key\t3\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmsg_dispatch_job_keys\tjob_id\t4\tcharacter varying\t17\t\tNO\t\tNO",
            "CONSTRAINT\tmsg_dispatch_job_keys\tmsg_dispatch_job_keys_pkey\tp\tPRIMARY KEY (application_code, client_id, idempotency_key)",
            "INDEX\tmsg_dispatch_job_keys\tidx_msg_dispatch_job_keys_created\tCREATE INDEX idx_msg_dispatch_job_keys_created ON public.msg_dispatch_job_keys USING btree (created_at)\ttrue",
            "INDEX\tmsg_dispatch_job_keys\tmsg_dispatch_job_keys_pkey\tCREATE UNIQUE INDEX msg_dispatch_job_keys_pkey ON public.msg_dispatch_job_keys USING btree (application_code, client_id, idempotency_key)\ttrue",
            "TABLE\tmsg_dispatch_job_keys\tr\t");

    /// V36 (Go `114_drop_transactional_foreign_keys.sql`, the three statements that apply here) drops
    /// the foreign keys of three transactional tables. The fixture is the Go schema captured at goose
    /// 57, before Go 114, so it still lists them: named and exact, and any other constraint change
    /// still fails. Drop the list when the fixture is next re-captured from a Go database at 114 or later.
    static final List<String> FOREIGN_KEYS_DROPPED_GO_114 = List.of(
            "CONSTRAINT\tiam_mfa_email_pins\tiam_mfa_email_pins_principal_id_fkey\tf\tFOREIGN KEY (principal_id) REFERENCES iam_principals(id) ON DELETE CASCADE",
            "CONSTRAINT\tiam_mfa_trusted_devices\tiam_mfa_trusted_devices_principal_id_fkey\tf\tFOREIGN KEY (principal_id) REFERENCES iam_principals(id) ON DELETE CASCADE",
            "CONSTRAINT\tiam_reset_approval_requests\tiam_reset_approval_requests_principal_id_fkey\tf\tFOREIGN KEY (principal_id) REFERENCES iam_principals(id) ON DELETE CASCADE");

    /// V37 (Go `122_payload_table.sql`, statement for statement) creates `msg_payloads` and adds
    /// `payload_id` to `msg_events`, `msg_events_read` and `msg_dispatch_jobs`. The fixture is the Go
    /// schema captured at goose 57, before Go 122, so it lacks all of them: named and exact, and any
    /// other change to those tables still fails (the dated `msg_payloads_YYYY_MM` partitions are not
    /// in any fingerprint). Drop the list when the fixture is next re-captured from a Go database at
    /// 122 or later.
    static final List<String> PAYLOAD_TABLE_LINES_GO_122 = List.of(
            "COLUMN\tmsg_dispatch_jobs\tpayload_id\t42\tcharacter varying\t13\t\tYES\t\tNO",
            "COLUMN\tmsg_events\tpayload_id\t17\tcharacter varying\t13\t\tYES\t\tNO",
            "COLUMN\tmsg_events_read\tpayload_id\t18\tcharacter varying\t13\t\tYES\t\tNO",
            "COLUMN\tmsg_payloads\tcreated_at\t2\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmsg_payloads\tdata\t3\ttext\t\t\tYES\t\tNO",
            "COLUMN\tmsg_payloads\tid\t1\tcharacter varying\t13\t\tNO\t\tNO",
            "COLUMN\tmsg_payloads\tref\t4\ttext\t\t\tYES\t\tNO",
            "COLUMN\tmsg_payloads\tsize\t5\tinteger\t\t32\tNO\t\tNO",
            "CONSTRAINT\tmsg_payloads\tchk_msg_payloads_data_or_ref\tc\tCHECK (((data IS NULL) <> (ref IS NULL)))",
            "CONSTRAINT\tmsg_payloads\tmsg_payloads_pkey\tp\tPRIMARY KEY (id, created_at)",
            "INDEX\tmsg_payloads\tmsg_payloads_pkey\tCREATE UNIQUE INDEX msg_payloads_pkey ON ONLY public.msg_payloads USING btree (id, created_at)\ttrue",
            "TABLE\tmsg_payloads\tp\tRANGE (created_at)");

    /// V49 and V50 (Go `137_client_lifecycle_revisions.sql` and `138_event_audience.sql`, statement
    /// for statement) create `app_client_lifecycle_revisions` with its sequence and add
    /// `audience_application_code` to `msg_events`. The fixture predates both: named and exact, and
    /// any other change to those objects still fails. Drop the list when the fixture is next
    /// re-captured from a Go database at 138 or later.
    static final List<String> CLIENT_LIFECYCLE_LINES_GO_137_138 = List.of(
            "COLUMN\tapp_client_lifecycle_revisions\tapplication_id\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tapp_client_lifecycle_revisions\tchanged_at\t4\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tapp_client_lifecycle_revisions\tclient_id\t2\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tapp_client_lifecycle_revisions\trevision\t3\tbigint\t\t64\tNO\t\tNO",
            "COLUMN\tmsg_events\taudience_application_code\t18\tcharacter varying\t100\t\tYES\t\tNO",
            "CONSTRAINT\tapp_client_lifecycle_revisions\tapp_client_lifecycle_revisions_pkey\tp\tPRIMARY KEY (application_id, client_id)",
            "INDEX\tapp_client_lifecycle_revisions\tapp_client_lifecycle_revisions_pkey\tCREATE UNIQUE INDEX app_client_lifecycle_revisions_pkey ON public.app_client_lifecycle_revisions USING btree (application_id, client_id)\ttrue",
            "SEQUENCE\tapp_client_lifecycle_revision_seq\tbigint\t1\t1\t9223372036854775807\t1\tNO",
            "TABLE\tapp_client_lifecycle_revision_seq\tS\t",
            "TABLE\tapp_client_lifecycle_revisions\tr\t");

    /// V52..V56 (Go `151_mail_types.sql` to `155_mail_controls.sql`, statement for statement) create
    /// the tables of applications' mail. The fixture predates them: named and exact, and any other
    /// change to those tables still fails. Drop the list when the fixture is next re-captured from a
    /// Go database at 155 or later.
    static final List<String> MAIL_LINES_GO_151_155 = List.of(
            "COLUMN\tmail_app_settings\tapplication_id\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_app_settings\tingest_burst\t4\tinteger\t\t32\tYES\t\tNO",
            "COLUMN\tmail_app_settings\tingest_paused\t2\tboolean\t\t\tNO\tfalse\tNO",
            "COLUMN\tmail_app_settings\tingest_rate\t3\tinteger\t\t32\tYES\t\tNO",
            "COLUMN\tmail_app_settings\trecipient_per_day\t6\tinteger\t\t32\tYES\t\tNO",
            "COLUMN\tmail_app_settings\trecipient_per_hour\t5\tinteger\t\t32\tYES\t\tNO",
            "COLUMN\tmail_app_settings\tupdated_at\t7\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_app_settings\tupdated_by\t8\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tapplication_id\t4\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tattempts\t15\tinteger\t\t32\tNO\t0\tNO",
            "COLUMN\tmail_deliveries\tbounce_permanent\t24\tboolean\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tbounced_at\t23\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tclient_id\t5\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tcomplained_at\t25\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tcounted_at\t18\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tcreated_at\t2\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tdelivered_at\t22\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tdropped_at\t26\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\texpires_at\t17\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tfingerprint\t11\tbytea\t\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tlast_error\t27\tcharacter varying\t255\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tlease_until\t16\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tmessage_id\t3\tcharacter varying\t64\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tnext_attempt_at\t14\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tprovider\t19\tcharacter varying\t16\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tprovider_message_id\t20\tcharacter varying\t255\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\treason\t13\tcharacter varying\t32\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\trecipient\t8\tcharacter varying\t254\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\trecipient_lower\t9\tcharacter varying\t254\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\trole\t10\tcharacter varying\t3\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tsent_at\t21\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_deliveries\tstatus\t12\tcharacter varying\t16\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tsubdomain\t7\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\ttype_id\t6\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_deliveries\tupdated_at\t28\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_domains\tchecked_at\t9\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_domains\tclient_id\t3\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_domains\tcreated_at\t11\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_domains\tcreated_by\t13\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_domains\tdns_records\t7\tjsonb\t\t\tNO\t'[]'::jsonb\tNO",
            "COLUMN\tmail_domains\tdomain\t2\tcharacter varying\t253\t\tNO\t\tNO",
            "COLUMN\tmail_domains\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_domains\townership_token\t4\tcharacter varying\t64\t\tNO\t\tNO",
            "COLUMN\tmail_domains\townership_verified_at\t5\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_domains\tprovider_status\t8\tjsonb\t\t\tNO\t'{}'::jsonb\tNO",
            "COLUMN\tmail_domains\tstatus\t6\tcharacter varying\t16\t\tNO\t\tNO",
            "COLUMN\tmail_domains\tupdated_at\t12\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_domains\tverified_at\t10\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_ingest_keys\tapplication_id\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_ingest_keys\tclient_key\t3\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_ingest_keys\tcreated_at\t6\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_ingest_keys\tkey\t4\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_ingest_keys\tkind\t2\tcharacter varying\t3\t\tNO\t\tNO",
            "COLUMN\tmail_ingest_keys\tmessage_id\t5\tcharacter varying\t64\t\tNO\t\tNO",
            "COLUMN\tmail_limits\taction\t10\tcharacter varying\t8\t\tNO\t'DROP'::character varying\tNO",
            "COLUMN\tmail_limits\tapplication_id\t4\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_limits\tclient_id\t3\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_limits\tcreated_at\t11\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_limits\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_limits\tlevel\t2\tcharacter varying\t16\t\tNO\t\tNO",
            "COLUMN\tmail_limits\tper_day\t8\tbigint\t\t64\tYES\t\tNO",
            "COLUMN\tmail_limits\tper_hour\t7\tbigint\t\t64\tYES\t\tNO",
            "COLUMN\tmail_limits\tper_month\t9\tbigint\t\t64\tYES\t\tNO",
            "COLUMN\tmail_limits\tsubdomain\t5\tcharacter varying\t100\t\tYES\t\tNO",
            "COLUMN\tmail_limits\ttype_id\t6\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_limits\tupdated_at\t12\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_limits\tupdated_by\t13\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_messages\tapplication_code\t4\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_messages\tapplication_id\t3\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_messages\tbodies_removed_at\t18\ttimestamp with time zone\t\t\tYES\t\tNO",
            "COLUMN\tmail_messages\tclient_id\t5\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_messages\tcorrelation_id\t15\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_messages\tcreated_at\t2\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_messages\texpires_at\t17\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_messages\theaders\t13\tjsonb\t\t\tYES\t\tNO",
            "COLUMN\tmail_messages\thtml_body\t12\ttext\t\t\tYES\t\tNO",
            "COLUMN\tmail_messages\tid\t1\tcharacter varying\t64\t\tNO\t\tNO",
            "COLUMN\tmail_messages\tidempotency_key\t16\tcharacter varying\t100\t\tYES\t\tNO",
            "COLUMN\tmail_messages\treceived_by\t19\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_messages\treference\t14\tcharacter varying\t255\t\tYES\t\tNO",
            "COLUMN\tmail_messages\treply_to\t9\tcharacter varying\t254\t\tYES\t\tNO",
            "COLUMN\tmail_messages\tsender_code\t8\tcharacter varying\t64\t\tYES\t\tNO",
            "COLUMN\tmail_messages\tsubject\t10\tcharacter varying\t255\t\tNO\t\tNO",
            "COLUMN\tmail_messages\ttext_body\t11\ttext\t\t\tYES\t\tNO",
            "COLUMN\tmail_messages\ttype_code\t7\tcharacter varying\t255\t\tNO\t\tNO",
            "COLUMN\tmail_messages\ttype_id\t6\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_pauses\tapplication_id\t2\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_pauses\tclient_id\t3\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_pauses\tcreated_at\t6\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_pauses\tcreated_by\t7\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_pauses\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_pauses\treason\t5\tcharacter varying\t16\t\tNO\t\tNO",
            "COLUMN\tmail_pauses\ttype_id\t4\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_senders\tapplication_id\t2\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_senders\tclient_id\t3\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_senders\tcode\t4\tcharacter varying\t64\t\tNO\t\tNO",
            "COLUMN\tmail_senders\tcreated_at\t8\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_senders\tdisplay_name\t6\tcharacter varying\t100\t\tYES\t\tNO",
            "COLUMN\tmail_senders\tdomain_id\t7\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_senders\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_senders\tlocal_part\t5\tcharacter varying\t64\t\tNO\t\tNO",
            "COLUMN\tmail_senders\tupdated_at\t9\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_senders\tupdated_by\t10\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_suppressions\taddress_lower\t3\tcharacter varying\t254\t\tNO\t\tNO",
            "COLUMN\tmail_suppressions\tclient_key\t2\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_suppressions\tcreated_at\t7\ttimestamp with time zone\t\t\tNO\t\tNO",
            "COLUMN\tmail_suppressions\tdelivery_id\t6\tcharacter varying\t17\t\tYES\t\tNO",
            "COLUMN\tmail_suppressions\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_suppressions\tprovider\t5\tcharacter varying\t16\t\tYES\t\tNO",
            "COLUMN\tmail_suppressions\treason\t4\tcharacter varying\t16\t\tNO\t\tNO",
            "COLUMN\tmail_types\taggregate\t6\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_types\tapplication_code\t4\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_types\tapplication_id\t3\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_types\tcode\t2\tcharacter varying\t255\t\tNO\t\tNO",
            "COLUMN\tmail_types\tcreated_at\t14\ttimestamp with time zone\t\t\tNO\tnow()\tNO",
            "COLUMN\tmail_types\tdeclared_repeat_window_seconds\t10\tinteger\t\t32\tNO\t\tNO",
            "COLUMN\tmail_types\tdescription\t9\tcharacter varying\t1000\t\tYES\t\tNO",
            "COLUMN\tmail_types\tessential\t12\tboolean\t\t\tNO\tfalse\tNO",
            "COLUMN\tmail_types\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_types\tmessage_name\t7\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_types\tmeter_id\t13\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\tmail_types\tname\t8\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_types\trepeat_window_seconds\t11\tinteger\t\t32\tYES\t\tNO",
            "COLUMN\tmail_types\tsubdomain\t5\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\tmail_types\tupdated_at\t15\ttimestamp with time zone\t\t\tNO\tnow()\tNO",
            "CONSTRAINT\tmail_app_settings\tmail_app_settings_pkey\tp\tPRIMARY KEY (application_id)",
            "CONSTRAINT\tmail_deliveries\tchk_mail_deliveries_role\tc\tCHECK (((role) = ANY (ARRAY['TO', 'CC', 'BCC'])))",
            "CONSTRAINT\tmail_deliveries\tchk_mail_deliveries_status\tc\tCHECK (((status) = ANY (ARRAY['PENDING', 'HELD', 'SENDING', 'SENT', 'DELIVERED', 'BOUNCED', 'COMPLAINED', 'DROPPED'])))",
            "CONSTRAINT\tmail_deliveries\tmail_deliveries_pkey\tp\tPRIMARY KEY (id, created_at)",
            "CONSTRAINT\tmail_domains\tchk_mail_domains_status\tc\tCHECK (((status) = ANY (ARRAY['PENDING', 'VERIFIED'])))",
            "CONSTRAINT\tmail_domains\tmail_domains_pkey\tp\tPRIMARY KEY (id)",
            "CONSTRAINT\tmail_ingest_keys\tchk_mail_ingest_keys_kind\tc\tCHECK (((kind) = ANY (ARRAY['ID', 'KEY'])))",
            "CONSTRAINT\tmail_ingest_keys\tmail_ingest_keys_pkey\tp\tPRIMARY KEY (application_id, kind, client_key, key)",
            "CONSTRAINT\tmail_limits\tchk_mail_limits_action\tc\tCHECK (((action) = ANY (ARRAY['DROP', 'HOLD'])))",
            "CONSTRAINT\tmail_limits\tchk_mail_limits_level\tc\tCHECK (((level) = ANY (ARRAY['CLIENT', 'APPLICATION', 'SUBDOMAIN', 'TYPE'])))",
            "CONSTRAINT\tmail_limits\tchk_mail_limits_window\tc\tCHECK (((per_hour IS NOT NULL) OR (per_day IS NOT NULL) OR (per_month IS NOT NULL)))",
            "CONSTRAINT\tmail_limits\tmail_limits_pkey\tp\tPRIMARY KEY (id)",
            "CONSTRAINT\tmail_messages\tmail_messages_pkey\tp\tPRIMARY KEY (id, created_at)",
            "CONSTRAINT\tmail_pauses\tchk_mail_pauses_reason\tc\tCHECK (((reason) = ANY (ARRAY['OPERATOR', 'SURGE'])))",
            "CONSTRAINT\tmail_pauses\tmail_pauses_pkey\tp\tPRIMARY KEY (id)",
            "CONSTRAINT\tmail_senders\tmail_senders_pkey\tp\tPRIMARY KEY (id)",
            "CONSTRAINT\tmail_suppressions\tchk_mail_suppressions_reason\tc\tCHECK (((reason) = ANY (ARRAY['BOUNCE', 'COMPLAINT'])))",
            "CONSTRAINT\tmail_suppressions\tmail_suppressions_pkey\tp\tPRIMARY KEY (id)",
            "CONSTRAINT\tmail_types\tchk_mail_types_declared_window\tc\tCHECK (((declared_repeat_window_seconds >= 0) AND (declared_repeat_window_seconds <= 86400)))",
            "CONSTRAINT\tmail_types\tchk_mail_types_window\tc\tCHECK (((repeat_window_seconds IS NULL) OR ((repeat_window_seconds >= 0) AND (repeat_window_seconds <= 86400))))",
            "CONSTRAINT\tmail_types\tmail_types_pkey\tp\tPRIMARY KEY (id)",
            "INDEX\tmail_app_settings\tmail_app_settings_pkey\tCREATE UNIQUE INDEX mail_app_settings_pkey ON public.mail_app_settings USING btree (application_id)\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_created\tCREATE INDEX idx_mail_deliveries_created ON ONLY public.mail_deliveries USING btree (application_id, created_at DESC)\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_due\tCREATE INDEX idx_mail_deliveries_due ON ONLY public.mail_deliveries USING btree (next_attempt_at) WHERE ((status) = ANY (ARRAY['PENDING', 'HELD']))\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_fingerprint\tCREATE INDEX idx_mail_deliveries_fingerprint ON ONLY public.mail_deliveries USING btree (fingerprint, counted_at)\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_leased\tCREATE INDEX idx_mail_deliveries_leased ON ONLY public.mail_deliveries USING btree (lease_until) WHERE ((status) = 'SENDING')\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_message\tCREATE INDEX idx_mail_deliveries_message ON ONLY public.mail_deliveries USING btree (message_id)\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_provider_message\tCREATE INDEX idx_mail_deliveries_provider_message ON ONLY public.mail_deliveries USING btree (provider_message_id) WHERE (provider_message_id IS NOT NULL)\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_recipient\tCREATE INDEX idx_mail_deliveries_recipient ON ONLY public.mail_deliveries USING btree (application_id, client_id, recipient_lower, counted_at)\ttrue",
            "INDEX\tmail_deliveries\tidx_mail_deliveries_type_counted\tCREATE INDEX idx_mail_deliveries_type_counted ON ONLY public.mail_deliveries USING btree (type_id, client_id, counted_at)\ttrue",
            "INDEX\tmail_deliveries\tmail_deliveries_pkey\tCREATE UNIQUE INDEX mail_deliveries_pkey ON ONLY public.mail_deliveries USING btree (id, created_at)\ttrue",
            "INDEX\tmail_domains\tidx_mail_domains_client\tCREATE INDEX idx_mail_domains_client ON public.mail_domains USING btree (client_id)\ttrue",
            "INDEX\tmail_domains\tmail_domains_pkey\tCREATE UNIQUE INDEX mail_domains_pkey ON public.mail_domains USING btree (id)\ttrue",
            "INDEX\tmail_domains\tuq_mail_domains_domain\tCREATE UNIQUE INDEX uq_mail_domains_domain ON public.mail_domains USING btree (domain)\ttrue",
            "INDEX\tmail_ingest_keys\tidx_mail_ingest_keys_created\tCREATE INDEX idx_mail_ingest_keys_created ON public.mail_ingest_keys USING btree (created_at)\ttrue",
            "INDEX\tmail_ingest_keys\tmail_ingest_keys_pkey\tCREATE UNIQUE INDEX mail_ingest_keys_pkey ON public.mail_ingest_keys USING btree (application_id, kind, client_key, key)\ttrue",
            "INDEX\tmail_limits\tmail_limits_pkey\tCREATE UNIQUE INDEX mail_limits_pkey ON public.mail_limits USING btree (id)\ttrue",
            "INDEX\tmail_limits\tuq_mail_limits_scope\tCREATE UNIQUE INDEX uq_mail_limits_scope ON public.mail_limits USING btree (level, COALESCE(client_id, ''), COALESCE(application_id, ''), COALESCE(subdomain, ''), COALESCE(type_id, ''))\ttrue",
            "INDEX\tmail_messages\tidx_mail_messages_application\tCREATE INDEX idx_mail_messages_application ON ONLY public.mail_messages USING btree (application_id, client_id, created_at)\ttrue",
            "INDEX\tmail_messages\tidx_mail_messages_bodies\tCREATE INDEX idx_mail_messages_bodies ON ONLY public.mail_messages USING btree (created_at) WHERE (bodies_removed_at IS NULL)\ttrue",
            "INDEX\tmail_messages\tidx_mail_messages_reference\tCREATE INDEX idx_mail_messages_reference ON ONLY public.mail_messages USING btree (reference, created_at)\ttrue",
            "INDEX\tmail_messages\tmail_messages_pkey\tCREATE UNIQUE INDEX mail_messages_pkey ON ONLY public.mail_messages USING btree (id, created_at)\ttrue",
            "INDEX\tmail_pauses\tmail_pauses_pkey\tCREATE UNIQUE INDEX mail_pauses_pkey ON public.mail_pauses USING btree (id)\ttrue",
            "INDEX\tmail_pauses\tuq_mail_pauses_scope\tCREATE UNIQUE INDEX uq_mail_pauses_scope ON public.mail_pauses USING btree (application_id, COALESCE(client_id, ''), COALESCE(type_id, ''))\ttrue",
            "INDEX\tmail_senders\tidx_mail_senders_domain\tCREATE INDEX idx_mail_senders_domain ON public.mail_senders USING btree (domain_id)\ttrue",
            "INDEX\tmail_senders\tmail_senders_pkey\tCREATE UNIQUE INDEX mail_senders_pkey ON public.mail_senders USING btree (id)\ttrue",
            "INDEX\tmail_senders\tuq_mail_senders_code\tCREATE UNIQUE INDEX uq_mail_senders_code ON public.mail_senders USING btree (application_id, COALESCE(client_id, ''), code)\ttrue",
            "INDEX\tmail_suppressions\tmail_suppressions_pkey\tCREATE UNIQUE INDEX mail_suppressions_pkey ON public.mail_suppressions USING btree (id)\ttrue",
            "INDEX\tmail_suppressions\tuq_mail_suppressions_address\tCREATE UNIQUE INDEX uq_mail_suppressions_address ON public.mail_suppressions USING btree (client_key, address_lower)\ttrue",
            "INDEX\tmail_types\tidx_mail_types_application\tCREATE INDEX idx_mail_types_application ON public.mail_types USING btree (application_id)\ttrue",
            "INDEX\tmail_types\tmail_types_pkey\tCREATE UNIQUE INDEX mail_types_pkey ON public.mail_types USING btree (id)\ttrue",
            "INDEX\tmail_types\tuq_mail_types_code\tCREATE UNIQUE INDEX uq_mail_types_code ON public.mail_types USING btree (code)\ttrue",
            "TABLE\tmail_app_settings\tr\t",
            "TABLE\tmail_deliveries\tp\tRANGE (created_at)",
            "TABLE\tmail_domains\tr\t",
            "TABLE\tmail_ingest_keys\tr\t",
            "TABLE\tmail_limits\tr\t",
            "TABLE\tmail_messages\tp\tRANGE (created_at)",
            "TABLE\tmail_pauses\tr\t",
            "TABLE\tmail_senders\tr\t",
            "TABLE\tmail_suppressions\tr\t",
            "TABLE\tmail_types\tr\t");

    /// A line of one of Go 151 to 155's tables (not this port's own `mail_outbox`).
    static boolean isMailLine(String fingerprintLine) {
        String[] fields = fingerprintLine.split("\t", -1);
        return fields.length > 1 && fields[1].startsWith("mail_") && !fields[1].startsWith("mail_outbox");
    }

    static boolean isClientLifecycleLine(String fingerprintLine) {
        String[] fields = fingerprintLine.split("\t", -1);
        return fields.length > 1 && fields[1].startsWith("app_client_lifecycle_revision");
    }

    /// V57 and V59 (Go `170_oauth_resources.sql` and `172_oidc_login_state_resource.sql`, statement
    /// for statement) create `oauth_resources` with its two indexes and add `oauth_resource` to
    /// `oauth_oidc_login_states`; V58 (Go 171) is data only. The fixture predates them: named and
    /// exact, and any other change to those objects still fails. Drop the list when the fixture is
    /// next re-captured from a Go database at 172 or later.
    static final List<String> OAUTH_RESOURCE_LINES_GO_170_172 = List.of(
            "COLUMN\toauth_oidc_login_states\toauth_resource\t19\tcharacter varying\t1000\t\tYES\t\tNO",
            "COLUMN\toauth_resources\tapplication_code\t4\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\toauth_resources\tapplication_id\t3\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\toauth_resources\tcreated_at\t6\ttimestamp with time zone\t\t\tNO\tnow()\tNO",
            "COLUMN\toauth_resources\tid\t1\tcharacter varying\t17\t\tNO\t\tNO",
            "COLUMN\toauth_resources\tname\t5\tcharacter varying\t100\t\tNO\t\tNO",
            "COLUMN\toauth_resources\tupdated_at\t7\ttimestamp with time zone\t\t\tNO\tnow()\tNO",
            "COLUMN\toauth_resources\turi\t2\tcharacter varying\t500\t\tNO\t\tNO",
            "CONSTRAINT\toauth_resources\toauth_resources_pkey\tp\tPRIMARY KEY (id)",
            "INDEX\toauth_resources\tidx_oauth_resources_application\tCREATE INDEX idx_oauth_resources_application ON public.oauth_resources USING btree (application_id)\ttrue",
            "INDEX\toauth_resources\toauth_resources_pkey\tCREATE UNIQUE INDEX oauth_resources_pkey ON public.oauth_resources USING btree (id)\ttrue",
            "INDEX\toauth_resources\tuq_oauth_resources_uri\tCREATE UNIQUE INDEX uq_oauth_resources_uri ON public.oauth_resources USING btree (uri)\ttrue",
            "TABLE\toauth_resources\tr\t");

    static boolean isOauthResourceLine(String fingerprintLine) {
        String[] fields = fingerprintLine.split("\t", -1);
        return fields.length > 1 && "oauth_resources".equals(fields[1]);
    }

    static boolean isPayloadTableLine(String fingerprintLine) {
        String[] fields = fingerprintLine.split("\t", -1);
        return fields.length > 1 && "msg_payloads".equals(fields[1]);
    }

    static boolean isArchiveTableLine(String fingerprintLine) {
        String[] fields = fingerprintLine.split("\t", -1);
        return fields.length > 1 && ARCHIVE_TABLE_GO_071.equals(fields[1]);
    }

    /// V21 created `msg_dispatch_queue` and V23 (Go 068, dispatch step 4) drops it again: the table is NOT in the
    /// Java schema and was never in the Go fixture, so no allowance remains — only the assertion that it is gone.
    static final String DISPATCH_QUEUE_TABLE = "msg_dispatch_queue";

    static boolean isDispatchQueueLine(String fingerprintLine) {
        String[] fields = fingerprintLine.split("\t", -1);
        return fields.length > 1 && DISPATCH_QUEUE_TABLE.equals(fields[1]);
    }

    static final String DIVERGENT_CONSTRAINT_TABLE = "msg_subscriptions";
    static final String DIVERGENT_CONSTRAINT_NAME = "chk_msg_subscriptions_source";
    static final String DIVERGENT_CONSTRAINT_JAVA_DEF =
            "CHECK (((source) = ANY (ARRAY['CODE', 'API', 'UI', 'FUNCTION'])))";

    /// True for the one `CONSTRAINT` line named by
    /// [#DIVERGENT_CONSTRAINT_TABLE]/[#DIVERGENT_CONSTRAINT_NAME] — matched
    /// by table and constraint name only, never by definition, so this
    /// still finds Go's un-widened line to exclude it from the strict
    /// comparison too.
    static boolean isDivergentConstraintLine(String line) {
        String[] fields = line.split("\t", -1);
        return fields.length >= 3 && "CONSTRAINT".equals(fields[0])
                && DIVERGENT_CONSTRAINT_TABLE.equals(fields[1]) && DIVERGENT_CONSTRAINT_NAME.equals(fields[2]);
    }

    /// Every constraint and index is named explicitly, starting with its table's
    /// name or `idx_<table>_` (V8, V13); a line is Java-only iff its own table
    /// column is a Java-only table, or — for a CONSTRAINT/INDEX row specifically
    /// — its object-name column (conname / indexname) starts with `<table>_` or
    /// `idx_<table>_` for one of them. Field positions, from
    /// [SchemaFingerprint#compute]: TABLE/COLUMN/SEQUENCE rows carry the
    /// table/relation name at index 1 and have no separate object-name column;
    /// CONSTRAINT and INDEX rows carry the table name at index 1 and the
    /// constraint/index name at index 2. A plain substring `contains` (the
    /// previous implementation) would also hide a Go table whose name merely
    /// *contains* a Java-only table's name, or a Go index whose name merely
    /// contains `idx_<table>_` as an interior substring rather than a prefix
    /// (§8 M17) — this splits on tab and checks exact field equality / prefix
    /// instead.
    static boolean isJavaOnly(String fingerprintLine) {
        String[] fields = fingerprintLine.split("\t", -1);
        if (fields.length < 2) {
            return false;
        }
        String kind = fields[0];
        String table = fields[1];
        boolean hasObjectName = fields.length > 2 && ("CONSTRAINT".equals(kind) || "INDEX".equals(kind));
        String objectName = hasObjectName ? fields[2] : null;
        for (String javaOnlyTable : JAVA_ONLY_TABLES) {
            if (table.equals(javaOnlyTable)) {
                return true;
            }
            if (objectName != null
                    && (objectName.startsWith(javaOnlyTable + "_") || objectName.startsWith("idx_" + javaOnlyTable + "_"))) {
                return true;
            }
        }
        return false;
    }

    @Test
    void javaMigratedSchemaMatchesGoSchemaFingerprint() throws Exception {
        DataSource ds = TestPg.newDatabase("fingerprint_java");
        Migrator.migrate(ds);
        String actual = SchemaFingerprint.compute(ds);

        String expected;
        try (InputStream in = getClass().getResourceAsStream(FIXTURE)) {
            assertThat(in).as("fixture %s (regenerate with -Dfc.regenerateFingerprint=true)", FIXTURE).isNotNull();
            expected = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> javaLines = actual.lines().filter(l -> !isJavaOnly(l)).toList();

        // The one named, exact divergent-constraint allowance (function-invocation.md
        // §4.1): assert the Java line is exactly the widened definition — not "any
        // definition" (a blanket-ignore mutant) — before excluding it from the
        // otherwise-exact comparison against Go.
        var actualDivergent = javaLines.stream().filter(SchemaFingerprintTest::isDivergentConstraintLine).toList();
        assertThat(actualDivergent).as("exactly one divergent-constraint line").hasSize(1);
        assertThat(actualDivergent.getFirst())
                .as("the divergent constraint is widened to exactly the Java definition, nothing else")
                .endsWith(DIVERGENT_CONSTRAINT_JAVA_DEF);

        // The one named, exact divergent-column allowance (V18): aud_logs.entity_id is
        // widened 17 -> 100 so a sync rollup's audit row (entity id = the application
        // code) fits. Asserted exactly, then compared as Go's line — any other change
        // to that column still fails.
        assertThat(javaLines).as("aud_logs.entity_id widened by V18, exactly").contains(WIDENED_COLUMN_JAVA);
        javaLines = javaLines.stream().map(l -> l.equals(WIDENED_COLUMN_JAVA) ? WIDENED_COLUMN_GO : l).toList();

        // The named, exact index allowance (V20 = Go 065 and V22 = Go 067, which the fixture
        // predates): Java has exactly the one new index and none of the fixture's three, nor
        // any of the partial indexes V20 added and V22 dropped.
        assertThat(javaLines).as("msg_dispatch_jobs indexes after V22, exactly")
                .containsAll(SCHEDULER_INDEXES_V22)
                .doesNotContainAnyElementsOf(SCHEDULER_INDEXES_GO_057)
                .doesNotContainAnyElementsOf(SCHEDULER_INDEXES_V20);
        assertThat(expected.lines().toList()).as("the fixture predates Go 065").containsAll(SCHEDULER_INDEXES_GO_057);

        // V21's table was retired by V23: neither side has it.
        assertThat(javaLines.stream().filter(SchemaFingerprintTest::isDispatchQueueLine).toList())
                .as("msg_dispatch_queue is retired").isEmpty();
        assertThat(expected.lines().filter(SchemaFingerprintTest::isDispatchQueueLine).toList())
                .as("the fixture predates the table").isEmpty();

        // V26's table (Go 071), which the fixture predates: exactly Go's lines.
        assertThat(javaLines.stream().filter(SchemaFingerprintTest::isArchiveTableLine).toList())
                .as("msg_subscription_event_types_archive as Go 071 creates it, exactly")
                .containsExactlyInAnyOrderElementsOf(ARCHIVE_TABLE_LINES_GO_071);
        assertThat(expected.lines().filter(SchemaFingerprintTest::isArchiveTableLine).toList())
                .as("the fixture predates Go 071").isEmpty();

        // V30's column and index (Go 078), which the fixture predates: exactly Go's two lines.
        assertThat(javaLines).as("msg_dispatch_pools.application_id and its index as Go 078 creates them, exactly")
                .containsAll(DISPATCH_POOL_OWNER_LINES_GO_078);
        assertThat(expected.lines().toList()).as("the fixture predates Go 078")
                .doesNotContainAnyElementsOf(DISPATCH_POOL_OWNER_LINES_GO_078);

        // V34's column and V35's table (Go 082, 099), which the fixture predates: exactly Go's lines.
        assertThat(javaLines).as("msg_dispatch_jobs.connection_id and msg_dispatch_job_keys as Go 082 and 099 create them, exactly")
                .containsAll(DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099);
        assertThat(javaLines.stream().filter(l -> l.split("\t", -1).length > 1 && "msg_dispatch_job_keys".equals(l.split("\t", -1)[1])).toList())
                .as("msg_dispatch_job_keys has no line beyond Go 099's")
                .containsExactlyInAnyOrderElementsOf(DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099.stream()
                        .filter(l -> l.contains("\tmsg_dispatch_job_keys\t")).toList());
        assertThat(expected.lines().toList()).as("the fixture predates Go 082 and 099")
                .doesNotContainAnyElementsOf(DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099);

        // V36's dropped foreign keys (Go 114), which the fixture predates: Java has none of them, the fixture all.
        assertThat(javaLines).as("the transactional foreign keys V36 drops, exactly")
                .doesNotContainAnyElementsOf(FOREIGN_KEYS_DROPPED_GO_114);
        assertThat(expected.lines().toList()).as("the fixture predates Go 114").containsAll(FOREIGN_KEYS_DROPPED_GO_114);

        // V37's table and columns (Go 122), which the fixture predates: exactly Go's lines.
        assertThat(javaLines).as("msg_payloads and the three payload_id columns as Go 122 creates them, exactly")
                .containsAll(PAYLOAD_TABLE_LINES_GO_122);
        assertThat(javaLines.stream().filter(SchemaFingerprintTest::isPayloadTableLine).toList())
                .as("msg_payloads has no line beyond Go 122's")
                .containsExactlyInAnyOrderElementsOf(PAYLOAD_TABLE_LINES_GO_122.stream()
                        .filter(SchemaFingerprintTest::isPayloadTableLine).toList());
        assertThat(expected.lines().toList()).as("the fixture predates Go 122")
                .doesNotContainAnyElementsOf(PAYLOAD_TABLE_LINES_GO_122);

        // V49 and V50 (Go 137 and 138), which the fixture predates: exactly Go's lines.
        assertThat(javaLines).as("the revision table, its sequence and the audience column as Go 137 and 138 make them")
                .containsAll(CLIENT_LIFECYCLE_LINES_GO_137_138);
        assertThat(javaLines.stream().filter(SchemaFingerprintTest::isClientLifecycleLine).toList())
                .as("the revision table and its sequence have no line beyond Go 137's")
                .containsExactlyInAnyOrderElementsOf(CLIENT_LIFECYCLE_LINES_GO_137_138.stream()
                        .filter(SchemaFingerprintTest::isClientLifecycleLine).toList());
        assertThat(expected.lines().toList()).as("the fixture predates Go 137")
                .doesNotContainAnyElementsOf(CLIENT_LIFECYCLE_LINES_GO_137_138);

        // V52..V56 (Go 151 to 155), which the fixture predates: exactly Go's lines.
        assertThat(javaLines.stream().filter(SchemaFingerprintTest::isMailLine).toList())
                .as("the mail tables as Go 151 to 155 make them, exactly")
                .containsExactlyInAnyOrderElementsOf(MAIL_LINES_GO_151_155);
        assertThat(expected.lines().toList()).as("the fixture predates Go 151")
                .doesNotContainAnyElementsOf(MAIL_LINES_GO_151_155);
        // V57 and V59 (Go 170 and 172), which the fixture predates: exactly Go's lines.
        assertThat(javaLines).as("oauth_resources and the login state's resource column as Go 170 and 172 make them")
                .containsAll(OAUTH_RESOURCE_LINES_GO_170_172);
        assertThat(javaLines.stream().filter(SchemaFingerprintTest::isOauthResourceLine).toList())
                .as("oauth_resources has no line beyond Go 170's")
                .containsExactlyInAnyOrderElementsOf(OAUTH_RESOURCE_LINES_GO_170_172.stream()
                        .filter(SchemaFingerprintTest::isOauthResourceLine).toList());
        assertThat(expected.lines().toList()).as("the fixture predates Go 170")
                .doesNotContainAnyElementsOf(OAUTH_RESOURCE_LINES_GO_170_172);

        // V41..V47's tables (Go 088 to 097 and 114), which the fixture predates: exactly the lines
        // Go's own migrations make on the fixture (IngestionSchemaAdoptionTest), and no ing_ line in
        // the fixture. Drop this when the fixture is next re-captured from a Go database at 114 or later.
        assertThat(IngestionSchemaAdoptionTest.ingLines(String.join("\n", javaLines)))
                .as("the ing_ tables as Go's migrations make them, exactly")
                .containsExactlyInAnyOrderElementsOf(IngestionSchemaAdoptionTest.goIngestionLines());
        assertThat(IngestionSchemaAdoptionTest.ingLines(expected)).as("the fixture predates Go 088").isEmpty();

        var javaLinesExceptDivergent = javaLines.stream().filter(l -> !isDivergentConstraintLine(l))
                .filter(l -> !IngestionSchemaAdoptionTest.isIngLine(l))
                .filter(l -> !isArchiveTableLine(l))
                .filter(l -> !DISPATCH_JOB_CONNECTION_AND_KEYS_LINES_GO_082_099.contains(l))
                .filter(l -> !PAYLOAD_TABLE_LINES_GO_122.contains(l))
                .filter(l -> !CLIENT_LIFECYCLE_LINES_GO_137_138.contains(l))
                .filter(l -> !MAIL_LINES_GO_151_155.contains(l))
                .filter(l -> !OAUTH_RESOURCE_LINES_GO_170_172.contains(l))
                .filter(l -> !DISPATCH_POOL_OWNER_LINES_GO_078.contains(l))
                .filter(l -> !SCHEDULER_INDEXES_V22.contains(l)).toList();
        var expectedLinesExceptDivergent = expected.lines().filter(l -> !isDivergentConstraintLine(l))
                .filter(l -> !SCHEDULER_INDEXES_GO_057.contains(l))
                .filter(l -> !FOREIGN_KEYS_DROPPED_GO_114.contains(l)).toList();
        assertThat(javaLinesExceptDivergent)
                .as("schema fingerprint: Java-migrated vs Go (src/test/resources/db/go-schema-fingerprint.txt), Java-only tables %s removed, the one divergent constraint line excluded", JAVA_ONLY_TABLES)
                .containsExactlyElementsOf(expectedLinesExceptDivergent);
        assertThat(actual.lines().filter(SchemaFingerprintTest::isJavaOnly).count())
                .as("every declared Java-only table is actually in the Java schema")
                .isGreaterThan(0);
    }

    /// §8 M17: the filter hides exactly the declared Java-only objects — a Go
    /// table whose name merely *contains* a Java-only table's name (rather than
    /// equalling it), or a Go index whose name merely contains `idx_<table>_`
    /// as an interior substring (rather than starting with it), must NOT be
    /// hidden; the real fn_ and mail_outbox lines must be.
    @Test
    void isJavaOnlyHidesExactlyTheDeclaredObjectsNotMereSubstringMatches() {
        // A hypothetical Go table whose name merely CONTAINS "fn_hosts" —
        // must not be hidden by a table so much as substring-matching it.
        assertThat(isJavaOnly("TABLE\txfn_hosts_archive\tr\t")).isFalse();
        assertThat(isJavaOnly("COLUMN\txfn_hosts_archive\tid\t1\tcharacter varying\t17\t\tNO\t\tNO")).isFalse();
        assertThat(isJavaOnly("CONSTRAINT\txfn_hosts_archive\txfn_hosts_archive_pkey\tp\tPRIMARY KEY (id)")).isFalse();
        // A hypothetical index on some OTHER Go table whose name merely
        // contains "fn_hosts" as an interior substring, not a prefix.
        assertThat(isJavaOnly("INDEX\tother_table\tidx_other_fn_hosts_x\tCREATE INDEX ...\ttrue")).isFalse();

        // The real fn_hosts table and its named index/constraints ARE hidden.
        assertThat(isJavaOnly("TABLE\tfn_hosts\tr\t")).isTrue();
        assertThat(isJavaOnly("COLUMN\tfn_hosts\tpool\t2\tcharacter varying\t63\t\tNO\t\tNO")).isTrue();
        assertThat(isJavaOnly("CONSTRAINT\tfn_hosts\tfn_hosts_pkey\tp\tPRIMARY KEY (id)")).isTrue();
        assertThat(isJavaOnly(
                "INDEX\tfn_hosts\tidx_fn_hosts_pool_last_heartbeat\tCREATE INDEX idx_fn_hosts_pool_last_heartbeat ON public.fn_hosts USING btree (pool, last_heartbeat)\ttrue"))
                .isTrue();

        // fn_trigger_objects (V13, function-invocation.md §4) is hidden exactly.
        assertThat(isJavaOnly("TABLE\tfn_trigger_objects\tr\t")).isTrue();
        assertThat(isJavaOnly("CONSTRAINT\tfn_trigger_objects\tfn_trigger_objects_pkey\tp\tPRIMARY KEY (function_id, kind, trigger_key)")).isTrue();
        assertThat(isJavaOnly("TABLE\txfn_trigger_objects_archive\tr\t")).isFalse();

        // mail_outbox keeps passing.
        assertThat(isJavaOnly("TABLE\tmail_outbox\tr\t")).isTrue();
        assertThat(isJavaOnly("CONSTRAINT\tmail_outbox\tmail_outbox_pkey\tp\tPRIMARY KEY (id)")).isTrue();
        assertThat(isJavaOnly(
                "INDEX\tmail_outbox\tidx_mail_outbox_status_next_attempt_at\tCREATE INDEX idx_mail_outbox_status_next_attempt_at ON public.mail_outbox USING btree (status, next_attempt_at)\ttrue"))
                .isTrue();
    }

    /// `normalizeConstraintDef` must canonicalise INDEX rows (a partial
    /// index's `WHERE` clause) the same way it already does CONSTRAINT rows
    /// — Postgres 18.4 vs 18.6 spell an `ANY (ARRAY[...])` predicate
    /// differently (`idx_dispatch_jobs_blocked_groups`,
    /// `idx_msg_scheduled_job_instances_active`): one casts the whole
    /// literal array once, the other casts each element. Both spellings of
    /// the same predicate must normalise to one identical string.
    @Test
    void normalizeConstraintDefCanonicalisesBothIndexArrayCastSpellings() {
        String elementWiseCast =
                "((status)::text = ANY (ARRAY[('FAILED'::character varying)::text, ('ERROR'::character varying)::text]))";
        String wholeArrayCast =
                "((status)::text = ANY ((ARRAY['FAILED'::character varying, 'ERROR'::character varying])::text[]))";

        String normalizedElementWise = SchemaFingerprint.normalizeConstraintDef(elementWiseCast);
        String normalizedWholeArray = SchemaFingerprint.normalizeConstraintDef(wholeArrayCast);

        assertThat(normalizedElementWise)
                .as("both spellings of the same predicate normalise to one canonical string")
                .isEqualTo(normalizedWholeArray);
        // Pin the actual shape too, not just their mutual equality — two
        // spellings could otherwise both be normalised into some OTHER
        // shared but wrong string and this assertion would still pass.
        assertThat(normalizedElementWise).isEqualTo("((status) = ANY (ARRAY['FAILED', 'ERROR']))");
    }

    /// Regenerates the fixture from `db/go-schema.sql` loaded into a fresh
    /// embedded database. Run with:
    ///
    ///     mvn -pl server -Dtest=SchemaFingerprintTest -Dfc.regenerateFingerprint=true test
    @Test
    @EnabledIfSystemProperty(named = "fc.regenerateFingerprint", matches = "true")
    void regenerateFixture() throws Exception {
        DataSource ds = TestPg.newDatabase("fingerprint_go");
        GoSchema.load(ds);
        String fingerprint = SchemaFingerprint.compute(ds);
        Files.createDirectories(FIXTURE_PATH.getParent());
        Files.writeString(FIXTURE_PATH, fingerprint, StandardCharsets.UTF_8);
        assertThat(fingerprint).isNotBlank();
    }
}
