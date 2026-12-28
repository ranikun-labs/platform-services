package com.ranikunlabs.platform.identity.application.port;

import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;

import java.util.Objects;
import java.util.UUID;

/**
 * YOU-CORE 가입 포트(store=dynamodb 전용, 계약 §3.10 보충 가입 원자성).
 *
 * <p>가입은 한 번의 원자적 Transact로 이메일·로그인 ID 잠금, 프로필, 자격증명, account-status(INACTIVE, version 1),
 * 감사를 쓴다. 부분 항목은 0개여야 한다. 기존 {@code IdentityAccountRegistrationPort}는 이메일 유일성을
 * 호출자가 책임진다는 계약이라 재사용하지 않는다.
 *
 * <p>결과 타입은 봉인된 타입이다. 중복은 {@link DuplicateEmail}·{@link DuplicateLoginId}로만 나오고,
 * 장애는 예외로 보낸다.
 */
public interface AccountRegistrationPort {

    RegistrationResult register(NewPasswordAccount account);

    sealed interface RegistrationResult permits Registered, DuplicateEmail, DuplicateLoginId {
    }

    record Registered(UUID accountId) implements RegistrationResult {
    }

    /** 같은 이메일이 인증 완료 상태이거나, 아직 만료되지 않은 pending 잠금이 있다. */
    record DuplicateEmail() implements RegistrationResult {
    }

    record DuplicateLoginId() implements RegistrationResult {
    }

    /**
     * 자격증명 해시는 이미 만들어진 값이다. 원문 비밀번호는 이 포트에 오지 않는다.
     *
     * @param consent 가입과 함께 남길 동의 기록. 같은 Transact라서 기록을 못 쓰면 계정도 생기지 않는다
     * @param signupMarkerHash 서버가 로그인 ID를 만든 가입(RPL-673)의 표식 해시. 이용자가 정한 로그인 ID면 null이다.
     *                         값이 있으면 같은 Transact에서 로그인 ID에 서버 생성 표시를 하고, 해시를 인증 대기 기한까지만 유효하게 저장한다
     */
    record NewPasswordAccount(UUID accountId, String email, String loginId, String passwordHash, TermsConsent consent,
                              String signupMarkerHash) {

        /** 이용자가 로그인 ID를 정한 가입. */
        public NewPasswordAccount(UUID accountId, String email, String loginId, String passwordHash, TermsConsent consent) {
            this(accountId, email, loginId, passwordHash, consent, null);
        }

        public NewPasswordAccount {
            Objects.requireNonNull(accountId);
            Objects.requireNonNull(email);
            Objects.requireNonNull(loginId);
            Objects.requireNonNull(passwordHash);
            Objects.requireNonNull(consent);
            if (email.isBlank() || loginId.isBlank() || passwordHash.isBlank()) {
                throw new IllegalArgumentException("email, loginId, and passwordHash must not be blank");
            }
        }
    }
}
