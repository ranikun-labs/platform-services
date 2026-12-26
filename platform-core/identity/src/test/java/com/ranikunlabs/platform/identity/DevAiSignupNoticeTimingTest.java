package com.ranikunlabs.platform.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 가입 안내 메일 제한 시간과 최소 응답 시간의 기동 규칙(RPL-621). 비밀번호 재설정과 같은 규칙이다. */
class DevAiSignupNoticeTimingTest {

    @Test
    void theNoticeLimitMustFitInsideTheMinimumResponseTimeWithMargin() {
        assertThatCode(() -> DevAiAuthConfiguration.requireSignupNoticeUsable(1_401)).doesNotThrowAnyException();
        assertThatCode(() -> DevAiAuthConfiguration.requireSignupNoticeUsable(1_500)).doesNotThrowAnyException();
        assertThatThrownBy(() -> DevAiAuthConfiguration.requireSignupNoticeUsable(1_400))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verification-min-response-millis");
    }
}
