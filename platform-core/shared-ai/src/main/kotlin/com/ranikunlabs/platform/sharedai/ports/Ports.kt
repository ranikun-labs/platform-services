package com.ranikunlabs.platform.sharedai.ports

import com.ranikunlabs.platform.sharedai.core.ExecutionContext
import com.ranikunlabs.platform.sharedai.core.ExecutionScope

data class ProductFact(
    val executionReference: String,
    val scope: ExecutionScope,
    val sourceReference: String,
    val producerReference: String,
    val name: String,
    val value: String,
)

fun interface ProductToolPort {
    fun readFact(context: ExecutionContext): ProductFact
}

data class RetrievedItem(
    val executionReference: String,
    val scope: ExecutionScope,
    val sourceReference: String,
    val producerReference: String,
    val content: String,
)

fun interface RetrieverPort {
    fun retrieve(context: ExecutionContext, query: String): List<RetrievedItem>
}

class ModelRequest(
    val executionReference: String,
    val scope: ExecutionScope,
    val query: String,
    val productFact: ProductFact,
    retrievedItems: List<RetrievedItem>,
) {
    val retrievedItems: List<RetrievedItem> = java.util.List.copyOf(retrievedItems)
}

/**
 * [usage]는 기존 응답 계약이 쓰는 합계다. [modelCalls]는 호출별 결과와 과금 칸이며, 모델을 부르지 않았으면 빈 목록이다.
 */
data class ModelResult @JvmOverloads constructor(
    val executionReference: String,
    val scope: ExecutionScope,
    val sourceReference: String,
    val producerReference: String,
    val interpretation: String,
    val usage: ModelUsage? = null,
    val modelCalls: List<NormalizedUsage> = emptyList(),
)

data class ModelUsage(
    val inputTokens: Int?,
    val outputTokens: Int?,
    val totalTokens: Int?,
)

/** 호출이 실패하면 [ModelCallException]으로 호출 결과를 알린다. 다른 예외는 결과를 모르는 호출로 기록된다. */
fun interface ModelGateway {
    fun interpret(request: ModelRequest): ModelResult
}

enum class ExecutionStage {
    PRODUCT_TOOL,
    RETRIEVER,
    MODEL,
    CORRELATION,
    TOTAL,
}

data class ExecutionMeasurement(
    val stage: ExecutionStage,
    val durationNanos: Long,
    val failureCategory: String?,
)

fun interface ExecutionTelemetry {
    fun record(
        context: ExecutionContext,
        skillId: String,
        measurement: ExecutionMeasurement,
    )
}
