package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.core.LoginEvidence;
import jakarta.servlet.Filter;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.UUID;

/**
 * 시험 전용. 제품 Bearer 체인으로 조립한 컨트롤러 시험에서, 인증이 끝난 요청에 서버가 기록한 로그인 증거가 있는 것처럼 바꾼다.
 * 실제 증거 전달(로그인 → refresh family → Access → 필터)은 DevAiConsentDynamoFlowTest가 본다.
 */
public final class RecentLoginTestFilter {

    public static final String JTI = UUID.randomUUID().toString();

    private RecentLoginTestFilter() {
    }

    public static Filter with(long loginAt, String interactionUid) {
        return (request, response, chain) -> {
            var context = SecurityContextHolder.getContext();
            var original = context.getAuthentication();
            if (original != null) {
                context.setAuthentication(new DevAiConsentBearerFilter.DevAiConsentAuthentication(
                        original.getName(), JTI, LoginEvidence.password(loginAt, interactionUid, "login-ref"), loginAt));
            }
            chain.doFilter(request, response);
        };
    }
}
