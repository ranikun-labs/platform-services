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
        return value == value.trim() && !value.contains('*') &&
            uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.rawPath.isNullOrEmpty() && uri.port in -1..65535
    }

    private companion object {
        val ALLOWED_PATHS = setOf("/api/v1/auth/login", "/api/v1/auth/dev-ai/disconnect/handoff")
    }
}
