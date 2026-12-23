package com.ranikunlabs.platform.identity.application.port;

import java.util.UUID;

/**
 * Finance 이용 자격이 회수된 적이 있는지 확인한다(인증 계약 부록 M.4). 자격 항목이 없다는 사실은 회수된 적이 없다는 증거가 아니다.
 *
 * <p>회수 이력을 어디에 보관할지는 아직 정하지 않았다. 그래서 구현이 없고, 구현이 없으면 부여는 항상 거부된다.
 */
@FunctionalInterface
public interface FinanceRevocationHistoryPort {

    enum Result {
        /** 회수된 적이 없음을 확인했다. 이때만 부여할 수 있다. */
        CONFIRMED_NOT_REVOKED,
        REVOKED,
        /** 확인하지 못했다. 회수된 것과 같이 부여하지 않는다. */
        UNCONFIRMED
    }

    Result check(UUID accountId);
}
