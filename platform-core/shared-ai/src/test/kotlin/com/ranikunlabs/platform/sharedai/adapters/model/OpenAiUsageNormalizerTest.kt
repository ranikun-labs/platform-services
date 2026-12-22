package com.ranikunlabs.platform.sharedai.adapters.model

import com.openai.core.jsonMapper
import com.openai.models.completions.CompletionUsage
import com.ranikunlabs.platform.sharedai.ports.ModelCallDisposition
import com.ranikunlabs.platform.sharedai.ports.NormalizedUsage
import com.ranikunlabs.platform.sharedai.ports.UsageMeasurementStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** 수치는 모두 합성값이다. */
class OpenAiUsageNormalizerTest {
    @Test
    fun `splits cached input from uncached input without overlap`() {
        val usage = normalize(
            """{"prompt_tokens":100,"completion_tokens":30,"total_tokens":130,
               "prompt_tokens_details":{"cached_tokens":40,"cache_write_tokens":0,"audio_tokens":0},
               "completion_tokens_details":{"reasoning_tokens":20,"audio_tokens":0}}""",
        )

        assertThat(usage).isEqualTo(
            NormalizedUsage(
                1, "model", "openai", null,
                ModelCallDisposition.RESPONDED, UsageMeasurementStatus.CONFIRMED, 60, 40, 0, 30, 130,
            ),
        )
    }

    @Test
    fun `keeps a reported zero as confirmed zero`() {
        val usage = normalize(body(0, 0, 0, """"cached_tokens":0,"cache_write_tokens":0"""))

        assertThat(usage.measurementStatus).isEqualTo(UsageMeasurementStatus.CONFIRMED)
        assertThat(usage.buckets()).containsExactly(0L, 0L, 0L, 0L)
    }

    @Test
    fun `keeps reported buckets of partial usage and leaves the rest unknown`() {
        assertUnconfirmed("""{"completion_tokens":30}""", null, null, null, 30, null)
        assertUnconfirmed("""{"prompt_tokens":100,"total_tokens":130}""", null, null, null, null, 130)
        // 캐시 토큰 수가 없으면 일반 입력을 100으로 단정하지 않는다.
        assertUnconfirmed(
            """{"prompt_tokens":100,"completion_tokens":30,"total_tokens":130}""", null, null, null, 30, 130,
        )
        assertUnconfirmed(
            """{"prompt_tokens":100,"completion_tokens":30,
               "prompt_tokens_details":{"cached_tokens":40,"cache_write_tokens":0}}""",
            60, 40, 0, 30, null,
        )
        assertUnconfirmed("{}", null, null, null, null, null)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", ",\"cache_write_tokens\":null"])
    fun `an unreported cache write leaves the input split unknown`(cacheWrite: String) {
        assertUnconfirmed(
            body(12000, 30, 12030, """"cached_tokens":4000$cacheWrite"""), null, 4000, null, 30, 12030,
        )
    }

    @Test
    fun `an explicit zero cache write confirms the input split`() {
        val usage = normalize(body(12000, 30, 12030, """"cached_tokens":4000,"cache_write_tokens":0"""))

        assertThat(usage.measurementStatus).isEqualTo(UsageMeasurementStatus.CONFIRMED)
        assertThat(usage.buckets()).containsExactly(8000L, 4000L, 0L, 30L)
    }

    @Test
    fun `does not estimate when the arithmetic does not reconcile`() {
        // 합계 불일치
        assertUnconfirmed(body(100, 30, 131, """"cached_tokens":40,"cache_write_tokens":0"""), 60, 40, 0, 30, 131)
        // 캐시가 입력보다 큼
        assertUnconfirmed(body(100, 30, 130, """"cached_tokens":101,"cache_write_tokens":0"""), null, 101, 0, 30, 130)
        // 음수
        assertUnconfirmed(body(-1, 30, 29, """"cached_tokens":0,"cache_write_tokens":0"""), null, 0, 0, 30, 29)
        assertUnconfirmed(body(100, -30, 70, """"cached_tokens":0,"cache_write_tokens":0"""), 100, 0, 0, null, 70)
        assertUnconfirmed(body(100, 30, 130, """"cached_tokens":-1,"cache_write_tokens":0"""), null, null, 0, 30, 130)
        // 추론 토큰이 출력보다 큼
        assertUnconfirmed(
            body(100, 30, 130, """"cached_tokens":40,"cache_write_tokens":0""", """"reasoning_tokens":31"""), 60, 40, 0, 30, 130,
        )
    }

    @Test
    fun `does not assign tokens that have no billing bucket`() {
        assertUnconfirmed(body(100, 30, 130, """"cached_tokens":40,"cache_write_tokens":10"""), null, 40, 10, 30, 130)
        assertUnconfirmed(body(100, 30, 130, """"cached_tokens":40,"cache_write_tokens":0,"audio_tokens":5"""), null, 40, 0, 30, 130)
        assertUnconfirmed(body(100, 30, 130, """"cached_tokens":40,"cache_write_tokens":0,"new_kind_tokens":5"""), null, 40, 0, 30, 130)
        assertUnconfirmed(
            body(100, 30, 130, """"cached_tokens":40,"cache_write_tokens":0""", """"audio_tokens":5"""), 60, 40, 0, null, 130,
        )
        assertUnconfirmed(
            """{"prompt_tokens":100,"completion_tokens":30,"total_tokens":130,"new_kind_tokens":5,
               "prompt_tokens_details":{"cached_tokens":40,"cache_write_tokens":0}}""",
            60, 40, 0, 30, 130,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["\"text\"", "1.5", "null", "{}"])
    fun `treats a malformed count as unknown`(prompt: String) {
        val usage = normalize(
            """{"prompt_tokens":$prompt,"completion_tokens":30,"total_tokens":130,
               "prompt_tokens_details":{"cached_tokens":0,"cache_write_tokens":0}}""",
        )

        assertThat(usage.measurementStatus).isEqualTo(UsageMeasurementStatus.UNCONFIRMED)
        assertThat(usage.inputUncached).isNull()
        assertThat(usage.output).isEqualTo(30)
    }

    @Test
    fun `answered call without usage is one unconfirmed call`() {
        val usage = OpenAiUsageNormalizer.normalize(1, "model", "openai", null)

        assertThat(usage.disposition).isEqualTo(ModelCallDisposition.RESPONDED)
        assertThat(usage.measurementStatus).isEqualTo(UsageMeasurementStatus.UNCONFIRMED)
        assertThat(usage.buckets()).containsOnlyNulls()
    }

    @Test
    fun `contract type rejects contradictory measurements`() {
        val confirmed = normalize(body(100, 30, 130, """"cached_tokens":40,"cache_write_tokens":0"""))

        assertThatThrownBy { confirmed.copy(inputCacheRead = null) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { confirmed.copy(output = -1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { confirmed.copy(disposition = ModelCallDisposition.UNKNOWN) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { confirmed.copy(disposition = ModelCallDisposition.NOT_SENT) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun body(prompt: Int, completion: Int, total: Int, promptDetails: String, completionDetails: String = "") =
        """{"prompt_tokens":$prompt,"completion_tokens":$completion,"total_tokens":$total,
           "prompt_tokens_details":{$promptDetails},"completion_tokens_details":{$completionDetails}}"""

    private fun normalize(json: String): NormalizedUsage =
        OpenAiUsageNormalizer.normalize(1, "model", "openai", jsonMapper().readValue(json, CompletionUsage::class.java))

    private fun assertUnconfirmed(json: String, uncached: Long?, read: Long?, write: Long?, output: Long?, total: Long?) {
        val usage = normalize(json)
        assertThat(usage.measurementStatus).describedAs(json).isEqualTo(UsageMeasurementStatus.UNCONFIRMED)
        assertThat(usage.buckets()).describedAs(json).containsExactly(uncached, read, write, output)
        assertThat(usage.referenceTotal).describedAs(json).isEqualTo(total)
    }

    private fun NormalizedUsage.buckets(): List<Long?> = listOf(inputUncached, inputCacheRead, inputCacheWrite, output)
}
