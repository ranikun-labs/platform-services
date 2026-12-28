package com.ranikunlabs.platform.identity;

/**
 * 아이디 없이 이메일로 가입하는 기능의 스위치(RPL-673, 계약 §3.10.b). 기본은 꺼짐이고, 꺼지면 가입과 인증이 기존과 같다.
 * 이메일 로그인이 꺼져 있으면 가입한 이용자가 로그인할 수 없으므로 함께 켜지 않으면 기동을 거부한다.
 */
public record DevAiEmailSignupSwitch(boolean enabled) {

    public static final String SIGNUP = "PLATFORM_IDENTITY_DEVAIAUTH_EMAILSIGNUP_ENABLED";
    public static final String LOGIN = "PLATFORM_IDENTITY_DEVAIAUTH_EMAILLOGIN_ENABLED";

    static DevAiEmailSignupSwitch of(boolean emailSignup, boolean emailLogin) {
        if (emailSignup && !emailLogin) {
            throw new IllegalStateException(SIGNUP + " requires " + LOGIN);
        }
        return new DevAiEmailSignupSwitch(emailSignup);
    }
}
