package com.ranikunlabs.platform.sharedai.adapters.model

import io.micrometer.observation.ObservationRegistry
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration

@ConfigurationProperties("platform.shared-ai.openai")
class OpenAiProviderProperties {
    var apiKey: String = ""
    var model: String = ""
    var maxOutputTokens: Int = 128
    // 측정 전 제안값(18s). 실행 전체 제한 시간(total-timeout)보다 짧아야 기동된다.
    var timeout: Duration = Duration.ofSeconds(18)

    fun validateForProviderMode() {
        require(apiKey.isNotBlank()) { "OpenAI mode requires platform.shared-ai.openai.api-key" }
        require(model.isNotBlank()) { "OpenAI mode requires platform.shared-ai.openai.model" }
        require(maxOutputTokens > 0) { "OpenAI mode requires a positive max-output-tokens value" }
        require(!timeout.isZero && !timeout.isNegative) { "OpenAI timeout must be positive" }
    }

    override fun toString(): String =
        "OpenAiProviderProperties{" +
            "apiKeyConfigured=${apiKey.isNotBlank()}, " +
            "model='$model', " +
            "maxOutputTokens=$maxOutputTokens, " +
            "timeout=$timeout" +
            "}"
}

/**
 * Shared AI 실행 한 건의 전체 제한 시간 설정(total-timeout)이다.
 *
 * 현재 동작: Provider 모드가 켜졌을 때 Provider 제한 시간(`platform.shared-ai.openai.timeout`)이
 * 이 값보다 짧은지만 기동 시점에 검증한다. 순서가 뒤집히면 Provider 호출 결과를 기다리는 동안
 * 실행 전체 예산이 먼저 끝나 "결과를 모르는 실행"이 생기므로, 그런 구성을 시작하지 않는다.
 *
 * 아직 강제하지 않음: 이 값으로 실행을 스스로 중단하는 동작은 없다. 강제는 후속 작업이다.
 * 기본값 21s는 측정 전 제안값이다.
 */
@ConfigurationProperties("platform.shared-ai.execution")
class SharedAiExecutionProperties {
    var totalTimeout: Duration = Duration.ofSeconds(21)

    fun validateOrderAgainst(providerTimeout: Duration) {
        require(!totalTimeout.isZero && !totalTimeout.isNegative) {
            "platform.shared-ai.execution.total-timeout must be positive, found $totalTimeout"
        }
        require(providerTimeout < totalTimeout) {
            "platform.shared-ai.openai.timeout ($providerTimeout) must be shorter than " +
                "platform.shared-ai.execution.total-timeout ($totalTimeout)"
        }
    }
}

/**
 * OpenAI SDK 진단 로그는 끈 상태로 고정한다.
 * Spring AI가 SDK의 환경 변수 기본값을 그대로 쓰므로, 이 변수가 비어 있지 않고 off가 아니면 기동을 실패시킨다.
 */
internal const val SDK_LOG_ENV = "OPENAI_LOG"

internal fun requireSdkDiagnosticsOff(getenv: (String) -> String?) {
    val value = getenv(SDK_LOG_ENV)?.trim()
    require(value.isNullOrEmpty() || value.equals("off", ignoreCase = true)) {
        "$SDK_LOG_ENV must be unset or off in Shared AI Spring AI mode"
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OpenAiProviderProperties::class, SharedAiExecutionProperties::class)
@ConditionalOnExpression(
    "\${platform.shared-ai.spring-ai.enabled:false} && !\${platform.shared-ai.foundation.enabled:false}",
)
class OpenAiProviderConfiguration {
    @Bean
    fun openAiChatModel(
        properties: OpenAiProviderProperties,
        executionProperties: SharedAiExecutionProperties,
        observationRegistryProvider: ObjectProvider<ObservationRegistry>,
    ): OpenAiChatModel {
        properties.validateForProviderMode()
        executionProperties.validateOrderAgainst(properties.timeout)
        return createChatModel(
            properties,
            observationRegistryProvider.getIfUnique { ObservationRegistry.NOOP },
            baseUrlOverride = null,
        )
    }

    @Bean
    fun openAiChatClient(chatModel: OpenAiChatModel): ChatClient = ChatClient.builder(chatModel).build()

    /**
     * 운영 Bean과 시험이 같은 생성 경로를 쓰도록 분리한 내부 함수다.
     * [baseUrlOverride]는 모듈 내부 시험에서만 로컬 서버를 향하게 하며, 설정 키로 노출하지 않는다.
     * 운영 Bean은 항상 null을 넘기므로 SDK 기본 주소를 쓴다.
     * 진단 로그는 끈 상태로 고정한다. 환경 변수 값 판정은 [getenv]로 주입해 시험한다.
     */
    internal fun createChatModel(
        properties: OpenAiProviderProperties,
        observationRegistry: ObservationRegistry,
        baseUrlOverride: String?,
        getenv: (String) -> String? = System::getenv,
    ): OpenAiChatModel {
        requireSdkDiagnosticsOff(getenv)
        val optionsBuilder = OpenAiChatOptions.builder()
            .apiKey(properties.apiKey)
            .model(properties.model)
            .maxCompletionTokens(properties.maxOutputTokens)
            .timeout(properties.timeout)
            .maxRetries(0)
        if (baseUrlOverride != null) {
            optionsBuilder.baseUrl(baseUrlOverride)
        }
        return OpenAiChatModel.builder()
            .options(optionsBuilder.build())
            .observationRegistry(observationRegistry)
            .httpClientBuilderCustomizer(OpenAiHttpClientBuilderCustomizer { it.interceptor(OneShotRequestBodyInterceptor()) })
            .build()
    }
}

/**
 * 요청 본문을 한 번만 보낼 수 있다고 표시해, OkHttp가 재사용 연결 실패 후 같은 요청을 다시 보내지 않게 한다.
 * 연결 풀 설정은 바꾸지 않는다. 적용 대상은 동기·비동기 호출이 공유하는 같은 OkHttp 클라이언트다.
 * 이 인터셉터는 애플리케이션 인터셉터로 등록되어, 재시도 계층이 보는 요청 본문에 표시가 남는다.
 * 호출 기록([OpenAiCallTrace])이 열려 있으면 전송과 응답 여부도 여기서 적는다.
 */
internal class OneShotRequestBodyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val trace = OpenAiCallTrace.current()
        trace?.onRequest(request)
        val oneShot = request.body?.let { body ->
            request.newBuilder()
                .method(request.method, OneShotRequestBody(body) { trace?.onBodyWrite(request) })
                .build()
        } ?: request
        val response = chain.proceed(oneShot)
        return trace?.onResponse(request, response) ?: response
    }
}

private class OneShotRequestBody(
    private val delegate: RequestBody,
    private val onWrite: () -> Unit,
) : RequestBody() {
    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun writeTo(sink: BufferedSink) {
        onWrite()
        delegate.writeTo(sink)
    }

    override fun isOneShot(): Boolean = true
}
