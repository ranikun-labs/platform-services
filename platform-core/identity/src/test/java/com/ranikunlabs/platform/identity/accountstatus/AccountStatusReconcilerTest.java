package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeLedger;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeMirror;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeSessions;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.Row;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciler;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusReconciler.Outcome;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AccountStatusReconcilerTest {

    private static final long NOW = 1_800_000_000L;
    private final UUID account = UUID.randomUUID();
    private FakeLedger ledger;
    private FakeMirror mirror;
    private AccountStatusReconciler reconciler;

    @BeforeEach
    void setUp() {
        ledger = new FakeLedger();
        mirror = new FakeMirror();
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        AccountStatusTransitionService transitions =
                new AccountStatusTransitionService(ledger, mirror, new FakeSessions(), clock, 30L);
        DevAiAccessService devAi = new DevAiAccessService(ledger, mirror, clock, 30L, new AccountStatusFakes.FakeAudit());
        reconciler = new AccountStatusReconciler(ledger, mirror, transitions, devAi);
    }

    @Test
    void inactiveAuroraWithStaleSuspendedMirrorIsRewrittenNotTreatedAsInSync() {
        ledger.rows.put(account, new Row(AccountStatus.INACTIVE, 4));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 4, NOW, NOW));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REPAIRED_BLOCK);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.INACTIVE);
        assertThat(mirror.items.get(account).revokedAfter()).isEqualTo(NOW + 30);
    }

    @Test
    void inactiveAuroraWithMissingMirrorWritesNothingO6() {
        ledger.rows.put(account, new Row(AccountStatus.INACTIVE, 4));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.SKIPPED_INACTIVE_WITHOUT_MIRROR);
        assertThat(mirror.items).doesNotContainKey(account);
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void inactiveAuroraWithActiveMirrorBecomesBlockedAndDevAiRevoked() {
        ledger.rows.put(account, new Row(AccountStatus.INACTIVE, 4));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 4, null, null, "GRANTED"));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REPAIRED_BLOCK);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.INACTIVE);
        assertThat(mirror.items.get(account).devAiAccess()).isEqualTo("REVOKED");
    }

    @Test
    void blockedAuroraWithMatchingMarkersStaysInSync() {
        ledger.rows.put(account, new Row(AccountStatus.SUSPENDED, 2));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 2, NOW, NOW));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.IN_SYNC);
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void mirrorGrantedWhileAuroraNotGrantedIsRevokedRegardlessOfVersion() {
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 5));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REVOKED_DEV_AI);
        AccountStatusMirror stored = mirror.items.get(account);
        assertThat(stored.devAiAccess()).isEqualTo("REVOKED");
        assertThat(stored.version()).isEqualTo(6);
        assertThat(stored.mcpRevokedAfter()).isEqualTo(NOW + 30);
        assertThat(stored.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(ledger.rows.get(account).devAiAccess).isEqualTo("REVOKED");
    }

    @Test
    void auroraGrantedWhileMirrorNotGrantedAlertsWithoutWriting() {
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 5));
        ledger.rows.get(account).devAiAccess = "GRANTED";
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.ALERT_DEV_AI_OPEN_DIRECTION);
        assertThat(mirror.items.get(account).devAiAccess()).isNull();
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void auroraBlockedWithMissingMirrorCreatesBlockedRow() {
        ledger.rows.put(account, new Row(AccountStatus.SUSPENDED, 4));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REPAIRED_BLOCK);
        AccountStatusMirror stored = mirror.items.get(account);
        assertThat(stored.status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(stored.version()).isEqualTo(4);
        assertThat(stored.revokedAfter()).isEqualTo(NOW + 30);
    }

    @Test
    void auroraBlockedWithActiveMirrorIsRepairedAsBlocked() {
        ledger.rows.put(account, new Row(AccountStatus.SUSPENDED, 2));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REPAIRED_BLOCK);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.SUSPENDED);
    }

    @Test
    void activeAuroraWithMissingMirrorCreatesActiveRowWithoutMarkers() {
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 0));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.CREATED_ACTIVE);
        AccountStatusMirror stored = mirror.items.get(account);
        assertThat(stored.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(stored.revokedAfter()).isNull();
        assertThat(stored.mcpRevokedAfter()).isNull();
    }

    @Test
    void activeAuroraWithBlockedMirrorAlertsAndNeverUnblocksAutomatically() {
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 3));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 3, NOW, NOW));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.ALERT_MIRROR_BLOCKED_AURORA_ACTIVE);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void inactiveAuroraWithoutMirrorCreatesNoBlockedRow() {
        ledger.rows.put(account, new Row(AccountStatus.INACTIVE, 4));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.SKIPPED_INACTIVE_WITHOUT_MIRROR);
        assertThat(mirror.items).doesNotContainKey(account);
        assertThat(mirror.writes).isEmpty();
    }

    @Test
    void inactiveAuroraWithMatchingBlockedMirrorIsStillRewrittenAtNewVersion() {
        ledger.rows.put(account, new Row(AccountStatus.INACTIVE, 4));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.INACTIVE, 4, NOW, NOW));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REPAIRED_BLOCK);
        assertThat(mirror.items.get(account).version()).isEqualTo(5);
    }

    @Test
    void inactiveAuroraWithExistingMirrorAlsoRecordsDevAiRevoked() {
        // O-6 (c) / contract §3.6: the rewrite of an existing INACTIVE row sets devAiAccess to REVOKED as well.
        ledger.rows.put(account, new Row(AccountStatus.INACTIVE, 4));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 4, null, null));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REPAIRED_BLOCK);
        assertThat(mirror.items.get(account).devAiAccess()).isEqualTo("REVOKED");
    }

    @Test
    void blockedAuroraWithAheadActiveMirrorConvergesToBlockInsteadOfThrowing() {
        ledger.rows.put(account, new Row(AccountStatus.SUSPENDED, 5));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 7, null, null));

        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.REPAIRED_BLOCK);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(mirror.items.get(account).version()).isEqualTo(8);
        assertThat(mirror.items.get(account).revokedAfter()).isEqualTo(NOW + 30);
    }

    @Test
    void missingAuroraAccountWritesNothing() {
        assertThat(reconciler.reconcile(account)).isEqualTo(Outcome.NOT_FOUND_IN_AURORA);
        assertThat(mirror.writes).isEmpty();
    }
}
