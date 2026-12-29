package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Dev AI 비밀번호 재설정 설정(인증 계약 부록 P). 켜고 끄는 값은 없다. Dev AI 인증이 켜져 있고 아래 값을 쓸 수 있으면 항상 제공한다(RPL-673).
 * 값을 쓸 수 없으면 재설정 두 경로만 닫고(404) 로그인과 가입은 그대로 둔다. 신규 가입 스위치와는 관계없다.
 *
 * @param dailyMailLimit    재설정 메일의 하루 전체 한도. 비용과 남용을 막는 필수 값이라 기본값이 없고, 없으면 재설정이 닫힌다
 * @param mailTimeoutMillis 메일 호출의 최대 대기 시간. 기본 900. 처리 여유를 더한 값이 최소 응답 시간보다 작지 않으면 재설정이 닫힌다
 */
@ConfigurationProperties(prefix = "platform.identity.dev-ai-auth.password-reset")
public record DevAiPasswordResetProperties(Integer dailyMailLimit, Long mailTimeoutMillis) {

    /**
     * 메일을 뺀 계정별 처리의 여유. 요청 하나가 메일 앞뒤로 저장소를 차례로 최대 14번 부르므로 한 번에 35ms로 넉넉히 잡은 추정이다.
     * 실제 시간은 DEV에서 재고, 넘으면 이 값과 최소 응답 시간을 함께 올린다.
     */
    static final long PROCESSING_MARGIN_MILLIS = 500;
    /** 최소 응답 시간 기본값 1500에서 처리 여유 500을 빼고 100을 더 남긴 값. */
    static final long DEFAULT_MAIL_TIMEOUT_MILLIS = 900;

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
        if (mailTimeoutMillis < 1 || mailTimeoutMillis >= minResponseMillis - PROCESSING_MARGIN_MILLIS) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.password-reset.mail-timeout-millis must be positive "
                    + "and, with " + PROCESSING_MARGIN_MILLIS + " ms for processing, shorter than verification-min-response-millis");
        }
    }
}
