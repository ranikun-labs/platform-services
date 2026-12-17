package com.ranikunlabs.platform.identity.adapter.http;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Dev AI 인증 경로의 요청 본문 크기 제한. 가입·로그인 본문은 작다(필드 3개 이하). 선언된 길이가 상한을 넘거나 알 수 없으면
 * (chunked) 본문을 읽기 전에 거부한다. 본문 내용은 보지 않는다. API Gateway→Lambda 경로는 항상 길이를 싣는다.
 */
final class DevAiRequestBodyLimitFilter extends OncePerRequestFilter {

    static final int MAX_BODY_BYTES = 4096;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long length = request.getContentLengthLong();
        if (length > MAX_BODY_BYTES) {
            response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            return;
        }
        if (length < 0) {
            response.setStatus(HttpServletResponse.SC_LENGTH_REQUIRED);
            return;
        }
        chain.doFilter(request, response);
    }
}
