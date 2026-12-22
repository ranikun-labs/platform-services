package com.ranikunlabs.platform.sharedai.adapters.model

import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import com.ranikunlabs.platform.sharedai.ports.ModelRequest
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.ranikunlabs.platform.sharedai.ports.RetrievedItem
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micrometer.observation.ObservationRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.client.ChatClient
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 한 번의 Shared AI 실행이 Provider 모델 요청을 정확히 1번만 보내는지 고정한다.
 *
 * 실제 OpenAiProviderConfiguration이 만든 OpenAiChatModel을 로컬 HTTP 서버로 향하게 한다.
 * 외부 Provider나 유료 호출은 하지 않는다. 기대 동작: SDK 내부 재시도 0회, 모델 호출 최대 1회.
 */
class OpenAiSingleAttemptContractTest {
    private val scope = ExecutionScope("product-a", "tenant-a", setOf("resource-a"))
    private val requestCount = AtomicInteger()
    private val receivedPaths = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile
    private var behavior: (HttpExchange) -> Unit = { respond(it, 200, SUCCESS_BODY) }
    private lateinit var server: HttpServer

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            requestCount.incrementAndGet()
            receivedPaths.add(exchange.requestURI.path)
            exchange.requestBody.readAllBytes()
            behavior(exchange)
        }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    @Test
    fun `successful provider response is one model request`() {
        behavior = { respond(it, 200, SUCCESS_BODY) }

        val result = gateway().interpret(request())

        assertThat(result.interpretation).isEqualTo("interpreted")
        assertSingleModelRequest()
    }

    @Test
    fun `authentication rejection is one model request without retry`() {
        behavior = { respond(it, 401, ERROR_BODY) }

        assertFailure(OpenAiFailureReason.AUTHENTICATION)
        assertSingleModelRequest()
    }

    @Test
    fun `rate limit rejection is one model request without retry`() {
        behavior = { respond(it, 429, ERROR_BODY) }

        assertFailure(OpenAiFailureReason.RATE_LIMITED)
        assertSingleModelRequest()
    }

    @Test
    fun `provider server error is one model request without retry`() {
        behavior = { respond(it, 500, ERROR_BODY) }

        assertFailure(OpenAiFailureReason.PROVIDER_UNAVAILABLE)
        assertSingleModelRequest()
    }

    @Test
    fun `provider response slower than the timeout is one model request without retry`() {
        behavior = { exchange ->
            Thread.sleep(SLOW_RESPONSE_MILLIS)
            runCatching { respond(exchange, 200, SUCCESS_BODY) }
        }

        // 알려진 분류 한계: SDK 응답 대기 시간 초과는 OkHttp의 InterruptedIOException("timeout")으로 올라와
        // OpenAiProviderFailureMapper가 TIMEOUT이 아니라 PROVIDER_UNAVAILABLE로 분류한다(후속 수정 대상).
        // 이 시험은 분류가 아니라 "실패 + 모델 요청 1회"만 고정한다.
        assertFailure(null)
        assertSingleModelRequest()
    }

    @Test
    fun `dropped provider connection is one model request without retry`() {
        behavior = { exchange -> exchange.close() }

        assertFailure(null)
        assertSingleModelRequest()
    }

    @Test
    fun `SDK diagnostic output stays empty for a fake question`() {
        behavior = { respond(it, 200, SUCCESS_BODY) }
        val originalErr = System.err
        val captured = java.io.ByteArrayOutputStream()
        System.setErr(java.io.PrintStream(captured, true, Charsets.UTF_8))
        try {
            gateway().interpret(request(query = FAKE_QUESTION))
        } finally {
            System.setErr(originalErr)
        }

        assertSingleModelRequest()
        assertThat(captured.toString(Charsets.UTF_8)).isEmpty()
    }

    /** 운영과 같은 생성 경로(OpenAiProviderConfiguration)로 만든 Gateway를 로컬 서버로 향하게 한다. */
    private fun gateway(): SpringAiModelGateway {
        val properties = OpenAiProviderProperties().apply {
            apiKey = "test-api-key"
            model = "test-model-id"
            timeout = Duration.ofSeconds(1)
        }
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val chatModel = OpenAiProviderConfiguration().createChatModel(
            properties,
            ObservationRegistry.NOOP,
            baseUrlOverride = baseUrl,
        )
        assertThat(chatModel.options.maxRetries).isZero()
        return SpringAiModelGateway(ChatClient.builder(chatModel).build(), "openai", "test-model-id", null)
    }

    private fun assertFailure(reason: OpenAiFailureReason?) {
        val failure = catchThrowable { gateway().interpret(request()) }
        assertThat(failure).isInstanceOf(OpenAiProviderFailure::class.java)
        if (reason != null) {
            assertThat((failure as OpenAiProviderFailure).reason).isEqualTo(reason)
        }
    }

    private fun assertSingleModelRequest() {
        assertThat(requestCount.get()).isEqualTo(1)
        assertThat(receivedPaths.single()).endsWith("/chat/completions")
    }

    private fun request(query: String = "review"): ModelRequest = ModelRequest(
        "execution-a",
        scope,
        query,
        ProductFact("execution-a", scope, "tool:fact", "tool:producer", "count", "3"),
        listOf(RetrievedItem("execution-a", scope, "retriever:doc", "retriever:producer", "approved guidance")),
    )

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val SLOW_RESPONSE_MILLIS = 3_000L
        const val FAKE_QUESTION = "FAKE-QUESTION-MARKER-7f3a"
        const val SUCCESS_BODY = """{"id":"chatcmpl-1","object":"chat.completion","created":1,""" +
            """"model":"test-model-id","choices":[{"index":0,"message":{"role":"assistant",""" +
            """"content":"interpreted"},"finish_reason":"stop"}],""" +
            """"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}"""
        const val ERROR_BODY = """{"error":{"message":"rejected","type":"api_error","code":null}}"""
    }
}
