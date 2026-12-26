package com.ranikunlabs.platform.gateway.ratelimit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.beans.factory.annotation.Autowired
import reactor.netty.DisposableServer
import reactor.netty.http.server.HttpServer
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "PLATFORM_GATEWAY_PORT=0",
        "PLATFORM_GATEWAY_REDIS_HOST=127.0.0.1",
        "PLATFORM_GATEWAY_REDIS_PORT=1",
        "PLATFORM_GATEWAY_REDIS_KEY_PREFIX=platform:gateway:",
        "PLATFORM_GATEWAY_INTERNAL_SECRET=integration-secret",
        "PLATFORM_GATEWAY_JWT_VERIFICATION_SECRET=platform-gateway-integration-secret-key-long-enough"
    ]
)
@AutoConfigureWebTestClient
class OAuthRedisDownHttpIntegrationTest(
    @Autowired private val webTestClient: WebTestClient
) {

    @BeforeEach
    fun resetInvocationCount() {
        upstreamInvocations.set(0)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "/api/v1/auth/oauth/kakao/authorization",
        "/api/v1/auth/oauth/kakao/exchange"
    ])
    fun `unreachable Redis returns 503 and does not invoke the OAuth upstream`(path: String) {
        webTestClient.post()
            .uri(path)
            .header("X-Forwarded-For", "203.0.113.10")
            .exchange()
            .expectStatus().isEqualTo(503)

        assertThat(upstreamInvocations).hasValue(0)
    }

    private companion object {
        val upstreamInvocations = AtomicInteger()

        lateinit var upstream: DisposableServer

        /**
         * The upstream listens on a port the OS picks (bind to 0). The fixed port 39153 sat in the Linux ephemeral range
         * (32768-60999), where another socket in the same JVM can take it before this bind runs. The Gateway URIs are set
         * as system properties after the upstream is bound, so they point at the real port. Spring reads system
         * properties before the context starts; the annotation no longer sets these two keys.
         */
        @JvmStatic
        @BeforeAll
        fun startUpstream() {
            upstream = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle { _, response ->
                    upstreamInvocations.incrementAndGet()
                    response.status(200).send()
                }
                .bindNow()
            val uri = "http://127.0.0.1:${upstream.port()}"
            System.setProperty("PLATFORM_GATEWAY_AUTH_URI", uri)
            System.setProperty("PLATFORM_GATEWAY_CARELOG_BE_URI", uri)
        }

        @JvmStatic
        @AfterAll
        fun stopUpstream() {
            upstream.disposeNow()
            System.clearProperty("PLATFORM_GATEWAY_AUTH_URI")
            System.clearProperty("PLATFORM_GATEWAY_CARELOG_BE_URI")
        }
    }
}
