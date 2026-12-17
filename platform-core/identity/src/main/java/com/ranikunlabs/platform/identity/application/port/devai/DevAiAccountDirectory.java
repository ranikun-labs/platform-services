package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Optional;
import java.util.UUID;

/** Dev AI 가입 계정 조회(ConsistentRead). 저장소 장애는 AccountStatusStoreException이다. */
public interface DevAiAccountDirectory {

    Optional<UUID> accountIdByLoginId(String normalizedLoginId);

    /** 정규화된 이메일. 인증 코드 발송에만 쓴다. */
    Optional<String> primaryEmail(UUID accountId);
}
