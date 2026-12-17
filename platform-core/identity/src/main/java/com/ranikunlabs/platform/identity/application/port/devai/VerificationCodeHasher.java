package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/** 인증 코드의 저장용 해시. 6자리 코드는 키 없는 해시로는 사전 대입이 되므로 키 기반(HMAC)이어야 한다. 원문 코드는 저장하지 않는다. */
public interface VerificationCodeHasher {

    String hash(UUID accountId, String code);
}
