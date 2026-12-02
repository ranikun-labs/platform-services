package com.ranikunlabs.platform.gateway.filter

import io.netty.channel.ConnectTimeoutException
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.cloud.gateway.filter.NettyRoutingFilter
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils
import org.springframework.core.Ordered
import org.springframework.dao.DataAccessException
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Answers 503 with a product marker when the proxy hop of a DEV product route cannot connect to its upstream
 * (refused, unresolvable, connect timeout). The DEV Worker reads the marker and may wake that product.
 *
 * It sits directly before the Netty routing filter, so it only sees failures raised by the proxy hop. Auth,
 * Redis and JWT failures happen earlier in the chain and never reach it. The product comes from the route id table.
 * Everything else (read timeouts, other routes, Redis-caused failures) is passed on unchanged.
 * Enabled only with `platform.gateway.upstream-unavailable-marker-enabled=true` (DEV configuration).
 */
@Component
@ConditionalOnProperty(
    prefix = "platform.gateway",
    name = ["upstream-unavailable-marker-enabled"],
    havingValue = "true"
)
class RouteUpstreamUnavailableFilter : GlobalFilter, Ordered {

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> =
        chain.filter(exchange).onErrorResume { failure ->
            val product = productOf(exchange)
            if (product == null || exchange.response.isCommitted || !isProxyConnectFailure(failure)) {
                Mono.error(failure)
            } else {
                exchange.response.statusCode = HttpStatus.SERVICE_UNAVAILABLE
                exchange.response.headers.contentType = MediaType.APPLICATION_JSON
                exchange.response.headers.set(UPSTREAM_UNAVAILABLE_HEADER, product)
                val body = "{\"code\":\"upstream_unavailable\"}".toByteArray(Charsets.UTF_8)
                exchange.response.writeWith(Mono.just(exchange.response.bufferFactory().wrap(body)))
            }
        }

    /** Directly before NettyRoutingFilter (the last global filter), so the proxy hop is the only thing inside. */
    override fun getOrder(): Int = NettyRoutingFilter.ORDER - 1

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

        /**
         * True when the cause chain has a connect-level failure and no Redis failure. A Redis connection error wraps
         * a ConnectException too, so Redis types are excluded explicitly. Read timeouts are not connect failures.
         */
        internal fun isProxyConnectFailure(failure: Throwable): Boolean {
            val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var connect = false
            var cause: Throwable? = failure
            while (cause != null && seen.add(cause)) {
                if (cause is RedisConnectionFailureException || cause is DataAccessException) return false
                if (cause is ConnectException || cause is UnknownHostException || cause is ConnectTimeoutException) {
                    connect = true
                }
                cause = cause.cause
            }
            return connect
        }
    }
}
