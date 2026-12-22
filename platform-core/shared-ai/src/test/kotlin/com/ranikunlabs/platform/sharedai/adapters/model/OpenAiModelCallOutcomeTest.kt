package com.ranikunlabs.platform.sharedai.adapters.model

import com.openai.errors.SubjectTokenProviderException
import com.openai.errors.UnauthorizedException
import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import com.ranikunlabs.platform.sharedai.ports.ModelCallDisposition
import com.ranikunlabs.platform.sharedai.ports.ModelRequest
import com.ranikunlabs.platform.sharedai.ports.NormalizedUsage
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.ranikunlabs.platform.sharedai.ports.UsageMeasurementStatus
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micrometer.observation.ObservationRegistry
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** 운영과 같은 생성 경로로 만든 모델을 로컬 가짜 서버로 향하게 해, 실패별 호출 결과와 사용량 보존을 고정한다. */
class OpenAiModelCallOutcomeTest {
    private val requestCount = AtomicInteger()

    @Volatile
    private var behavior: (HttpExchange) -> Unit = {}
    private lateinit var server: HttpServer
    private val executor = Executors.newCachedThreadPool()

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = executor
        server.createContext("/") { exchange ->
            requestCount.incrementAndGet()
            exchange.requestBody.readAllBytes()
            behavior(exchange)
        }
        server.start()
    }

    @AfterEach
    fun stopServer() {
        server.stop(0)
        executor.shutdownNow()
    }

    @Test
    fun `success carries both the existing totals and the normalized call`() {
        behavior = { respond(it, 200, completion("interpreted", USAGE)) }

        val result = gateway().interpret(request())

        assertThat(result.usage!!.inputTokens).isEqualTo(100)
        assertThat(result.modelCalls).containsExactly(MEASURED)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @ParameterizedTest
    @CsvSource(
        "401, AUTHENTICATION",
        "403, AUTHENTICATION",
        "429, RATE_LIMITED",
        "400, INVALID_REQUEST",
        "500, PROVIDER_UNAVAILABLE",
    )
    fun `an error response is an answered call with unknown tokens and no retry`(status: Int, reason: String) {
        behavior = { respond(it, status, ERROR_BODY) }

        val failure = failure()

        assertThat(failure.reason.name).isEqualTo(reason)
        assertCall(failure, ModelCallDisposition.RESPONDED)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @Test
    fun `an empty answer keeps the reported usage`() {
        behavior = { respond(it, 200, completion("", USAGE)) }

        val failure = failure()

        assertThat(failure.reason).isEqualTo(OpenAiFailureReason.EMPTY_TEXT)
        assertThat(failure.modelCalls).containsExactly(MEASURED)
    }

    @Test
    fun `usage survives when the answer has no choices`() {
        val body = """{"id":"c","object":"chat.completion","created":1,"model":"m","choices":[],"usage":$USAGE}"""
        behavior = { respond(it, 200, body) }

        val failure = failure()

        assertThat(failure.reason).isEqualTo(OpenAiFailureReason.EMPTY_TEXT)
        assertThat(failure.modelCalls).containsExactly(MEASURED)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @Test
    fun `partial usage that breaks SDK conversion keeps the reported buckets`() {
        behavior = { respond(it, 200, completion("interpreted", """{"completion_tokens":30}""")) }

        val call = failure().modelCalls.single()

        assertThat(call.disposition).isEqualTo(ModelCallDisposition.RESPONDED)
        assertThat(call.measurementStatus).isEqualTo(UsageMeasurementStatus.UNCONFIRMED)
        assertThat(call.output).isEqualTo(30)
        assertThat(listOf<Long?>(call.inputUncached, call.inputCacheRead, call.inputCacheWrite, call.referenceTotal))
            .containsOnlyNulls()
    }

    @Test
    fun `an unreadable answer is an answered call with unknown tokens`() {
        behavior = { respond(it, 200, "not json") }

        assertCall(failure(), ModelCallDisposition.RESPONDED)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @Test
    fun `a response timeout is a timeout with an unknown outcome`() {
        behavior = { exchange ->
            runCatching {
                Thread.sleep(3_000)
                respond(exchange, 200, completion("late", USAGE))
            }
        }

        val failure = failure(gateway(timeout = Duration.ofSeconds(1)))

        assertThat(failure.reason).isEqualTo(OpenAiFailureReason.TIMEOUT)
        assertCall(failure, ModelCallDisposition.UNKNOWN)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @Test
    fun `a dropped connection has an unknown outcome`() {
        behavior = { it.close() }

        assertCall(failure(), ModelCallDisposition.UNKNOWN)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @Test
    fun `an answer cut off midway has an unknown outcome`() {
        behavior = { exchange ->
            exchange.sendResponseHeaders(200, 1_000)
            exchange.responseBody.write("{".toByteArray())
            exchange.responseBody.flush()
            exchange.close()
        }

        assertCall(failure(), ModelCallDisposition.UNKNOWN)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @Test
    fun `a refused connection is a call that was not sent`() {
        val gateway = gateway()
        server.stop(0)

        val failure = failure(gateway)

        assertThat(failure.reason).isEqualTo(OpenAiFailureReason.PROVIDER_UNAVAILABLE)
        assertThat(failure.modelCalls).containsExactly(NormalizedUsage.notSent(1, "test-model-id", "openai"))
        assertThat(requestCount.get()).isZero()
    }

    @Test
    fun `a rejected token exchange is not a model response`() {
        behavior = { respond(it, 401, "{}") }
        // SDK는 교환 거부를 모델 응답 거부와 같은 예외로 올린다. 교환 요청만 실제 HTTP 계층을 지나게 해 재현한다.
        val http = OkHttpClient.Builder().addInterceptor(OneShotRequestBodyInterceptor()).build()
        val rejection = mock(UnauthorizedException::class.java)
        `when`(rejection.statusCode()).thenReturn(401)
        val chatModel = failingModel {
            val exchange = Request.Builder().url("${baseUrl()}/oauth/token").post("{}".toRequestBody()).build()
            http.newCall(exchange).execute().close()
            rejection
        }

        val failure = failure(gatewayOf(chatModel))

        assertThat(failure.reason).isEqualTo(OpenAiFailureReason.CREDENTIAL_EXCHANGE)
        assertThat(failure.modelCalls.single().disposition).isEqualTo(ModelCallDisposition.NOT_SENT)
        assertThat(requestCount.get()).isEqualTo(1)
    }

    @Test
    fun `a missing identity token is a call that was not sent`() {
        val failure = failure(gatewayOf(failingModel { SubjectTokenProviderException("test", "no token", null) }))

        assertThat(failure.reason).isEqualTo(OpenAiFailureReason.CREDENTIAL_EXCHANGE)
        assertThat(failure.modelCalls).containsExactly(NormalizedUsage.notSent(1, "test-model-id", "openai"))
    }

    @Test
    fun `an exception without transport evidence has an unknown outcome`() {
        assertCall(failure(gatewayOf(failingModel { IllegalStateException("x") })), ModelCallDisposition.UNKNOWN)
    }

    @Test
    fun `one call does not inherit evidence from the previous call`() {
        val gateway = gateway()
        behavior = { respond(it, 200, completion("", USAGE)) }
        assertThat(failure(gateway).modelCalls).containsExactly(MEASURED)

        behavior = { it.close() }
        assertCall(failure(gateway), ModelCallDisposition.UNKNOWN)
        assertThat(OpenAiCallTrace.current()).isNull()
    }

    @Test
    fun `failure text exposes neither credential nor question nor provider detail`() {
        behavior = { respond(it, 401, ERROR_BODY) }

        val failure = failure()

        assertThat(failure.toString() + failure.modelCalls).doesNotContain(API_KEY, QUESTION, SERVER_DETAIL)
    }

    private fun assertCall(failure: OpenAiProviderFailure, disposition: ModelCallDisposition) {
        assertThat(failure.modelCalls).containsExactly(
            NormalizedUsage(
                1, "test-model-id", "openai", null,
                disposition, UsageMeasurementStatus.UNCONFIRMED, null, null, null, null, null,
            ),
        )
    }

    private fun failure(gateway: SpringAiModelGateway = gateway()): OpenAiProviderFailure =
        catchThrowable { gateway.interpret(request()) } as OpenAiProviderFailure

    private fun gateway(timeout: Duration = Duration.ofSeconds(10)) = gatewayOf(
        OpenAiProviderConfiguration().createChatModel(
            OpenAiProviderProperties().apply {
                apiKey = API_KEY
                model = "test-model-id"
                this.timeout = timeout
            },
            ObservationRegistry.NOOP,
            baseUrlOverride = baseUrl(),
        ),
    )

    private fun gatewayOf(model: ChatModel) =
        SpringAiModelGateway(ChatClient.builder(model).build(), "openai", "test-model-id", null)

    private fun failingModel(failure: () -> Throwable): ChatModel = mock(ChatModel::class.java).also {
        `when`(it.options).thenReturn(ChatOptions.builder().build())
        `when`(it.call(any(Prompt::class.java))).thenAnswer { throw failure() }
    }

    private fun baseUrl() = "http://127.0.0.1:${server.address.port}"

    private fun request(): ModelRequest {
        val scope = ExecutionScope("product-a", "tenant-a", setOf("resource-a"))
        return ModelRequest(
            "execution-a",
            scope,
            QUESTION,
            ProductFact("execution-a", scope, "tool:fact", "tool:producer", "count", "3"),
            emptyList(),
        )
    }

    private fun respond(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun completion(content: String, usage: String) =
        """{"id":"c","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,"message":""" +
            """{"role":"assistant","content":"$content"},"finish_reason":"stop"}],"usage":$usage}"""

    private companion object {
        const val API_KEY = "FAKE-KEY-MARKER"
        const val QUESTION = "FAKE-QUESTION-MARKER"
        const val SERVER_DETAIL = "FAKE-PROVIDER-DETAIL"
        const val ERROR_BODY = """{"error":{"message":"$SERVER_DETAIL","type":"api_error","code":null}}"""
        const val USAGE = """{"prompt_tokens":100,"completion_tokens":30,"total_tokens":130,""" +
            """"prompt_tokens_details":{"cached_tokens":40,"cache_write_tokens":0}}"""
        val MEASURED = NormalizedUsage(
            1, "test-model-id", "openai", null,
            ModelCallDisposition.RESPONDED, UsageMeasurementStatus.CONFIRMED, 60, 40, 0, 30, 130,
        )
    }
}
