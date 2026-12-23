package com.ranikunlabs.platform.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Dev AI 비인증·남용 가능 경로의 클라이언트 IP 단위 제한(RPL-450). 기본은 켜짐이다.
 * 한도는 IP당 고정 창(window) 카운터다. 계약 값이 없어 코드 기본값을 쓴다(계약 미정, 코드 기본값).
 * 값이 잘못되면(한도 0 이하, 창 0 이하) 기동에 실패한다. 0은 제한을 없애므로 허용하지 않는다.
 * 가입과 인증번호 발송은 한 주소에서 10분에 30회다. 여러 사람이 같은 주소를 쓰는 경우를 고려한 초기값이며 설정으로 바꾼다(RPL-557).
 * requireClientIp가 켜지면 클라이언트 주소가 없거나 루프백·미지정·사설 등 공개 주소가 아니거나 해석할 수 없을 때 계수하지 않고
 * 503으로 거부한다(RPL-450).
 * Lambda 프로필에서만 켠다. 기본은 꺼짐이라 로컬·ECS 동작은 그대로다.
 */
@ConfigurationProperties(prefix = "platform.identity.dev-ai-auth.ip-rate-limit")
public record DevAiIpRateLimitProperties(
        Boolean enabled,
        Limit login,
        Limit signup,
        Limit verifyRequest,
        Limit verifyConfirm,
        Limit googleStart,
        Limit consent,
        Limit refresh,
        Boolean requireClientIp
) {

    /** 버킷 하나의 한도. limit 건을 windowSeconds 창 안에서 허용한다. */
    public record Limit(Integer limit, Long windowSeconds) {
    }

    public DevAiIpRateLimitProperties {
        enabled = enabled == null || enabled;
        requireClientIp = requireClientIp != null && requireClientIp;
        login = withDefaults(login, 20, 60);
        signup = withDefaults(signup, 30, 600);
        verifyRequest = withDefaults(verifyRequest, 30, 600);
        verifyConfirm = withDefaults(verifyConfirm, 20, 60);
        googleStart = withDefaults(googleStart, 20, 60);
        consent = withDefaults(consent, 30, 60);
        refresh = withDefaults(refresh, 60, 60);
        for (Limit l : new Limit[] {login, signup, verifyRequest, verifyConfirm, googleStart, consent, refresh}) {
            if (l.limit() < 1 || l.limit() > 100_000) {
                throw new IllegalStateException("platform.identity.dev-ai-auth.ip-rate-limit.*.limit must be between 1 and 100000");
            }
            if (l.windowSeconds() < 1 || l.windowSeconds() > 86_400) {
                throw new IllegalStateException("platform.identity.dev-ai-auth.ip-rate-limit.*.window-seconds must be between 1 and 86400");
            }
        }
    }

    private static Limit withDefaults(Limit configured, int limit, long windowSeconds) {
        if (configured == null) {
            return new Limit(limit, windowSeconds);
        }
        return new Limit(configured.limit() == null ? limit : configured.limit(),
                configured.windowSeconds() == null ? windowSeconds : configured.windowSeconds());
    }
}
