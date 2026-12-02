package com.ranikunlabs.platform.gateway.filter

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import reactor.core.publisher.Mono
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class RouteUpstreamUnavailableExceptionHandlerTest {

    private val handler = RouteUpstreamUnavailableExceptionHandler()

    private fun exchangeOn(routeId: String?): MockServerWebExchange {
        val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/users/managers"))
        if (routeId != null) {
            val route = Route.async().id(routeId).uri("http://127.0.0.1:1").predicate { true }.build()
            exchange.attributes[ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR] = route
        }
        return exchange
    }

    /** Runs the handler; returns the error it propagated, or null when it handled the failure. */
    private fun propagated(exchange: MockServerWebExchange, failure: Throwable): Throwable? =
        handler.handle(exchange, failure).then(Mono.empty<Throwable>())
            .onErrorResume { Mono.just(it) }
            .block()

    @Test
    fun `connect refused on carelog-be answers 503 with the carelog marker and no body detail`() {
        val exchange = exchangeOn("carelog-be")

        val error = propagated(exchange, ConnectException("Connection refused"))

        assertThat(error).isNull()
        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly("carelog")
        assertThat(exchange.response.headers.contentType.toString()).startsWith("application/json")
        assertThat(exchange.response.bodyAsString.block()).isEqualTo("{\"code\":\"upstream_unavailable\"}")
    }

    @Test
    fun `unresolvable upstream on finance-be answers 503 with the finance marker`() {
        val exchange = exchangeOn("finance-be")

        val error = propagated(exchange, UnknownHostException("cloud map name not found"))

        assertThat(error).isNull()
        assertThat(exchange.response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly("finance")
    }

    @Test
    fun `connect failure wrapped in another exception is still recognised`() {
        val exchange = exchangeOn("carelog-be")
        val wrapped = IllegalStateException("routing failed", ConnectException("Connection refused"))

        assertThat(propagated(exchange, wrapped)).isNull()
        assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).containsExactly("carelog")
    }

    @Test
    fun `a read timeout after connecting is not reclassified`() {
        val exchange = exchangeOn("carelog-be")
        val failure = SocketTimeoutException("read timed out")

        assertThat(propagated(exchange, failure)).isSameAs(failure)
        assertThat(exchange.response.statusCode).isNull()
        assertThat(exchange.response.headers["X-Ranikun-Upstream-Unavailable"]).isNull()
    }

    @Test
    fun `other routes keep the default error handling even on connect failure`() {
        for (routeId in listOf("auth-login", "carelog-rag", "gateway-auth")) {
            val exchange = exchangeOn(routeId)
            val failure = ConnectException("Connection refused")

            assertThat(propagated(exchange, failure)).isSameAs(failure)
            assertThat(exchange.response.statusCode).isNull()
        }
    }

    @Test
    fun `a request with no matched route keeps the default error handling`() {
        val exchange = exchangeOn(null)
        val failure = ConnectException("Connection refused")

        assertThat(propagated(exchange, failure)).isSameAs(failure)
        assertThat(exchange.response.statusCode).isNull()
    }

    @Test
    fun `the product comes from the route table only`() {
        assertThat(RouteUpstreamUnavailableExceptionHandler.ROUTE_PRODUCTS)
            .containsExactlyInAnyOrderEntriesOf(mapOf("carelog-be" to "carelog", "finance-be" to "finance"))
    }
}
