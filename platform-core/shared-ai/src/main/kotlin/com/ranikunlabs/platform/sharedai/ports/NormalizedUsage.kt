package com.ranikunlabs.platform.sharedai.ports

/** 모델 요청이 실제로 나갔고 응답을 받았는지. 토큰 수를 아는지와는 별개다. */
enum class ModelCallDisposition {
    /** 요청이 전송 지점에서 나가지 않았음을 확인했다. */
    NOT_SENT,

    /** 응답을 받았다. 성공 응답은 본문까지 다 받은 경우이고, 오류 응답은 상태 코드를 받은 것으로 충분하다. */
    RESPONDED,

    /** 나갔는지, 처리됐는지 알 수 없다. */
    UNKNOWN,
}

enum class UsageMeasurementStatus {
    CONFIRMED,
    UNCONFIRMED,
}

/**
 * 모델 호출 1건의 결과와 토큰 수. 금액은 담지 않는다.
 *
 * 과금 칸 넷은 서로 겹치지 않는다. 모르는 칸은 0이 아니라 `null`이고, 그때 측정 상태는 미확정이다.
 * 미확정이어도 Provider가 알려준 칸은 보존한다. [referenceTotal]은 Provider가 준 합계이며 대조용이다.
 * [billingScopeRef]는 아직 공급원이 없어 항상 `null`이다.
 * [modelRef]·[provider]는 호출을 시도한 쪽이 알려주지 못한 실패에서만 `null`이다.
 */
data class NormalizedUsage(
    val callSeq: Int,
    val modelRef: String?,
    val provider: String?,
    val billingScopeRef: String?,
    val disposition: ModelCallDisposition,
    val measurementStatus: UsageMeasurementStatus,
    val inputUncached: Long?,
    val inputCacheRead: Long?,
    val inputCacheWrite: Long?,
    val output: Long?,
    val referenceTotal: Long?,
) {
    init {
        val buckets = listOf(inputUncached, inputCacheRead, inputCacheWrite, output)
        require(callSeq >= FIRST_CALL_SEQ) { "callSeq must be positive" }
        require((buckets + referenceTotal).all { it == null || it >= 0 }) { "token counts must be null or nonnegative" }
        when (disposition) {
            ModelCallDisposition.NOT_SENT -> require(
                measurementStatus == UsageMeasurementStatus.CONFIRMED && buckets.all { it == 0L },
            ) { "a call that was not sent has confirmed zero tokens" }
            ModelCallDisposition.RESPONDED -> require(
                measurementStatus == UsageMeasurementStatus.UNCONFIRMED || buckets.none { it == null },
            ) { "confirmed usage requires every billing bucket" }
            ModelCallDisposition.UNKNOWN -> require(
                measurementStatus == UsageMeasurementStatus.UNCONFIRMED && buckets.all { it == null },
            ) { "a call with an unknown outcome has no token counts" }
        }
    }

    companion object {
        const val FIRST_CALL_SEQ = 1

        /** 요청이 나가지 않았음이 확인된 호출. 이 0은 추정이 아니라 확인된 값이다. */
        @JvmStatic
        fun notSent(callSeq: Int, modelRef: String?, provider: String?) = NormalizedUsage(
            callSeq, modelRef, provider, null,
            ModelCallDisposition.NOT_SENT, UsageMeasurementStatus.CONFIRMED, 0, 0, 0, 0, null,
        )

        /** 결과를 모르는 호출. 토큰 수도 모른다. */
        @JvmStatic
        fun unknownOutcome(callSeq: Int, modelRef: String?, provider: String?) = NormalizedUsage(
            callSeq, modelRef, provider, null,
            ModelCallDisposition.UNKNOWN, UsageMeasurementStatus.UNCONFIRMED, null, null, null, null, null,
        )
    }
}

/**
 * 모델 호출 실패. 호출 결과와 알고 있는 토큰 수를 함께 옮긴다.
 * [message]에는 인증 정보·질문·Provider 오류 원문을 넣지 않는다.
 */
open class ModelCallException(
    message: String,
    cause: Throwable?,
    val modelCalls: List<NormalizedUsage>,
) : RuntimeException(message, cause)
