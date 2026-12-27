package com.ranikunlabs.platform.gateway.route

import com.ranikunlabs.platform.gateway.GatewayApplication
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.reactive.server.WebTestClient
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * The carelog-be upstream is a port with nothing listening (connect refused). With the DEV marker enabled, the Gateway
 * must answer 503 with the carelog product marker, so the DEV Worker knows the product is down and may wake it.
 *
 * The refused port is picked by binding to port 0 and closing that socket before the context loads, so nothing listens on it
 * when the Gateway connects. The port is not held during the test. Another process could take it in the gap before the connect.
 * That risk is not observed in runs and is not excluded by construction (estimate, not measured). Fixed ports (39158, 39163)
 * were inside the Linux ephemeral range and could be taken by another socket, which made the connect succeed (self-connect)
 * or reach another listener.
 */
@SpringBootTest(
    classes = [GatewayApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "PLATFORM_GATEWAY_PORT=0",
        "PLATFORM_GATEWAY_REDIS_HOST=127.0.0.1",
        "PLATFORM_GATEWAY_REDIS_PORT=1",
        "PLATFORM_GATEWAY_REDIS_KEY_PREFIX=platform:gateway:",
        "PLATFORM_GATEWAY_AUTH_URI=http://127.0.0.1:19158",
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
            .uri("/api/v1/swagger-ui")
            .exchange()
            .expectStatus().isEqualTo(503)
            .expectHeader().valueEquals("X-Ranikun-Upstream-Unavailable", "carelog")
            .expectBody().json("{\"code\":\"upstream_unavailable\"}")
    }

    companion object {
        /**
         * A port that nothing listens on. The OS picks it (bind to 0) and the socket is closed before the context loads.
         * The old fixed ports 39158 and 39163 sat in the Linux ephemeral range, where an outgoing client socket can take
         * the same number (self-connect) and another test class bound 39158.
         */
        @JvmStatic
        @BeforeAll
        fun pickRefusedUpstream() {
            val port = ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", 0)); it.localPort }
            System.setProperty("PLATFORM_GATEWAY_CARELOG_BE_URI", "http://127.0.0.1:$port")
        }

        @JvmStatic
        @AfterAll
        fun clearRefusedUpstream() {
            System.clearProperty("PLATFORM_GATEWAY_CARELOG_BE_URI")
        }
    }
}
