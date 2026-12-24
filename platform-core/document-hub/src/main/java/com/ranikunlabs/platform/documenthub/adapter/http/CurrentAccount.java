package com.ranikunlabs.platform.documenthub.adapter.http;

import com.ranikunlabs.platform.documenthub.domain.AccountId;

/**
 * 요청한 사람의 계정을 확인한다. 웹 진입이 계정을 얻는 유일한 길이다.
 *
 * <p>{@code Authorization} 값만 넘긴다. 구현이 본문, 주소, 다른 헤더에 적힌 계정 번호를 믿을 수 없게 하기 위해서다.
 */
@FunctionalInterface
public interface CurrentAccount {

    /** 실제 확인을 연결하기 전의 기본값. 모든 요청을 거부한다. */
    CurrentAccount DENY_ALL = authorization -> {
        throw new AccountRejectedException(AccountRejectedException.Reason.UNAUTHENTICATED);
    };

    /**
     * @param authorization {@code Authorization} 헤더 값. 없거나 여러 개면 null
     * @return 확인된 계정. null을 돌려주면 거부로 본다.
     * @throws AccountRejectedException 확인하지 못했거나 이용 권한이 없을 때
     */
    AccountId verify(String authorization);
}
