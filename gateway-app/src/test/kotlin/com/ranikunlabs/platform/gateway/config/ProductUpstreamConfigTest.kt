package com.ranikunlabs.platform.gateway.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.boot.test.context.TestConfiguration

class ProductUpstreamConfigTest {
    private val context = ApplicationContextRunner()
        .withUserConfiguration(TestConfiguration::class.java)
        .withPropertyValues(
            "platform.gateway.internal-secret=test-secret",
            "platform.gateway.jwt-verification-secret=test-jwt-secret"
        )

    @Test
    fun `defaults to ECS for both products`() {
        context.run {
            assertThat(it).hasNotFailed()
            assertThat(it.getBean(GatewayConfig::class.java).productUpstream)
                .isEqualTo(ProductUpstreamConfig())
        }
    }

    @Test
    fun `invalid values and lambda fail startup independently for each product`() {
        for (product in listOf("finance", "carelog")) {
            for (value in listOf("lamda", "", "lambda")) {
                context.withPropertyValues("platform.gateway.product-upstream.$product=$value").run {
                    assertThat(it).hasFailed()
                    val causes = generateSequence(requireNotNull(it.startupFailure)) { cause -> cause.cause }.toList()
                    val expected = if (value == "lambda") {
                        "platform.gateway.product-upstream.$product cannot use lambda: signing integration is unavailable"
                    } else {
                        "platform.gateway.product-upstream.$product must be ecs or lambda"
                    }
                    assertThat(causes.mapNotNull(Throwable::message)).anySatisfy { message ->
                        assertThat(message).contains(expected)
                    }
                }
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GatewayConfig::class)
    class TestConfiguration
}
