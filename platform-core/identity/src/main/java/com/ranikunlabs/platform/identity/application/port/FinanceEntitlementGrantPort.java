package com.ranikunlabs.platform.identity.application.port;

import java.util.UUID;

/**
 * Finance 이용 자격 부여(인증 계약 부록 M.2). 가입이나 이메일 인증과 분리된 내부 동작이다. HTTP로 노출하지 않는다.
 * 저장소 장애는 AccountStatusStoreException이다.
 */
public interface FinanceEntitlementGrantPort {

    enum Result {
        GRANTED,
        /** 이미 부여돼 있다. 아무것도 쓰지 않았다. */
        ALREADY_GRANTED,
        /** 자격 항목이 부여 상태가 아니거나 회수된 적이 있다. 이 동작으로 되살리지 않는다. */
        REFUSED,
        /** 회수된 적이 없음을 확인하지 못했다. 아무것도 쓰지 않았다. */
        HISTORY_UNCONFIRMED,
        /** 계정이 없거나 ACTIVE가 아니다. */
        ACCOUNT_NOT_ACTIVE
    }

    Result grant(UUID accountId);
}
