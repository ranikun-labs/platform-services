package com.ranikunlabs.platform.gateway.filter

import io.netty.channel.ConnectTimeoutException
import java.net.ConnectException
import java.net.UnknownHostException
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.core.Ordered
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import reactor.core.publisher.Mono
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Answers 503 with a product marker when a DEV product route cannot even connect to its upstream
 * (refused, unresolvable, connect timeout). The marker tells the DEV Worker that the product is down
 * and may be woken. Only the routes listed in [ROUTE_PRODUCTS] are touched, and the product comes from the
 * route id, never from the client. Every other failure, including read timeouts, goes to the next handler unchanged.
 */
@Component
class RouteUpstreamUnavailableExceptionHandler : WebExceptionHandler, Ordered {

    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        val product = productOf(exchange)
        if (product == null || exchange.response.isCommitted || !isConnectFailure(ex)) {
            return Mono.error(ex)
        }
        exchange.response.statusCode = HttpStatus.SERVICE_UNAVAILABLE
        exchange.response.headers.contentType = MediaType.APPLICATION_JSON
        exchange.response.headers.set(UPSTREAM_UNAVAILABLE_HEADER, product)
        val body = "{\"code\":\"upstream_unavailable\"}".toByteArray(Charsets.UTF_8)
        return exchange.response.writeWith(Mono.just(exchange.response.bufferFactory().wrap(body)))
    }

    /** Ahead of Spring Boot's default error handler (order -1), so only these routes reach it first. */
    override fun getOrder(): Int = -2

    companion object {
        const val UPSTREAM_UNAVAILABLE_HEADER = "X-Ranikun-Upstream-Unavailable"

        /** Route id to product. carelog-rag is deliberately absent: it is not the carelog-dev-api service. */
        internal val ROUTE_PRODUCTS: Map<String, String> = mapOf(
            "carelog-be" to "carelog",
            "finance-be" to "finance"
        )

        private fun productOf(exchange: ServerWebExchange): String? {
            val route = exchange.getAttribute<Route>(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR) ?: return null
            return ROUTE_PRODUCTS[route.id]
        }

        /** True when the failure is a connect-level failure somewhere in the cause chain. Read timeouts are not. */
        internal fun isConnectFailure(failure: Throwable): Boolean {
            val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var cause: Throwable? = failure
            while (cause != null && seen.add(cause)) {
                if (cause is ConnectException || cause is UnknownHostException || cause is ConnectTimeoutException) {
                    return true
                }
                cause = cause.cause
            }
            return false
        }
    }
}
