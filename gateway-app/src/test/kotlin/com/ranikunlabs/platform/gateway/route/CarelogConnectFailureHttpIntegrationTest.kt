package com.ranikunlabs.platform.gateway.route

import com.ranikunlabs.platform.gateway.GatewayApplication
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.reactive.server.WebTestClient

/**
 * The carelog-be upstream is a port with nothing listening (connect refused). With the DEV marker enabled, the Gateway
 * must answer 503 with the carelog product marker, so the DEV Worker knows the product is down and may wake it.
 */
@SpringBootTest(
    classes = [GatewayApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "PLATFORM_GATEWAY_PORT=0",
        "PLATFORM_GATEWAY_REDIS_HOST=127.0.0.1",
        "PLATFORM_GATEWAY_REDIS_PORT=1",
        "PLATFORM_GATEWAY_REDIS_KEY_PREFIX=platform:gateway:",
        "PLATFORM_GATEWAY_AUTH_URI=http://127.0.0.1:39158",
        "PLATFORM_GATEWAY_CARELOG_BE_URI=http://127.0.0.1:39163",
        "PLATFORM_GATEWAY_CARELOG_RAG_URI=http://127.0.0.1:39164",
        "PLATFORM_GATEWAY_INTERNAL_SECRET=connect-failure-test-secret",
        "PLATFORM_GATEWAY_JWT_VERIFICATION_SECRET=platform-gateway-connect-failure-test-secret-key",
        "PLATFORM_GATEWAY_UPSTREAM_UNAVAILABLE_MARKER_ENABLED=true"
    ]
)
@AutoConfigureWebTestClient
class CarelogConnectFailureHttpIntegrationTest(
    @Autowired private val webTestClient: WebTestClient
) {

    @Test
    fun `refused carelog-be upstream answers 503 with the carelog marker when enabled`() {
        webTestClient.get()
            .uri("/api/v1/users/managers")
            .exchange()
            .expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("X-Ranikun-Upstream-Unavailable", "carelog")
            .expectBody().json("{\"code\":\"upstream_unavailable\"}")
    }
}
