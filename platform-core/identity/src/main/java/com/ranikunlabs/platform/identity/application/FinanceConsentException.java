package com.ranikunlabs.platform.identity.application;

import java.util.Objects;

/** Finance 약관 때문에 토큰을 주지 않은 이유(인증 계약 부록 R.5). 계정 정보는 싣지 않는다. */
public final class FinanceConsentException extends RuntimeException {

    public enum Reason {
        /** 약관 목록이 비었거나 시행 중인 버전이 없다. 계정을 찾기 전에 모두에게 같다. */
        TERMS_UNAVAILABLE,
        /** 동의 요청에 확인란이 없다. 계정을 찾기 전에 판정한다. */
        AGREEMENT_MISSING,
        /** 보낸 약관 버전이 현재 버전이 아니다. */
        TERMS_CHANGED,
        /** 비밀번호, 계정 상태, 이용 자격이 모두 맞고 유효한 동의만 없다. */
        CONSENT_REQUIRED
    }

    private final Reason reason;
    private final String termsVersion;

    /** @param termsVersion 지금 동의받을 약관 버전. 시행 중인 버전이 없으면 null */
    public FinanceConsentException(Reason reason, String termsVersion) {
        super("finance consent: " + Objects.requireNonNull(reason), null, false, false);
        this.reason = reason;
        this.termsVersion = termsVersion;
    }

    public Reason reason() {
        return reason;
    }

    public String termsVersion() {
        return termsVersion;
    }
}
