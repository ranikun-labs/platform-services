package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusLedgerPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusNotFoundException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.LockedAccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * DynamoDB 계정 원장(store=dynamodb 운영자 부여 전용). Aurora 원장({@code JpaAccountStatusLedgerAdapter})을 대신한다.
 *
 * <p>잠금 대신 낙관적 잠금이다. 작업 전에 계정 항목을 강하게 일관되게 읽고, 작업이 부여 값을 기록했을 때만 작업이 끝난 뒤
 * version 조건부 쓰기로 커밋한다. 쓰기는 {@link DynamoAccountStatusStoreAdapter#commitOperatorGrant}가 한 Transact로 한다.
 * 그 사이 version이 바뀌었으면 쓰지 않고 예외로 끝낸다(fail-closed). 항목이 없으면 {@link AccountStatusNotFoundException}이다.
 *
 * <p>이 원장은 {@code GRANTED} 기록만 받는다. 전이(transition)와 회수는 지원하지 않는다(예외, 쓰지 않음).
 */
public class DynamoAccountStatusLedgerAdapter implements AccountStatusLedgerPort {

    static final String GRANT_ACTION = "DEV_AI_GRANT";

    private final DynamoAccountStatusStoreAdapter store;
    private final Clock clock;
    private final boolean mirrorCommitsTransitions;

    /** 운영자 부여 전용 원장. 상태 전이는 지원하지 않는다. */
    public DynamoAccountStatusLedgerAdapter(DynamoAccountStatusStoreAdapter store, Clock clock) {
        this(store, clock, false);
    }

    /**
     * @param mirrorCommitsTransitions true면 상태 전이({@code recordTransition})를 받아들이되 쓰지 않는다. DynamoDB 저장소에서는
     *        전이 서비스가 먼저 쓰는 미러(상태·버전·회수 마커를 한 조건부 쓰기로 기록)가 곧 원본이므로 Aurora 커밋에 해당하는 별도
     *        쓰기가 없다(RPL-563). false면 기존대로 거부한다.
     */
    public DynamoAccountStatusLedgerAdapter(DynamoAccountStatusStoreAdapter store, Clock clock, boolean mirrorCommitsTransitions) {
        this.store = Objects.requireNonNull(store);
        this.clock = Objects.requireNonNull(clock);
        this.mirrorCommitsTransitions = mirrorCommitsTransitions;
    }

    @Override
    public <T> T withLockedAccount(UUID accountId, Function<LockedAccountStatus, T> work) {
        Objects.requireNonNull(accountId);
        Objects.requireNonNull(work);
        AccountStatusMirror current = store.read(accountId).orElseThrow(AccountStatusNotFoundException::new);
        Working working = new Working(current, mirrorCommitsTransitions);
        T result = work.apply(working);
        if (working.pendingVersion != null) {
            AccountStatusStorePort.WriteResult written = store.commitOperatorGrant(
                    accountId, current.version(), working.pendingVersion,
                    new AccountStatusStorePort.Audit(GRANT_ACTION, clock.instant()));
            if (written != AccountStatusStorePort.WriteResult.COMMITTED) {
                // 버전 경합이나 회수 미완료 표식이면 아무것도 쓰지 않은 것이다. 같은 명령을 재실행하게 둔다.
                throw new AccountStatusStoreException("dev AI grant commit refused: " + written, null);
            }
        }
        return result;
    }

    private static final class Working implements LockedAccountStatus {

        private final AccountStatusMirror current;
        private Long pendingVersion;

        private final boolean mirrorCommitsTransitions;

        private Working(AccountStatusMirror current, boolean mirrorCommitsTransitions) {
            this.current = current;
            this.mirrorCommitsTransitions = mirrorCommitsTransitions;
        }

        @Override
        public AccountStatus status() {
            return current.status();
        }

        @Override
        public long version() {
            return current.version();
        }

        @Override
        public String devAiAccess() {
            return current.devAiAccess();
        }

        @Override
        public void recordTransition(AccountStatus nextStatus, long nextVersion) {
            if (mirrorCommitsTransitions) {
                return;
            }
            throw new UnsupportedOperationException("DynamoDB ledger supports only the operator grant");
        }

        @Override
        public void recordDevAiAccess(String value, long nextVersion) {
            if (!"GRANTED".equals(value)) {
                throw new UnsupportedOperationException("DynamoDB ledger supports only the GRANTED write");
            }
            if (nextVersion <= current.version() || pendingVersion != null) {
                throw new IllegalStateException("invalid ledger write version");
            }
            pendingVersion = nextVersion;
        }
    }
}
