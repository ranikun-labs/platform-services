package com.ranikunlabs.platform.sharedai.application

import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import com.ranikunlabs.platform.sharedai.ports.ExecutionTelemetry
import com.ranikunlabs.platform.sharedai.ports.ModelCallDisposition
import com.ranikunlabs.platform.sharedai.ports.ModelCallException
import com.ranikunlabs.platform.sharedai.ports.ModelGateway
import com.ranikunlabs.platform.sharedai.ports.ModelResult
import com.ranikunlabs.platform.sharedai.ports.NormalizedUsage
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.ranikunlabs.platform.sharedai.ports.ProductToolPort
import com.ranikunlabs.platform.sharedai.ports.RetrieverPort
import com.ranikunlabs.platform.sharedai.ports.UsageMeasurementStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock

/** 두 기능 모두에서 모델 호출 기록이 실행 결과까지 남는지 고정한다. */
class ModelCallPreservationTest {
    private val measured = NormalizedUsage(
        1, "model", "provider", null,
        ModelCallDisposition.RESPONDED, UsageMeasurementStatus.CONFIRMED, 60, 40, 0, 30, 130,
    )

    @ParameterizedTest
    @ValueSource(strings = [FINANCE, REVIEW])
    fun `success and later failures keep the calls already made`(skill: String) {
        assertThat(execute(skill) { result(it.executionReference) }.modelCalls).containsExactly(measured)

        val blank = execute(skill) { result(it.executionReference, interpretation = " ") }
        assertFailure(blank, TechnicalFailureCategory.MODEL_FAILURE, measured)

        val foreign = execute(skill) { result("another-execution") }
        assertFailure(foreign, TechnicalFailureCategory.CORRELATION_FAILURE, measured)
    }

    @ParameterizedTest
    @ValueSource(strings = [FINANCE, REVIEW])
    fun `a model failure keeps the usage reported with it`(skill: String) {
        val result = execute(skill) { throw ModelCallException("failed", null, listOf(measured)) }

        assertFailure(result, TechnicalFailureCategory.MODEL_FAILURE, measured)
    }

    @ParameterizedTest
    @ValueSource(strings = [FINANCE, REVIEW])
    fun `a model failure without evidence is one call with an unknown outcome`(skill: String) {
        val result = execute(skill) { throw IllegalStateException("failed") }

        assertFailure(result, TechnicalFailureCategory.MODEL_FAILURE, NormalizedUsage.unknownOutcome(1, null, null))
    }

    @ParameterizedTest
    @ValueSource(strings = [FINANCE, REVIEW])
    fun `an execution that never reached the model has no calls`(skill: String) {
        val result = execute(skill, ProductToolPort { throw IllegalStateException("failed") }) {
            throw AssertionError("model must not be called")
        }

        assertFailure(result, TechnicalFailureCategory.PRODUCT_TOOL_FAILURE)
    }

    private fun assertFailure(
        result: ExecutionResult,
        category: TechnicalFailureCategory,
        vararg calls: NormalizedUsage,
    ) {
        assertThat(result).isInstanceOf(ExecutionResult.TechnicalFailure::class.java)
        assertThat((result as ExecutionResult.TechnicalFailure).category).isEqualTo(category)
        assertThat(result.modelCalls).containsExactly(*calls)
    }

    private fun result(executionReference: String, interpretation: String = "interpreted") =
        ModelResult(executionReference, SCOPE, "model:source", "model:producer", interpretation, null, listOf(measured))

    private fun execute(
        skill: String,
        productTool: ProductToolPort = ProductToolPort {
            ProductFact(it.executionReference, it.scope, "tool:fact", "tool:producer", "count", "3")
        },
        gateway: ModelGateway,
    ): ExecutionResult {
        val telemetry = ExecutionTelemetry { _, _, _ -> }
        val validator = PortResultCorrelationValidator()
        val clock = Clock.systemUTC()
        val service = SharedAiExecutionService(
            SkillRegistry(
                listOf(
                    FinanceGeneralAnalysisSkillHandler(productTool, gateway, telemetry, validator, clock),
                    ReviewKnowledgeSkillHandler(
                        productTool,
                        RetrieverPort { _, _ -> emptyList() },
                        gateway,
                        telemetry,
                        validator,
                        clock,
                    ),
                ),
            ),
        )
        return service.submit(ExecutionContextSeed(SCOPE, "principal", "request"), SkillId(skill), "question")
    }

    private companion object {
        const val FINANCE = "finance.general-analysis@1"
        const val REVIEW = "review-knowledge"
        val SCOPE = ExecutionScope("finance", "tenant-a", setOf("resource-a"))
    }
}
