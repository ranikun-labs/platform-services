package com.ranikunlabs.platform.gateway.route

import com.ranikunlabs.platform.gateway.GatewayApplication
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.reactive.server.WebTestClient
import reactor.netty.DisposableServer
import reactor.netty.http.server.HttpServer
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(
    classes = [GatewayApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "PLATFORM_GATEWAY_PORT=0",
        "PLATFORM_GATEWAY_REDIS_HOST=127.0.0.1",
        "PLATFORM_GATEWAY_REDIS_PORT=1",
        "PLATFORM_GATEWAY_REDIS_KEY_PREFIX=platform:gateway:",
        "PLATFORM_GATEWAY_AUTH_URI=http://127.0.0.1:39158",
        "PLATFORM_GATEWAY_INTERNAL_SECRET=auth-failure-test-secret",
        "PLATFORM_GATEWAY_JWT_VERIFICATION_SECRET=platform-gateway-auth-failure-test-secret-key"
    ]
)
@AutoConfigureWebTestClient
class GatewayAuthUpstreamFailureHttpIntegrationTest(
    @Autowired private val webTestClient: WebTestClient
) {

    @BeforeEach
    fun resetFixture() {
        carelogInvocations.set(0)
    }

    @Test
    fun `unreachable Auth upstream returns 5xx without falling through to Carelog`() {
        webTestClient.post()
            .uri("/api/v1/auth/login")
            .exchange()
            .expectStatus().is5xxServerError

        assertThat(carelogInvocations).hasValue(0)
    }

    private companion object {
        val carelogInvocations = AtomicInteger()
        // Port 0 (the OS picks a free port). The Carelog URI is set as a system property in startUpstream.
        // The Auth URI (127.0.0.1:39158) stays a fixed, unbound address on purpose: the test needs Auth to be unreachable.
        lateinit var carelogUpstream: DisposableServer

        @JvmStatic
        @BeforeAll
        fun startUpstream() {
            carelogUpstream = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle { _, response ->
                    carelogInvocations.incrementAndGet()
                    response.status(200).sendString(reactor.core.publisher.Mono.just("CARELOG"))
                }
                .bindNow()
            System.setProperty("PLATFORM_GATEWAY_CARELOG_BE_URI", "http://127.0.0.1:${carelogUpstream.port()}")
        }

        @JvmStatic
        @AfterAll
        fun stopUpstream() {
            carelogUpstream.disposeNow()
            System.clearProperty("PLATFORM_GATEWAY_CARELOG_BE_URI")
        }
    }
}
