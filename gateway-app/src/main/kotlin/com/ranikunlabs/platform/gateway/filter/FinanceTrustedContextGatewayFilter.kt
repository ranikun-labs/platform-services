package com.ranikunlabs.platform.gateway.filter

import com.ranikunlabs.platform.gateway.config.FinanceTrustedContextConfig
import com.ranikunlabs.platform.gateway.config.GatewayConfig
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.type.AnnotatedTypeMetadata
import com.ranikunlabs.platform.gateway.config.isExplicitDevEnvironment
import org.springframework.core.Ordered
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.cloud.gateway.filter.GatewayFilterChain
import org.springframework.cloud.gateway.filter.GlobalFilter
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64

internal const val FINANCE_TRUSTED_CONTEXT_PROFILE = "finance-trusted-context-reference"
internal const val FINANCE_DEV_PROFILE = "dev"

// Filter remains gated by its enable flags and the profile or explicit DEV marker.
@Component
@Conditional(FinanceTrustedContextCondition::class)
class FinanceTrustedContextGatewayFilter(
    private val gatewayConfig: GatewayConfig,
    private val environment: Environment
) : GlobalFilter, Ordered {

    init {
        FinanceTrustedContextProfileGuard.validate(
            gatewayConfig.financeTrustedContext,
            environment,
            gatewayConfig.financeReference.enabled
        )
    }

    override fun filter(exchange: ServerWebExchange, chain: GatewayFilterChain): Mono<Void> {
        val request = exchange.request
        val path = request.uri.path
        if (!FinanceTrustedContextWire.isFinanceJournalNamespace(path)) {
            return chain.filter(exchange)
        }

        // Defense in depth: default-off must stay 404 even when this bean is loaded under the dev profile.
        if (!gatewayConfig.financeTrustedContext.enabled && !gatewayConfig.financeReference.enabled) {
            exchange.response.statusCode = HttpStatus.NOT_FOUND
            return exchange.response.setComplete()
        }

        if (!FinanceTrustedContextWire.isSupportedRoute(request.method, path, request.uri.rawPath)) {
            return reject(exchange, HttpStatus.FORBIDDEN)
        }

        val verifiedSubject = exchange.getAttribute<String>(VERIFIED_IDENTITY_SUBJECT_ATTRIBUTE)
            ?: return reject(exchange, HttpStatus.UNAUTHORIZED)
        val headers = FinanceTrustedContextWire.createHeaders(
            verifiedSubject,
            gatewayConfig.financeTrustedContext.serviceSecret
        ) ?: return reject(exchange, HttpStatus.UNAUTHORIZED)

        val forwarded = exchange.mutate()
            .request { builder ->
                builder.headers { values ->
                    values.keys
                        .filter { name -> name.startsWith("X-Finance-", ignoreCase = true) }
                        .forEach(values::remove)
                    listOf(
                        HttpHeaders.AUTHORIZATION,
                        HttpHeaders.COOKIE,
                        "X-User-Id",
                        "X-Organization-Id",
                        "X-Role",
                        "X-Public-Id",
                        "X-Gateway-Secret",
                        "X-Service-Id",
                        "X-Service-Secret",
                        // Identity-style headers Finance rejects outright; strip rather than forward.
                        "X-Crm-User-Id",
                        "X-Identity-User-Id"
                    ).forEach(values::remove)
                    headers.forEach { (name, value) -> values.set(name, value) }
                }
            }
            .build()
        return chain.filter(forwarded)
    }

    override fun getOrder(): Int = 0

    private fun reject(exchange: ServerWebExchange, status: HttpStatus): Mono<Void> {
        exchange.response.statusCode = status
        return exchange.response.setComplete()
    }
}

@Component
class FinanceTrustedContextProfileGuard(
    gatewayConfig: GatewayConfig,
    environment: Environment
) {
    init {
        validate(gatewayConfig.financeTrustedContext, environment, gatewayConfig.financeReference.enabled)
    }

    companion object {
        fun validate(
            config: FinanceTrustedContextConfig,
            environment: Environment,
            strictReferenceEnabled: Boolean = false
        ) {
            val fixtureProfileActive = environment.activeProfiles.any {
                it.equals(FINANCE_TRUSTED_CONTEXT_PROFILE, ignoreCase = true)
            }
            val devProfileActive = environment.activeProfiles.any {
                it.trim().equals(FINANCE_DEV_PROFILE, ignoreCase = true)
            }
            val explicitDev = isExplicitDevEnvironment(environment)
            val productionProfileActive = environment.activeProfiles.any(::isProductionValue)
            val productionMarker = sequenceOf(
                environment.getProperty("PLATFORM_ENVIRONMENT"),
                environment.getProperty("platform.metrics.environment"),
                environment.getProperty("platform.environment")
            ).filterNotNull().any(::isProductionValue)

            // Production markers are fatal only when trusted context is requested (flag, fixture, or dev profile);
            // a plain production boot without the flag is unaffected.
            val trustedContextRequested = config.enabled || strictReferenceEnabled || fixtureProfileActive || devProfileActive
            require(!(trustedContextRequested && (productionProfileActive || productionMarker))) {
                "Finance trusted-context reference profile cannot run with a production marker."
            }
            if (strictReferenceEnabled) {
                require(!config.enabled) {
                    "Finance reference JWT mode cannot be combined with Core-marker compatibility mode."
                }
            } else if (config.enabled) {
                require(fixtureProfileActive || devProfileActive || explicitDev) {
                    "Finance trusted-context requires its explicit fixture profile or the dev profile, or an explicit DEV deployment marker, together with the enable flag."
                }
            } else {
                require(!fixtureProfileActive) {
                    "Finance trusted-context fixture profile requires platform.gateway.finance-trusted-context.enabled=true."
                }
            }
            if (config.enabled) {
                FinanceTrustedContextWire.validateServiceSecret(config.serviceSecret)
            }
        }

        private fun isProductionValue(value: String): Boolean {
            val normalized = value.trim()
            return normalized.equals("prod", ignoreCase = true) ||
                normalized.equals("production", ignoreCase = true)
        }
    }
}

internal object FinanceTrustedContextWire {
    const val VERSION_HEADER = "X-Finance-Context-Version"
    const val SERVICE_ID_HEADER = "X-Finance-Service-Id"
    const val SERVICE_SECRET_HEADER = "X-Finance-Service-Secret"
    const val AUDIENCE_HEADER = "X-Finance-Audience"
    const val SUBJECT_HEADER = "X-Finance-Subject"

    const val VERSION = "1"
    const val SERVICE_ID = "gateway-app"
    const val AUDIENCE = "finance-journal"
    const val MAX_SUBJECT_UTF8_BYTES = 256
    const val MAX_CONTEXT_HEADER_VALUE_BYTES = 2048

    // Gateway-facing namespace. The route strips "/api" and forwards to the upstream "/finance/**".
    private const val GATEWAY_NAMESPACE = "/api/finance"
    private const val JOURNALS_PATH = "$GATEWAY_NAMESPACE/journals"
    // Exact-match only: one POST route for the DART earnings analysis. No prefix, wildcard, or case folding.
    private const val DART_EARNINGS_ANALYSIS_PATH = "$GATEWAY_NAMESPACE/dart-earnings/analysis"
    private const val UUID_PATH = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val journalId = Regex(UUID_PATH)
    private val retrospectiveCollection = Regex("$JOURNALS_PATH/$UUID_PATH/retrospectives")
    private val retrospectiveDetail = Regex("$JOURNALS_PATH/$UUID_PATH/retrospectives/$UUID_PATH")

    fun isFinanceJournalNamespace(path: String): Boolean =
        path == GATEWAY_NAMESPACE || path.startsWith("$GATEWAY_NAMESPACE/")

    fun isSupportedRoute(method: HttpMethod?, path: String, rawPath: String?): Boolean {
        if (path != rawPath) return false
        return when {
            path == JOURNALS_PATH -> method == HttpMethod.GET || method == HttpMethod.POST
            path == "$JOURNALS_PATH/deleted" -> method == HttpMethod.GET
            retrospectiveCollection.matches(path) -> method == HttpMethod.GET || method == HttpMethod.POST
            retrospectiveDetail.matches(path) -> method == HttpMethod.GET
            path == DART_EARNINGS_ANALYSIS_PATH -> method == HttpMethod.POST
            path.startsWith("$JOURNALS_PATH/") && method == HttpMethod.POST -> {
                val entryPath = path.removePrefix("$JOURNALS_PATH/")
                when {
                    entryPath.endsWith("/delete") -> journalId.matches(entryPath.removeSuffix("/delete"))
                    entryPath.endsWith("/restore") -> journalId.matches(entryPath.removeSuffix("/restore"))
                    else -> false
                }
            }
            path.startsWith("$JOURNALS_PATH/") && (method == HttpMethod.GET || method == HttpMethod.PATCH) ->
                journalId.matches(path.removePrefix("$JOURNALS_PATH/"))
            else -> false
        }
    }

    fun createHeaders(subject: String, serviceSecret: String): Map<String, String>? {
        val encodedSubject = encodeSubject(subject) ?: return null
        if (!isValidServiceSecret(serviceSecret)) return null
        val values = linkedMapOf(
            VERSION_HEADER to VERSION,
            SERVICE_ID_HEADER to SERVICE_ID,
            SERVICE_SECRET_HEADER to serviceSecret,
            AUDIENCE_HEADER to AUDIENCE,
            SUBJECT_HEADER to encodedSubject
        )
        val totalValueBytes = values.values.sumOf { it.toByteArray(StandardCharsets.UTF_8).size }
        return values.takeIf { totalValueBytes <= MAX_CONTEXT_HEADER_VALUE_BYTES }
    }

    fun validateServiceSecret(serviceSecret: String) {
        require(isValidServiceSecret(serviceSecret)) {
            "Finance trusted-context fixture proof must be at least 32 printable ASCII bytes without commas."
        }
        val minimumValues = VERSION.toByteArray(StandardCharsets.UTF_8).size +
            SERVICE_ID.toByteArray(StandardCharsets.UTF_8).size +
            AUDIENCE.toByteArray(StandardCharsets.UTF_8).size +
            serviceSecret.toByteArray(StandardCharsets.UTF_8).size
        require(minimumValues < MAX_CONTEXT_HEADER_VALUE_BYTES) {
            "Finance trusted-context fixture proof exceeds the supported header-value envelope."
        }
    }

    private fun isValidServiceSecret(value: String): Boolean =
        value.toByteArray(StandardCharsets.UTF_8).size >= 32 &&
            value.all { it.code in 0x21..0x7e && it != ',' }

    private fun encodeSubject(subject: String): String? {
        if (subject.isBlank() || subject.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
        val encoded = try {
            val buffer: ByteBuffer = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(subject))
            ByteArray(buffer.remaining()).also { bytes -> buffer.get(bytes) }
        } catch (_: CharacterCodingException) {
            return null
        }
        if (encoded.isEmpty() || encoded.size > MAX_SUBJECT_UTF8_BYTES) return null
        return Base64.getUrlEncoder().withoutPadding().encodeToString(encoded)
    }
}

internal class FinanceTrustedContextCondition : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
        context.environment.activeProfiles.any {
            it.equals(FINANCE_TRUSTED_CONTEXT_PROFILE, ignoreCase = true) ||
                it.trim().equals(FINANCE_DEV_PROFILE, ignoreCase = true)
        } || isExplicitDevEnvironment(context.environment)
}
