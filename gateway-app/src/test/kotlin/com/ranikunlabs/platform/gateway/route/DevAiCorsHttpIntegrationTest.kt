package com.ranikunlabs.platform.gateway.route

import com.ranikunlabs.platform.gateway.GatewayApplication
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.test.web.reactive.server.WebTestClient

@SpringBootTest(classes = [GatewayApplication::class], webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "PLATFORM_GATEWAY_PORT=0",
        "PLATFORM_GATEWAY_AUTH_URI=http://127.0.0.1:39159",
        "PLATFORM_GATEWAY_REDIS_HOST=localhost",
        "PLATFORM_GATEWAY_REDIS_PORT=6379",
        "PLATFORM_GATEWAY_REDIS_KEY_PREFIX=platform:gateway:",
        "PLATFORM_GATEWAY_CARELOG_BE_URI=http://localhost:8080",
        "PLATFORM_GATEWAY_INTERNAL_SECRET=test-secret",
        "PLATFORM_GATEWAY_JWT_VERIFICATION_SECRET=registration-test-secret-long-enough-123456",
        "PLATFORM_GATEWAY_CARELOG_REGISTRATION_ENABLED=true",
        "platform.gateway.carelog-registration-allowed-origins[0]=https://carelog.example",
        "platform.gateway.dev-ai-cors-allowed-origin=https://devai.ranikunlabs.com"
    ])
@AutoConfigureWebTestClient
class DevAiCorsHttpIntegrationTest {
    @Autowired private lateinit var client: WebTestClient

    @Test
    fun `preflight on handoff and login is answered by gateway for dev ai origin only`() {
        listOf("/api/v1/auth/login", "/api/v1/auth/dev-ai/disconnect/handoff").forEach { path ->
            client.options().uri("http://localhost$path").header(HttpHeaders.ORIGIN, "https://devai.ranikunlabs.com")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "Authorization, Content-Type")
                .exchange().expectStatus().isOk
                .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://devai.ranikunlabs.com")
                .expectHeader().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)
            client.options().uri("http://localhost$path").header(HttpHeaders.ORIGIN, "https://other.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .exchange().expectStatus().isForbidden
        }
    }

    @Test
    fun `actual post to login from dev ai origin carries exact allow-origin header`() {
        client.post().uri("http://localhost/api/v1/auth/login")
            .header(HttpHeaders.ORIGIN, "https://devai.ranikunlabs.com")
            .header(HttpHeaders.CONTENT_TYPE, "application/json")
            .bodyValue("{}")
            .exchange()
            .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://devai.ranikunlabs.com")
            .expectHeader().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)
    }

    @Test
    fun `actual post to login from other origin is forbidden`() {
        client.post().uri("http://localhost/api/v1/auth/login")
            .header(HttpHeaders.ORIGIN, "https://other.example")
            .header(HttpHeaders.CONTENT_TYPE, "application/json")
            .bodyValue("{}")
            .exchange()
            .expectStatus().isForbidden
    }

    @Test
    fun `carelog registration cors is unchanged`() {
        client.options().uri("http://localhost/api/v1/auth/carelog/registration")
            .header(HttpHeaders.ORIGIN, "https://carelog.example")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
            .exchange().expectStatus().isOk
            .expectHeader().valueEquals(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://carelog.example")
        client.options().uri("http://localhost/api/v1/auth/carelog/registration")
            .header(HttpHeaders.ORIGIN, "https://devai.ranikunlabs.com")
            .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
            .exchange().expectStatus().isForbidden
    }
}
