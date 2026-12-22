package com.ranikunlabs.platform.sharedai.adapters.model

import com.openai.core.JsonField
import com.openai.core.JsonValue
import com.openai.models.completions.CompletionUsage
import com.ranikunlabs.platform.sharedai.ports.ModelCallDisposition
import com.ranikunlabs.platform.sharedai.ports.NormalizedUsage
import com.ranikunlabs.platform.sharedai.ports.UsageMeasurementStatus
import kotlin.jvm.optionals.getOrNull

/**
 * 응답을 받은 OpenAI 호출의 사용량을 겹치지 않는 과금 칸으로 옮긴다.
 *
 * OpenAI의 입력 합계는 캐시 입력을, 출력 합계는 추론 토큰을 포함한다. 검산이 하나라도 어긋나거나
 * 칸으로 나눌 수 없는 토큰이 있으면 미확정으로 두고, 추정 없이 알 수 있는 칸만 남긴다.
 */
internal object OpenAiUsageNormalizer {
    fun normalize(callSeq: Int, modelRef: String, provider: String, usage: CompletionUsage?): NormalizedUsage {
        val promptDetails = usage?._promptTokensDetails()?.known()
        val completionDetails = usage?._completionTokensDetails()?.known()

        val prompt = usage?._promptTokens()?.count()
        val completion = usage?._completionTokens()?.count()
        val total = usage?._totalTokens()?.count()
        val cached = promptDetails?._cachedTokens()?.count()
        val cacheWrite = promptDetails?._cacheWriteTokens()?.count()

        // 캐시 쓰기는 입력 합계에 포함되므로 합계 검산으로는 누락을 찾을 수 없다. Provider가 0이라고 알려준 때만
        // 일반 입력을 나눈다. 음성 토큰은 해당하는 칸이 없어, 있으면 나누지 않는다.
        val inputSplittable = promptDetails != null &&
            cacheWrite == 0L &&
            promptDetails._audioTokens().absentOrZero() &&
            promptDetails._additionalProperties().noUnknownTokens()
        val outputSplittable = usage != null &&
            (completionDetails != null || usage._completionTokensDetails().absent()) &&
            (completionDetails == null || completionDetails._audioTokens().absentOrZero() &&
                completionDetails._additionalProperties().noUnknownTokens())

        val inputUncached = if (inputSplittable && prompt != null && cached != null && cached <= prompt) {
            prompt - cached
        } else {
            null
        }
        val output = completion.takeIf { outputSplittable }

        val confirmed = usage != null &&
            usage._additionalProperties().noUnknownTokens() &&
            inputUncached != null &&
            output != null &&
            prompt != null &&
            total != null &&
            total - prompt == output &&
            (completionDetails == null || listOf(
                completionDetails._reasoningTokens(),
                completionDetails._acceptedPredictionTokens(),
                completionDetails._rejectedPredictionTokens(),
            ).all { it.absent() || (it.count() ?: Long.MAX_VALUE) <= output })

        return NormalizedUsage(
            callSeq = callSeq,
            modelRef = modelRef,
            provider = provider,
            billingScopeRef = null,
            disposition = ModelCallDisposition.RESPONDED,
            measurementStatus = if (confirmed) UsageMeasurementStatus.CONFIRMED else UsageMeasurementStatus.UNCONFIRMED,
            inputUncached = inputUncached,
            inputCacheRead = cached,
            inputCacheWrite = cacheWrite,
            output = output,
            referenceTotal = total,
        )
    }

    private fun <T : Any> JsonField<T>.known(): T? = asKnown().getOrNull()

    /** 음수는 유효한 토큰 수가 아니므로 모르는 값으로 본다. */
    private fun JsonField<Long>.count(): Long? = known()?.takeIf { it >= 0 }

    private fun JsonField<*>.absent(): Boolean = isMissing() || isNull()

    private fun JsonField<Long>.absentOrZero(): Boolean = absent() || known() == 0L

    private fun Map<String, JsonValue>.noUnknownTokens(): Boolean =
        values.all { it.absent() || it.asNumber().getOrNull()?.toDouble() == 0.0 }
}
