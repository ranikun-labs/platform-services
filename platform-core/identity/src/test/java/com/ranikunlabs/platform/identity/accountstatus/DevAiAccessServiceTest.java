package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeLedger;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeMirror;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeSessions;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.Row;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.RevokeResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Dev AI eligibility (contract §3.10, O-18). Fail-closed defaults and the I1–I4 cases. */
class DevAiAccessServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 30L;
    private static final String OPERATOR = "arn:aws:sts::123456789012:assumed-role/dev-ai-operator/owner-session";

    private final UUID account = UUID.randomUUID();
    private FakeLedger ledger;
    private FakeMirror mirror;
    private DevAiAccessService devAi;
    private AccountStatusTransitionService transitions;
    private AccountStatusFakes.FakeAudit audit;

    @Test
    void grantAndRevokeEachWriteOneAuditRecord() {
        devAi.grant(account, OPERATOR);
        devAi.revoke(account);

        assertThat(audit.records).containsExactly("GRANT:COMPLETED", "REVOKE:COMPLETED");
    }

    @Test
    void refusedGrantIsAuditedAndFailedRevokeIsAuditedAsFailed() {
        ledger.rows.get(account).status = AccountStatus.SUSPENDED;
        devAi.grant(account, OPERATOR);
        ledger.rows.get(account).status = AccountStatus.ACTIVE;
        devAi.grant(account, OPERATOR);
        mirror.failWrite = true;
        assertThatThrownBy(() -> devAi.revoke(account)).isInstanceOf(AccountStatusStoreException.class);

        assertThat(audit.records).containsExactly("GRANT:REFUSED", "GRANT:COMPLETED", "REVOKE:FAILED");
    }

    @Test
    void phaseTwoAlertIsAuditedWithItsOutcome() {
        mirror.forcedConflicts = 1;
        devAi.grant(account, OPERATOR);

        assertThat(audit.records).containsExactly("GRANT:ALERT_MIRROR_NOT_GRANTED");
    }

    @Test
    void grantRejectsUnverifiedOperatorBeforeAnyWrite() {
        assertThatThrownBy(() -> devAi.grant(account, "operator; injected\nline"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> devAi.grant(account, null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ledger.rows.get(account).devAiAccess).isNull();
        assertThat(mirror.writes).isEmpty();
        assertThat(audit.records).isEmpty();
    }

    @Test
    void grantAuditsTheVerifiedOperator() {
        devAi.grant(account, OPERATOR);

        assertThat(audit.operators).containsExactly(OPERATOR);
    }

    @Test
    void phaseTwoStorageFailureIsAlertAndNeverCompleted() {
        mirror.failWrite = true;

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.ALERT_MIRROR_NOT_GRANTED);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");
        assertThat(mirror.items.get(account).devAiGranted()).isFalse();
        assertThat(audit.records).containsExactly("GRANT:ALERT_MIRROR_NOT_GRANTED");
    }

    @Test
    void phaseOneCommitFailureIsThrownAndAuditedAsFailed() {
        ledger.failCommitOnce = true;

        assertThatThrownBy(() -> devAi.grant(account, OPERATOR)).isInstanceOf(IllegalStateException.class);
        assertThat(ledger.rows.get(account).devAiAccess).isNull();
        assertThat(mirror.writes).isEmpty();
        assertThat(audit.records).containsExactly("GRANT:FAILED");
    }

    @Test
    void mirrorOnlyGrantedIsClosedByAGrantRerunWithBothSidesWritten() {
        // Mirror GRANTED v5, Aurora not granted. This is a mismatch, not a NO_OP. An explicit operator grant
        // writes both sides and reports COMPLETED, which is the behavior the runbook describes in §3-5.
        ledger.rows.get(account).devAiAccess = null;
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.COMPLETED);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");
        assertThat(ledger.rows.get(account).version).isEqualTo(6);
        assertThat(mirror.items.get(account).version()).isEqualTo(6);
    }

    @Test
    void mirrorOnlyGrantedIsRefusedWithoutAnyWriteAndAudited() {
        // RPL-447 reproduction. Mirror GRANTED v5, Aurora not GRANTED. This is a state mismatch, so it must not be
        // reported as a normal grant. Expected: REFUSED_MIRROR_ONLY_GRANTED, zero writes, one audit record.
        ledger.rows.get(account).devAiAccess = null;
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));

        assertThat(devAi.grant(account, OPERATOR).name()).isEqualTo("REFUSED_MIRROR_ONLY_GRANTED");
        assertThat(ledger.rows.get(account).devAiAccess).isNull();
        assertThat(ledger.rows.get(account).version).isEqualTo(5);
        assertThat(mirror.writes).isEmpty();
        assertThat(audit.records).containsExactly("GRANT:REFUSED_MIRROR_ONLY_GRANTED");
    }

    @BeforeEach
    void setUp() {
        ledger = new FakeLedger();
        mirror = new FakeMirror();
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        audit = new AccountStatusFakes.FakeAudit();
        devAi = new DevAiAccessService(ledger, mirror, clock, SKEW, audit);
        transitions = new AccountStatusTransitionService(ledger, mirror, new FakeSessions(), clock, SKEW);
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 5));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null));
    }

    @Test
    void grantWritesAuroraThenMirrorAndBothReadGranted() {
        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.COMPLETED);

        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");
        assertThat(ledger.rows.get(account).version).isEqualTo(6);
        AccountStatusMirror stored = mirror.items.get(account);
        assertThat(stored.devAiGranted()).isTrue();
        assertThat(stored.version()).isEqualTo(6);
        assertThat(stored.status()).isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    void grantIsRefusedWhenAuroraIsNotActive() {
        ledger.rows.get(account).status = AccountStatus.SUSPENDED;

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.REFUSED);
        assertThat(ledger.rows.get(account).devAiAccess).isNull();
        assertThat(mirror.items.get(account).devAiAccess()).isNull();
    }

    @Test
    void grantIsRefusedWithoutMirrorRow() {
        mirror.items.remove(account);

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.REFUSED);
        assertThat(ledger.rows.get(account).devAiAccess).isNull();
    }

    @Test
    void grantIsRefusedWhileMirrorHoldsAnUnfinishedRevoke() {
        // Aurora GRANTED v6, mirror REVOKED v7: step 1 of a revoke finished and step 2 did not (I4).
        ledger.rows.get(account).version = 6;
        ledger.rows.get(account).devAiAccess = "GRANTED";
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 7, null, NOW, "REVOKED"));

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.REFUSED);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");
        assertThat(mirror.items.get(account).devAiAccess()).isEqualTo("REVOKED");
    }

    @Test
    void phaseTwoConflictAlertsWithoutRetryAndLeavesAuroraGranted() {
        mirror.forcedConflicts = 1;

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.ALERT_MIRROR_NOT_GRANTED);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");
        assertThat(mirror.items.get(account).devAiGranted()).isFalse();
        assertThat(mirror.writes).containsExactly("devai");
    }

    @Test
    void revokeWritesMirrorFirstAndSetsMarkerThenAurora() {
        devAi.grant(account, OPERATOR);

        assertThat(devAi.revoke(account)).isEqualTo(RevokeResult.COMPLETED);

        AccountStatusMirror stored = mirror.items.get(account);
        assertThat(stored.devAiAccess()).isEqualTo("REVOKED");
        assertThat(stored.version()).isEqualTo(7);
        assertThat(stored.mcpRevokedAfter()).isEqualTo(NOW + SKEW);
        assertThat(stored.revokedAfter()).isNull();
        assertThat(stored.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("REVOKED");
        assertThat(ledger.rows.get(account).version).isEqualTo(7);
    }

    @Test
    void revokeWithoutMirrorRowWritesOnlyAurora() {
        ledger.rows.get(account).devAiAccess = "GRANTED";
        mirror.items.remove(account);

        assertThat(devAi.revoke(account)).isEqualTo(RevokeResult.AURORA_ONLY);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("REVOKED");
        assertThat(mirror.items).doesNotContainKey(account);
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void revokeMirrorFailureThrowsAndDoesNotCommitAurora() {
        devAi.grant(account, OPERATOR);
        mirror.failWrite = true;

        assertThatThrownBy(() -> devAi.revoke(account)).isInstanceOf(AccountStatusStoreException.class);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");
        assertThat(ledger.rows.get(account).version).isEqualTo(6);
    }

    @Test
    void revokeReRunFinishesAuroraOnlyWhenMirrorAlreadyRevoked() {
        // I4: mirror REVOKED v7, Aurora GRANTED v6. Re-running must not lower the version.
        ledger.rows.get(account).version = 6;
        ledger.rows.get(account).devAiAccess = "GRANTED";
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 7, null, NOW, "REVOKED"));

        assertThat(devAi.revoke(account)).isEqualTo(RevokeResult.COMPLETED);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("REVOKED");
        assertThat(ledger.rows.get(account).version).isEqualTo(7);
        assertThat(mirror.items.get(account).version()).isEqualTo(7);
    }

    @Test
    void revokeIsNoOpWhenBothSidesAlreadyRevoked() {
        ledger.rows.get(account).devAiAccess = "REVOKED";
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "REVOKED"));

        assertThat(devAi.revoke(account)).isEqualTo(RevokeResult.NO_OP);
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void regrantAfterRevokeWithoutLoweringMcpMarker() {
        devAi.grant(account, OPERATOR);
        devAi.revoke(account);
        long markerBefore = mirror.items.get(account).mcpRevokedAfter();

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.COMPLETED);
        assertThat(mirror.items.get(account).devAiGranted()).isTrue();
        assertThat(mirror.items.get(account).mcpRevokedAfter()).isEqualTo(markerBefore);
    }

    @Test
    void grantWhenBothSidesAlreadyGrantedIsNoOpAndKeepsVersion() {
        // Contract §3.10 I3: same target on both sides writes nothing and keeps version.
        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.COMPLETED);
        mirror.writes.clear();

        assertThat(devAi.grant(account, OPERATOR)).isEqualTo(GrantResult.NO_OP);
        assertThat(ledger.rows.get(account).version).isEqualTo(6);
        assertThat(mirror.items.get(account).version()).isEqualTo(6);
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void blockAndUnblockDoNotTouchDevAiAccess() {
        devAi.grant(account, OPERATOR);

        transitions.block(account);
        assertThat(mirror.items.get(account).devAiGranted()).isTrue();
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");

        transitions.unblock(account);
        assertThat(mirror.items.get(account).devAiGranted()).isTrue();
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("GRANTED");
    }
}
