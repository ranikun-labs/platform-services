package com.ranikunlabs.platform.sharedai.application.earnings

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class EarningsInterpretationServiceTest {
    private val period = "2026년 3분기"

    @Test
    fun `numbers and direction words come from code and the model only picks an allowed ID`() {
        val selector = RecordingSelector("INTERP_GROWTH")
        val service = EarningsInterpretationService(selector, AlwaysAllowQuota())

        val result = service.interpret(facts(EarningsMetric("매출액", 1_100_000, 1_000_000)))

        assertThat(result.status).isEqualTo(InterpretationStatus.GENERATED)
        assertThat(result.sections).containsExactly(
            EarningsSection(SentenceKind.FACT, "FACT_METRIC_CURRENT", "$period 매출액: 1,100,000원."),
            EarningsSection(SentenceKind.FACT, "FACT_PRIOR_CHANGE_UP", "매출액 전년 동기 대비 10.0% 증가."),
            EarningsSection(
                SentenceKind.INTERPRETATION,
                "INTERP_GROWTH",
                "전년 동기 대비 줄어든 지표 없이 늘어난 지표가 있습니다.",
            ),
        )
    }

    @Test
    fun `numbers and extra text in the model response are ignored`() {
        val service = EarningsInterpretationService(
            RecordingSelector("999999 매출 2배 INTERP_GROWTH 증가율 50%"),
            AlwaysAllowQuota(),
        )

        val result = service.interpret(facts(EarningsMetric("매출액", 1_100_000, 1_000_000)))

        assertThat(result.status).isEqualTo(InterpretationStatus.GENERATED)
        assertThat(result.sections.joinToString("\n") { it.text }).doesNotContain("999999", "50%", "2배")
    }

    @Test
    fun `a disallowed template ID is dropped and the result becomes UNKNOWN`() {
        val service = EarningsInterpretationService(RecordingSelector("INTERP_STRONG_GROWTH"), AlwaysAllowQuota())

        val result = service.interpret(facts(EarningsMetric("매출액", 1_100_000, 1_000_000)))

        assertThat(result.status).isEqualTo(InterpretationStatus.UNAVAILABLE)
        assertThat(result.sections.map { it.kind }).doesNotContain(SentenceKind.INTERPRETATION)
        assertThat(result.sections.last()).isEqualTo(
            EarningsSection(
                SentenceKind.UNKNOWN,
                "UNKNOWN_INTERPRETATION_FAILED",
                "해석 문장을 만들지 못했습니다. 수치는 그대로입니다.",
            ),
        )
    }

    @Test
    fun `a response naming two IDs is rejected even if one of them is allowed`() {
        val service = EarningsInterpretationService(
            RecordingSelector("INTERP_GROWTH INTERP_DECLINE"),
            AlwaysAllowQuota(),
        )

        val result = service.interpret(facts(EarningsMetric("매출액", 1_100_000, 1_000_000)))

        assertThat(result.status).isEqualTo(InterpretationStatus.UNAVAILABLE)
        assertThat(result.sections.map { it.kind }).doesNotContain(SentenceKind.INTERPRETATION)
    }

    @Test
    fun `a model failure keeps the FACT sections and marks the interpretation unavailable`() {
        val service = EarningsInterpretationService({ throw IllegalStateException("provider down") }, AlwaysAllowQuota())

        val result = service.interpret(facts(EarningsMetric("매출액", 1_100_000, 1_000_000)))

        assertThat(result.status).isEqualTo(InterpretationStatus.UNAVAILABLE)
        assertThat(result.sections.filter { it.kind == SentenceKind.FACT }).hasSize(2)
        assertThat(result.sections.last().templateId).isEqualTo("UNKNOWN_INTERPRETATION_FAILED")
    }

    @Test
    fun `when the daily quota is exhausted the model is not called and facts are kept`() {
        val selector = RecordingSelector("INTERP_GROWTH")
        val service = EarningsInterpretationService(selector, DenyQuota())

        val result = service.interpret(facts(EarningsMetric("매출액", 1_100_000, 1_000_000)))

        assertThat(result.status).isEqualTo(InterpretationStatus.OMITTED_QUOTA)
        assertThat(selector.calls).isZero()
        assertThat(result.sections.map { it.kind }).containsExactly(
            SentenceKind.FACT,
            SentenceKind.FACT,
            SentenceKind.UNKNOWN,
        )
    }

    @Test
    fun `without any prior value no interpretation is requested and quota is not consumed`() {
        val selector = RecordingSelector("INTERP_GROWTH")
        val quota = CountingQuota()
        val service = EarningsInterpretationService(selector, quota)

        val result = service.interpret(facts(EarningsMetric("매출액", 1_100_000, null)))

        assertThat(result.status).isEqualTo(InterpretationStatus.UNAVAILABLE)
        assertThat(selector.calls).isZero()
        assertThat(quota.attempts).isZero()
        assertThat(result.sections).contains(
            EarningsSection(
                SentenceKind.UNKNOWN,
                "UNKNOWN_PRIOR_NOT_AVAILABLE",
                "매출액의 전년 동기 값을 확인하지 못해 증감을 알 수 없습니다.",
            ),
        )
    }

    @Test
    fun `a zero or negative prior value is reported as UNKNOWN without a percentage`() {
        val service = EarningsInterpretationService(RecordingSelector("INTERP_GROWTH"), AlwaysAllowQuota())

        val zero = service.interpret(facts(EarningsMetric("영업이익", 500, 0)))
        val negative = service.interpret(facts(EarningsMetric("영업이익", 500, -300)))

        assertThat(zero.sections.map { it.templateId }).contains("UNKNOWN_PRIOR_ZERO")
        assertThat(negative.sections.map { it.templateId }).contains("UNKNOWN_PRIOR_NEGATIVE")
        assertThat(zero.sections.joinToString { it.text }).doesNotContain("%")
        assertThat(negative.sections.joinToString { it.text }).doesNotContain("%")
    }

    @Test
    fun `opposite directions request the mixed interpretation with direction counts only`() {
        val selector = RecordingSelector("INTERP_MIXED")
        val service = EarningsInterpretationService(selector, AlwaysAllowQuota())

        val result = service.interpret(
            EarningsFacts(
                period,
                "원",
                listOf(EarningsMetric("매출액", 1_100_000, 1_000_000), EarningsMetric("영업이익", 90_000, 100_000)),
            ),
        )

        assertThat(result.status).isEqualTo(InterpretationStatus.GENERATED)
        assertThat(selector.lastRequest?.allowedTemplateIds).containsExactly("INTERP_MIXED")
        assertThat(selector.lastRequest?.directionCounts).containsEntry(ChangeDirection.UP, 1)
            .containsEntry(ChangeDirection.DOWN, 1)
        assertThat(selector.lastRequest.toString()).doesNotContain("매출액", "영업이익", "1100000")
    }

    @Test
    fun `a metric name containing placeholder syntax is not substituted again`() {
        val service = EarningsInterpretationService(RecordingSelector("INTERP_GROWTH"), AlwaysAllowQuota())

        val result = service.interpret(facts(EarningsMetric("{unit}X", 100, 50)))

        assertThat(result.sections.first().text).isEqualTo("$period {unit}X: 100원.")
    }

    private fun facts(vararg metrics: EarningsMetric) = EarningsFacts(period, "원", metrics.toList())

    private class RecordingSelector(private val raw: String?) : EarningsTemplateSelector {
        var calls = 0
        var lastRequest: TemplateSelectionRequest? = null

        override fun select(request: TemplateSelectionRequest): String? {
            calls += 1
            lastRequest = request
            return raw
        }
    }

    private class CountingQuota : EarningsAiQuota {
        var attempts = 0

        override fun tryAcquire(): Boolean {
            attempts += 1
            return true
        }
    }

    private class AlwaysAllowQuota : EarningsAiQuota {
        override fun tryAcquire(): Boolean = true
    }

    private class DenyQuota : EarningsAiQuota {
        override fun tryAcquire(): Boolean = false
    }
}
