package com.ranikunlabs.platform.identity;

import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;
import java.util.Set;

/**
 * Dev AI 인증 API 설정(RPL-446, 계약 부록 J). 기본은 꺼져 있다. 켜면 아래 값이 모두 필수이며 하나라도 없으면 기동에 실패한다.
 * 기본값을 두지 않은 이유: iss·aud·Origin·환경·시간 값은 Owner 확인 전 값(확정안·UNKNOWN)이라 코드에 고정하지 않는다.
 * 비밀 값(서명 키·이메일 HMAC 키)은 여기에 두지 않는다. Secret 이름·ARN만 받고, 값은 처음 사용할 때 가져온다(SnapStart).
 *
 * @param environment        dev|local|test|prod. DEV 전용 우편함은 dev·local·test에서만 허용된다.
 * @param identityTable      identity 테이블 이름(런타임 주입)
 * @param issuer             Access iss (확정안 urn:ranikunlabs:identity:devai, Owner 문자열 확인 전 활성화 금지)
 * @param audience           Access aud (확정안 devai-identity-api, 같은 조건)
 * @param signingSecretId    Access 서명 키의 Secret 이름·ARN (값 아님)
 * @param emailKeySecretId   이메일 HMAC 키의 Secret 이름·ARN (서명 키와 달라야 한다)
 * @param emailKeyId         HMAC keyId(EMAIL# 키에 들어간다). 형식·회전 주기는 UNKNOWN
 * @param allowedOrigins     승인된 FE Origin 목록(정확 일치). 실제 값은 UNKNOWN
 * @param sameSite           기본 Lax. None은 명시했을 때만 허용한다
 * @param sender             인증 코드 발송: dev | ses
 * @param attemptLockoutSeconds 이메일 인증 코드 시도가 상한에 닿은 뒤의 임시 제한 시간. 기본 900(15분, Owner 결정). 영구 잠금은 없다
 * @param tokenClockSkewSeconds Access JWT 검증의 시계 오차 허용. 기본 10(계약 O-2, 2026-12-10 Owner 결정), 상한 30. 30을 넘거나 음수면 기동에 실패한다
 * @param loginFailureLimit  계정별 연속 로그인 실패 상한. 기본 10. 이 횟수에 닿으면 잠근다
 * @param loginLockoutSeconds 로그인 잠금 시간. 기본 900(15분, 이메일 코드 제한과 같은 값). 잠금 중에도 응답은 일반 실패와 같다
 * @param verificationMinResponseMillis 가입, 인증 코드 요청·확인과 비밀번호 로그인 실패의 최소 응답 시간. 기본 1500, 1~10000. 계정 유무에 따른 처리 시간 차이를 덮는다
 * @param signupEnabled      Dev AI 신규 계정 생성 스위치. 기본 true(현재 동작). false면 새 계정이 만들어지는 경로를 막는다:
 *                           가입 요청과 가입용 이메일 코드 발송(503 temporarily_unavailable, 계정 존재 비노출), 그리고 Google 로그인의
 *                           신규 생성과 미인증 잠금 인수(리디렉트 일반 실패 general_error). 이미 연결된 Google 계정 로그인, 로그인·갱신·로그아웃,
 *                           이메일 인증 완료는 그대로 둔다. Finance·Carelog·공용 가입·Kakao는 대상이 아니다.
 *                           `enabled=false`(기능 전체 끄기)와 다르다. 그쪽은 로그인까지 끈다.
 * @param emailSendDailyLimit 한 이메일 주소로 24시간 안에 보내는 인증 메일 수의 상한(RPL-450). 기본 10. 1 미만이면 기동에 실패한다
 * @param terms              약관 목록 {@code 버전|시행일|reagree 또는 notice}를 {@code ;}로 이은 값({@link com.ranikunlabs.platform.identity.core.TermsCatalog}).
 *                           비어 있거나 시행 중인 버전이 없으면 이메일 가입은 503으로 닫힌다. 로그인에는 영향이 없다
 * @param privacyNoticeVersion 가입 화면이 보여 주는 개인정보 고지의 버전. terms와 함께 설정한다
 * @param verificationMail   Dev AI 메일 전체의 모양(sender=ses, 그림은 가입 인증 메일에만 있다): {@code text}(기본) | {@code html} | {@code html-image}. 비었거나 모르는 값이면 text다
 */
@ConfigurationProperties(prefix = "platform.identity.dev-ai-auth")
public record DevAiAuthProperties(
        boolean enabled,
        String environment,
        String identityTable,
        String issuer,
        String audience,
        String signingSecretId,
        String emailKeySecretId,
        String emailKeyId,
        List<String> allowedOrigins,
        String sameSite,
        String sender,
        String sesFromAddress,
        Long pendingWindowSeconds,
        Long codeTtlSeconds,
        Integer maxAttempts,
        Long resendCooldownSeconds,
        Long attemptLockoutSeconds,
        Long tokenClockSkewSeconds,
        Integer loginFailureLimit,
        Long loginLockoutSeconds,
        Long verificationMinResponseMillis,
        Boolean signupEnabled,
        Integer emailSendDailyLimit,
        String terms,
        String privacyNoticeVersion,
        String verificationMail
) {

    /** 시도 상한 뒤 임시 제한 기본값(15분). */
    public static final long DEFAULT_ATTEMPT_LOCKOUT_SECONDS = 900;
    /** 계정별 연속 로그인 실패 상한 기본값. */
    public static final int DEFAULT_LOGIN_FAILURE_LIMIT = 10;
    /** 로그인 잠금 시간 기본값(15분). 이메일 코드 제한과 같다. */
    public static final long DEFAULT_LOGIN_LOCKOUT_SECONDS = 900;
    /** 인증 코드 요청·확인 최소 응답 시간 기본값(밀리초). 동기 SES 발송 시간을 덮는 값(DEV 측정으로 확인 필요). */
    public static final long DEFAULT_VERIFICATION_MIN_RESPONSE_MILLIS = 1_500;
    /** 최소 응답 시간 상한(밀리초). 이보다 크면 요청이 지나치게 느려지므로 기동을 거부한다. */
    public static final long MAX_VERIFICATION_MIN_RESPONSE_MILLIS = 10_000;
    /** 로그인 잠금 시간 상한(1일). 실패 카운터 행의 TTL보다 길어지지 않게 한다. */
    public static final long MAX_LOGIN_LOCKOUT_SECONDS = 86_400;
    /** Access 검증 시계 오차 허용의 기본값(계약 O-2 = 10초, 2026-12-10 Owner 결정). */
    public static final long DEFAULT_TOKEN_CLOCK_SKEW_SECONDS = 10;
    /** Access 검증 시계 오차 허용의 상한. 설정이 이 값을 넘으면 기동을 거부한다. */
    public static final long MAX_TOKEN_CLOCK_SKEW_SECONDS = 30;

    private static final Set<String> SENDERS = Set.of("dev", "ses");
    private static final Set<String> SAME_SITE = Set.of("Lax", "Strict", "None");

    public DevAiAuthProperties {
        if (sameSite == null || sameSite.isBlank()) {
            sameSite = "Lax";
        }
        allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
        if (attemptLockoutSeconds == null) {
            attemptLockoutSeconds = DEFAULT_ATTEMPT_LOCKOUT_SECONDS;
        }
        if (tokenClockSkewSeconds == null) {
            tokenClockSkewSeconds = DEFAULT_TOKEN_CLOCK_SKEW_SECONDS;
        }
        if (loginFailureLimit == null) {
            loginFailureLimit = DEFAULT_LOGIN_FAILURE_LIMIT;
        }
        if (loginLockoutSeconds == null) {
            loginLockoutSeconds = DEFAULT_LOGIN_LOCKOUT_SECONDS;
        }
        if (verificationMinResponseMillis == null) {
            verificationMinResponseMillis = DEFAULT_VERIFICATION_MIN_RESPONSE_MILLIS;
        }
        if (signupEnabled == null) {
            signupEnabled = true;
        }
        if (emailSendDailyLimit == null) {
            emailSendDailyLimit = EmailSendQuota.DEFAULT_LIMIT;
        }
    }

    public void requireCompleteWhenEnabled() {
        if (!enabled) {
            return;
        }
        text(environment, "environment");
        text(identityTable, "identity-table");
        text(issuer, "issuer");
        text(audience, "audience");
        text(signingSecretId, "signing-secret-id");
        text(emailKeySecretId, "email-key-secret-id");
        text(emailKeyId, "email-key-id");
        text(sender, "sender");
        if (signingSecretId.equals(emailKeySecretId)) {
            throw new IllegalStateException(
                    "platform.identity.dev-ai-auth.signing-secret-id and email-key-secret-id must differ (keys are separate)");
        }
        if (!SENDERS.contains(sender)) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.sender must be dev or ses");
        }
        if ("ses".equals(sender)) {
            text(sesFromAddress, "ses-from-address");
        }
        if (!SAME_SITE.contains(sameSite)) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.same-site must be Lax, Strict, or None");
        }
        if (allowedOrigins.isEmpty()) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.allowed-origins is required when enabled");
        }
        positive(pendingWindowSeconds, "pending-window-seconds");
        positive(codeTtlSeconds, "code-ttl-seconds");
        positive(maxAttempts == null ? null : maxAttempts.longValue(), "max-attempts");
        // 0 은 재발급 제한을 없애 시도 상한 우회의 한 축이 되므로 허용하지 않는다.
        positive(resendCooldownSeconds, "resend-cooldown-seconds");
        positive(attemptLockoutSeconds, "attempt-lockout-seconds");
        if (emailSendDailyLimit < 1) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.email-send-daily-limit must be positive");
        }
        if (loginFailureLimit < 1) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.login-failure-limit must be positive (0 would remove the limit)");
        }
        positive(loginLockoutSeconds, "login-lockout-seconds");
        if (verificationMinResponseMillis < 1 || verificationMinResponseMillis > MAX_VERIFICATION_MIN_RESPONSE_MILLIS) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.verification-min-response-millis must be between 1 and "
                    + MAX_VERIFICATION_MIN_RESPONSE_MILLIS);
        }
        if (loginLockoutSeconds > MAX_LOGIN_LOCKOUT_SECONDS) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.login-lockout-seconds must be at most "
                    + MAX_LOGIN_LOCKOUT_SECONDS + " (longer lock would outlive the failure-row TTL)");
        }
        if (tokenClockSkewSeconds < 0 || tokenClockSkewSeconds > MAX_TOKEN_CLOCK_SKEW_SECONDS) {
            throw new IllegalStateException("platform.identity.dev-ai-auth.token-clock-skew-seconds must be between 0 and "
                    + MAX_TOKEN_CLOCK_SKEW_SECONDS);
        }
    }

    private static void text(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("platform.identity.dev-ai-auth." + name + " is required when enabled");
        }
    }

    private static void positive(Long value, String name) {
        if (value == null || value < 1) {
            throw new IllegalStateException("platform.identity.dev-ai-auth." + name + " is required and must be positive");
        }
    }

    @Override
    public String toString() {
        return "DevAiAuthProperties[enabled=" + enabled + ", environment=" + environment + ", sender=" + sender + "]";
    }
}
