package com.ranikunlabs.platform.sharedai.adapters.model

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import com.ranikunlabs.platform.sharedai.ports.ModelRequest
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.ranikunlabs.platform.sharedai.ports.RetrievedItem
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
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
    private val probes = listOf(apiKeyProbe, signatureProbe, questionProbe, modelTextProbe, providerBodyProbe)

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

    private fun assertFailureHidesProbes(expected: OpenAiFailureReason) {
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
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val options = OpenAiChatOptions.builder()
            .apiKey(apiKeyProbe)
            .baseUrl(baseUrl)
            .model("fake-model")
            .maxCompletionTokens(16)
            .timeout(Duration.ofSeconds(5))
            .maxRetries(0)
            .build()
        val chatModel = OpenAiChatModel.builder()
            .options(options)
            .observationRegistry(ObservationRegistry.NOOP)
            .build()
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
