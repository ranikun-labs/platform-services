package com.ranikunlabs.platform.documenthub.application.port;

import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.RequestKind;

/**
 * 계정별 요청 횟수 제한. 진입 계층이 계정을 확인한 뒤, 입력을 읽거나 업무를 처리하기 전에 부른다.
 * 웹과 AI 진입이 같은 구현을 쓴다.
 */
@FunctionalInterface
public interface RequestLimiter {

    /**
     * 요청 하나를 센다. 예외 없이 돌아왔을 때만 처리한다.
     *
     * @throws RequestLimitExceededException 한도를 넘었을 때
     * @throws com.ranikunlabs.platform.documenthub.domain.DocumentHubException 셌는지 확인하지 못했을 때
     *         {@code TEMPORARILY_UNAVAILABLE}. 세지 못한 요청은 통과시키지 않는다.
     */
    void acquire(AccountId accountId, RequestKind kind);
}
