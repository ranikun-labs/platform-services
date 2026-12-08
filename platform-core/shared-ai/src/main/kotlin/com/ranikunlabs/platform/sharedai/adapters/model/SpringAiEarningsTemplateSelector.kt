package com.ranikunlabs.platform.sharedai.adapters.model

import com.ranikunlabs.platform.sharedai.application.earnings.EarningsTemplateSelector
import com.ranikunlabs.platform.sharedai.application.earnings.ChangeDirection
import com.ranikunlabs.platform.sharedai.application.earnings.TemplateSelectionRequest
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.openai.OpenAiChatOptions

/**
 * 해석 틀 ID 선택용 모델 어댑터. 모델명은 설정에서 받는다(하드코딩 금지).
 * 프롬프트는 허용 ID와 방향 개수만 보낸다. 기업명·수치는 보내지 않는다.
 */
class SpringAiEarningsTemplateSelector(
    private val chatClient: ChatClient,
    private val model: String,
) : EarningsTemplateSelector {
    init {
        require(model.isNotBlank()) { "earnings interpretation model must not be blank" }
    }

    override fun select(request: TemplateSelectionRequest): String? =
        chatClient
            .prompt()
            .options(OpenAiChatOptions.builder().model(model).maxCompletionTokens(MAX_OUTPUT_TOKENS))
            .system(
                "You choose exactly one template ID from the allowed list. " +
                    "Reply with that ID only. Never write numbers, units, or sentences.",
            )
            .user(
                "allowed: ${request.allowedTemplateIds.joinToString(",")}\n" +
                    "directions: UP=${request.directionCounts[ChangeDirection.UP] ?: 0}" +
                    " DOWN=${request.directionCounts[ChangeDirection.DOWN] ?: 0}" +
                    " FLAT=${request.directionCounts[ChangeDirection.FLAT] ?: 0}",
            )
            .call()
            .content()

    private companion object {
        const val MAX_OUTPUT_TOKENS = 16
    }
}
