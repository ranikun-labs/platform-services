package com.ranikunlabs.platform.sharedai.application.earnings

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class EarningsTemplateSelectionParserTest {
    private val allowed = listOf("INTERP_GROWTH")

    @Test
    fun `an empty or missing response selects nothing`() {
        assertThat(EarningsTemplateSelectionParser.parse(null, allowed)).isNull()
        assertThat(EarningsTemplateSelectionParser.parse("   ", allowed)).isNull()
    }

    @Test
    fun `the single allowed identifier is accepted`() {
        assertThat(EarningsTemplateSelectionParser.parse("INTERP_GROWTH", allowed)).isEqualTo("INTERP_GROWTH")
    }

    @Test
    fun `an identifier outside the allowed list is rejected`() {
        assertThat(EarningsTemplateSelectionParser.parse("INTERP_DECLINE", allowed)).isNull()
    }

    @Test
    fun `lowercase or numeric text without an allowed identifier selects nothing`() {
        assertThat(EarningsTemplateSelectionParser.parse("growth 12.5", allowed)).isNull()
    }

    @Test
    fun `every fixed template renders without digits so no number can leak through text`() {
        EarningsSentenceTemplates.interpretationIds.forEach { id ->
            assertThat(EarningsSentenceTemplates.render(id)).doesNotContainPattern("[0-9]")
        }
        assertThat(EarningsSentenceTemplates.allTemplateIds()).contains(
            EarningsSentenceTemplates.INTERP_GROWTH,
            EarningsSentenceTemplates.INTERP_DECLINE,
            EarningsSentenceTemplates.INTERP_MIXED,
        )
    }
}
