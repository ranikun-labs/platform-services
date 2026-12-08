package com.ranikunlabs.platform.sharedai.application.earnings

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * DART 실적 해석 (RPL-360). 계약: finance-harness-be `docs/contracts/dart-earnings-interpretation-v2.md` 2·5절.
 *
 * 역할 분리:
 * - 수치·증감률·방향어·단위·기간은 이 코드가 계산해 틀에 채운다. 모델 응답 텍스트는 문장으로 쓰지 않는다.
 * - 모델은 허용 목록(이 요청에서 코드가 고른 틀 ID)에 든 ID 하나만 고를 수 있다.
 *   숫자, 여러 ID, 허용 밖 ID, 빈 응답은 모두 버리고 해석을 UNAVAILABLE로 둔다.
 * - FACT와 UNKNOWN은 모델 없이 코드가 만든다.
 */
data class EarningsMetric(
    val name: String,
    val current: Long,
    /** 전년 동기 값. null이면 비교 조회가 없었다는 뜻이다. */
    val prior: Long?,
)

data class EarningsFacts(
    val periodLabel: String,
    val unit: String,
    val metrics: List<EarningsMetric>,
) {
    init {
        require(periodLabel.isNotBlank()) { "periodLabel must not be blank" }
        require(unit.isNotBlank()) { "unit must not be blank" }
        require(metrics.isNotEmpty()) { "metrics must not be empty" }
    }
}

enum class SentenceKind { FACT, INTERPRETATION, UNKNOWN }

enum class ChangeDirection { UP, DOWN, FLAT }

enum class InterpretationStatus {
    /** 모델이 허용 틀 ID를 골라 해석 문장이 들어갔다. */
    GENERATED,

    /** 일일 AI 호출 상한에 걸려 모델을 부르지 않았다. 수치는 그대로다. */
    OMITTED_QUOTA,

    /** 해석 문장을 만들 근거가 없거나, 모델 실패·잘못된 응답이었다. 수치는 그대로다. */
    UNAVAILABLE,
}

data class EarningsSection(
    val kind: SentenceKind,
    val templateId: String,
    val text: String,
)

data class EarningsInterpretationResult(
    val status: InterpretationStatus,
    val sections: List<EarningsSection>,
)

/**
 * 문장 틀. 숫자는 `{name}` 자리표시자로만 들어가며, 값은 코드가 채운다.
 * INTERPRETATION 틀과 그 적용 조건은 v2 계약에서 아직 미정이라 **초안**이다.
 */
object EarningsSentenceTemplates {
    const val FACT_METRIC_CURRENT = "FACT_METRIC_CURRENT"
    const val FACT_PRIOR_CHANGE_UP = "FACT_PRIOR_CHANGE_UP"
    const val FACT_PRIOR_CHANGE_DOWN = "FACT_PRIOR_CHANGE_DOWN"
    const val FACT_PRIOR_CHANGE_FLAT = "FACT_PRIOR_CHANGE_FLAT"

    const val UNKNOWN_PRIOR_NOT_AVAILABLE = "UNKNOWN_PRIOR_NOT_AVAILABLE"
    const val UNKNOWN_PRIOR_ZERO = "UNKNOWN_PRIOR_ZERO"
    const val UNKNOWN_PRIOR_NEGATIVE = "UNKNOWN_PRIOR_NEGATIVE"
    const val UNKNOWN_INTERPRETATION_NO_BASIS = "UNKNOWN_INTERPRETATION_NO_BASIS"
    const val UNKNOWN_INTERPRETATION_OMITTED_QUOTA = "UNKNOWN_INTERPRETATION_OMITTED_QUOTA"
    const val UNKNOWN_INTERPRETATION_FAILED = "UNKNOWN_INTERPRETATION_FAILED"

    /** 초안. v2 계약의 INTERPRETATION 틀 목록 확정 전까지 최소 3개만 둔다. */
    const val INTERP_GROWTH = "INTERP_GROWTH"
    const val INTERP_DECLINE = "INTERP_DECLINE"
    const val INTERP_MIXED = "INTERP_MIXED"

    private val texts: Map<String, String> = mapOf(
        FACT_METRIC_CURRENT to "{period} {name}: {current}{unit}.",
        FACT_PRIOR_CHANGE_UP to "{name} 전년 동기 대비 {rate}% 증가.",
        FACT_PRIOR_CHANGE_DOWN to "{name} 전년 동기 대비 {rate}% 감소.",
        FACT_PRIOR_CHANGE_FLAT to "{name} 전년 동기 대비 변동 없음.",
        UNKNOWN_PRIOR_NOT_AVAILABLE to "{name}의 전년 동기 값을 확인하지 못해 증감을 알 수 없습니다.",
        UNKNOWN_PRIOR_ZERO to "{name}의 전년 동기 값이 0이라 증감률을 계산할 수 없습니다.",
        UNKNOWN_PRIOR_NEGATIVE to "{name}의 전년 동기 값이 음수라 증감률을 표시하지 않습니다.",
        UNKNOWN_INTERPRETATION_NO_BASIS to "비교할 수 있는 값이 없어 해석 문장을 만들지 않았습니다.",
        UNKNOWN_INTERPRETATION_OMITTED_QUOTA to "오늘 해석 생성 한도에 도달해 해석 문장을 생략했습니다. 수치는 그대로입니다.",
        UNKNOWN_INTERPRETATION_FAILED to "해석 문장을 만들지 못했습니다. 수치는 그대로입니다.",
        INTERP_GROWTH to "전년 동기 대비 줄어든 지표 없이 늘어난 지표가 있습니다.",
        INTERP_DECLINE to "전년 동기 대비 늘어난 지표 없이 줄어든 지표가 있습니다.",
        INTERP_MIXED to "전년 동기 대비 늘어난 지표와 줄어든 지표가 함께 있습니다.",
    )

    val interpretationIds: Set<String> = setOf(INTERP_GROWTH, INTERP_DECLINE, INTERP_MIXED)

    private val placeholder = Regex("\\{(\\w+)}")

    /** 틀에 값을 채운다. 값은 한 번만 치환하므로 이름 값 안의 중괄호는 다시 치환되지 않는다. */
    fun render(templateId: String, values: Map<String, String> = emptyMap()): String {
        val template = requireNotNull(texts[templateId]) { "unknown template: $templateId" }
        return placeholder.replace(template) { match ->
            val key = match.groupValues[1]
            requireNotNull(values[key]) { "missing value '$key' for template $templateId" }
        }
    }

    fun placeholdersOf(templateId: String): Set<String> =
        placeholder.findAll(requireNotNull(texts[templateId])).map { it.groupValues[1] }.toSet()

    fun allTemplateIds(): Set<String> = texts.keys
}

/** 모델에 보내는 요청. 허용 ID와 방향 개수만 보낸다. 기업명·수치는 보내지 않는다. */
data class TemplateSelectionRequest(
    val allowedTemplateIds: List<String>,
    val directionCounts: Map<ChangeDirection, Int>,
)

/** 모델 호출 포트. 구현체가 모델 응답 문자열을 그대로 돌려준다. 실패는 예외로 전달한다. */
fun interface EarningsTemplateSelector {
    fun select(request: TemplateSelectionRequest): String?
}

/**
 * 일일 AI 호출 상한 포트.
 * 호출 직전에 한 번 `tryAcquire`를 부른다. 실제 모델 호출을 시도한 횟수만 센다.
 */
fun interface EarningsAiQuota {
    fun tryAcquire(): Boolean
}

/**
 * 해석 틀 ID 파서. 응답에서 대문자 식별자 토큰만 본다. 숫자와 일반 문장은 무시한다.
 * 정확히 하나의 토큰이고 그것이 허용 목록에 있을 때만 ID를 돌려준다.
 * 여러 토큰, 허용 밖 토큰, 토큰 없음은 모두 null이다.
 */
object EarningsTemplateSelectionParser {
    private val identifier = Regex("[A-Z][A-Z0-9_]*")

    fun parse(raw: String?, allowedTemplateIds: Collection<String>): String? {
        if (raw.isNullOrBlank()) return null
        val tokens = identifier.findAll(raw).map { it.value }.toSet()
        val single = tokens.singleOrNull() ?: return null
        return single.takeIf { it in allowedTemplateIds }
    }
}

class EarningsInterpretationService(
    private val selector: EarningsTemplateSelector,
    private val quota: EarningsAiQuota,
) {
    fun interpret(facts: EarningsFacts): EarningsInterpretationResult {
        val sections = mutableListOf<EarningsSection>()
        val changes = facts.metrics.map { metric -> metric to changeOf(metric) }

        facts.metrics.forEach { metric ->
            sections += fact(
                EarningsSentenceTemplates.FACT_METRIC_CURRENT,
                mapOf("period" to facts.periodLabel, "name" to metric.name, "current" to formatAmount(metric.current), "unit" to facts.unit),
            )
        }
        changes.forEach { (metric, change) ->
            when (change) {
                is Change.Known -> sections += fact(
                    changeTemplate(change.direction),
                    mapOf("name" to metric.name, "rate" to change.rate.toPlainString()),
                )
                is Change.Unknown -> sections += EarningsSection(
                    SentenceKind.UNKNOWN,
                    change.templateId,
                    EarningsSentenceTemplates.render(change.templateId, mapOf("name" to metric.name)),
                )
            }
        }

        val directions = changes.mapNotNull { (_, change) -> (change as? Change.Known)?.direction }
        val directionCounts = ChangeDirection.entries.associateWith { direction -> directions.count { it == direction } }
        val interpretationId = when {
            directionCounts.getValue(ChangeDirection.UP) > 0 && directionCounts.getValue(ChangeDirection.DOWN) > 0 ->
                EarningsSentenceTemplates.INTERP_MIXED
            directionCounts.getValue(ChangeDirection.UP) > 0 -> EarningsSentenceTemplates.INTERP_GROWTH
            directionCounts.getValue(ChangeDirection.DOWN) > 0 -> EarningsSentenceTemplates.INTERP_DECLINE
            else -> null
        }
        if (interpretationId == null) {
            sections += unknown(EarningsSentenceTemplates.UNKNOWN_INTERPRETATION_NO_BASIS)
            return EarningsInterpretationResult(InterpretationStatus.UNAVAILABLE, sections)
        }
        if (!quota.tryAcquire()) {
            sections += unknown(EarningsSentenceTemplates.UNKNOWN_INTERPRETATION_OMITTED_QUOTA)
            return EarningsInterpretationResult(InterpretationStatus.OMITTED_QUOTA, sections)
        }

        val allowed = listOf(interpretationId)
        val selected = try {
            EarningsTemplateSelectionParser.parse(
                selector.select(TemplateSelectionRequest(allowed, directionCounts)),
                allowed,
            )
        } catch (failure: RuntimeException) {
            null
        }
        if (selected == null) {
            sections += unknown(EarningsSentenceTemplates.UNKNOWN_INTERPRETATION_FAILED)
            return EarningsInterpretationResult(InterpretationStatus.UNAVAILABLE, sections)
        }
        sections += EarningsSection(
            SentenceKind.INTERPRETATION,
            selected,
            EarningsSentenceTemplates.render(selected),
        )
        return EarningsInterpretationResult(InterpretationStatus.GENERATED, sections)
    }

    private fun changeOf(metric: EarningsMetric): Change {
        val prior = metric.prior
            ?: return Change.Unknown(EarningsSentenceTemplates.UNKNOWN_PRIOR_NOT_AVAILABLE)
        if (prior == 0L) return Change.Unknown(EarningsSentenceTemplates.UNKNOWN_PRIOR_ZERO)
        if (prior < 0L) return Change.Unknown(EarningsSentenceTemplates.UNKNOWN_PRIOR_NEGATIVE)
        val delta = metric.current - prior
        val direction = when {
            delta > 0L -> ChangeDirection.UP
            delta < 0L -> ChangeDirection.DOWN
            else -> ChangeDirection.FLAT
        }
        val rate = BigDecimal.valueOf(delta).abs()
            .multiply(BigDecimal.valueOf(100))
            .divide(BigDecimal.valueOf(prior), 1, RoundingMode.HALF_UP)
        return Change.Known(direction, rate)
    }

    private fun changeTemplate(direction: ChangeDirection): String = when (direction) {
        ChangeDirection.UP -> EarningsSentenceTemplates.FACT_PRIOR_CHANGE_UP
        ChangeDirection.DOWN -> EarningsSentenceTemplates.FACT_PRIOR_CHANGE_DOWN
        ChangeDirection.FLAT -> EarningsSentenceTemplates.FACT_PRIOR_CHANGE_FLAT
    }

    private fun fact(templateId: String, values: Map<String, String>) = EarningsSection(
        SentenceKind.FACT,
        templateId,
        EarningsSentenceTemplates.render(templateId, values),
    )

    private fun unknown(templateId: String) = EarningsSection(
        SentenceKind.UNKNOWN,
        templateId,
        EarningsSentenceTemplates.render(templateId),
    )

    private fun formatAmount(value: Long): String = String.format(Locale.ROOT, "%,d", value)

    private sealed interface Change {
        data class Known(val direction: ChangeDirection, val rate: BigDecimal) : Change
        data class Unknown(val templateId: String) : Change
    }
}
