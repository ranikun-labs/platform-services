package com.ranikunlabs.platform.sharedai.adapters.model

import io.micrometer.observation.ObservationRegistry
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class OpenAiSdkDiagnosticsGuardTest {
    @Test
    fun `unset empty and off values keep SDK diagnostics off`() {
        listOf(null, "", "   ", "off", "OFF", " off ").forEach { value ->
            assertThatCode { requireSdkDiagnosticsOff { if (it == SDK_LOG_ENV) value else null } }
                .doesNotThrowAnyException()
        }
    }

    @Test
    fun `debug info error and unknown values refuse startup and name only the key`() {
        listOf("debug", "DEBUG", "info", "error", "trace", "anything-else").forEach { value ->
            assertThatThrownBy { requireSdkDiagnosticsOff { if (it == SDK_LOG_ENV) value else null } }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("OPENAI_LOG must be unset or off in Shared AI Spring AI mode")
                .hasMessageNotContaining(value)
        }
    }

    @Test
    fun `chat model creation refuses to build while SDK diagnostics are enabled`() {
        val properties = OpenAiProviderProperties().apply {
            apiKey = "test-api-key"
            model = "test-model-id"
        }
        assertThatThrownBy {
            OpenAiProviderConfiguration().createChatModel(
                properties,
                ObservationRegistry.NOOP,
                baseUrlOverride = null,
                getenv = { if (it == SDK_LOG_ENV) "debug" else null },
            )
        }.hasMessage("OPENAI_LOG must be unset or off in Shared AI Spring AI mode")
    }
}
