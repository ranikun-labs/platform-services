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
import org.springframework.ai.chat.prompt.Prompt
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 한 프로세스 안에서 Shared AI 호출 한 번이 SDK 계층과 HTTP 계층(OkHttp 연결 재시도 포함)을 거쳐
 * 모델 요청을 한 번만 보내는지 고정한다.
 *
 * 실제 OpenAiProviderConfiguration이 만든 OpenAiChatModel을 로컬 HTTP 서버로 향하게 한다.
 * 외부 Provider나 유료 호출은 하지 않는다. 네트워크 중간 장비나 Provider 쪽 재전송은 이 시험 범위 밖이다.
 */
class OpenAiSingleAttemptContractTest {
    private val scope = ExecutionScope("product-a", "tenant-a", setOf("resource-a"))
    private val requestCount = AtomicInteger()
    private val receivedPaths = ConcurrentLinkedQueue<String>()
    private val remotePorts = ConcurrentLinkedQueue<Int>()

    /** 요청 순번(1부터)과 응답 동작. 기본 동작은 모든 요청에 200을 준다. */
    @Volatile
    private var behavior: (HttpExchange, Int) -> Unit = always { respond(it, 200, SUCCESS_BODY) }
    private lateinit var server: HttpServer

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            val index = requestCount.incrementAndGet()
            receivedPaths.add(exchange.requestURI.path)
            remotePorts.add(exchange.remoteAddress.port)
            exchange.requestBody.readAllBytes()
            behavior(exchange, index)
        }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    @Test
    fun `successful provider response is one model request`() {
        behavior = always { respond(it, 200, SUCCESS_BODY) }

        val result = gateway().interpret(request())

        assertThat(result.interpretation).isEqualTo("interpreted")
        assertSingleModelRequest()
    }

    @Test
    fun `authentication rejection is one model request without retry`() {
        behavior = always { respond(it, 401, ERROR_BODY) }

        assertFailure(OpenAiFailureReason.AUTHENTICATION)
        assertSingleModelRequest()
    }

    @Test
    fun `rate limit rejection is one model request without retry`() {
        behavior = always { respond(it, 429, ERROR_BODY) }

        assertFailure(OpenAiFailureReason.RATE_LIMITED)
        assertSingleModelRequest()
    }

    @Test
    fun `provider server error is one model request without retry`() {
        behavior = always { respond(it, 500, ERROR_BODY) }

        assertFailure(OpenAiFailureReason.PROVIDER_UNAVAILABLE)
        assertSingleModelRequest()
    }

    @Test
    fun `provider response slower than the timeout is one model request without retry`() {
        behavior = always { exchange ->
            Thread.sleep(SLOW_RESPONSE_MILLIS)
            runCatching { respond(exchange, 200, SUCCESS_BODY) }
        }

        // 알려진 분류 한계: SDK 응답 대기 시간 초과는 OkHttp의 InterruptedIOException("timeout")으로 올라와
        // OpenAiProviderFailureMapper가 TIMEOUT이 아니라 PROVIDER_UNAVAILABLE로 분류한다(후속 수정 대상).
        // 이 시험은 분류가 아니라 "실패 + 모델 요청 1회"만 고정한다.
        assertFailure(null, timeout = Duration.ofSeconds(1))
        assertSingleModelRequest()
    }

    @Test
    fun `dropped provider connection is one model request without retry`() {
        behavior = always { exchange -> exchange.close() }

        assertFailure(null)
        assertSingleModelRequest()
    }

    @Test
    fun `reused connection that drops after full request sends one model request per call`() {
        // 1번째 요청 성공, 2번째는 서버가 요청 본문을 전부 받은 뒤 응답 없이 끊는다.
        // 3번째(재전송이 일어났다면)는 성공을 돌려준다. 재전송이 없다면 3번째는 오지 않는다.
        behavior = { exchange, index ->
            when (index) {
                2 -> exchange.close()
                else -> respond(exchange, 200, SUCCESS_BODY)
            }
        }
        val model = chatModel(Duration.ofSeconds(10))
        val gateway = SpringAiModelGateway(ChatClient.builder(model).build(), "openai", "test-model-id", null)

        val first = catchThrowable { gateway.interpret(request()) }
        val second = catchThrowable { gateway.interpret(request()) }

        assertThat(first).isNull()
        // 연결 재사용 전제: 같은 TCP 연결(같은 원격 포트)에서 두 요청이 나갔어야 한다.
        assertThat(remotePorts.toList()).hasSize(2)
        assertThat(remotePorts.toList()[1]).isEqualTo(remotePorts.toList()[0])
        // 이 시험의 핵심: 두 번째 호출은 실패해야 하고, 서버가 받은 모델 요청은 총 2회여야 한다.
        assertThat(second).isInstanceOf(OpenAiProviderFailure::class.java)
        assertThat(requestCount.get()).isEqualTo(2)
    }

    @Test
    fun `reused connection that drops during streaming sends one model request per call`() {
        behavior = { exchange, index ->
            when (index) {
                2 -> exchange.close()
                else -> respondSse(exchange, STREAM_CHUNKS)
            }
        }
        val model = chatModel(Duration.ofSeconds(10))

        val first = catchThrowable { model.stream(Prompt("question")).collectList().block(Duration.ofSeconds(10)) }
        val second = catchThrowable { model.stream(Prompt("question")).collectList().block(Duration.ofSeconds(10)) }

        assertThat(first).isNull()
        assertThat(remotePorts.toList()).hasSize(2)
        assertThat(remotePorts.toList()[1]).isEqualTo(remotePorts.toList()[0])
        assertThat(second).isNotNull
        assertThat(requestCount.get()).isEqualTo(2)
    }

    @Test
    fun `SDK diagnostic output stays empty for a fake question`() {
        behavior = always { respond(it, 200, SUCCESS_BODY) }
        val originalErr = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured, true, Charsets.UTF_8))
        try {
            gateway().interpret(request(query = FAKE_QUESTION))
        } finally {
            System.setErr(originalErr)
        }

        assertSingleModelRequest()
        assertThat(captured.toString(Charsets.UTF_8)).isEmpty()
    }

    /** 운영과 같은 생성 경로(OpenAiProviderConfiguration)로 만든 Gateway를 로컬 서버로 향하게 한다. */
    private fun gateway(timeout: Duration = Duration.ofSeconds(10)): SpringAiModelGateway =
        SpringAiModelGateway(ChatClient.builder(chatModel(timeout)).build(), "openai", "test-model-id", null)

    private fun chatModel(timeout: Duration) = OpenAiProviderConfiguration().createChatModel(
        OpenAiProviderProperties().apply {
            apiKey = "test-api-key"
            model = "test-model-id"
            this.timeout = timeout
        },
        ObservationRegistry.NOOP,
        baseUrlOverride = "http://127.0.0.1:${server.address.port}",
    ).also { assertThat(it.options.maxRetries).isZero() }

    private fun assertFailure(reason: OpenAiFailureReason?, timeout: Duration = Duration.ofSeconds(10)) {
        val failure = catchThrowable { gateway(timeout).interpret(request()) }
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

    private fun always(action: (HttpExchange) -> Unit): (HttpExchange, Int) -> Unit = { exchange, _ -> action(exchange) }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun respondSse(exchange: HttpExchange, chunks: List<String>) {
        val bytes = chunks.joinToString("") { "data: $it\n\n" }.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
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
        val STREAM_CHUNKS = listOf(
            """{"id":"c1","object":"chat.completion.chunk","created":1,"model":"test-model-id","choices":[{"index":0,"delta":{"role":"assistant","content":"interpreted"},"finish_reason":null}]}""",
            """{"id":"c1","object":"chat.completion.chunk","created":1,"model":"test-model-id","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
            "[DONE]",
        )
    }
}
