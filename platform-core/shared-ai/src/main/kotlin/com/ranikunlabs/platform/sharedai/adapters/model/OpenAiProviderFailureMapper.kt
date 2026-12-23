package com.ranikunlabs.platform.sharedai.adapters.model

import com.openai.errors.OpenAIIoException
import com.openai.errors.OpenAIServiceException
import com.openai.errors.SubjectTokenProviderException
import com.ranikunlabs.platform.sharedai.ports.ModelCallException
import com.ranikunlabs.platform.sharedai.ports.NormalizedUsage
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

internal enum class OpenAiFailureReason {
    /** 모델 요청 전에 Provider 접근 토큰을 준비하지 못했다. 모델 응답이 아니다. */
    CREDENTIAL_EXCHANGE,

    /** 모델 요청에 대한 응답이 401 또는 403이다. */
    AUTHENTICATION,
    RATE_LIMITED,
    TIMEOUT,
    PROVIDER_UNAVAILABLE,
    INVALID_REQUEST,
    CANCELLED,
    INVALID_RESPONSE,
    EMPTY_TEXT,
    UNKNOWN_PROVIDER_FAILURE,
}

internal object OpenAiProviderFailureMapper {
    /**
     * SDK는 토큰 교환 거부와 모델 응답 거부를 같은 예외로 올린다. 교환 단계에서 멈췄는지는 호출 기록으로만 알 수 있어
     * [stoppedAtTokenExchange]로 받는다.
     */
    fun map(failure: Throwable, stoppedAtTokenExchange: Boolean = false): OpenAiFailureReason {
        val causes = generateSequence(failure) { it.cause }.toList()
        val statusCode = causes
            .filterIsInstance<OpenAIServiceException>()
            .firstOrNull()
            ?.statusCode()

        return when {
            stoppedAtTokenExchange || causes.any { it is SubjectTokenProviderException } ->
                OpenAiFailureReason.CREDENTIAL_EXCHANGE
            causes.any { it is CancellationException } -> OpenAiFailureReason.CANCELLED
            causes.any { it is TimeoutException || it is HttpTimeoutException || it.isOkHttpTimeout() } ->
                OpenAiFailureReason.TIMEOUT
            statusCode == 401 || statusCode == 403 -> OpenAiFailureReason.AUTHENTICATION
            statusCode == 429 -> OpenAiFailureReason.RATE_LIMITED
            statusCode != null && statusCode >= 500 -> OpenAiFailureReason.PROVIDER_UNAVAILABLE
            statusCode != null && statusCode in 400..499 -> OpenAiFailureReason.INVALID_REQUEST
            causes.any { it is OpenAIIoException || it is IOException } ->
                OpenAiFailureReason.PROVIDER_UNAVAILABLE
            causes.any { it is IllegalArgumentException } -> OpenAiFailureReason.INVALID_REQUEST
            else -> OpenAiFailureReason.UNKNOWN_PROVIDER_FAILURE
        }
    }

    /**
     * OkHttp는 호출 전체 제한 시간 초과를 InterruptedIOException("timeout")으로 올린다.
     * 스레드 중단도 같은 형식("interrupted")이라 문구까지 확인해야 둘이 섞이지 않는다.
     */
    private fun Throwable.isOkHttpTimeout(): Boolean =
        this is SocketTimeoutException || (this is InterruptedIOException && message == "timeout")
}

internal class OpenAiProviderFailure(
    val reason: OpenAiFailureReason,
    cause: Throwable? = null,
    modelCalls: List<NormalizedUsage> =
        listOf(NormalizedUsage.unknownOutcome(NormalizedUsage.FIRST_CALL_SEQ, null, null)),
) : ModelCallException("OpenAI provider call failed: ${reason.name}", cause, modelCalls)
