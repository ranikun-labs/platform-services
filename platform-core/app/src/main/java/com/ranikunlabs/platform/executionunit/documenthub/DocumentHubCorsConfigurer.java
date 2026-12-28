package com.ranikunlabs.platform.executionunit.documenthub;

import com.ranikunlabs.platform.documenthub.adapter.http.DocumentHubController;
import java.util.List;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 문서 허브 웹 경로의 CORS. 허용 출처가 없으면 매핑을 만들지 않아 어떤 출처에도 CORS 헤더를 주지 않는다.
 * 쿠키를 쓰지 않으므로 credentials는 끈다. 메서드와 요청 헤더는 계약(문서 허브 §7)에 적힌 것만 연다.
 */
final class DocumentHubCorsConfigurer implements WebMvcConfigurer {

    static final List<String> METHODS = List.of("GET", "POST", "PATCH", "DELETE");
    static final List<String> HEADERS = List.of("Authorization", "Content-Type", "Idempotency-Key");
    /** 계약 §7에 적힌 응답 머리말. 브라우저 스크립트가 읽을 수 있어야 한다. */
    static final List<String> EXPOSED_HEADERS = List.of("Retry-After", "Content-Disposition");

    private final List<String> allowedOrigins;

    DocumentHubCorsConfigurer(List<String> allowedOrigins) {
        for (String origin : allowedOrigins) {
            if (!DocumentHubUnitSettings.isExactOrigin(origin)) {
                throw new IllegalArgumentException("CORS origin must be an exact origin");
            }
        }
        this.allowedOrigins = List.copyOf(allowedOrigins);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        if (allowedOrigins.isEmpty()) {
            return;
        }
        registry.addMapping(DocumentHubController.BASE + "/**")
                .allowedOrigins(allowedOrigins.toArray(String[]::new))
                .allowedMethods(METHODS.toArray(String[]::new))
                .allowedHeaders(HEADERS.toArray(String[]::new))
                .exposedHeaders(EXPOSED_HEADERS.toArray(String[]::new))
                .allowCredentials(false);
    }
}
