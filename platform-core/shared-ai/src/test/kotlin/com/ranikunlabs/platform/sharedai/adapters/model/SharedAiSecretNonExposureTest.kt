package com.ranikunlabs.platform.sharedai.adapters.model

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.openai.errors.RateLimitException
import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import com.ranikunlabs.platform.sharedai.ports.ModelRequest
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.ranikunlabs.platform.sharedai.ports.RetrievedItem
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.metadata.DefaultUsage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import java.util.concurrent.TimeoutException
import java.util.logging.Formatter
import java.util.logging.Handler
import java.util.logging.Level as JulLevel
import java.util.logging.LogRecord

/**
 * Synthetic-probe scan. Every probe is an obviously fake marker. Failures are produced by a mocked
 * ChatModel that throws SDK-shaped exceptions (no network, no real provider call).
 * Checked surfaces: captured logs (Logback root at TRACE, JUL root at ALL, System.Logger),
 * Micrometer meter names and tags, OpenAiProviderFailure message/toString, and the properties dump.
 * The success interpretation is returned to the caller by design, so it is scanned only in logs,
 * metrics and the configuration dump.
 */
class SharedAiSecretNonExposureTest {
    private val apiKeyProbe = "fake-api-key-PROBE-7f3a"
    private val signatureProbe = "fake-signature-PROBE-7f3a"
    private val questionProbe = "fake-question-PROBE-질문원문-7f3a"
    private val modelTextProbe = "fake-model-text-PROBE-7f3a"
    private val providerBodyProbe = "fake-provider-body-PROBE-7f3a"
    private val probes = listOf(apiKeyProbe, signatureProbe, questionProbe, modelTextProbe, providerBodyProbe)

    private val scope = ExecutionScope("product-a", "tenant-a", setOf("resource-a"))

    private lateinit var chatModel: ChatModel
    private lateinit var behavior: () -> ChatResponse
    private lateinit var logCapture: LogCapture
    private lateinit var meterRegistry: SimpleMeterRegistry

    @BeforeEach
    fun setUp() {
        chatModel = mock(ChatModel::class.java)
        `when`(chatModel.options).thenReturn(ChatOptions.builder().build())
        `when`(chatModel.call(any(Prompt::class.java))).thenAnswer { behavior() }
        behavior = { successResponse() }
        logCapture = LogCapture.start()
        meterRegistry = SimpleMeterRegistry()
    }

    @AfterEach
    fun tearDown() {
        logCapture.stop()
    }

    @Test
    fun `capture pipeline detects deliberate leaks so the scans below are meaningful`() {
        LoggerFactory.getLogger("sharedai.selfcheck").warn("deliberate {}", apiKeyProbe)
        System.getLogger("sharedai.selfcheck.jul").log(System.Logger.Level.DEBUG, "deliberate {0}", questionProbe)
        meterRegistry.counter("selfcheck.metric", "tag", providerBodyProbe).increment()
        val leakedFailure = IllegalStateException("deliberate $modelTextProbe")

        assertThat(logCapture.text()).contains(apiKeyProbe).contains(questionProbe)
        assertThat(meterDump()).contains(providerBodyProbe)
        assertThat(leakedFailure.toString()).contains(modelTextProbe)
    }

    @Test
    fun `successful model call leaks no probe into logs, metrics or configuration dump`() {
        behavior = { successResponse() }

        val result = gateway().interpret(request())

        assertThat(result.interpretation).contains(modelTextProbe)
        assertNoProbeOnOperationalSurfaces()
    }

    @Test
    fun `401 authentication failure leaks no probe into logs, metrics or failure messages`() {
        behavior = { throw providerError(401, "invalid key $apiKeyProbe signature $signatureProbe") }
        assertFailureHidesProbes(OpenAiFailureReason.AUTHENTICATION)
    }

    @Test
    fun `429 rate limit leaks no probe into logs, metrics or failure messages`() {
        behavior = { throw providerError(429, providerBodyProbe) }
        assertFailureHidesProbes(OpenAiFailureReason.RATE_LIMITED)
    }

    @Test
    fun `500 provider failure leaks no probe into logs, metrics or failure messages`() {
        behavior = { throw providerError(500, "$providerBodyProbe $questionProbe") }
        assertFailureHidesProbes(OpenAiFailureReason.PROVIDER_UNAVAILABLE)
    }

    @Test
    fun `timeout leaks no probe into logs, metrics or failure messages`() {
        behavior = {
            throw RuntimeException("upstream $providerBodyProbe", TimeoutException("timed out $apiKeyProbe"))
        }
        assertFailureHidesProbes(OpenAiFailureReason.TIMEOUT)
    }

    @Test
    fun `malformed response error leaks no probe into logs, metrics or failure messages`() {
        behavior = { throw IllegalArgumentException("bad format $providerBodyProbe $modelTextProbe") }
        assertFailureHidesProbes(OpenAiFailureReason.INVALID_REQUEST)
    }

    @Test
    fun `OpenAI provider properties dump never shows the api key`() {
        val properties = OpenAiProviderProperties().apply {
            apiKey = apiKeyProbe
            model = "fake-model"
        }

        assertThat(properties.toString())
            .contains("apiKeyConfigured=true")
            .doesNotContain(apiKeyProbe)
    }

    private fun assertFailureHidesProbes(expectedReason: OpenAiFailureReason) {
        var failure: OpenAiProviderFailure? = null
        assertThatThrownBy { gateway().interpret(request()) }
            .isInstanceOfSatisfying(OpenAiProviderFailure::class.java) { failure = it }
        val captured = requireNotNull(failure)

        assertThat(captured.reason).isEqualTo(expectedReason)
        probes.forEach { probe ->
            assertThat(captured.message.orEmpty()).`as`("failure message").doesNotContain(probe)
            assertThat(captured.toString()).`as`("failure toString").doesNotContain(probe)
        }
        // Reported as a fact, not asserted: whether the internal cause chain keeps provider text.
        val internalCauseHoldsProbe = generateSequence<Throwable>(captured.cause) { it.cause }
            .any { cause -> probes.any { cause.toString().contains(it) } }
        println("SHARED_AI_CAUSE_CHAIN reason=$expectedReason providerTextInInternalCause=$internalCauseHoldsProbe")
        assertNoProbeOnOperationalSurfaces()
    }

    private fun assertNoProbeOnOperationalSurfaces() {
        val logs = logCapture.text()
        val metrics = meterDump()
        val properties = OpenAiProviderProperties().apply {
            apiKey = apiKeyProbe
            model = "fake-model"
        }.toString()
        probes.forEach { probe ->
            assertThat(logs).`as`("captured logs").doesNotContain(probe)
            assertThat(metrics).`as`("micrometer names and tags").doesNotContain(probe)
            assertThat(properties).`as`("properties dump").doesNotContain(probe)
        }
    }

    private fun meterDump(): String = meterRegistry.meters.joinToString("\n") { meter ->
        val id = meter.id
        val tags = id.tags.joinToString(",") { "${it.key}=${it.value}" }
        "${id.name} $tags"
    }

    private fun providerError(status: Int, detail: String): RuntimeException {
        val sdkException = mock(RateLimitException::class.java)
        `when`(sdkException.statusCode()).thenReturn(status)
        return RuntimeException("provider replied: $detail", sdkException)
    }

    private fun successResponse(): ChatResponse = ChatResponse(
        listOf(Generation(AssistantMessage(modelTextProbe))),
        ChatResponseMetadata.builder().usage(DefaultUsage(3, 2, 5)).build(),
    )

    private fun gateway(): SpringAiModelGateway =
        SpringAiModelGateway(ChatClient.builder(chatModel).build(), "openai", "fake-model", meterRegistry)

    private fun request(): ModelRequest {
        val productFact = ProductFact("execution-a", scope, "tool:fact", "tool:producer", "count", "3")
        val retrieved = RetrievedItem("execution-a", scope, "retriever:doc", "retriever:producer", "approved guidance")
        return ModelRequest("execution-a", scope, questionProbe, productFact, listOf(retrieved))
    }

    /** Captures every log line emitted via Logback (SLF4J and Log4j bridge) and JUL / System.Logger. */
    private class LogCapture private constructor(
        private val logbackRoot: Logger,
        private val appender: ListAppender<ILoggingEvent>,
        private val previousLogbackLevel: Level,
        private val julRoot: java.util.logging.Logger,
        private val julHandler: CapturingHandler,
        private val previousJulLevel: JulLevel,
    ) {
        fun text(): String {
            val logback = appender.list.joinToString("\n") { event ->
                buildString {
                    append(event.formattedMessage).append(' ').append(event.loggerName)
                    event.argumentArray?.forEach { append(' ').append(it.toString()) }
                    var proxy = event.throwableProxy
                    while (proxy != null) {
                        append(' ').append(proxy.className).append(": ").append(proxy.message)
                        proxy = proxy.cause
                    }
                }
            }
            return logback + "\n" + julHandler.text()
        }

        fun stop() {
            logbackRoot.detachAppender(appender)
            logbackRoot.level = previousLogbackLevel
            julRoot.removeHandler(julHandler)
            julRoot.level = previousJulLevel
        }

        companion object {
            fun start(): LogCapture {
                val logbackRoot = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                val previousLogbackLevel = logbackRoot.level
                logbackRoot.level = Level.TRACE
                logbackRoot.addAppender(appender)

                val julRoot = java.util.logging.Logger.getLogger("")
                val previousJulLevel = julRoot.level
                val julHandler = CapturingHandler()
                julRoot.level = JulLevel.ALL
                julRoot.addHandler(julHandler)
                return LogCapture(logbackRoot, appender, previousLogbackLevel, julRoot, julHandler, previousJulLevel)
            }
        }
    }

    private class CapturingHandler : Handler() {
        private val lines = mutableListOf<String>()
        private val formatter = object : Formatter() {
            override fun format(record: LogRecord): String = formatMessage(record)
        }

        init {
            level = JulLevel.ALL
        }

        @Synchronized
        override fun publish(record: LogRecord) {
            val thrown = generateSequence(record.thrown) { it.cause }.joinToString(" ") { it.toString() }
            lines += listOf(formatter.format(record), record.loggerName.orEmpty(), thrown).joinToString(" ")
        }

        @Synchronized
        fun text(): String = lines.joinToString("\n")

        override fun flush() {}
        override fun close() {}
    }
}
