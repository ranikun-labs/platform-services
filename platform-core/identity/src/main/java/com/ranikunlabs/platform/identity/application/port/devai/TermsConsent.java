package com.ranikunlabs.platform.identity.application.port.devai;

import com.ranikunlabs.platform.identity.core.Product;
import java.util.Objects;

/**
 * 계정에 남길 제품별 동의 기록(부록 O.6, R.5). 제품은 항상 적는다. 생략했을 때의 기본값은 없다. 버전과 시각은 서버가 정한 값이다. 생년월일, 나이, IP는 받지도 쓰지도 않는다.
 *
 * @param product              동의한 제품. Dev AI와 Finance만 받는다
 * @param termsVersion         동의한 약관 버전
 * @param privacyNoticeVersion 함께 보여 준 개인정보 고지의 버전(동의가 아니다)
 * @param channel              {@link #EMAIL} 또는 {@link #GOOGLE}
 * @param ageConfirmed         이번에 연령 확인을 받았는지. Dev AI는 만 14세 이상이고, 기존 확인 기록이 있는 재동의만 false다
 * @param ageMinimum           확인할 때 보인 기준 나이. Dev AI 기록에는 쓰지 않으므로 null이다. 다른 제품은 확인을 받았을 때만 있다
 * @param at                   서버 시각(epoch 초)
 */
public record TermsConsent(Product product, String termsVersion, String privacyNoticeVersion, String channel,
                           boolean ageConfirmed, Integer ageMinimum, long at) {

    public static final String EMAIL = "email";
    public static final String GOOGLE = "google";

    public TermsConsent {
        Objects.requireNonNull(termsVersion);
        Objects.requireNonNull(privacyNoticeVersion);
        Objects.requireNonNull(channel);
        boolean ageMinimumExpected = switch (Objects.requireNonNull(product)) {
            case DEV_HARNESS -> false;
            case FINANCE_HARNESS -> ageConfirmed;
            case CARELOG -> throw new IllegalArgumentException("terms consent is not supported for this product");
        };
        if (ageMinimumExpected != (ageMinimum != null)) {
            throw new IllegalArgumentException("ageMinimum must be present exactly when a non Dev AI consent confirms the age");
        }
    }
}
