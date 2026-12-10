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
import org.springframework.http.HttpHeaders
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
 * Answers 503 + Retry-After when the proxy hop of a DEV route cannot connect to its upstream
 * (refused, unresolvable, connect timeout).
 * - Product routes (carelog-be, finance-be) also carry a product marker. The DEV Worker reads it and may wake that product.
 * - Platform Core routes (login, signup, OAuth, identity) get 503 + Retry-After without a marker (RPL-504). During a
 *   cold start Core can come up after the Gateway; the connect failure used to surface as 500.
 * A connect failure means the request never reached the upstream, so retrying is safe. Read timeouts are left alone:
 * the upstream may already have processed a POST, and a retry could duplicate it.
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
                exchange.response.headers.set(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
                if (product != PLATFORM_CORE) exchange.response.headers.set(UPSTREAM_UNAVAILABLE_HEADER, product)
                val body = "{\"code\":\"upstream_unavailable\"}".toByteArray(Charsets.UTF_8)
                exchange.response.writeWith(Mono.just(exchange.response.bufferFactory().wrap(body)))
            }
        }

    /** Directly before NettyRoutingFilter (the last global filter), so the proxy hop is the only thing inside. */
    override fun getOrder(): Int = NettyRoutingFilter.ORDER - 1

    companion object {
        const val UPSTREAM_UNAVAILABLE_HEADER = "X-Ranikun-Upstream-Unavailable"

        /** Seconds a client should wait before retrying. Core cold start is about 2 minutes; clients poll. */
        const val RETRY_AFTER_SECONDS = "10"

        /** Internal marker for Platform Core routes: 503 + Retry-After, but no product header (not a wakeable product). */
        internal const val PLATFORM_CORE = "platform-core"

        /** Route id to product. carelog-rag is deliberately absent: it is not the carelog-dev-api service. */
        internal val ROUTE_PRODUCTS: Map<String, String> = mapOf(
            "carelog-be" to "carelog",
            "finance-be" to "finance"
        )

        /** Routes whose upstream is Platform Core (`PLATFORM_GATEWAY_AUTH_URI` in application.yml). A test keeps this in sync. */
        internal val PLATFORM_CORE_ROUTES: Set<String> = setOf(
            "carelog-registration",
            "finance-reference-signup",
            "finance-reference-login",
            "kakao-oauth-authorization",
            "kakao-oauth-exchange",
            "platform-identity-auth"
        )

        private fun productOf(exchange: ServerWebExchange): String? {
            val route = exchange.getAttribute<Route>(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR) ?: return null
            return ROUTE_PRODUCTS[route.id] ?: PLATFORM_CORE.takeIf { route.id in PLATFORM_CORE_ROUTES }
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
