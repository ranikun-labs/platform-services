package com.ranikunlabs.platform.sharedai.adapters.model

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import com.ranikunlabs.platform.sharedai.ports.ModelCallDisposition
import com.ranikunlabs.platform.sharedai.ports.ModelRequest
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.ranikunlabs.platform.sharedai.ports.RetrievedItem
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler
import io.micrometer.observation.ObservationRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.client.ChatClient
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Formatter
import java.util.logging.Handler
import java.util.logging.Level as JulLevel
import java.util.logging.LogRecord

/**
 * Real OpenAI SDK HTTP path: the production-shaped OpenAiChatModel (SDK client, no retry) points at a
 * loopback JDK HttpServer through options.baseUrl. Probes are obviously fake markers. No external call.
 * Scanned surfaces: Logback and JUL/System.Logger logs, stderr, Micrometer names and tags,
 * OpenAiProviderFailure message/toString, and the properties dump.
 * The full SDK cause chain is reported as a fact (count of probe hits), not asserted.
 */
class SharedAiRealSdkSecretNonExposureTest {
    private val apiKeyProbe = "fake-api-key-PROBE-real-9d1e"
    private val signatureProbe = "fake-signature-PROBE-real-9d1e"
    private val questionProbe = "fake-question-PROBE-real-질문원문-9d1e"
    private val modelTextProbe = "fake-model-text-PROBE-real-9d1e"
    private val providerBodyProbe = "fake-provider-body-PROBE-real-9d1e"
    private val systemTextProbe = "You interpret evidence selected by the application"
    private val probes =
        listOf(apiKeyProbe, signatureProbe, questionProbe, systemTextProbe, modelTextProbe, providerBodyProbe)

    private val scope = ExecutionScope("product-a", "tenant-a", setOf("resource-a"))
    private val requestCount = AtomicInteger()
    private lateinit var server: HttpServer
    private lateinit var behavior: (HttpExchange) -> Unit
    private lateinit var logCapture: Capture
    private lateinit var meterRegistry: SimpleMeterRegistry
    private lateinit var originalErr: PrintStream
    private lateinit var stderr: ByteArrayOutputStream

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            requestCount.incrementAndGet()
            exchange.requestBody.readAllBytes()
            behavior(exchange)
        }
        server.start()
        behavior = { respond(it, 200, successBody()) }
        originalErr = System.err
        stderr = ByteArrayOutputStream()
        System.setErr(PrintStream(stderr, true, Charsets.UTF_8))
        logCapture = Capture.start()
        meterRegistry = SimpleMeterRegistry()
    }

    @AfterEach
    fun stopServer() {
        logCapture.stop()
        System.setErr(originalErr)
        server.stop(0)
    }

    @Test
    fun `real SDK 200 success leaks no probe into logs, stderr, metrics or dump`() {
        behavior = { respond(it, 200, successBody()) }

        val result = gateway().interpret(request())

        assertThat(result.interpretation).contains(modelTextProbe)
        assertSingleRequest()
        assertNoProbeOnSurfaces()
    }

    @Test
    fun `real SDK 401 leaks no probe into failure message, logs, stderr or metrics`() {
        behavior = { respond(it, 401, errorBody(), signatureProbe) }
        assertFailureHidesProbes(OpenAiFailureReason.AUTHENTICATION)
    }

    @Test
    fun `real SDK 500 leaks no probe into failure message, logs, stderr or metrics`() {
        behavior = { respond(it, 500, errorBody(), signatureProbe) }
        assertFailureHidesProbes(OpenAiFailureReason.PROVIDER_UNAVAILABLE)
    }

    /** 성공 상태이지만 답변이 없거나 형식이 어긋난 응답도, 질문과 응답 본문이 어느 레벨의 로그에도 남지 않아야 한다. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("unusableAnswers")
    fun `real SDK 200 without a usable answer leaks no probe on any surface`(
        name: String,
        choices: String,
        expected: String,
    ) {
        behavior = { respond(it, 200, answerBody(choices)) }

        val failure = assertFailureHidesProbes(OpenAiFailureReason.valueOf(expected))

        val call = failure.modelCalls.single()
        assertThat(call.disposition).`as`(name).isEqualTo(ModelCallDisposition.RESPONDED)
        assertThat(call.output).isEqualTo(2)
        assertThat(call.referenceTotal).isEqualTo(5)
    }

    @Test
    fun `real SDK 200 that is not JSON leaks no probe on any surface`() {
        behavior = { respond(it, 200, "$providerBodyProbe $questionProbe") }

        val failure = assertFailureHidesProbes(OpenAiFailureReason.PROVIDER_UNAVAILABLE)

        assertThat(failure.modelCalls.single().disposition).isEqualTo(ModelCallDisposition.RESPONDED)
    }

    @Test
    fun `real SDK 200 with unknown response fields leaks no probe on any surface`() {
        val extra = ""","x_text":"$questionProbe","x_object":{"a":["$providerBodyProbe",1,null]},"x_null":null"""
        behavior = { respond(it, 200, answerBody(answerChoice(""""content":"$modelTextProbe""""), extra)) }

        assertThat(gateway().interpret(request()).interpretation).contains(modelTextProbe)

        assertSingleRequest()
        assertNoProbeOnSurfaces()
    }

    @Test
    fun `OpenAI provider properties dump never shows the api key`() {
        val dump = OpenAiProviderProperties().apply {
            apiKey = apiKeyProbe
            model = "fake-model"
        }.toString()
        assertThat(dump).contains("apiKeyConfigured=true").doesNotContain(apiKeyProbe)
    }

    /**
     * Fact check for SDK DEBUG logging. Run with OPENAI_LOG=debug in the Gradle process environment.
     * Reports only; does not assert. Records whether the question body, the API key and Authorization appear.
     */
    @Test
    fun `SDK debug logging is observed on the real HTTP path`() {
        behavior = { respond(it, 200, successBody()) }

        gateway().interpret(request())

        val logs = logCapture.text()
        val err = stderr.toString(Charsets.UTF_8)
        println(
            "SHARED_AI_REAL_SDK_DEBUG_FACT envOpenAiLog=${System.getenv("OPENAI_LOG")} " +
                "questionInLogs=${logs.contains(questionProbe)} questionInStderr=${err.contains(questionProbe)} " +
                "apiKeyInLogs=${logs.contains(apiKeyProbe)} apiKeyInStderr=${err.contains(apiKeyProbe)} " +
                "bearerTextInLogs=${logs.contains("Bearer", ignoreCase = true)} " +
                "bearerTextInStderr=${err.contains("Bearer", ignoreCase = true)} " +
                "logEvents=${logCapture.count()} stderrBytes=${stderr.size()}",
        )
        println("SHARED_AI_REAL_SDK_DEBUG_STDERR_SAMPLE=" + err.take(600).replace("\n", "\\n"))
    }

    private fun assertFailureHidesProbes(expected: OpenAiFailureReason): OpenAiProviderFailure {
        val thrown = catchThrowable { gateway().interpret(request()) }
        assertThat(thrown).isInstanceOf(OpenAiProviderFailure::class.java)
        val failure = thrown as OpenAiProviderFailure

        assertThat(failure.reason).isEqualTo(expected)
        assertSingleRequest()
        probes.forEach { probe ->
            assertThat(failure.message.orEmpty()).`as`("failure message").doesNotContain(probe)
            assertThat(failure.toString()).`as`("failure toString").doesNotContain(probe)
        }
        val chainHits = generateSequence<Throwable>(failure.cause) { it.cause }
            .sumOf { cause -> probes.count { cause.toString().contains(it) } }
        println("SHARED_AI_REAL_SDK_CAUSE_CHAIN reason=$expected probeHitsInInternalCauseChain=$chainHits")
        assertNoProbeOnSurfaces()
        return failure
    }

    private fun assertSingleRequest() {
        assertThat(requestCount.get()).isEqualTo(1)
    }

    private fun assertNoProbeOnSurfaces() {
        val logs = logCapture.text()
        val err = stderr.toString(Charsets.UTF_8)
        val metrics = meterRegistry.meters.joinToString("\n") { meter ->
            meter.id.name + " " + meter.id.tags.joinToString(",") { "${it.key}=${it.value}" }
        }
        val dump = OpenAiProviderProperties().apply {
            apiKey = apiKeyProbe
            model = "fake-model"
        }.toString()
        probes.forEach { probe ->
            assertThat(logs).`as`("captured logs").doesNotContain(probe)
            assertThat(err).`as`("stderr").doesNotContain(probe)
            assertThat(metrics).`as`("micrometer names and tags").doesNotContain(probe)
            assertThat(dump).`as`("properties dump").doesNotContain(probe)
        }
    }

    private fun gateway(): SpringAiModelGateway {
        // 운영 Bean과 같은 생성 경로를 쓴다. 관찰 처리도 켜서 그 경로의 출력까지 검사한다.
        val observationRegistry = ObservationRegistry.create().apply {
            observationConfig().observationHandler(DefaultMeterObservationHandler(meterRegistry))
        }
        val chatModel = OpenAiProviderConfiguration().createChatModel(
            OpenAiProviderProperties().apply {
                apiKey = apiKeyProbe
                model = "fake-model"
                maxOutputTokens = 16
                timeout = Duration.ofSeconds(5)
            },
            observationRegistry,
            baseUrlOverride = "http://127.0.0.1:${server.address.port}",
            // SDK_DEBUG_FACT 시험은 환경 변수를 켠 채로 실행하므로 여기서는 기동 판정을 건너뛴다.
            getenv = { null },
        )
        return SpringAiModelGateway(ChatClient.builder(chatModel).build(), "openai", "fake-model", meterRegistry)
    }

    private fun request(): ModelRequest {
        val productFact = ProductFact("execution-a", scope, "tool:fact", "tool:producer", "count", "3")
        val retrieved = RetrievedItem("execution-a", scope, "retriever:doc", "retriever:producer", "approved guidance")
        return ModelRequest("execution-a", scope, questionProbe, productFact, listOf(retrieved))
    }

    private fun successBody(): String =
        """{"id":"chatcmpl-fake","object":"chat.completion","created":1,"model":"fake-model",""" +
            """"choices":[{"index":0,"message":{"role":"assistant","content":"$modelTextProbe"},""" +
            """"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}"""

    private fun answerBody(choices: String, extraFields: String = ""): String =
        """{"id":"chatcmpl-fake","object":"chat.completion","created":1,"model":"fake-model"$choices$extraFields,""" +
            """"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}"""

    private fun errorBody(): String =
        """{"error":{"message":"$providerBodyProbe key $apiKeyProbe","type":"fake_error","param":null,"code":null}}"""

    private fun respond(exchange: HttpExchange, status: Int, body: String, signature: String? = null) {
        exchange.responseHeaders.add("Content-Type", "application/json")
        if (signature != null) {
            exchange.responseHeaders.add("x-fake-signature", signature)
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private companion object {
        fun answerChoice(message: String) =
            ""","choices":[{"index":0,"message":{"role":"assistant",$message},"finish_reason":"stop"}]"""

        @JvmStatic
        fun unusableAnswers(): List<Arguments> {
            val empty = OpenAiFailureReason.EMPTY_TEXT.name
            val unknown = OpenAiFailureReason.UNKNOWN_PROVIDER_FAILURE.name
            return listOf(
                Arguments.of("choices empty", ""","choices":[]""", empty),
                Arguments.of("choices missing", "", unknown),
                Arguments.of("choices null", ""","choices":null""", unknown),
                Arguments.of("choices object", ""","choices":{}""", unknown),
                Arguments.of("choices text", ""","choices":"fake-question-PROBE-real-질문원문-9d1e"""", unknown),
                Arguments.of("choice null", ""","choices":[null]""", unknown),
                Arguments.of("choice empty", ""","choices":[{}]""", unknown),
                Arguments.of(
                    "message null",
                    ""","choices":[{"index":0,"message":null,"finish_reason":"stop"}]""",
                    unknown,
                ),
                Arguments.of(
                    "message empty",
                    ""","choices":[{"index":0,"message":{},"finish_reason":"stop"}]""",
                    empty,
                ),
                Arguments.of("content null", answerChoice(""""content":null"""), empty),
                Arguments.of("content blank", answerChoice(""""content":" """"), empty),
                Arguments.of(
                    "refusal only",
                    answerChoice(""""content":null,"refusal":"fake-model-text-PROBE-real-9d1e""""),
                    empty,
                ),
            )
        }
    }

    /** Logback root (TRACE) and JUL root (ALL) capture; same pipeline as the synthetic scan. */
    private class Capture private constructor(
        private val logbackRoot: Logger,
        private val appender: ListAppender<ILoggingEvent>,
        private val previousLogbackLevel: Level,
        private val julRoot: java.util.logging.Logger,
        private val julHandler: Collector,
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

        fun count(): Int = appender.list.size + julHandler.count()

        fun stop() {
            logbackRoot.detachAppender(appender)
            logbackRoot.level = previousLogbackLevel
            julRoot.removeHandler(julHandler)
            julRoot.level = previousJulLevel
        }

        companion object {
            fun start(): Capture {
                val logbackRoot = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
                val appender = ListAppender<ILoggingEvent>().apply { start() }
                val previousLogbackLevel = logbackRoot.level
                logbackRoot.level = Level.TRACE
                logbackRoot.addAppender(appender)

                val julRoot = java.util.logging.Logger.getLogger("")
                val previousJulLevel = julRoot.level
                val julHandler = Collector()
                julRoot.level = JulLevel.ALL
                julRoot.addHandler(julHandler)
                return Capture(logbackRoot, appender, previousLogbackLevel, julRoot, julHandler, previousJulLevel)
            }
        }
    }

    private class Collector : Handler() {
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

        @Synchronized
        fun count(): Int = lines.size

        override fun flush() {}
        override fun close() {}
    }
}
