package com.ranikunlabs.platform.gateway.filter

import com.ranikunlabs.platform.gateway.blacklist.RedisBlacklistService
import com.ranikunlabs.platform.gateway.config.FinanceReferenceJwtConfig
import com.ranikunlabs.platform.gateway.config.FinanceReferenceJwtKeyConfig
import com.ranikunlabs.platform.gateway.config.FinanceReferenceProfileGuard
import com.ranikunlabs.platform.gateway.config.GatewayConfig
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date

/**
 * Regression guard: tokens shaped exactly like the claims each legitimate Core access-token issuer produces
 * must still pass the Gateway. Claim shapes are copied from the Core sources cited on each test.
 *
 * - Core login, refresh rotate, and Kakao OAuth share JwtTokenProvider.generateAccessToken:
 *   platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/token/JwtTokenProvider.java:47-58
 *   (claims: sub, organizationId, role, publicId, iat, exp; HS256 with the Core JWT secret).
 * - Finance reference access token:
 *   platform-core/identity/src/main/java/com/ranikunlabs/platform/identity/adapter/token/FinanceReferenceJwtAccessTokenIssuer.java:36-44
 *   (claims: sub (opaque), iss, aud (single string), token_use=access, iat, exp; HS256 with the reference key).
 */
class LegitimateIssuerTokenRegressionTest {

    private val coreSecret = "platform-gateway-regression-core-secret-key-0123456789abcdef"
    private val coreKey = Keys.hmacShaKeyFor(coreSecret.toByteArray(StandardCharsets.UTF_8))
    private val referenceSecret = "platform-gateway-regression-finance-reference-key-0123456789"
    private val referenceKey = Keys.hmacShaKeyFor(referenceSecret.toByteArray(StandardCharsets.UTF_8))
    private val internalSecret = "test-internal-secret"
    private val organizationId = "11111111-1111-1111-1111-111111111111"
    private val publicId = "22222222-2222-2222-2222-222222222222"
    private val accountId = "9f8c1f5a-8a1a-4f9f-b9e3-2cc1d3b1a123"

    private val coreConfig = GatewayConfig(
        internalSecret = internalSecret,
        jwtVerificationSecret = coreSecret
    )

    private val financeConfig = GatewayConfig(
        internalSecret = internalSecret,
        jwtVerificationSecret = coreSecret,
        financeReference = FinanceReferenceJwtConfig(
            enabled = true,
            jwt = FinanceReferenceJwtKeyConfig(verificationKey = referenceSecret),
            issuer = FinanceReferenceProfileGuard.EXPECTED_ISSUER,
            audience = FinanceReferenceProfileGuard.EXPECTED_AUDIENCE,
            purpose = FinanceReferenceProfileGuard.EXPECTED_PURPOSE,
            clockSkewSeconds = 30,
            maxTokenLifetimeSeconds = 300
        )
    )

    /** Mirrors the Carelog filter wiring used by the characterization tests. */
    private fun coreFilter(redis: ReactiveStringRedisTemplate): JwtGlobalFilter = JwtGlobalFilter(
        JwtVerifier(coreSecret),
        RedisBlacklistService(redis),
        coreConfig,
        AuthPublicRequestMatcher(),
        OAuthPublicRequestMatcher()
    )

    /** Mirrors the strict Finance reference wiring (financeReference.enabled = true). */
    private fun financeFilter(redis: ReactiveStringRedisTemplate): JwtGlobalFilter = JwtGlobalFilter(
        JwtVerifier(coreSecret),
        RedisBlacklistService(redis),
        financeConfig,
        AuthPublicRequestMatcher(),
        OAuthPublicRequestMatcher(financeConfig)
    )

    /**
     * Same claim set as JwtTokenProvider.generateAccessToken. Login, rotate and Kakao all call it,
     * so one shape covers all three legitimate Core issuance paths.
     */
    private fun coreAccessToken(
        subject: String = accountId,
        role: String = "MANAGER",
        issuedAt: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS),
        validity: Long = 3600
    ): String = Jwts.builder()
        .subject(subject)
        .claim("organizationId", organizationId)
        .claim("role", role)
        .claim("publicId", publicId)
        .issuedAt(Date.from(issuedAt))
        .expiration(Date.from(issuedAt.plusSeconds(validity)))
        .signWith(coreKey)
        .compact()

    /** Same claim set as FinanceReferenceJwtAccessTokenIssuer.issue (HS256, reference key). */
    private fun financeReferenceAccessToken(subject: String = accountId): String {
        val issuedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        return Jwts.builder()
            .subject(subject)
            .issuer(FinanceReferenceProfileGuard.EXPECTED_ISSUER)
            .audience().single(FinanceReferenceProfileGuard.EXPECTED_AUDIENCE)
            .claim("token_use", "access")
            .issuedAt(Date.from(issuedAt))
            .expiration(Date.from(issuedAt.plusSeconds(300)))
            .signWith(referenceKey, Jwts.SIG.HS256)
            .compact()
    }

    @Test
    fun `Core login access token passes and gets trusted headers`() {
        assertCoreTokenForwarded(coreAccessToken(), "/api/v1/patients")
    }

    @Test
    fun `Core refresh rotate access token passes and gets trusted headers`() {
        // Rotate issues a new access token for the same account with a fresh iat/exp; the claim shape is unchanged.
        assertCoreTokenForwarded(coreAccessToken(), "/api/v1/patients")
    }

    @Test
    fun `Core Kakao OAuth access token passes and gets trusted headers`() {
        // OAuthLoginService.issueEligibleClaims -> AuthTokenIssuanceService.issue -> JwtTokenProvider (same shape).
        assertCoreTokenForwarded(coreAccessToken(), "/api/v1/patients")
    }

    @Test
    fun `Finance reference access token passes on Finance path and forwards only the verified subject`() {
        val redis = mock(ReactiveStringRedisTemplate::class.java)
        val token = financeReferenceAccessToken()
        `when`(redis.hasKey("blacklist:$token")).thenReturn(Mono.just(false))
        var downstream: ServerWebExchange? = null
        val chain = GatewayFilterChain { exchange ->
            downstream = exchange
            Mono.empty()
        }
        val request = exchange(
            "/api/finance/journals",
            mapOf(
                "Authorization" to "Bearer $token",
                "X-User-Id" to "attacker",
                "X-Organization-Id" to "evil-org",
                "X-Role" to "ADMIN"
            )
        )

        financeFilter(redis).filter(request, chain).block()

        assertThat(downstream).isNotNull
        assertThat(downstream!!.getAttribute<String>(VERIFIED_IDENTITY_SUBJECT_ATTRIBUTE)).isEqualTo(accountId)
        // The strict Finance path does not inject Core trusted headers; spoofed ones must be stripped.
        assertThat(downstream!!.request.headers.getFirst("X-User-Id")).isNull()
        assertThat(downstream!!.request.headers.getFirst("X-Organization-Id")).isNull()
        assertThat(downstream!!.request.headers.getFirst("X-Role")).isNull()
        assertThat(downstream!!.request.headers.getFirst("X-Gateway-Secret")).isNull()
    }

    @Test
    fun `Core access token is rejected on the strict Finance path`() {
        // Separation guard: the Finance path accepts only the reference token format, never a Core token.
        val redis = mock(ReactiveStringRedisTemplate::class.java)
        val token = coreAccessToken()
        `when`(redis.hasKey("blacklist:$token")).thenReturn(Mono.just(false))
        var downstream: ServerWebExchange? = null
        val chain = GatewayFilterChain { exchange ->
            downstream = exchange
            Mono.empty()
        }
        val request = exchange("/api/finance/journals", mapOf("Authorization" to "Bearer $token"))

        financeFilter(redis).filter(request, chain).block()

        assertThat(request.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(downstream).isNull()
    }

    private fun assertCoreTokenForwarded(token: String, path: String) {
        val redis = mock(ReactiveStringRedisTemplate::class.java)
        `when`(redis.hasKey("blacklist:$token")).thenReturn(Mono.just(false))
        var downstream: ServerWebExchange? = null
        val chain = GatewayFilterChain { exchange ->
            downstream = exchange
            Mono.empty()
        }
        val request = exchange(path, mapOf("Authorization" to "Bearer $token", "X-Role" to "ADMIN"))

        coreFilter(redis).filter(request, chain).block()

        assertThat(downstream).isNotNull
        val headers = downstream!!.request.headers
        assertThat(headers.getFirst("X-User-Id")).isEqualTo(accountId)
        assertThat(headers.getFirst("X-Organization-Id")).isEqualTo(organizationId)
        assertThat(headers.getFirst("X-Role")).isEqualTo("MANAGER")
        assertThat(headers.getFirst("X-Public-Id")).isEqualTo(publicId)
        assertThat(headers.getFirst("X-Gateway-Secret")).isEqualTo(internalSecret)
    }

    private fun exchange(path: String, headers: Map<String, String> = emptyMap()): MockServerWebExchange {
        val builder = MockServerHttpRequest.method(HttpMethod.GET, path)
        headers.forEach { (name, value) -> builder.header(name, value) }
        return MockServerWebExchange.from(builder.build())
    }
}
