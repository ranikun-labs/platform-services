package com.ranikunlabs.platform.gateway.config

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

class DevAiCorsConfigurationTest {
    private val origin = "https://devai.ranikunlabs.com"
    private val login = "/api/v1/auth/login"
    private val handoff = "/api/v1/auth/dev-ai/disconnect/handoff"
    private val consentConfirm = "/api/v1/auth/dev-ai/consent/confirm"
    private val consentToken = "/api/v1/auth/dev-ai/consent/token"
    private val codeRequest = "/api/v1/auth/dev-ai/consent/email-code/request"
    private val codeConfirm = "/api/v1/auth/dev-ai/consent/email-code/confirm"

    private fun filter(configured: String = origin): WebFilter =
        DevAiCorsConfiguration().devAiCorsFilter(GatewayConfig(devAiCorsAllowedOrigin = configured))

    private fun preflight(path: String, requestOrigin: String?, filter: WebFilter = filter()): MockServerWebExchange {
        val request = MockServerHttpRequest.options("http://gateway.test$path")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization, Content-Type")
        if (requestOrigin != null) request.header(HttpHeaders.ORIGIN, requestOrigin)
        val exchange = MockServerWebExchange.from(request)
        filter.filter(exchange, WebFilterChain { Mono.empty() }).block()
        return exchange
    }

    @Test
    fun `allows configured origin on both paths with exact headers and no credentials`() {
        listOf(login, consentConfirm, consentToken, codeRequest, codeConfirm, handoff).forEach { path ->
            val headers = preflight(path, origin).response.headers
            assertThat(headers.getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(origin)
            assertThat(headers.getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS)).isEqualTo("POST,OPTIONS")
            assertThat(headers.getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS))
                .isEqualTo("Authorization, Content-Type")
            assertThat(headers.containsKey(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isFalse()
        }
    }

    @Test
    fun `rejects other origin`() {
        listOf(login, consentConfirm, consentToken, codeRequest, codeConfirm, handoff).forEach { path ->
            val exchange = preflight(path, "https://elsewhere.example")
            assertThat(exchange.response.headers.containsKey(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isFalse()
        }
    }

    @Test
    fun `rejects null origin`() {
        listOf(login, consentConfirm, consentToken, codeRequest, codeConfirm, handoff).forEach { path ->
            val exchange = preflight(path, "null")
            assertThat(exchange.response.headers.containsKey(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isFalse()
        }
    }

    @Test
    fun `does not add cors headers on other paths`() {
        val exchange = preflight("/api/v1/auth/refresh", origin)
        assertThat(exchange.response.headers.containsKey(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isFalse()
        assertThat(exchange.response.headers.containsKey(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS)).isFalse()
    }

    @Test
    fun `is disabled when origin is empty`() {
        val exchange = preflight(login, origin, filter(""))
        assertThat(exchange.response.headers.containsKey(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isFalse()
    }

    @Test
    fun `rejects wildcard and malformed configured origins`() {
        listOf("*", "https://*.ranikunlabs.com", "https://devai.ranikunlabs.com/path",
            "https://user@devai.ranikunlabs.com", "https://devai.ranikunlabs.com?q=1",
            "https://bad host", "null", "https://a.example,https://b.example").forEach { bad ->
            assertThatThrownBy { filter(bad) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `rejects http origin unless host is loopback`() {
        listOf("http://devai.ranikunlabs.com", "http://10.0.0.5:8080", "http://example.localhost.evil").forEach { bad ->
            assertThatThrownBy { filter(bad) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Test
    fun `rejects explicit https port 443`() {
        assertThatThrownBy { filter("https://devai.ranikunlabs.com:443") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `allows http origin on loopback hosts`() {
        listOf("http://localhost:3000", "http://127.0.0.1:5173", "http://[::1]:5173").forEach { ok ->
            val headers = preflight(login, ok, filter(ok)).response.headers
            assertThat(headers.getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo(ok)
        }
    }
}
