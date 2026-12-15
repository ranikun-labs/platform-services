package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeLedger;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeMirror;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.FakeSessions;
import com.ranikunlabs.platform.identity.accountstatus.AccountStatusFakes.Row;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusTransitionService.UnblockResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.IllegalAccountStatusTransitionException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AccountStatusTransitionServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 30L;

    private final UUID account = UUID.randomUUID();
    private FakeLedger ledger;
    private FakeMirror mirror;
    private FakeSessions sessions;
    private AccountStatusTransitionService service;

    @BeforeEach
    void setUp() {
        ledger = new FakeLedger();
        mirror = new FakeMirror();
        sessions = new FakeSessions();
        Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
        service = new AccountStatusTransitionService(ledger, mirror, sessions, clock, SKEW);
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 0));
    }

    @Test
    void blockWritesMirrorFirstThenCommitsAuroraAndDeletesSessions() {
        service.block(account);

        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(ledger.rows.get(account).version).isEqualTo(1);
        AccountStatusMirror stored = mirror.items.get(account);
        assertThat(stored.status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(stored.version()).isEqualTo(1);
        assertThat(stored.revokedAfter()).isEqualTo(NOW + SKEW);
        assertThat(stored.mcpRevokedAfter()).isEqualTo(NOW + SKEW);
        assertThat(sessions.deleteForAccountCalls).isEqualTo(1);
    }

    @Test
    void mirrorReadFailureLeavesAuroraUncommittedAndKeepsSessions() {
        mirror.failRead = true;

        assertThatThrownBy(() -> service.block(account)).isInstanceOf(AccountStatusStoreException.class);

        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
        assertThat(ledger.rows.get(account).version).isZero();
        assertThat(sessions.deleteForAccountCalls).isZero();
    }

    @Test
    void mirrorWriteFailureLeavesAuroraUncommitted() {
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 0, null, null));
        mirror.failWrite = true;

        assertThatThrownBy(() -> service.block(account)).isInstanceOf(AccountStatusStoreException.class);

        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    void auroraCommitFailureLeavesMirrorBlockedAndIsNotRolledBack() {
        ledger.failCommitOnce = true;

        assertThatThrownBy(() -> service.block(account)).isInstanceOf(IllegalStateException.class);

        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(sessions.deleteForAccountCalls).isZero();
    }

    @Test
    void conditionConflictIsRetriedAndSucceedsWithinTheLimit() {
        mirror.forcedConflicts = AccountStatusTransitionService.MAX_CONDITION_ATTEMPTS - 1;

        service.block(account);

        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.SUSPENDED);
    }

    @Test
    void conditionConflictBeyondTheLimitFailsWithoutCommittingAurora() {
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 0, null, null));
        mirror.forcedConflicts = AccountStatusTransitionService.MAX_CONDITION_ATTEMPTS;

        assertThatThrownBy(() -> service.block(account)).isInstanceOf(AccountStatusMirrorConflictException.class);

        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
        assertThat(mirror.writes).hasSize(AccountStatusTransitionService.MAX_CONDITION_ATTEMPTS);
    }

    @Test
    void existingLaterMarkersAreNeverLowered() {
        long laterMarker = NOW + 10_000;
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 0, null, laterMarker));

        service.block(account);

        AccountStatusMirror stored = mirror.items.get(account);
        assertThat(stored.mcpRevokedAfter()).isEqualTo(laterMarker);
        assertThat(stored.revokedAfter()).isEqualTo(NOW + SKEW);
    }

    @Test
    void logoutMarkerSurvivesALaterBlockAndUnblockT29() {
        long logoutMarker = NOW + 100;
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 0, logoutMarker, null));

        service.block(account);
        assertThat(mirror.items.get(account).revokedAfter()).isGreaterThanOrEqualTo(logoutMarker);

        service.unblock(account);
        assertThat(mirror.items.get(account).revokedAfter()).isGreaterThanOrEqualTo(logoutMarker);
    }

    @Test
    void blockRejectsNonActiveSourceWithoutTouchingMirror() {
        ledger.rows.put(account, new Row(AccountStatus.SUSPENDED, 1));

        assertThatThrownBy(() -> service.block(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);
        assertThat(mirror.writes).isEmpty();
        assertThat(sessions.deleteForAccountCalls).isZero();
    }

    @Test
    void unblockCompletesWhenAuroraAndMirrorAgree() {
        service.block(account);

        assertThat(service.unblock(account)).isEqualTo(UnblockResult.COMPLETED);
        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
        assertThat(ledger.rows.get(account).version).isEqualTo(2);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(mirror.items.get(account).version()).isEqualTo(2);
        assertThat(mirror.items.get(account).revokedAfter()).isEqualTo(NOW + SKEW);
    }

    @Test
    void unblockRestoresMirrorAtMaxOfAuroraAndMirrorPlusOneWhenMirrorIsAhead() {
        // Contract §3.5 / §3.10 I1: the normal release writes max(Aurora version, mirror version) + 1 and
        // reuses the version read under the Aurora lock (no re-read before the conditional write).
        service.block(account);
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 9, NOW + SKEW, NOW + SKEW));

        assertThat(service.unblock(account)).isEqualTo(UnblockResult.COMPLETED);
        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(mirror.items.get(account).version()).isEqualTo(10);
    }

    @Test
    void unblockStorageFailureIsReportedNotAsSuccess() {
        service.block(account);
        mirror.failWrite = true;

        assertThat(service.unblock(account)).isEqualTo(UnblockResult.AURORA_COMMITTED_MIRROR_NOT_RESTORED);
        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
    }

    @Test
    void unblockRerunRestoresMirrorWhenAuroraIsAlreadyActiveAfterFailedRestore() {
        // Two-step release failed after Aurora committed ACTIVE v8 while the mirror stayed SUSPENDED v7 (T50).
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 8));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 7, NOW + SKEW, NOW + SKEW));

        assertThat(service.unblock(account)).isEqualTo(UnblockResult.COMPLETED);
        assertThat(ledger.rows.get(account).status).isEqualTo(AccountStatus.ACTIVE);
        assertThat(ledger.rows.get(account).version).isEqualTo(8);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(mirror.items.get(account).version()).isEqualTo(8);
    }

    @Test
    void unblockRerunRefusesToRestoreWhenMirrorIsAheadOfAurora() {
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 8));
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 9, NOW + SKEW, NOW + SKEW));

        assertThatThrownBy(() -> service.unblock(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);
        assertThat(mirror.items.get(account).status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(mirror.items.get(account).version()).isEqualTo(9);
    }

    @Test
    void unblockRerunRestoresSuspendedMirrorWhenAuroraActiveT50() {
        service.block(account);
        mirror.failWrite = true;
        assertThat(service.unblock(account)).isEqualTo(UnblockResult.AURORA_COMMITTED_MIRROR_NOT_RESTORED);
        mirror.failWrite = false;
        AccountStatusMirror before = mirror.items.get(account);

        assertThat(service.unblock(account)).isEqualTo(UnblockResult.COMPLETED);
        AccountStatusMirror after = mirror.items.get(account);
        assertThat(ledger.rows.get(account).version).isEqualTo(2);
        assertThat(after.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(after.version()).isEqualTo(2);
        assertThat(after.revokedAfter()).isEqualTo(before.revokedAfter());
        assertThat(after.mcpRevokedAfter()).isEqualTo(before.mcpRevokedAfter());
        assertThat(after.devAiAccess()).isEqualTo(before.devAiAccess());
    }

    @Test
    void unblockRerunDoesNotWriteWhenConditionsDoNotHoldT50() {
        // Aurora ACTIVE v2 in every case below.
        ledger.rows.put(account, new Row(AccountStatus.ACTIVE, 2));

        // mirror already ACTIVE
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 2, NOW, NOW));
        assertThatThrownBy(() -> service.unblock(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);
        // mirror SUSPENDED but ahead of Aurora
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 3, NOW, NOW));
        assertThatThrownBy(() -> service.unblock(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);
        // mirror INACTIVE
        mirror.items.put(account, new AccountStatusMirror(AccountStatus.INACTIVE, 1, NOW, NOW));
        assertThatThrownBy(() -> service.unblock(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);
        // mirror missing
        mirror.items.remove(account);
        assertThatThrownBy(() -> service.unblock(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);

        assertThat(mirror.writes).isEmpty();
        assertThat(ledger.rows.get(account).version).isEqualTo(2);
    }

    @Test
    void unblockRejectsActiveAndWithdrawnSources() {
        assertThatThrownBy(() -> service.unblock(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);
        ledger.rows.put(account, new Row(AccountStatus.WITHDRAWN, 3));
        assertThatThrownBy(() -> service.unblock(account)).isInstanceOf(IllegalAccountStatusTransitionException.class);
    }

    @Test
    void concurrentBlocksAndUnblocksAreSerializedPerAccount() throws InterruptedException {
        AtomicInteger blockSuccesses = new AtomicInteger();
        AtomicInteger unblockReturns = new AtomicInteger();
        Runnable blockThenUnblock = () -> {
            for (int i = 0; i < 20; i++) {
                try {
                    service.block(account);
                    blockSuccesses.incrementAndGet();
                } catch (IllegalAccountStatusTransitionException ignored) {
                    // already blocked by the other thread
                }
                try {
                    service.unblock(account);
                    unblockReturns.incrementAndGet();
                } catch (IllegalAccountStatusTransitionException ignored) {
                    // already active by the other thread
                }
            }
        };
        Thread first = new Thread(blockThenUnblock);
        Thread second = new Thread(blockThenUnblock);
        first.start();
        second.start();
        first.join();
        second.join();

        // Every normal Aurora transition (a block or a normal unblock) calls recordTransition once and bumps the
        // version by one. A T50 recovery unblock returns without recordTransition. The split is exact:
        int normalTransitions = ledger.transitions.get();
        assertThat(ledger.rows.get(account).version).isEqualTo(normalTransitions);
        int normalUnblocks = normalTransitions - blockSuccesses.get();
        int recoveryUnblocks = unblockReturns.get() - normalUnblocks;
        assertThat(normalUnblocks).isGreaterThanOrEqualTo(0);
        assertThat(recoveryUnblocks).isGreaterThanOrEqualTo(0);
    }
}
