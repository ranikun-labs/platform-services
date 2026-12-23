package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/** 재설정 전용 코드 해시. 계정과 이메일에 묶고, 가입 인증 코드와 입력을 나눠 서로 쓸 수 없게 한다. */
@FunctionalInterface
public interface PasswordResetCodeHasher {

    String hash(UUID accountId, String normalizedEmail, String code);
}
