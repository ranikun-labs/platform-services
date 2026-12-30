package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.Objects;

/**
 * 계정에 남길 동의 기록(부록 O.6). 버전과 시각은 서버가 정한 값이다. 생년월일, 나이, IP는 받지도 쓰지도 않는다.
 *
 * @param termsVersion         동의한 약관 버전
 * @param privacyNoticeVersion 함께 보여 준 개인정보 고지의 버전(동의가 아니다)
 * @param channel              {@link #EMAIL} 또는 {@link #GOOGLE}
 * @param ageConfirmed         이번에 만 14세 이상 확인을 받았는지. 기존 확인 기록이 있는 재동의만 false다
 * @param at                   서버 시각(epoch 초)
 * @param termsSha256          카탈로그 방식의 약관 문서 해시(서버 목록 값). 기존 방식이면 null이고 기록하지 않는다(RPL-393)
 * @param privacyNoticeSha256  카탈로그 방식의 처리방침 문서 해시(서버 목록 값). 기존 방식이면 null이고 기록하지 않는다
 */
public record TermsConsent(String termsVersion, String privacyNoticeVersion, String channel, boolean ageConfirmed, long at,
                           String termsSha256, String privacyNoticeSha256) {

    public static final String EMAIL = "email";
    public static final String GOOGLE = "google";

    /** 해시 없이 쓰는 기존 형태. */
    public TermsConsent(String termsVersion, String privacyNoticeVersion, String channel, boolean ageConfirmed, long at) {
        this(termsVersion, privacyNoticeVersion, channel, ageConfirmed, at, null, null);
    }

    public TermsConsent {
        Objects.requireNonNull(termsVersion);
        Objects.requireNonNull(privacyNoticeVersion);
        Objects.requireNonNull(channel);
    }
}
