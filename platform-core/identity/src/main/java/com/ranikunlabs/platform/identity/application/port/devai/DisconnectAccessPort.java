package com.ranikunlabs.platform.identity.application.port.devai;

import java.time.Instant;
import java.util.UUID;

/**
 * 연결 해제 요청에만 쓰는 Access 발급(부록 O.5). 일반 Access와 aud가 달라 로그인, 동의, 새 연결, 갱신에는 쓸 수 없다.
 * refresh는 만들지 않는다.
 */
public interface DisconnectAccessPort {

    /** @param notAfter 만료 상한(재동의 대기의 만료) */
    IssuedDevAiAccessToken issue(UUID accountId, long loginCompletedAt, Instant notAfter);
}
