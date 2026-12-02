package com.ranikunlabs.platform.gateway.route

import com.ranikunlabs.platform.gateway.GatewayApplication
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.reactive.server.WebTestClient

/** Same refused carelog-be upstream, marker not enabled (the default outside DEV). Behaviour must be unchanged. */
@SpringBootTest(
    classes = [GatewayApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "PLATFORM_GATEWAY_PORT=0",
        "PLATFORM_GATEWAY_REDIS_HOST=127.0.0.1",
        "PLATFORM_GATEWAY_REDIS_PORT=1",
        "PLATFORM_GATEWAY_REDIS_KEY_PREFIX=platform:gateway:",
        "PLATFORM_GATEWAY_AUTH_URI=http://127.0.0.1:39158",
        "PLATFORM_GATEWAY_CARELOG_BE_URI=http://127.0.0.1:39165",
        "PLATFORM_GATEWAY_CARELOG_RAG_URI=http://127.0.0.1:39166",
        "PLATFORM_GATEWAY_INTERNAL_SECRET=marker-disabled-test-secret",
        "PLATFORM_GATEWAY_JWT_VERIFICATION_SECRET=platform-gateway-marker-disabled-test-secret-key"
    ]
)
@AutoConfigureWebTestClient
class CarelogConnectFailureMarkerDisabledHttpIntegrationTest(
    @Autowired private val webTestClient: WebTestClient
) {

    @Test
    fun `with the marker disabled a refused carelog-be upstream keeps the default error and no marker`() {
        webTestClient.get()
            .uri("/api/v1/users/managers")
            .exchange()
            .expectStatus().is5xxServerError
            .expectHeader().doesNotExist("X-Ranikun-Upstream-Unavailable")
    }
}
