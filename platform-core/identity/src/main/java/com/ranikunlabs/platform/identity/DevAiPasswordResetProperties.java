package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Dev AI 비밀번호 재설정 설정(인증 계약 부록 P). 기본은 꺼짐이고, 신규 가입 스위치와는 관계없다.
 *
 * @param enabled           켜지 않으면 두 경로는 404다
 * @param dailyMailLimit    재설정 메일의 하루 전체 한도. 값이 정해지지 않아 기본값이 없고, 켤 때 없으면 기동에 실패한다
 * @param mailTimeoutMillis 메일 호출의 최대 대기 시간. 기본 1000. 최소 응답 시간보다 짧지 않으면 기동에 실패한다
 */
@ConfigurationProperties(prefix = "platform.identity.dev-ai-auth.password-reset")
public record DevAiPasswordResetProperties(boolean enabled, Integer dailyMailLimit, Long mailTimeoutMillis) {

    static final long DEFAULT_MAIL_TIMEOUT_MILLIS = 1_000;

    public DevAiPasswordResetProperties {
        if (mailTimeoutMillis == null) {
            mailTimeoutMillis = DEFAULT_MAIL_TIMEOUT_MILLIS;
        }
    }

    void requireUsable(long minResponseMillis) {
        if (dailyMailLimit == null || dailyMailLimit < 1) {
            throw new IllegalStateException(
                    "platform.identity.dev-ai-auth.password-reset.daily-mail-limit is required and must be positive");
        }
        if (mailTimeoutMillis < 1 || mailTimeoutMillis >= minResponseMillis) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.password-reset.mail-timeout-millis must be positive "
                    + "and shorter than verification-min-response-millis");
        }
    }
}
