package com.ranikunlabs.platform.gateway.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.reactive.CorsConfigurationSource
import org.springframework.web.cors.reactive.CorsWebFilter
import org.springframework.web.server.WebFilter
import java.net.URI

/**
 * Dev AI 브라우저 앱 전용 CORS. 허용 경로 두 개와 단일 정확 Origin만 열고 credentials는 허용하지 않는다.
 * `platform.gateway.dev-ai-cors-allowed-origin`이 비어 있으면(기본값) 아무 것도 열지 않는다.
 */
@Configuration(proxyBeanMethods = false)
class DevAiCorsConfiguration {
    @Bean
    fun devAiCorsFilter(config: GatewayConfig): WebFilter {
        val origin = config.devAiCorsAllowedOrigin
        if (origin.isEmpty()) {
            return WebFilter { exchange, chain -> chain.filter(exchange) }
        }
        require(isExactOrigin(origin)) { "Dev AI CORS origin must be one exact HTTP(S) origin" }
        val cors = CorsConfiguration().apply {
            allowedOrigins = listOf(origin)
            allowedMethods = listOf("POST", "OPTIONS")
            allowedHeaders = listOf("Authorization", "Content-Type")
            allowCredentials = false
        }
        val filter = CorsWebFilter(CorsConfigurationSource { cors })
        return WebFilter { exchange, chain ->
            if (exchange.request.uri.path in ALLOWED_PATHS) {
                filter.filter(exchange, chain)
            } else {
                chain.filter(exchange)
            }
        }
    }

    private fun isExactOrigin(value: String): Boolean {
        val uri = try { URI.create(value) } catch (_: IllegalArgumentException) { return false }
        val host = uri.host
        return value == value.trim() && !value.contains('*') &&
            !host.isNullOrBlank() && isAllowedScheme(uri.scheme, host) &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath.isNullOrEmpty() && uri.port != HTTPS_DEFAULT_PORT
    }

    // https만 허용한다. http는 로컬 개발용 loopback 호스트에서만 허용한다.
    // 명시적 :443은 거부한다. 브라우저는 Origin 헤더에서 기본 포트를 생략하므로(https://host)
    // :443이 붙은 설정값은 문자열 비교에서 영원히 일치하지 않아 조용히 CORS가 막힌다. 기동 시 실패로 드러낸다.
    private fun isAllowedScheme(scheme: String?, host: String): Boolean = when (scheme) {
        "https" -> true
        "http" -> host in LOOPBACK_HOSTS
        else -> false
    }

    private companion object {
        val ALLOWED_PATHS = setOf(
            "/api/v1/auth/login",
            "/api/v1/auth/dev-ai/consent/token",
            "/api/v1/auth/dev-ai/consent/confirm",
            "/api/v1/auth/dev-ai/consent/email-code/request",
            "/api/v1/auth/dev-ai/consent/email-code/confirm",
            "/api/v1/auth/dev-ai/disconnect/handoff",
        )
        val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")
        const val HTTPS_DEFAULT_PORT = 443
    }
}
