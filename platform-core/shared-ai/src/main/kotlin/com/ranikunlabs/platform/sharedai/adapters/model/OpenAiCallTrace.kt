package com.ranikunlabs.platform.sharedai.adapters.model

import com.openai.core.jsonMapper
import com.openai.models.completions.CompletionUsage
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * 모델 호출 한 건이 HTTP 계층에서 어디까지 갔는지에 대한 증거.
 *
 * SDK 예외만으로는 요청이 나갔는지 알 수 없고, 응답 변환 중 실패하면 사용량도 사라진다. 그래서 전송 지점에서
 * 직접 적는다. 동기 호출은 인터셉터가 호출 스레드에서 돌기 때문에 ThreadLocal로 잇는다. 스트리밍처럼 기록을
 * 열지 않은 호출은 영향을 받지 않는다. 응답 본문은 보관하지 않고 사용량만 남긴다.
 */
internal class OpenAiCallTrace {
    private var tokenExchangeSeen = false
    private var modelBodyStarted = false

    var modelRequestSeen = false
        private set
    var responded = false
        private set
    var usage: CompletionUsage? = null
        private set

    /** 성공 응답을 받았지만 답변 후보 목록이 비어 있다. */
    var emptyAnswer = false
        private set

    /** 토큰 교환 요청은 있었지만 모델 요청까지 가지 못했다. */
    val stoppedAtTokenExchange: Boolean get() = tokenExchangeSeen && !modelRequestSeen

    /** 모델 요청이 HTTP 계층에 들어왔지만 본문을 한 바이트도 쓰지 않았다(연결 실패 등). */
    val modelRequestNotSent: Boolean get() = modelRequestSeen && !modelBodyStarted

    fun onRequest(request: Request) {
        if (request.isModelRequest()) {
            modelRequestSeen = true
            responded = false
            usage = null
            emptyAnswer = false
        } else if (request.url.encodedPath.endsWith(TOKEN_EXCHANGE_PATH)) {
            tokenExchangeSeen = true
        }
    }

    fun onBodyWrite(request: Request) {
        if (request.isModelRequest()) modelBodyStarted = true
    }

    /**
     * 성공 응답은 본문을 끝까지 읽어야 받은 것으로 본다. 도중에 끊기면 결과를 모르는 호출이다.
     * 답변 후보가 없는 응답은 받은 사실과 사용량을 적은 뒤, 프레임워크로 넘기지 않고 여기서 [EmptyAnswerException]으로 끝낸다.
     */
    fun onResponse(request: Request, response: Response): Response {
        if (!request.isModelRequest()) return response
        val body = response.body
        if (!response.isSuccessful || body == null) {
            responded = true
            return response
        }
        val contentType = body.contentType()
        val bytes = body.bytes()
        responded = true
        val answer = runCatching { jsonMapper().readTree(bytes) }.getOrNull()
        usage = runCatching {
            answer?.get("usage")?.let { jsonMapper().treeToValue(it, CompletionUsage::class.java) }
        }.getOrNull()
        emptyAnswer = answer?.get("choices")?.let { it.isArray && it.isEmpty } ?: false
        if (emptyAnswer) throw EmptyAnswerException()
        return response.newBuilder().body(bytes.toResponseBody(contentType)).build()
    }

    companion object {
        private const val MODEL_PATH = "/chat/completions"
        private const val TOKEN_EXCHANGE_PATH = "/oauth/token"
        private val active = ThreadLocal<OpenAiCallTrace>()

        fun current(): OpenAiCallTrace? = active.get()

        fun <T> record(trace: OpenAiCallTrace, action: () -> T): T {
            val previous = active.get()
            active.set(trace)
            try {
                return action()
            } finally {
                if (previous == null) active.remove() else active.set(previous)
            }
        }

        private fun Request.isModelRequest() = url.encodedPath.endsWith(MODEL_PATH)
    }
}

/** 재시도 대상인 IOException으로 만들지 않는다. 이미 응답을 받은 호출이다. 문구에 요청·응답 내용을 넣지 않는다. */
internal class EmptyAnswerException : RuntimeException("Model answer has no choices")
