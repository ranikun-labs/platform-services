package com.ranikunlabs.platform.sharedai.application

import com.ranikunlabs.platform.sharedai.ports.ModelCallException
import com.ranikunlabs.platform.sharedai.ports.ModelGateway
import com.ranikunlabs.platform.sharedai.ports.ModelRequest
import com.ranikunlabs.platform.sharedai.ports.ModelResult
import com.ranikunlabs.platform.sharedai.ports.NormalizedUsage

/** 실행 한 건이 부른 모델 호출의 기록. 뒤 단계가 실패해도 이미 나간 호출의 기록을 잃지 않게 한다. */
internal class ModelCallLog {
    var calls: List<NormalizedUsage> = emptyList()
        private set

    fun interpret(gateway: ModelGateway, request: ModelRequest): ModelResult = try {
        gateway.interpret(request).also { calls = java.util.List.copyOf(it.modelCalls) }
    } catch (failure: ModelCallException) {
        calls = java.util.List.copyOf(failure.modelCalls)
        throw failure
    } catch (failure: Exception) {
        // Gateway가 결과를 알려주지 않은 실패다. "호출 없음"으로 단정하지 않는다.
        calls = listOf(NormalizedUsage.unknownOutcome(NormalizedUsage.FIRST_CALL_SEQ, null, null))
        throw failure
    }
}
