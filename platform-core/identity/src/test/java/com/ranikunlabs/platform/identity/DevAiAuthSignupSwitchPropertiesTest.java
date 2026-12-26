package com.ranikunlabs.platform.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 가입 전용 스위치(platform.identity.dev-ai-auth.signup-enabled)의 기본값은 현재 동작(허용)과 같아야 한다. */
class DevAiAuthSignupSwitchPropertiesTest {

    @Test
    void signupIsEnabledWhenTheSwitchIsUnset() {
        var unset = new DevAiAuthProperties(true, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertThat(unset.signupEnabled()).isTrue();
    }

    @Test
    void signupCanBeSwitchedOffWithoutAffectingOtherSettings() {
        var off = new DevAiAuthProperties(true, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, false, null, null, null, null);
        assertThat(off.signupEnabled()).isFalse();
        assertThat(off.enabled()).isTrue();
    }
}
