package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Google 인증은 끝났지만 연령 확인과 약관 동의를 아직 받지 못한 대기(부록 O.3). 원문 식별자는 브라우저 쿠키에만 있고 여기에는
 * SHA-256만 온다. 한 번만 소비되고 수명을 늘리지 않는다. 저장소 장애는 AccountStatusStoreException이다.
 */
public interface GoogleSignupPendingPort {

    enum Kind {
        /** 신규 가입. sub와 email이 있고 계정은 아직 없다. */
        SIGNUP,
        /** 기존 계정의 재동의. accountId만 있다. */
        REAGREEMENT
    }

    /** @param authenticatedAt Google 콜백을 끝낸 서버 시각(epoch 초). 확인을 누른 시각으로 바꾸지 않는다 */
    record Pending(Kind kind, String sub, String email, UUID accountId,
                   String consentClientId, String interactionUid, String bindingHash, String scope,
                   long authenticatedAt, long expiresAt) {

        public Pending {
            Objects.requireNonNull(kind);
            boolean valid = kind == Kind.SIGNUP ? sub != null && email != null && accountId == null
                    : sub == null && email == null && accountId != null;
            if (!valid) {
                throw new IllegalArgumentException("pending values do not match its kind");
            }
        }

        @Override
        public String toString() {
            return "Pending[" + kind + "]";
        }
    }

    enum Reagreement {
        DONE,
        /** 만료됐거나 이미 소비됐다. */
        EXPIRED,
        /** 계정이 이용할 수 없는 상태이거나 이 인증 뒤에 폐기됐다. 대기는 그대로다. */
        NOT_GRANTED
    }

    void save(String cookieHash, Pending pending);

    /** 만료 전이고 소비되지 않은 대기. 상태를 바꾸지 않는다. */
    Optional<Pending> find(String cookieHash, long now);

    /** 대기 소비, 계정 상태 확인, 동의 기록, 감사를 한 트랜잭션으로 한다. 같은 버전의 기록이 이미 있으면 기록과 감사는 쓰지 않는다. entry는 감사의 진입 종류다. */
    Reagreement confirmReagreement(String cookieHash, UUID accountId, long authenticatedAt, TermsConsent consent, String entry, long now);

    /** 해제 전용 Access 발급 감사. 실패하면 예외이고 호출자는 발급하지 않는다. */
    void recordDisconnectAccess(UUID accountId, String entry, long now);
}
