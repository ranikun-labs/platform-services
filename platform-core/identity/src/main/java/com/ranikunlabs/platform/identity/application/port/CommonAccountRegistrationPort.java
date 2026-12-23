package com.ranikunlabs.platform.identity.application.port;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.RegistrationResult;

import java.util.Objects;
import java.util.UUID;

/**
 * 제품 약관 동의 없이 공통 계정만 만든다(인증 계약 부록 R.5, RPL-559). 제품 동의는 그 제품을 처음 쓸 때 따로 받는다.
 *
 * <p>가입할 때 동의가 필수인 Dev AI 코드는 이 포트를 쓰지 않는다(MUST NOT). 그래서 {@link AccountRegistrationPort}에 메서드를
 * 더하지 않고 나눴다. 중복 판정과 결과의 뜻은 그 포트와 같다.
 */
public interface CommonAccountRegistrationPort {

    RegistrationResult registerCommon(NewCommonAccount account);

    /** 자격증명 해시는 이미 만들어진 값이다. 원문 비밀번호는 이 포트에 오지 않는다. */
    record NewCommonAccount(UUID accountId, String email, String loginId, String passwordHash) {

        public NewCommonAccount {
            Objects.requireNonNull(accountId);
            Objects.requireNonNull(email);
            Objects.requireNonNull(loginId);
            Objects.requireNonNull(passwordHash);
            if (email.isBlank() || loginId.isBlank() || passwordHash.isBlank()) {
                throw new IllegalArgumentException("email, loginId, and passwordHash must not be blank");
            }
        }
    }
}
