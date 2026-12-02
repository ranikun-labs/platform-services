package com.ranikunlabs.platform.gateway.route

import com.ranikunlabs.platform.gateway.GatewayApplication
import com.ranikunlabs.platform.gateway.blacklist.RedisBlacklistService
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.ArgumentMatchers.anyString
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.test.web.reactive.server.WebTestClient
import reactor.core.publisher.Mono
import java.net.ConnectException
import java.nio.charset.StandardCharsets
import java.util.Date

/**
 * Authenticated Carelog request while Redis (the token blacklist) is down. The carelog upstream is also down, so a
 * marker here would be a false "product down" signal. The answer must be the existing auth answer, with no marker.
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
        "PLATFORM_GATEWAY_CARELOG_BE_URI=http://127.0.0.1:39167",
        "PLATFORM_GATEWAY_CARELOG_RAG_URI=http://127.0.0.1:39168",
        "PLATFORM_GATEWAY_INTERNAL_SECRET=redis-outage-test-secret",
        "PLATFORM_GATEWAY_JWT_VERIFICATION_SECRET=platform-gateway-redis-outage-test-secret-key-0123456789",
        "PLATFORM_GATEWAY_UPSTREAM_UNAVAILABLE_MARKER_ENABLED=true"
    ]
)
@AutoConfigureWebTestClient
@Import(CarelogRedisOutageHttpIntegrationTest.RedisDownConfiguration::class)
class CarelogRedisOutageHttpIntegrationTest(
    @Autowired private val webTestClient: WebTestClient
) {

    @Test
    fun `authenticated carelog request during a Redis outage gets the auth answer and no product marker`() {
        val token = Jwts.builder()
            .subject("9f8c1f5a-8a1a-4f9f-b9e3-2cc1d3b1a123")
            .claim("organizationId", "11111111-1111-1111-1111-111111111111")
            .claim("role", "MANAGER")
            .claim("publicId", "22222222-2222-2222-2222-222222222222")
            .expiration(Date(4102444800000L))
            .signWith(key)
            .compact()

        webTestClient.get()
            .uri("/api/v1/account/me")
            .header("Authorization", "Bearer $token")
            .exchange()
            .expectHeader().doesNotExist("X-Ranikun-Upstream-Unavailable")
            .expectStatus().is5xxServerError
    }

    @TestConfiguration(proxyBeanMethods = false)
    class RedisDownConfiguration {

        @Bean
        @Primary
        fun redisDownBlacklistService(): RedisBlacklistService {
            val redisTemplate = mock(ReactiveStringRedisTemplate::class.java)
            `when`(redisTemplate.hasKey(anyString())).thenReturn(
                Mono.error(RedisConnectionFailureException("Unable to connect to Redis", ConnectException("Connection refused")))
            )
            return RedisBlacklistService(redisTemplate)
        }
    }

    private companion object {
        val key = Keys.hmacShaKeyFor(
            "platform-gateway-redis-outage-test-secret-key-0123456789".toByteArray(StandardCharsets.UTF_8)
        )
    }
}
