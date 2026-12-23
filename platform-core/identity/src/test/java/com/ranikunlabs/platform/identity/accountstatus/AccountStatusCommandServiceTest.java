package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RegrantResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RevokeResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.IllegalAccountStatusTransitionException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 판정 순서와 마커 규칙을 시험한다. 저장소는 실제 DynamoDB 조건과 같은 규칙(version, 마커, 상태, 표식)을 가진
 * 메모리 구현이다. 식 문자열 자체는 DynamoAccountStatusStoreAdapterTest가 고정한다.
 */
class AccountStatusCommandServiceTest {

    private static final long NOW = 1_800_000_000L;
    private static final long SKEW = 10;
    private static final long FAR_FUTURE = NOW + 100_000;

    private final Clock clock = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private final UUID account = UUID.randomUUID();

    @Test
    void blockMovesActiveToSuspendedAndNeverLowersMarkers() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, FAR_FUTURE));

        service(store).block(account);

        AccountStatusMirror after = store.row(account);
        assertThat(after.status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(after.version()).isEqualTo(4);
        assertThat(after.revokedAfter()).isEqualTo(NOW + SKEW);
        assertThat(after.mcpRevokedAfter()).isEqualTo(FAR_FUTURE);
    }

    @Test
    void blockOfMissingRowIsNotFoundAndCreatesNothing() {
        FakeStore store = new FakeStore();

        assertThatThrownBy(() -> service(store).block(account)).isInstanceOf(AccountStatusNotFoundException.class);
        assertThat(store.row(account)).isNull();
    }

    @Test
    void blockFromSuspendedIsRejectedWithoutWriting() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.SUSPENDED, 2, NOW, NOW));

        assertThatThrownBy(() -> service(store).block(account))
                .isInstanceOf(IllegalAccountStatusTransitionException.class);
        assertThat(store.writes).isZero();
    }

    @Test
    void blockRereadsAndRecomputesAfterAConditionMiss() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, null));
        store.beforeNextWrite = () -> store.bumpVersionWithoutStatusChange(account);

        service(store).block(account);

        assertThat(store.row(account).status()).isEqualTo(AccountStatus.SUSPENDED);
        assertThat(store.writes).isEqualTo(2);
    }

    @Test
    void blockGivesUpAfterTheAttemptLimit() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, null));
        store.alwaysBumpBeforeWrite = true;

        assertThatThrownBy(() -> service(store).block(account))
                .isInstanceOf(AccountStatusMirrorConflictException.class);
        assertThat(store.writes).isEqualTo(AccountStatusCommandService.MAX_CONDITION_ATTEMPTS);
    }

    @Test
    void revokeWritesRevokedAndMcpMarkerAndResolvesPending() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.REVOKED);

        AccountStatusMirror after = store.row(account);
        assertThat(after.devAiAccess()).isEqualTo("REVOKED");
        assertThat(after.version()).isEqualTo(6);
        assertThat(after.mcpRevokedAfter()).isEqualTo(NOW + SKEW);
        // 회수는 계정 상태와 revokedAfter를 건드리지 않는다.
        assertThat(after.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(after.revokedAfter()).isNull();
        assertThat(store.pendingOpen(account)).isFalse();
    }

    @Test
    void secondRevokeIsNoopAndStillClosesPending() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "REVOKED"));
        store.markPendingOpen(account);

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.NOOP);
        assertThat(store.writes).isZero();
        assertThat(store.pendingOpen(account)).isFalse();
    }

    @Test
    void revokeOfMissingRowMarksPendingAndCreatesNoRow() {
        FakeStore store = new FakeStore();

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.FAILED);
        assertThat(store.row(account)).isNull();
        assertThat(store.pendingOpen(account)).isTrue();
    }

    @Test
    void revokeThatNeverWinsItsConditionFailsAndLeavesPendingOpen() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.alwaysBumpBeforeWrite = true;

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.FAILED);
        assertThat(store.pendingOpen(account)).isTrue();
    }

    @Test
    void storageFailureDuringRevokeMarksPendingAndFailsClosed() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.failNextRevokeWrite = true;

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.FAILED);
        assertThat(store.pendingOpen(account)).isTrue();
    }

    @Test
    void automaticGrantSetsGrantedForActiveAccountWithoutDevAiCopy() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null));

        assertThat(service(store).grantDevAiAutomatically(account)).isTrue();
        assertThat(store.row(account).devAiAccess()).isEqualTo("GRANTED");
        assertThat(store.row(account).version()).isEqualTo(3);
    }

    @Test
    void automaticGrantIsDeniedWhilePendingIsOpen() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null));
        store.markPendingOpen(account);

        assertThat(service(store).grantDevAiAutomatically(account)).isFalse();
        assertThat(store.row(account).devAiAccess()).isNull();
    }

    @Test
    void automaticGrantNeverRevivesRevoked() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 4, null, NOW, "REVOKED"));

        assertThat(service(store).grantDevAiAutomatically(account)).isFalse();
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
    }

    @Test
    void automaticGrantIsDeniedForNonActiveOrMissingAccounts() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.INACTIVE, 1, null, null));

        assertThat(service(store).grantDevAiAutomatically(account)).isFalse();
        assertThat(service(store).grantDevAiAutomatically(UUID.randomUUID())).isFalse();
    }

    @Test
    void automaticGrantStorageFailureIsDeniedNotThrown() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null));
        store.failReads = true;

        assertThat(service(store).grantDevAiAutomatically(account)).isFalse();
    }

    @Test
    void revokeArrivingAfterGrantReadWinsAndGrantIsDenied() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null));
        // 부여가 읽은 뒤, 쓰기 전에 회수가 끝난다.
        store.afterNextRead = () -> service(store).revokeDevAi(account);

        assertThat(service(store).grantDevAiAutomatically(account)).isFalse();
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
        assertThat(store.pendingOpen(account)).isFalse();
    }

    @Test
    void concurrentRevokeAndAutomaticGrantAlwaysEndRevoked() throws InterruptedException {
        for (int round = 0; round < 50; round++) {
            FakeStore store = new FakeStore();
            UUID id = UUID.randomUUID();
            store.put(id, new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null));
            AccountStatusCommandService service = service(store);
            CountDownLatch start = new CountDownLatch(1);
            Thread grant = new Thread(() -> await(start, () -> service.grantDevAiAutomatically(id)));
            Thread revoke = new Thread(() -> await(start, () -> service.revokeDevAi(id)));
            grant.start();
            revoke.start();
            start.countDown();
            grant.join();
            revoke.join();

            assertThat(store.row(id).devAiAccess()).isEqualTo("REVOKED");
            assertThat(store.pendingOpen(id)).isFalse();
            assertThat(store.row(id).mcpRevokedAfter()).isNotNull();
        }
    }

    /**
     * MAJOR-1 재현(NOOP 경로): R1이 REVOKED v5를 읽고 멈춘다 → 운영자 재부여 GRANTED v6 → 회수 R3가 v6에서
     * 쓰기 장애로 표식을 연다 → R1이 재개해 표식을 닫으려 한다. 표식은 열린 채여야 한다.
     * 수정 전에는 R1의 오래된 읽기가 R3의 표식을 닫아 이 시험이 FAIL했다.
     */
    @Test
    void staleNoopRevokeCannotCloseAnotherRevokesPendingMark() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "REVOKED"));
        AccountStatusCommandService service = service(store);
        store.afterNextRead = () -> {
            // R1이 스냅샷을 잡은 뒤에 끼어드는 순서
            assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.REGRANTED);
            store.failNextRevokeWrite = true;
            assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.FAILED);
        };

        assertThat(service.revokeDevAi(account)).isEqualTo(RevokeResult.NOOP);

        assertThat(store.row(account).devAiAccess()).isEqualTo("GRANTED");
        assertThat(store.pendingOpen(account)).isTrue();
    }

    /**
     * MAJOR-1 재현(COMMITTED 경로): R1이 v5→REVOKED v6을 커밋한 뒤 표식을 닫기 전에, 재부여와 실패한 회수 R3가
     * 끼어든다. R1의 종결은 관찰한 v6과 맞지 않으므로 표식은 열린 채여야 하고, R1 결과는 여전히 REVOKED다.
     */
    @Test
    void committedRevokeCannotCloseMarkAfterInterleavedRegrantAndFailedRevoke() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        AccountStatusCommandService service = service(store);
        store.beforeNextResolve = () -> {
            assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.REGRANTED);
            store.failNextRevokeWrite = true;
            assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.FAILED);
        };

        assertThat(service.revokeDevAi(account)).isEqualTo(RevokeResult.REVOKED);

        assertThat(store.row(account).devAiAccess()).isEqualTo("GRANTED");
        assertThat(store.pendingOpen(account)).isTrue();
    }

    /**
     * MINOR-6: 종결이 KEPT_OPEN으로 남은 뒤 운영자 재부여는 "미완료 회수 표식" 이유로 거부되어야 한다.
     * 회수 R1은 v6을 커밋하고, 종결 직전에 버전만 v7로 올라간다(상태는 여전히 REVOKED).
     */
    @Test
    void regrantReportsOpenRevokeMarkWhenItWasLeftBehindByAKeptOpenResolve() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        // 앞선 회수가 실패해 표식이 열려 있었던 상태다.
        store.markPendingOpen(account);
        store.beforeNextResolve = () -> store.bumpVersionWithoutStatusChange(account);

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.REVOKED);
        assertThat(store.pendingOpen(account)).isTrue();

        assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.PENDING_REVOKE_OPEN);
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");

        // 운영 절차: 회수를 다시 실행하면 NOOP 경로에서 표식이 닫히고, 그 뒤 재부여가 된다.
        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.NOOP);
        assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.REGRANTED);
    }

    /** NIT: 종결 단계 저장소 예외(COMMITTED 경로). 표식은 다시 열리고 결과는 REVOKED로 유지된다. */
    @Test
    void resolveStorageFailureAfterCommittedRevokeReopensMarkAndKeepsRevoked() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.failNextResolve = true;

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.REVOKED);
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
        assertThat(store.pendingOpen(account)).isTrue();
    }

    /** NIT: 종결 단계 예외와 표식 재개 예외가 겹쳐도 결과는 REVOKED다. 표식 상태는 알 수 없으므로 경보로 남긴다. */
    @Test
    void resolveAndMarkBothFailingStillReportsRevokedAsTheCommitDid() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.failNextResolve = true;
        store.failNextMark = true;

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.REVOKED);
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
        assertThat(store.pendingOpen(account)).isFalse();
    }

    /** NIT: NOOP 경로에서 종결이 실패하면 결과는 NOOP이고, 이미 열린 표식은 그대로 남는다. */
    @Test
    void noopResolveStorageFailureKeepsNoopAndTheOpenMark() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "REVOKED"));
        store.markPendingOpen(account);
        store.failNextResolve = true;

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.NOOP);
        assertThat(store.pendingOpen(account)).isTrue();
    }

    /** 정상 순서에서는 같은 버전이므로 표식이 닫힌다(회귀 방지). */
    @Test
    void uninterruptedRevokeClosesItsOwnMark() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.markPendingOpen(account);

        assertThat(service(store).revokeDevAi(account)).isEqualTo(RevokeResult.REVOKED);
        assertThat(store.pendingOpen(account)).isFalse();
    }

    @Test
    void regrantOnlyFromRevokedAndActiveAndKeepsMarkers() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 6, null, FAR_FUTURE, "REVOKED"));

        assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.REGRANTED);
        AccountStatusMirror after = store.row(account);
        assertThat(after.devAiAccess()).isEqualTo("GRANTED");
        assertThat(after.mcpRevokedAfter()).isEqualTo(FAR_FUTURE);
        assertThat(after.version()).isEqualTo(7);
    }

    @Test
    void regrantIsDeniedWhenNotRevokedOrWhilePending() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 6, null, null, "GRANTED"));
        assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.NOT_ELIGIBLE);

        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 6, null, null, "REVOKED"));
        store.markPendingOpen(account);
        assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.PENDING_REVOKE_OPEN);
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
    }

    private static final String OPERATOR = "arn:aws:sts::123456789012:assumed-role/ops/alice";
    private static final String REASON = "승인 티켓 기준 회수";

    @Test
    void operatorRevokeWritesRevokedAndOneAuditInTheSameWrite() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON))
                .isEqualTo(OperatorRevokeResult.REVOKED);

        AccountStatusMirror after = store.row(account);
        assertThat(after.devAiAccess()).isEqualTo("REVOKED");
        assertThat(after.version()).isEqualTo(6);
        assertThat(after.mcpRevokedAfter()).isEqualTo(NOW + SKEW);
        assertThat(after.status()).isEqualTo(AccountStatus.ACTIVE);
        assertThat(store.audits).hasSize(1);
        assertThat(store.audits.get(0).action()).isEqualTo("DEV_AI_REVOKE");
        assertThat(store.audits.get(0).actor()).isEqualTo(OPERATOR);
        assertThat(store.audits.get(0).reason()).isEqualTo(REASON);
    }

    @Test
    void operatorRevokeFailureWritesNeitherTheRevokeNorTheAudit() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.failNextOperatorWrite = true;

        assertThatThrownBy(() -> service(store).revokeDevAiByOperator(account, OPERATOR, REASON))
                .isInstanceOf(AccountStatusStoreException.class);
        assertThat(store.row(account).devAiAccess()).isEqualTo("GRANTED");
        assertThat(store.audits).isEmpty();
    }

    @Test
    void operatorRevokeTwiceIsIdempotentAndWritesNoSecondAudit() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        AccountStatusCommandService service = service(store);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        int writesAfterFirst = store.writes;
        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON))
                .isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.writes).isEqualTo(writesAfterFirst);
        assertThat(store.audits).hasSize(1);
        assertThat(store.row(account).version()).isEqualTo(6);
    }

    @Test
    void operatorRevokeOfMissingAccountCreatesNothingAndWritesNothing() {
        FakeStore store = new FakeStore();

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.NOT_FOUND);
        assertThat(store.row(account)).isNull();
        assertThat(store.writes).isZero();
        assertThat(store.audits).isEmpty();
        assertThat(store.pendingOpen(account)).isFalse();
    }

    @Test
    void operatorRevokeOfNeverGrantedAccountIsNotGrantedAndWritesNothing() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, null));

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.NOT_GRANTED);
        assertThat(store.row(account).devAiAccess()).isNull();
        assertThat(store.writes).isZero();
        assertThat(store.audits).isEmpty();
    }

    @Test
    void operatorRevokeOfAnUnknownValueIsNotGrantedAndWritesNothing() {
        FakeStore store = new FakeStore();
        store.devAiProfiles.add(account);
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "SOMETHING_ELSE"));

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.NOT_GRANTED);
        assertThat(store.row(account).devAiAccess()).isEqualTo("SOMETHING_ELSE");
        assertThat(store.writes).isZero();
    }

    @Test
    void operatorRevokeOfAnEmptyDevAiAccountRereadsWhenAGrantLandsFirst() {
        FakeStore store = new FakeStore();
        store.devAiProfiles.add(account);
        store.put(account, new AccountStatusMirror(AccountStatus.INACTIVE, 1, null, null, null));
        store.beforeNextWrite = () -> store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null, "GRANTED"));

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
        assertThat(store.row(account).version()).isEqualTo(3);
        assertThat(store.audits).hasSize(1);
    }

    @Test
    void operatorRevokeRacingAnotherRevokeEndsAlreadyRevokedWithoutSecondAudit() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        // 읽은 뒤 쓰기 직전에 다른 회수가 먼저 끝난 상황을 만든다. 조건이 실패하고 재읽기에서 REVOKED로 끝난다.
        store.beforeNextWrite = () -> store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 6, null, NOW, "REVOKED"));

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON))
                .isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.audits).isEmpty();
    }

    @Test
    void operatorRevokeRetriesWhenVersionMovesWhileStillGranted() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.beforeNextWrite = () -> store.bumpVersionWithoutStatusChange(account);

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        assertThat(store.writes).isEqualTo(2);
        assertThat(store.audits).hasSize(1);
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
    }

    @Test
    void operatorRevokeGivesUpAfterTheAttemptLimitWithoutAudit() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.alwaysBumpBeforeWrite = true;

        assertThatThrownBy(() -> service(store).revokeDevAiByOperator(account, OPERATOR, REASON))
                .isInstanceOf(AccountStatusMirrorConflictException.class);
        assertThat(store.writes).isEqualTo(AccountStatusCommandService.MAX_CONDITION_ATTEMPTS);
        assertThat(store.audits).isEmpty();
    }

    @Test
    void operatorRevokeRejectsBadOperatorOrReasonBeforeAnyRead() {
        FakeStore store = new FakeStore();
        store.failReads = true;
        AccountStatusCommandService service = service(store);

        assertThatThrownBy(() -> service.revokeDevAiByOperator(account, "alice", REASON))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.revokeDevAiByOperator(account, OPERATOR, "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.revokeDevAiByOperator(account, OPERATOR, "줄\n바꿈"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.revokeDevAiByOperator(account, OPERATOR, "가".repeat(201)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.writes).isZero();
    }

    @Test
    void operatorRevokeWhoseCloseFailsDoesNotCreateAMarkSoRegrantIsStillPossible() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        // 회수 쓰기는 성공하지만 표식 닫기 요청만 거부된다.
        store.failNextResolve = true;

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        assertThat(store.row(account).devAiAccess()).isEqualTo("REVOKED");
        assertThat(store.pendingOpen(account)).isFalse();
        assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.REGRANTED);
    }

    @Test
    void operatorRevokeWhoseCloseFailsKeepsAnExistingMarkUntilTheRerunCloses() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        store.markPendingOpen(account);
        store.failNextResolve = true;
        AccountStatusCommandService service = service(store);

        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        assertThat(store.pendingOpen(account)).isTrue();
        assertThat(service.revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.pendingOpen(account)).isFalse();
    }

    @Test
    void operatorRevokeNeverLowersAnExistingFutureMcpMarker() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, FAR_FUTURE, "GRANTED"));

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON)).isEqualTo(OperatorRevokeResult.REVOKED);
        assertThat(store.row(account).mcpRevokedAfter()).isEqualTo(FAR_FUTURE);
    }

    @Test
    void operatorRerunClosesPendingMarkSoRegrantIsNotBlocked() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 6, null, NOW, "REVOKED"));
        store.markPendingOpen(account);

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON))
                .isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.pendingOpen(account)).isFalse();
        assertThat(store.audits).isEmpty();
        assertThat(service(store).regrantDevAi(account)).isEqualTo(RegrantResult.REGRANTED);
    }

    @Test
    void operatorRerunRereadsWhenThePendingCloseSeesAMovedVersion() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 6, null, NOW, "REVOKED"));
        store.markPendingOpen(account);
        // 첫 종결 시도 직전에 version이 움직인다. 첫 종결은 KEPT_OPEN이고 재읽기 후 다시 닫는다.
        store.beforeNextResolve = () -> store.bumpVersionWithoutStatusChange(account);

        assertThat(service(store).revokeDevAiByOperator(account, OPERATOR, REASON))
                .isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
        assertThat(store.pendingOpen(account)).isFalse();
        assertThat(store.row(account).version()).isEqualTo(7);
    }

    @Test
    void operatorReasonRejectsAtSignAndBidiAndLineSeparatorCharacters() {
        FakeStore store = new FakeStore();
        store.put(account, new AccountStatusMirror(AccountStatus.ACTIVE, 5, null, null, "GRANTED"));
        AccountStatusCommandService service = service(store);

        for (String bad : List.of("a@b", "줄\u2028바꿈", "문단\u2029", "x\u202Ey", "x\u2066y", "x\u2069y")) {
            assertThatThrownBy(() -> service.revokeDevAiByOperator(account, OPERATOR, bad))
                    .as("reason %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(store.writes).isZero();
        assertThat(store.audits).isEmpty();
    }

    @Test
    void negativeSkewIsRejected() {
        assertThatThrownBy(() -> new AccountStatusCommandService(new FakeStore(), clock, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private AccountStatusCommandService service(FakeStore store) {
        return new AccountStatusCommandService(store, clock, SKEW);
    }

    private static void await(CountDownLatch start, Runnable action) {
        try {
            start.await();
            action.run();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * DynamoDB 조건을 흉내 낸 메모리 저장소. 메서드는 동기화되어 단일 항목 조건부 쓰기처럼 원자적이다.
     */
    static final class FakeStore implements AccountStatusStorePort {

        private final Map<UUID, AccountStatusMirror> rows = new HashMap<>();
        /** 값은 미완료 여부다. 키가 없으면 표식 자체가 없다. */
        private final Map<UUID, Boolean> pending = new HashMap<>();
        int writes;
        boolean alwaysBumpBeforeWrite;
        boolean failNextRevokeWrite;
        boolean failReads;
        Runnable beforeNextWrite;
        Runnable afterNextRead;
        Runnable beforeNextResolve;
        boolean failNextResolve;
        boolean failNextMark;
        boolean failNextOperatorWrite;
        final List<AccountStatusStorePort.Audit> audits = new ArrayList<>();
        /** Dev AI 가입 기록(identity PROFILE)이 있는 계정. */
        final java.util.Set<UUID> devAiProfiles = new java.util.HashSet<>();

        synchronized void put(UUID id, AccountStatusMirror row) {
            rows.put(id, row);
        }

        synchronized AccountStatusMirror row(UUID id) {
            return rows.get(id);
        }

        synchronized boolean pendingOpen(UUID id) {
            return Boolean.TRUE.equals(pending.get(id));
        }

        synchronized void markPendingOpen(UUID id) {
            pending.put(id, true);
        }

        synchronized void bumpVersionWithoutStatusChange(UUID id) {
            AccountStatusMirror r = rows.get(id);
            rows.put(id, new AccountStatusMirror(r.status(), r.version() + 1, r.revokedAfter(),
                    r.mcpRevokedAfter(), r.devAiAccess()));
        }

        @Override
        public synchronized Optional<AccountStatusMirror> read(UUID accountId) {
            if (failReads) {
                throw new AccountStatusStoreException("injected read failure", null);
            }
            AccountStatusMirror snapshot = rows.get(accountId);
            if (afterNextRead != null) {
                Runnable hook = afterNextRead;
                afterNextRead = null;
                hook.run();
            }
            return Optional.ofNullable(snapshot);
        }

        @Override
        public synchronized WriteResult transition(UUID accountId, AccountStatusMirror expected, AccountStatus next,
                                                   long newVersion, long newRevokedAfter, long newMcpRevokedAfter,
                                                   Audit audit) {
            beforeWrite();
            writes++;
            if (!matches(accountId, expected)) {
                return WriteResult.CONDITION_FAILED;
            }
            AccountStatusMirror current = rows.get(accountId);
            rows.put(accountId, new AccountStatusMirror(next, newVersion, newRevokedAfter, newMcpRevokedAfter,
                    current.devAiAccess()));
            return WriteResult.COMMITTED;
        }

        /** 운영자 상태 변경은 실제 엔진으로 시험한다(DynamoOperatorStatusLocalTest). */
        @Override
        public WriteResult changeStatusByOperator(UUID accountId, AccountStatusMirror expected, AccountStatus next,
                                                  long marker, long withdrawnAt, Audit audit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public synchronized WriteResult revokeDevAi(UUID accountId, AccountStatusMirror expected, long newVersion,
                                                    long newMcpRevokedAfter) {
            beforeWrite();
            writes++;
            if (failNextRevokeWrite) {
                failNextRevokeWrite = false;
                throw new AccountStatusStoreException("injected revoke failure", null);
            }
            if (!matches(accountId, expected)) {
                return WriteResult.CONDITION_FAILED;
            }
            AccountStatusMirror current = rows.get(accountId);
            rows.put(accountId, new AccountStatusMirror(current.status(), newVersion, current.revokedAfter(),
                    newMcpRevokedAfter, "REVOKED"));
            return WriteResult.COMMITTED;
        }

        @Override
        public synchronized WriteResult revokeDevAiByOperator(UUID accountId, AccountStatusMirror expected, long newVersion,
                                                              long newMcpRevokedAfter, Audit audit) {
            beforeWrite();
            if (failNextOperatorWrite) {
                failNextOperatorWrite = false;
                throw new AccountStatusStoreException("injected operator revoke failure", null);
            }
            AccountStatusMirror current = rows.get(accountId);
            boolean empty = expected.devAiAccess() == null;
            // 조건: 읽은 자격 값(GRANTED 또는 없음), 읽은 version, 마커. 회수와 감사는 같은 쓰기에서 함께 남는다.
            if (matches(accountId, expected) && empty && current.devAiAccess() == null && !devAiProfiles.contains(accountId)) {
                return WriteResult.NOT_DEV_AI_ACCOUNT;
            }
            writes++;
            if (!matches(accountId, expected)
                    || !(empty ? current.devAiAccess() == null : "GRANTED".equals(current.devAiAccess()))) {
                return WriteResult.CONDITION_FAILED;
            }
            rows.put(accountId, new AccountStatusMirror(current.status(), newVersion, current.revokedAfter(),
                    newMcpRevokedAfter, "REVOKED"));
            audits.add(audit);
            return WriteResult.COMMITTED;
        }

        @Override
        public synchronized WriteResult grantDevAi(UUID accountId, long readVersion, long newVersion, GrantMode mode) {
            beforeWrite();
            writes++;
            AccountStatusMirror current = rows.get(accountId);
            // DynamoDB와 같은 순서: 계정 조건(0번)이 먼저, 그다음 표식 확인(1번)이다.
            if (current == null || current.version() != readVersion || current.status() != AccountStatus.ACTIVE) {
                return WriteResult.CONDITION_FAILED;
            }
            boolean modeOk = mode == GrantMode.AUTOMATIC
                    ? current.devAiAccess() == null
                    : "REVOKED".equals(current.devAiAccess());
            if (!modeOk) {
                return WriteResult.CONDITION_FAILED;
            }
            if (pendingOpen(accountId)) {
                return WriteResult.PENDING_OPEN;
            }
            rows.put(accountId, new AccountStatusMirror(current.status(), newVersion, current.revokedAfter(),
                    current.mcpRevokedAfter(), "GRANTED"));
            return WriteResult.COMMITTED;
        }

        @Override
        public synchronized void markRevokePending(UUID accountId) {
            if (failNextMark) {
                failNextMark = false;
                throw new AccountStatusStoreException("injected mark failure", null);
            }
            pending.put(accountId, true);
        }

        @Override
        public synchronized ResolveOutcome resolveRevokePending(UUID accountId, long observedVersion) {
            if (failNextResolve) {
                failNextResolve = false;
                throw new AccountStatusStoreException("injected resolve failure", null);
            }
            if (beforeNextResolve != null) {
                Runnable hook = beforeNextResolve;
                beforeNextResolve = null;
                hook.run();
            }
            AccountStatusMirror current = rows.get(accountId);
            // 계정 조건(REVOKED, 관찰 버전)을 먼저 본다. 맞지 않으면 표식을 닫지 않는다.
            if (current == null || !"REVOKED".equals(current.devAiAccess()) || current.version() != observedVersion) {
                return ResolveOutcome.KEPT_OPEN;
            }
            if (!pending.containsKey(accountId) || !pending.get(accountId)) {
                return ResolveOutcome.ALREADY_CLOSED;
            }
            pending.put(accountId, false);
            return ResolveOutcome.RESOLVED;
        }

        private void beforeWrite() {
            if (alwaysBumpBeforeWrite) {
                // 쓰기 직전마다 다른 쓰기가 끼어든 것처럼 version을 올린다.
                for (UUID id : List.copyOf(rows.keySet())) {
                    bumpVersionWithoutStatusChange(id);
                }
            }
            if (beforeNextWrite != null) {
                Runnable hook = beforeNextWrite;
                beforeNextWrite = null;
                hook.run();
            }
        }

        private boolean matches(UUID accountId, AccountStatusMirror expected) {
            AccountStatusMirror current = rows.get(accountId);
            return current != null
                    && current.version() == expected.version()
                    && Objects.equals(current.revokedAfter(), expected.revokedAfter())
                    && Objects.equals(current.mcpRevokedAfter(), expected.mcpRevokedAfter());
        }
    }
}
