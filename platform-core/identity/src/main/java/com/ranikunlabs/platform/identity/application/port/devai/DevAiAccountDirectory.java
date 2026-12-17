package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Optional;
import java.util.UUID;

/** Dev AI 가입 계정 조회(ConsistentRead). 저장소 장애는 AccountStatusStoreException이다. */
public interface DevAiAccountDirectory {

    Optional<UUID> accountIdByLoginId(String normalizedLoginId);

    /** 정규화된 이메일. 인증 코드 발송에만 쓴다. */
    Optional<String> primaryEmail(UUID accountId);

    /**
     * 이 계정이 자기 이메일의 EMAIL# 잠금을 아직 소유하는지. 대기 만료 뒤 다른 계정이 잠금을 인수했으면 false다.
     * 인증 코드 발송 전에 확인해 빼앗긴 옛 대기 계정에는 메일을 보내지 않는다.
     */
    boolean ownsEmailLock(UUID accountId);
}
