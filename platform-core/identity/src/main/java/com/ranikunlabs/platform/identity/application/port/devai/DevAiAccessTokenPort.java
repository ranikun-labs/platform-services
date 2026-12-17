package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/**
 * Dev AI 전용 Access 발급 포트(DEC-164). 수명 30분, 클레임은 iss·aud·sub·jti·iat·exp뿐이다.
 * 이메일·전화번호·제품 클레임·자격 상태는 싣지 않는다. 이 토큰은 Refresh 폐기로 즉시 무효화되지 않는다(만료까지 유효).
 */
public interface DevAiAccessTokenPort {

    /** DEC-164 확정: 30분. */
    long LIFETIME_SECONDS = 1800;

    /**
     * 서명 키를 미리 읽어 발급 가능한지 확인한다. refresh 회전은 옛 토큰을 소비하므로, 키를 못 읽어 새 토큰을 못 내주는 일이
     * 소비 뒤에 생기지 않게 회전 전에 호출한다. 실패하면 {@link IllegalStateException}이다.
     */
    void ensureReady();

    IssuedDevAiAccessToken issue(UUID accountId);
}
