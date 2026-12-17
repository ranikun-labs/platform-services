package com.ranikunlabs.platform.identity.adapter.http;

import org.springframework.http.ResponseCookie;

import java.time.Duration;
import java.util.Set;

/**
 * Dev AI refresh 쿠키(DEC-165). 이름 {@code __Secure-devai_refresh}, HttpOnly, Secure, Domain 미지정(host-only).
 * Path는 작성자 확정안 {@code /api/v1/auth/dev-ai/session}(로그인·갱신·로그아웃 3개 경로만 포함)이며 Owner 문자열 확인 전
 * 활성화 금지다. SameSite는 설정값이고 기본 Lax다(최종값은 same-site 실측 후 확정, NOT_RUN). 값은 refresh 원문 하나뿐이다.
 */
public final class DevAiRefreshCookie {

    public static final String NAME = "__Secure-devai_refresh";
    public static final String PATH = "/api/v1/auth/dev-ai/session";

    private final String sameSite;

    public DevAiRefreshCookie(String sameSite) {
        if (!Set.of("Lax", "Strict", "None").contains(sameSite)) {
            throw new IllegalArgumentException("unsupported SameSite value");
        }
        this.sameSite = sameSite;
    }

    public String issue(String rawRefresh, long maxAgeSeconds) {
        return build(rawRefresh, maxAgeSeconds);
    }

    /** 같은 이름·Path로 Max-Age=0. */
    public String delete() {
        return build("", 0);
    }

    private String build(String value, long maxAgeSeconds) {
        return ResponseCookie.from(NAME, value)
                .httpOnly(true).secure(true).path(PATH)
                .maxAge(Duration.ofSeconds(maxAgeSeconds)).sameSite(sameSite).build().toString();
    }
}
