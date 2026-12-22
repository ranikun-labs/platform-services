package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.util.Objects;
import java.util.UUID;

/**
 * Dev AI 자격(Beta 이용 권한) 판정. 이 클래스는 읽기만 한다.
 *
 * <p>자격은 계정을 검증하는 쓰기(이메일 인증 완료, Google 신규 가입)와 운영자 부여 절차
 * ({@code DevAiAccessService.grant}, CLI {@code grant --account-id})에서만 생긴다(RPL-446, 2026-12-22 Owner 결정: Open Beta).
 * 로그인·갱신·OAuth는 자격을 만들거나 복구하지 않는다.
 * 행 없음·비ACTIVE·{@code devAiAccess}가 GRANTED가 아닌 모든 값(없음·REVOKED·알 수 없는 값)은 NOT_GRANTED다(fail-closed).
 * 과거에 남아 있을 수 있는 부여 표식(GRANT_PENDING#)은 읽지 않으므로 권한을 만들지 못한다.
 */
public class DevAiEntitlementService {

    public enum Result {
        GRANTED,
        /** 부여되지 않았다. 쓰지 않았다(fail-closed). */
        NOT_GRANTED,
        /** 저장소 장애로 판정 불가. */
        UNAVAILABLE
    }

    private final AccountStatusStorePort store;

    public DevAiEntitlementService(AccountStatusStorePort store) {
        this.store = Objects.requireNonNull(store);
    }

    /** 요청당 1회 읽기로 판정한다. 쓰기는 없다. */
    public Result ensureGranted(UUID accountId) {
        Objects.requireNonNull(accountId);
        try {
            AccountStatusMirror stored = store.read(accountId).orElse(null);
            if (stored == null || stored.status() != AccountStatus.ACTIVE) {
                return Result.NOT_GRANTED;
            }
            return stored.devAiGranted() ? Result.GRANTED : Result.NOT_GRANTED;
        } catch (AccountStatusStoreException storageFailure) {
            return Result.UNAVAILABLE;
        }
    }
}
