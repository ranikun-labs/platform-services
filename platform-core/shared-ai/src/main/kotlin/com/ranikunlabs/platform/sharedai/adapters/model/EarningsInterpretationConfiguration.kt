package com.ranikunlabs.platform.sharedai.adapters.model

import com.ranikunlabs.platform.sharedai.application.earnings.DailyEarningsAiQuota
import com.ranikunlabs.platform.sharedai.application.earnings.EarningsAiQuota
import com.ranikunlabs.platform.sharedai.application.earnings.EarningsInterpretationService
import org.springframework.ai.chat.client.ChatClient
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import java.time.Clock

@ConfigurationProperties("platform.shared-ai.earnings-interpretation")
class EarningsInterpretationProperties {
    var enabled: Boolean = false
    var model: String = ""

    fun validateForEnabled() {
        require(model.isNotBlank()) { "earnings interpretation requires platform.shared-ai.earnings-interpretation.model" }
    }
}

/**
 * 실적 해석 서비스 배선. 기본값은 꺼짐이고, local/test 프로필에서만 켜진다(범위 밖: 운영·dev 노출).
 * 현재 호출자는 없다. Finance→Shared AI 호출 경로와 HTTP 엔드포인트는 별도 PR이다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EarningsInterpretationProperties::class)
@Profile("local | test")
@ConditionalOnExpression(
    "\${platform.shared-ai.earnings-interpretation.enabled:false} && \${platform.shared-ai.spring-ai.enabled:false}",
)
class EarningsInterpretationConfiguration {
    @Bean
    fun earningsAiQuota(): EarningsAiQuota = DailyEarningsAiQuota(Clock.systemUTC())

    @Bean
    fun earningsInterpretationService(
        chatClient: ChatClient,
        properties: EarningsInterpretationProperties,
        quota: EarningsAiQuota,
    ): EarningsInterpretationService {
        properties.validateForEnabled()
        return EarningsInterpretationService(
            SpringAiEarningsTemplateSelector(chatClient, properties.model),
            quota,
        )
    }
}
