package com.ranikunlabs.platform.sharedai.adapters.model

import com.ranikunlabs.platform.sharedai.core.ExecutionScope
import com.ranikunlabs.platform.sharedai.ports.ModelRequest
import com.ranikunlabs.platform.sharedai.ports.ProductFact
import com.sun.net.httpserver.HttpServer
import io.micrometer.observation.ObservationRegistry
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.beans.factory.support.StaticListableBeanFactory

/** Transport-only synthetic proof; not a Finance HTTP admission or live authorization test. */
class FinanceOneShotWireSyntheticTest {
    @Test
    fun `real gateway sends fixed options to loopback and does not retry fake failure`() {
        val arrivals = AtomicInteger()
        val body = AtomicReference<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            arrivals.incrementAndGet()
            body.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val response = "{}".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(503, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val properties = OpenAiProviderProperties().apply {
                apiKey = "synthetic-only"
                model = "gpt-5.4-mini"
                maxOutputTokens = 1024
                timeout = Duration.ofSeconds(5)
            }
            val factory = StaticListableBeanFactory().apply { addBean("observations", ObservationRegistry.NOOP) }
            val configured = OpenAiProviderConfiguration().openAiChatModel(properties, factory.getBeanProvider(ObservationRegistry::class.java))
            assertThat(configured.options.store).isFalse()
            assertThat(configured.options.maxRetries).isZero()
            assertThat(configured.options.maxCompletionTokens).isEqualTo(1024)
            val options = configured.options.mutate().baseUrl("http://127.0.0.1:${server.address.port}/v1").build()
            val gateway = SpringAiModelGateway(ChatClient.builder(OpenAiChatModel.builder().options(options).build()).build(), "synthetic", "gpt-5.4-mini", null)
            val scope = ExecutionScope("finance", "synthetic", setOf("synthetic-resource"))
            val request = ModelRequest("synthetic-execution", scope, "synthetic-question", ProductFact("synthetic-execution", scope, "synthetic-fact", "synthetic", "fixture", "synthetic"), emptyList())
            val failure = runCatching { gateway.interpret(request) }.exceptionOrNull()
            assertThat(failure).isInstanceOf(OpenAiProviderFailure::class.java)
            assertThat(arrivals.get()).isEqualTo(1)
            val json = requireNotNull(body.get())
            assertThat(json.contains(Regex("\\\"store\\\"\\s*:\\s*false"))).isTrue()
            assertThat(json.contains(Regex("\\\"model\\\"\\s*:\\s*\\\"gpt-5\\.4-mini\\\""))).isTrue()
            assertThat(json.contains(Regex("\\\"max_completion_tokens\\\"\\s*:\\s*1024"))).isTrue()
        } finally { server.stop(0) }
    }
}
