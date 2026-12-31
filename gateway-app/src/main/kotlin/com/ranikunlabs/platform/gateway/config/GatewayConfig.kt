package com.ranikunlabs.platform.gateway.config

import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated

@Validated
@ConfigurationProperties(prefix = "platform.gateway")
data class GatewayConfig(
    val productUpstream: ProductUpstreamConfig = ProductUpstreamConfig(),
    val publicPaths: List<String> = emptyList(),
    @field:NotBlank val internalSecret: String = "",
    @field:NotBlank val jwtVerificationSecret: String = "",
    @field:Valid val financeTrustedContext: FinanceTrustedContextConfig = FinanceTrustedContextConfig(),
    @field:Valid val oauthRateLimit: OAuthRateLimitConfig = OAuthRateLimitConfig(),
    val carelogRegistrationEnabled: Boolean = false,
    val carelogRegistrationAllowedOrigins: List<String> = emptyList(),
    val devAiCorsAllowedOrigin: String = "",
    @field:Valid val financeReference: FinanceReferenceJwtConfig = FinanceReferenceJwtConfig()
)

data class FinanceTrustedContextConfig(
    val enabled: Boolean = false,
    val serviceSecret: String = ""
)

data class FinanceReferenceJwtConfig(
    val enabled: Boolean = false,
    @field:Valid val jwt: FinanceReferenceJwtKeyConfig = FinanceReferenceJwtKeyConfig(),
    val issuer: String = "",
    val audience: String = "",
    val purpose: String = "",
    @field:Min(0) val clockSkewSeconds: Int = 0,
    @field:Min(0) val maxTokenLifetimeSeconds: Int = 0
) {
    override fun toString(): String =
        "FinanceReferenceJwtConfig[enabled=$enabled, jwt=$jwt, issuer=$issuer, " +
            "audience=$audience, purpose=$purpose, clockSkewSeconds=$clockSkewSeconds, " +
            "maxTokenLifetimeSeconds=$maxTokenLifetimeSeconds]"
}

data class FinanceReferenceJwtKeyConfig(
    val verificationKey: String = ""
) {
    override fun toString(): String = "FinanceReferenceJwtKeyConfig[verificationKey=REDACTED]"
}

data class OAuthRateLimitConfig(
    @field:Min(1) val trustedProxyHops: Int = 1,
    @field:Valid val authorization: RateLimitBucketConfig = RateLimitBucketConfig(5, 10),
    @field:Valid val exchange: RateLimitBucketConfig = RateLimitBucketConfig(3, 6),
    @field:Valid val registration: RateLimitBucketConfig = RateLimitBucketConfig(2, 4)
)

data class RateLimitBucketConfig(
    @field:Min(1) val replenishRate: Int = 1,
    @field:Min(1) val burstCapacity: Int = 1
)

/** Lambda routing remains unavailable until the signing and trust integration is implemented. */
data class ProductUpstreamConfig(
    val finance: String = "ecs",
    val carelog: String = "ecs"
) {
    init {
        for ((product, upstream) in listOf("finance" to finance, "carelog" to carelog)) {
            require(upstream == "ecs" || upstream == "lambda") {
                "platform.gateway.product-upstream.$product must be ecs or lambda"
            }
            require(upstream != "lambda") {
                "platform.gateway.product-upstream.$product cannot use lambda: signing integration is unavailable"
            }
        }
    }
}
