package com.ranikunlabs.platform.gateway.route

import com.ranikunlabs.platform.gateway.GatewayApplication
import com.ranikunlabs.platform.gateway.config.GatewayConfig
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.cloud.gateway.route.Route
import org.springframework.cloud.gateway.route.RouteLocator
import org.springframework.http.HttpMethod
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.test.context.TestPropertySource
import reactor.core.publisher.Mono
import java.net.URI

@SpringBootTest(
    classes = [GatewayApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "PLATFORM_GATEWAY_PORT=0",
        "PLATFORM_GATEWAY_FINANCE_BE_URI=http://finance-ecs.test:8080",
        "PLATFORM_GATEWAY_CARELOG_BE_URI=http://carelog-ecs.test:8080",
        "PLATFORM_GATEWAY_AUTH_URI=http://platform-core.test:8081",
        "PLATFORM_GATEWAY_REDIS_HOST=localhost",
        "PLATFORM_GATEWAY_REDIS_PORT=6379",
        "PLATFORM_GATEWAY_REDIS_KEY_PREFIX=platform:gateway:",
        "PLATFORM_GATEWAY_INTERNAL_SECRET=integration-secret",
        "PLATFORM_GATEWAY_JWT_VERIFICATION_SECRET=platform-gateway-integration-secret-key-long-enough"
    ]
)
abstract class ProductUpstreamRouteRegressionTest {
    @Autowired private lateinit var routeLocator: RouteLocator
    @Autowired private lateinit var config: GatewayConfig

    @Test
    fun `product routes select one ECS target and preserve core route targets`() {
        val routes = routeLocator.routes.collectList().block()!!
        assertThat(config.productUpstream.finance).isEqualTo("ecs")
        assertThat(config.productUpstream.carelog).isEqualTo("ecs")
        assertThat(routes.count { it.id == "finance-be" }).isEqualTo(1)
        assertThat(routes.count { it.id == "carelog-be" }).isEqualTo(1)
        assertThat(routes.single { it.id == "finance-be" }.uri).isEqualTo(URI.create("http://finance-ecs.test:8080"))
        assertThat(routes.single { it.id == "carelog-be" }.uri).isEqualTo(URI.create("http://carelog-ecs.test:8080"))
        assertThat(firstMatching(routes, HttpMethod.GET, "/api/finance/journals").id).isEqualTo("finance-be")
        assertThat(firstMatching(routes, HttpMethod.GET, "/api/v1/patients").id).isEqualTo("carelog-be")
        val coreRoutes = listOf(
            "carelog-registration", "finance-reference-signup", "finance-reference-login",
            "kakao-oauth-authorization", "kakao-oauth-exchange", "platform-identity-auth"
        )
        coreRoutes.forEach { id ->
            assertThat(routes.single { it.id == id }.uri).isEqualTo(URI.create("http://platform-core.test:8081"))
        }
        assertThat(firstMatching(routes, HttpMethod.POST, "/api/v1/auth/login").id)
            .isEqualTo("platform-identity-auth")
    }

    private fun firstMatching(routes: List<Route>, method: HttpMethod, path: String): Route = routes.first {
        Mono.from(it.predicate.apply(MockServerWebExchange.from(MockServerHttpRequest.method(method, path).build())))
            .block() == true
    }
}

class DefaultProductUpstreamRouteRegressionTest : ProductUpstreamRouteRegressionTest()

@TestPropertySource(properties = [
    "platform.gateway.product-upstream.finance=ecs",
    "platform.gateway.product-upstream.carelog=ecs"
])
class EcsRollbackProductUpstreamRouteRegressionTest : ProductUpstreamRouteRegressionTest()
