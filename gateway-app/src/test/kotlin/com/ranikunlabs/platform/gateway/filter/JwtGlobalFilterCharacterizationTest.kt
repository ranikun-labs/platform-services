package com.ranikunlabs.platform.gateway.filter

import com.ranikunlabs.platform.gateway.blacklist.RedisBlacklistService
import com.ranikunlabs.platform.gateway.config.GatewayConfig
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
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
import java.util.Date

class JwtGlobalFilterCharacterizationTest {

    private val secret = "platform-gateway-characterization-test-secret-key-0123456789"
    private val key = Keys.hmacShaKeyFor(secret.toByteArray(StandardCharsets.UTF_8))
    private val internalSecret = "test-internal-secret"
    private val organizationId = "11111111-1111-1111-1111-111111111111"
    private val publicId = "22222222-2222-2222-2222-222222222222"
    private val emailSubject = "manager@example.com"

    private lateinit var redisTemplate: ReactiveStringRedisTemplate
    private lateinit var filter: JwtGlobalFilter
    private var capturedExchange: ServerWebExchange? = null
    private val chain = GatewayFilterChain { exchange ->
        capturedExchange = exchange
        Mono.empty()
    }

    @Test
    fun `registration disabled is never forwarded including authenticated requests`() {
        val request = exchange(HttpMethod.POST, "/api/v1/auth/carelog/registration",
            mapOf("Authorization" to "Bearer anything"))
        filter.filter(request, chain).block()
        assertThat(request.response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(capturedExchange).isNull()
    }

    @Test
    fun `registration enabled forwards exact POST and preserves idempotency key`() {
        val config = GatewayConfig(internalSecret = internalSecret, jwtVerificationSecret = secret,
            carelogRegistrationEnabled = true)
        val enabled = JwtGlobalFilter(JwtVerifier(secret), RedisBlacklistService(redisTemplate),
            config, AuthPublicRequestMatcher(config), OAuthPublicRequestMatcher(config))
        val request = exchange(HttpMethod.POST, "/api/v1/auth/carelog/registration",
            mapOf("Idempotency-Key" to "test-operation"))
        enabled.filter(request, chain).block()
        assertThat(headerOf("Idempotency-Key")).isEqualTo("test-operation")
        assertThat(headerOf("X-Gateway-Secret")).isEqualTo(internalSecret)
        verifyNoInteractions(redisTemplate)
    }

    @BeforeEach
    fun setUp() {
        redisTemplate = mock(ReactiveStringRedisTemplate::class.java)
        val config = GatewayConfig(
            publicPaths = listOf(
                "/api/v1/swagger-ui"
            ),
            internalSecret = internalSecret,
            jwtVerificationSecret = secret
        )
        filter = JwtGlobalFilter(
            JwtVerifier(secret),
            RedisBlacklistService(redisTemplate),
            config,
            AuthPublicRequestMatcher(),
            OAuthPublicRequestMatcher()
        )
        capturedExchange = null
    }

    @Test
    fun `configured Product public prefix preserves startsWith behavior and injects only gateway secret`() {
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/swagger-ui/extra",
            mapOf(
                "X-User-Id" to "spoofed-user",
                "X-Gateway-Secret" to "spoofed-secret",
                "X-Service-Id" to "spoofed-service",
                "X-Service-Secret" to "spoofed-service-secret"
            )
        )

        filter.filter(exchange, chain).block()

        assertThat(headerOf("X-Gateway-Secret")).isEqualTo(internalSecret)
        assertThat(headerOf("X-User-Id")).isNull()
        assertThat(headerOf("X-Service-Id")).isNull()
        assertThat(headerOf("X-Service-Secret")).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "/api/v1/users/managers",
        "/api/v1/users/managers/extra"
    ])
    fun `retired carelog signup path is no longer public and requires authentication`(path: String) {
        val request = exchange(HttpMethod.POST, path)

        filter.filter(request, chain).block()

        assertThat(request.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "/api/v1/auth/login",
        "/api/v1/auth/refresh"
    ])
    fun `exact Auth POST endpoints are public and strip externally supplied service headers`(path: String) {
        val exchange = exchange(
            HttpMethod.POST,
            path,
            mapOf(
                "X-Service-Id" to "spoofed-service",
                "X-Service-Secret" to "spoofed-service-secret"
            )
        )

        filter.filter(exchange, chain).block()

        assertThat(headerOf("X-Gateway-Secret")).isEqualTo(internalSecret)
        assertThat(headerOf("X-Service-Id")).isNull()
        assertThat(headerOf("X-Service-Secret")).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @Test
    fun `OPTIONS on a configured public prefix retains the current public-path behavior`() {
        val exchange = exchange(HttpMethod.OPTIONS, "/api/v1/auth/login")

        filter.filter(exchange, chain).block()

        assertThat(headerOf("X-Gateway-Secret")).isEqualTo(internalSecret)
        assertThat(exchange.response.statusCode).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "/api/v1/auth/oauth/kakao/authorization",
        "/api/v1/auth/oauth/kakao/exchange"
    ])
    fun `exact OAuth POST routes bypass JWT and remove spoofed identity headers`(path: String) {
        val exchange = exchange(
            HttpMethod.POST,
            path,
            mapOf(
                "X-User-Id" to "spoofed-user",
                "X-Organization-Id" to "spoofed-org",
                "X-Role" to "spoofed-role",
                "X-Public-Id" to "spoofed-public",
                "X-Gateway-Secret" to "spoofed-secret",
                "X-Service-Id" to "spoofed-service",
                "X-Service-Secret" to "spoofed-service-secret"
            )
        )

        filter.filter(exchange, chain).block()

        assertThat(headerOf("X-Gateway-Secret")).isEqualTo(internalSecret)
        assertThat(headerOf("X-User-Id")).isNull()
        assertThat(headerOf("X-Organization-Id")).isNull()
        assertThat(headerOf("X-Role")).isNull()
        assertThat(headerOf("X-Public-Id")).isNull()
        assertThat(headerOf("X-Service-Id")).isNull()
        assertThat(headerOf("X-Service-Secret")).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "/api/v1/internal",
        "/api/v1/internal/identity/claims/11111111-1111-1111-1111-111111111111"
    ])
    fun `internal API paths are forbidden before authentication or routing`(path: String) {
        val exchange = exchange(
            HttpMethod.GET,
            path,
            mapOf(
                "X-Service-Id" to "platform-identity",
                "X-Service-Secret" to "spoofed-service-secret"
            )
        )

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(capturedExchange).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @Test
    fun `service credentials never bypass user authentication`() {
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/patients",
            mapOf(
                "X-Service-Id" to "platform-identity",
                "X-Service-Secret" to "platform-identity-service-secret-0123456789"
            )
        )

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "GET /api/v1/auth/oauth/kakao/authorization",
        "PUT /api/v1/auth/oauth/kakao/exchange",
        "POST /api/v1/auth/oauth/kakao/authorization/extra",
        "POST /api/v1/auth/oauth/kakao/link"
    ])
    fun `non exact OAuth requests remain protected`(request: String) {
        val (method, path) = request.split(" ", limit = 2)
        val exchange = exchange(HttpMethod.valueOf(method), path)

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @Test
    fun `missing authorization returns unauthorized`() {
        val exchange = exchange(HttpMethod.GET, "/api/v1/patients")

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
    }

    @Test
    fun `OPTIONS on a protected path remains unauthorized without special handling`() {
        val exchange = exchange(HttpMethod.OPTIONS, "/api/v1/patients")

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
    }

    @ParameterizedTest
    @ValueSource(strings = ["Bearer", "bearer valid-token", "NotBearer x", " Bearer x"])
    fun `malformed bearer returns unauthorized`(authorization: String) {
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/patients",
            mapOf("Authorization" to authorization)
        )

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
    }

    @Test
    fun `empty bearer preserves IllegalArgumentException propagation`() {
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/patients",
            mapOf("Authorization" to "Bearer ")
        )

        assertThatThrownBy { filter.filter(exchange, chain) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThat(capturedExchange).isNull()
    }

    @Test
    fun `blacklisted token returns unauthorized`() {
        val token = validToken(emailSubject)
        `when`(redisTemplate.hasKey("blacklist:$token")).thenReturn(Mono.just(true))
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/patients",
            mapOf("Authorization" to "Bearer $token")
        )

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
    }

    @Test
    fun `blacklist failure propagates without downstream`() {
        val token = validToken(emailSubject)
        val failure = RuntimeException("redis down")
        `when`(redisTemplate.hasKey("blacklist:$token")).thenReturn(Mono.error(failure))
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/patients",
            mapOf("Authorization" to "Bearer $token")
        )

        assertThatThrownBy { filter.filter(exchange, chain).block() }
            .isSameAs(failure)
        assertThat(capturedExchange).isNull()
    }

    @Test
    fun `invalid JWT returns unauthorized`() {
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/patients",
            mapOf("Authorization" to "Bearer not-a-jwt")
        )

        filter.filter(exchange, chain).block()

        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
        verifyNoInteractions(redisTemplate)
    }

    @Test
    fun `valid token injects claims and replaces spoofed trusted headers`() {
        val token = validToken(emailSubject)
        `when`(redisTemplate.hasKey("blacklist:$token")).thenReturn(Mono.just(false))
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/patients",
            mapOf(
                "Authorization" to "Bearer $token",
                "X-User-Id" to "attacker",
                "X-Organization-Id" to "evil-org",
                "X-Role" to "ADMIN",
                "X-Public-Id" to "evil-public",
                "X-Gateway-Secret" to "leaked-secret",
                "X-Service-Id" to "spoofed-service",
                "X-Service-Secret" to "spoofed-service-secret"
            )
        )

        filter.filter(exchange, chain).block()

        assertThat(headerOf("X-User-Id")).isEqualTo(emailSubject)
        assertThat(headerOf("X-Organization-Id")).isEqualTo(organizationId)
        assertThat(headerOf("X-Role")).isEqualTo("MANAGER")
        assertThat(headerOf("X-Public-Id")).isEqualTo(publicId)
        assertThat(headerOf("X-Gateway-Secret")).isEqualTo(internalSecret)
        assertThat(headerOf("X-Service-Id")).isNull()
        assertThat(headerOf("X-Service-Secret")).isNull()
    }

    @ParameterizedTest
    @ValueSource(strings = ["/api/v1/patients", "/api/v1/patients/x"])
    fun `refresh-shaped JWT with only sub and jti is rejected before downstream`(path: String) {
        val refreshToken = Jwts.builder()
            .subject(emailSubject)
            .id("33333333-3333-3333-3333-333333333333")
            .expiration(Date(4102444800000L))
            .signWith(key)
            .compact()

        assertRejectedBeforeDownstream(refreshToken, path)
    }

    @Test
    fun `complete access token reaches protected api route with trusted headers`() {
        val token = signedAccessToken(identityClaims())
        `when`(redisTemplate.hasKey("blacklist:$token")).thenReturn(Mono.just(false))

        filter.filter(exchange(HttpMethod.GET, "/api/v1/patients/x", mapOf("Authorization" to "Bearer $token")), chain)
            .block()

        assertThat(capturedExchange).isNotNull
        assertThat(headerOf("X-User-Id")).isEqualTo(emailSubject)
        assertThat(headerOf("X-Organization-Id")).isEqualTo(organizationId)
        assertThat(headerOf("X-Role")).isEqualTo("MANAGER")
        assertThat(headerOf("X-Public-Id")).isEqualTo(publicId)
        assertThat(headerOf("X-Gateway-Secret")).isEqualTo(internalSecret)
    }

    @ParameterizedTest
    @ValueSource(strings = ["organizationId", "publicId"])
    fun `access token missing an identity claim is rejected before downstream`(missingClaim: String) {
        val token = signedAccessToken(identityClaims() - missingClaim)

        assertRejectedBeforeDownstream(token, "/api/v1/patients")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "   "])
    fun `access token with blank role is rejected before downstream`(role: String) {
        val token = signedAccessToken(identityClaims() + ("role" to role))

        assertRejectedBeforeDownstream(token, "/api/v1/patients")
    }

    @Test
    fun `UUID accountId subject reaches downstream as X-User-Id`() {
        val accountId = "9f8c1f5a-8a1a-4f9f-b9e3-2cc1d3b1a123"
        val token = validToken(accountId)
        `when`(redisTemplate.hasKey("blacklist:$token")).thenReturn(Mono.just(false))
        val downstreamFixture = GatewayFilterChain { downstreamExchange ->
            assertThat(downstreamExchange.request.headers.getFirst("X-User-Id")).isEqualTo(accountId)
            Mono.empty()
        }
        val exchange = exchange(
            HttpMethod.GET,
            "/api/v1/account/me",
            mapOf("Authorization" to "Bearer $token")
        )

        filter.filter(exchange, downstreamFixture).block()
    }

    private fun identityClaims(): Map<String, Any> = mapOf(
        "organizationId" to organizationId,
        "role" to "MANAGER",
        "publicId" to publicId
    )

    private fun signedAccessToken(claims: Map<String, Any>): String {
        val builder = Jwts.builder()
            .subject(emailSubject)
            .expiration(Date(4102444800000L))
        claims.forEach { (name, value) -> builder.claim(name, value) }
        return builder.signWith(key).compact()
    }

    private fun assertRejectedBeforeDownstream(token: String, path: String) {
        `when`(redisTemplate.hasKey("blacklist:$token")).thenReturn(Mono.just(false))
        val request = exchange(HttpMethod.GET, path, mapOf("Authorization" to "Bearer $token"))

        filter.filter(request, chain).block()

        assertThat(request.response.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(capturedExchange).isNull()
    }

    private fun validToken(subject: String): String = Jwts.builder()
        .subject(subject)
        .claim("organizationId", organizationId)
        .claim("role", "MANAGER")
        .claim("publicId", publicId)
        .expiration(Date(4102444800000L))
        .signWith(key)
        .compact()

    private fun exchange(
        method: HttpMethod,
        path: String,
        headers: Map<String, String> = emptyMap()
    ): MockServerWebExchange {
        val builder = MockServerHttpRequest.method(method, path)
        headers.forEach { (name, value) -> builder.header(name, value) }
        return MockServerWebExchange.from(builder.build())
    }

    private fun headerOf(name: String): String? =
        capturedExchange!!.request.headers.getFirst(name)
}
