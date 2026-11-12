package io.flowcatalyst.platform.principal;

import static io.flowcatalyst.db.generated.Tables.IAM_MFA_EMAIL_PINS;
import static io.flowcatalyst.db.generated.Tables.IAM_MFA_TRUSTED_DEVICES;
import static io.flowcatalyst.db.generated.Tables.IAM_PRINCIPALS;
import static io.flowcatalyst.db.generated.Tables.IAM_RESET_APPROVAL_REQUESTS;
import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.time.Instant;

import javax.sql.DataSource;

import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;

import io.flowcatalyst.platform.auth.mfa.MfaRepository;
import io.flowcatalyst.platform.resetapproval.ResetApprovalRepository;
import io.flowcatalyst.platform.resetapproval.ResetApprovalRequest;
import io.flowcatalyst.platform.resetapproval.ResetApprovalStatus;
import io.flowcatalyst.platform.shared.tsid.EntityType;
import io.flowcatalyst.sdk.usecase.jdbc.DbTx;
import io.flowcatalyst.testpg.TestPg;

/// Owner ruling 2026-11-10 (migration V36): `iam_mfa_email_pins`, `iam_mfa_trusted_devices` and
/// `iam_reset_approval_requests` carry no foreign key to `iam_principals`, so deleting a principal
/// must remove their rows itself ([PrincipalRepository#delete]). Deletes a principal with children
/// present and counts what is left, for that principal and for a neighbour.
class PrincipalDeleteCleanupTest {

    private static final DataSource DS = TestPg.dataSource();
    private static final DSLContext DB = DSL.using(DS, SQLDialect.POSTGRES);
    private static final PrincipalRepository PRINCIPALS = new PrincipalRepository(DS);
    private static final MfaRepository MFA = new MfaRepository(DS);
    private static final ResetApprovalRepository RESETS = new ResetApprovalRepository(DS);

    private static Principal seed() throws Exception {
        var p = Principal.newService(EntityType.SERVICE_ACCOUNT.generate(), "cleanup-" + EntityType.PRINCIPAL.generate());
        try (Connection c = DS.getConnection()) {
            c.setAutoCommit(true);
            PRINCIPALS.persist(p, DbTx.wrapForBootstrap(c));
        }
        MFA.issuePin(p.id(), "login", "hash", Instant.now().plusSeconds(600));
        MFA.insertTrustedDevice(p.id(), "tokenhash-" + p.id(), "laptop", Instant.now().plusSeconds(3600));
        var now = Instant.now();
        var r = new ResetApprovalRequest(EntityType.RESET_APPROVAL_REQUEST.generate(), p.id(), null,
                ResetApprovalStatus.PENDING, true, null, null, null, now.plus(ResetApprovalRequest.TTL), now);
        try (Connection c = DS.getConnection()) {
            c.setAutoCommit(true);
            RESETS.persist(r, DbTx.wrapForBootstrap(c));
        }
        return p;
    }

    private static int[] counts(String principalId) {
        return new int[] {
                DB.fetchCount(IAM_MFA_EMAIL_PINS, IAM_MFA_EMAIL_PINS.PRINCIPAL_ID.eq(principalId)),
                DB.fetchCount(IAM_MFA_TRUSTED_DEVICES, IAM_MFA_TRUSTED_DEVICES.PRINCIPAL_ID.eq(principalId)),
                DB.fetchCount(IAM_RESET_APPROVAL_REQUESTS, IAM_RESET_APPROVAL_REQUESTS.PRINCIPAL_ID.eq(principalId)) };
    }

    @Test
    void deletingAPrincipalRemovesItsTransactionalRowsAndOnlyThose() throws Exception {
        var doomed = seed();
        var neighbour = seed();
        assertThat(counts(doomed.id())).containsExactly(1, 1, 1);

        try (Connection c = DS.getConnection()) {
            c.setAutoCommit(true);
            PRINCIPALS.delete(doomed, DbTx.wrapForBootstrap(c));
        }

        assertThat(DB.fetchCount(IAM_PRINCIPALS, IAM_PRINCIPALS.ID.eq(doomed.id()))).as("the principal is gone").isZero();
        assertThat(counts(doomed.id())).as("no orphan pins, devices or reset requests").containsExactly(0, 0, 0);
        assertThat(counts(neighbour.id())).as("the neighbour keeps its rows").containsExactly(1, 1, 1);
        assertThat(DB.fetchCount(IAM_PRINCIPALS, IAM_PRINCIPALS.ID.eq(neighbour.id()))).isEqualTo(1);
    }
}
