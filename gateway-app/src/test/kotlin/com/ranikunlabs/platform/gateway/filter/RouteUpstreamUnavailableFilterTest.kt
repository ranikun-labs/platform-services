package com.ranikunlabs.platform.gateway.filter

import io.netty.channel.ConnectTimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.http.HttpStatus
import org.springframework.http.HttpMethod
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Mono
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class RouteUpstreamUnavailableFilterTest {

    private val filter = RouteUpstreamUnavailableFilter()

    private fun exchangeOn(routeId: String?): MockServerWebExchange {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/swagger-ui"))
        if (routeId != null) {
            val route = Route.async().id(routeId).uri("http://127.0.0.1:1").predicate { true }.build()
            exchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route
        }
        return exchange
    }

    /** Runs the filter with a chain that fails with [failure]. Returns the error that was propagated, or null if handled. */
    private fun run(exchange: MockServerWebExchange, failure: Throwable): Throwable? {
        val chain = GatewayFilterChain { Mono.error<Void>(failure) }
        return filter.filter(exchange, chain).then(Mono.empty<Throwable>())
            .onErrorResume { Mono.just(it) }
            .block()
    }

    @Test
    fun `product HTTP errors pass through without a wake marker or retry`() {
        for (routeId in listOf("finance-be", "carelog-be")) {
            for (status in listOf(HttpStatus.FORBIDDEN, HttpStatus.TOO_MANY_REQUESTS,
                HttpStatus.BAD_GATEWAY, HttpStatus.GATEWAY_TIMEOUT)) {
                val exchange = exchangeOn(routeId)
                var calls = 0
                val chain = GatewayFilterChain {
                    calls++
                    exchange.response.statusCode = status
                    exchange.response.headers.set("X-Test-Upstream", "preserved")
                    val body = exchange.response.bufferFactory().wrap("product-error".toByteArray())
                    exchange.response.writeWith(Mono.just(body))
                }

                filter.filter(exchange, chain).block()

                assertThat(calls).isEqualTo(1)
                assertThat(exchange.response.statusCode).isEqualTo(status)
                assertThat(exchange.response.headers["X-Test-Upstream"]).containsExactly("preserved")
                assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).isNull()
                assertThat(exchange.response.headers["Retry-After"]).isNull()
                assertThat(exchange.response.bodyAsString.block()).isEqualTo("product-error")
            }
        }
    }

    @Test
    fun `product read timeouts are propagated without wake marker or retry`() {
        for (routeId in listOf("finance-be", "carelog-be")) {
            for (method in listOf(HttpMethod.GET, HttpMethod.POST)) {
                val exchange = MockServerWebExchange.from(MockServerHttpRequest.method(method, "/api/test"))
                exchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] =
                    Route.async().id(routeId).uri("http://127.0.0.1:1").predicate { true }.build()
                val failure = SocketTimeoutException("read timed out")
                var calls = 0
                val chain = GatewayFilterChain { calls++; Mono.error<Void>(failure) }

                val error = filter.filter(exchange, chain).then(Mono.empty<Throwable>())
                    .onErrorResume { Mono.just(it) }.block()

                assertThat(error).isSameAs(failure)
                assertThat(calls).isEqualTo(1)
                assertThat(exchange.response.statusCode).isNull()
                assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).isNull()
                assertThat(exchange.response.headers["Retry-After"]).isNull()
            }
        }
    }

    @Test
    fun `product connection failures get their ECS marker without retry`() {
        for ((routeId, product) in mapOf("finance-be" to "finance", "carelog-be" to "carelog")) {
            val exchange = exchangeOn(routeId)
            var calls = 0
            val chain = GatewayFilterChain { calls++; Mono.error<Void>(ConnectException("refused")) }

            filter.filter(exchange, chain).block()

            assertThat(calls).isEqualTo(1)
            assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly(product)
            assertThat(exchange.response.headers["Retry-After"]).containsExactly("10")
        }
    }

    @Test
    fun `connect refused on carelog-be answers 503 with the carelog marker`() {
        val exchange = exchangeOn("carelog-be")

        val error = run(exchange, ConnectException("Connection refused"))

        assertThat(error).isNull()
        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly("carelog")
        assertThat(exchange.response.headers.contentType.toString()).startsWith("application/json")
        assertThat(exchange.response.headers["Retry-After"]).containsExactly("10")
        assertThat(exchange.response.bodyAsString.block()).isEqualTo("{\"code\":\"upstream_unavailable\"}")
    }

    @Test
    fun `unresolvable upstream and connect timeout on finance-be answer the finance marker`() {
        val unresolved = exchangeOn("finance-be")
        assertThat(run(unresolved, UnknownHostException("cloud map name not found"))).isNull()
        assertThat(unresolved.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly("finance")

        val timedOut = exchangeOn("finance-be")
        assertThat(run(timedOut, ConnectTimeoutException("connect timed out"))).isNull()
        assertThat(timedOut.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly("finance")
    }

    @Test
    fun `a connect failure wrapped in another exception on the proxy hop is still recognised`() {
        val exchange = exchangeOn("carelog-be")
        val wrapped = IllegalStateException("routing failed", ConnectException("Connection refused"))

        assertThat(run(exchange, wrapped)).isNull()
        assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly("carelog")
    }

    @Test
    fun `a Redis connection failure that wraps a connect error is never the product marker`() {
        val exchange = exchangeOn("carelog-be")
        val redis = RedisConnectionFailureException("Unable to connect to Redis", ConnectException("Connection refused"))

        assertThat(run(exchange, redis)).isSameAs(redis)
        assertThat(exchange.response.statusCode).isNull()
        assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).isNull()
    }

    @Test
    fun `a read timeout after connecting is not reclassified`() {
        val exchange = exchangeOn("carelog-be")
        val failure = SocketTimeoutException("read timed out")

        assertThat(run(exchange, failure)).isSameAs(failure)
        assertThat(exchange.response.statusCode).isNull()
    }

    @Test
    fun `connect refused on a Platform Core route answers 503 with Retry-After and no product marker`() {
        for (routeId in RouteUpstreamUnavailableFilter.PLATFORM_CORE_ROUTES) {
            val exchange = exchangeOn(routeId)

            assertThat(run(exchange, ConnectException("Connection refused"))).isNull()
            assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            assertThat(exchange.response.headers["Retry-After"]).containsExactly("10")
            assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).isNull()
            assertThat(exchange.response.bodyAsString.block()).isEqualTo("{\"code\":\"upstream_unavailable\"}")
        }
    }

    @Test
    fun `a read timeout on a Platform Core route is not reclassified (a retried POST could duplicate)`() {
        val exchange = exchangeOn("finance-reference-signup")
        val failure = SocketTimeoutException("read timed out")

        assertThat(run(exchange, failure)).isSameAs(failure)
        assertThat(exchange.response.statusCode).isNull()
    }

    @Test
    fun `other routes keep the default error handling even on connect failure`() {
        for (routeId in listOf("auth-login", "gateway-auth")) {
            val exchange = exchangeOn(routeId)
            val failure = ConnectException("Connection refused")

            assertThat(run(exchange, failure)).isSameAs(failure)
            assertThat(exchange.response.statusCode).isNull()
        }
    }

    @Test
    fun `the Platform Core route set matches every application yml route that targets the auth uri`() {
        val yml = requireNotNull(javaClass.classLoader.getResource("application.yml")).readText()
        val coreIds = Regex("""- id: ([\w-]+)\s+uri: \$\{PLATFORM_GATEWAY_AUTH_URI}""")
            .findAll(yml).map { it.groupValues[1] }.toSet()

        assertThat(coreIds).isNotEmpty()
        assertThat(RouteUpstreamUnavailableFilter.PLATFORM_CORE_ROUTES).isEqualTo(coreIds)
    }

    @Test
    fun `a request with no matched route keeps the default error handling`() {
        val exchange = exchangeOn(null)
        val failure = ConnectException("Connection refused")

        assertThat(run(exchange, failure)).isSameAs(failure)
        assertThat(exchange.response.statusCode).isNull()
    }

    @Test
    fun `the product comes from the route table only`() {
        assertThat(RouteUpstreamUnavailableFilter.ROUTE_PRODUCTS)
            .containsExactlyInAnyOrderEntriesOf(mapOf("carelog-be" to "carelog", "finance-be" to "finance"))
    }
}
