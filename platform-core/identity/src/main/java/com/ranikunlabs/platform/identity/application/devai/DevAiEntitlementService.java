package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.GrantMode;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.application.port.devai.GrantPendingPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.util.Objects;
import java.util.UUID;

/**
 * Dev AI 자격 자동 부여·복구(DEC-160, 계약 부록 J.3). 범용 복구 프레임워크가 아니라 Dev AI 로그인·인증 확인 경로의
 * 요청당 1회 시도다. 루프·배치·스케줄러는 없다.
 *
 * <p>규칙: 행 없음·비ACTIVE는 부여하지 않는다. {@code devAiAccess}가 이미 GRANTED면 쓰지 않는다. REVOKED나 다른 값이면
 * 절대 부여하지 않는다(회수 우선, REVOKED 재부여는 운영자 Use Case만). 값이 없을 때만, 그리고 미완료 GRANT_PENDING# 표식이
 * 있을 때만 부여한다. 부여 쓰기는 기존 자동 부여 Transact(version·ACTIVE·attribute_not_exists(devAiAccess) +
 * REVOKE_PENDING# 확인)를 그대로 쓴다. Carelog·Finance 가입 계정은 표식이 없어서 대상이 아니다.
 */
public class DevAiEntitlementService {

    public enum Result {
        GRANTED,
        /** 부여 조건이 아니거나 막혔다. 쓰지 않았다(fail-closed). */
        NOT_GRANTED,
        /** 저장소 장애로 판정 불가. */
        UNAVAILABLE
    }

    private final AccountStatusStorePort store;
    private final GrantPendingPort pending;

    public DevAiEntitlementService(AccountStatusStorePort store, GrantPendingPort pending) {
        this.store = Objects.requireNonNull(store);
        this.pending = Objects.requireNonNull(pending);
    }

    /** 요청당 정확히 1회 시도한다. */
    public Result ensureGranted(UUID accountId) {
        Objects.requireNonNull(accountId);
        try {
            AccountStatusMirror stored = store.read(accountId).orElse(null);
            if (stored == null || stored.status() != AccountStatus.ACTIVE) {
                return Result.NOT_GRANTED;
            }
            if (stored.devAiGranted()) {
                resolveQuietly(accountId);
                return Result.GRANTED;
            }
            if (stored.devAiAccess() != null) {
                // REVOKED 또는 알 수 없는 값. 자동으로 되살리지 않는다.
                return Result.NOT_GRANTED;
            }
            if (!pending.isPending(accountId)) {
                return Result.NOT_GRANTED;
            }
            WriteResult written = store.grantDevAi(accountId, stored.version(), stored.version() + 1, GrantMode.AUTOMATIC);
            if (written != WriteResult.COMMITTED) {
                return Result.NOT_GRANTED;
            }
            resolveQuietly(accountId);
            return Result.GRANTED;
        } catch (AccountStatusStoreException storageFailure) {
            return Result.UNAVAILABLE;
        }
    }

    /** 표식 종결이 실패해도 부여 결과는 바뀌지 않는다. 표식이 남아 있어도 다음 요청이 GRANTED를 보고 다시 닫는다. */
    private void resolveQuietly(UUID accountId) {
        try {
            pending.resolve(accountId);
        } catch (AccountStatusStoreException ignored) {
            // 안전 방향: 표식이 열려 있어도 devAiAccess가 이미 있으므로 추가 부여는 일어나지 않는다.
        }
    }
}
