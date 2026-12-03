package com.ranikunlabs.platform.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.jayway.jsonpath.JsonPath;
import com.ranikunlabs.platform.sharedai.adapters.model.OpenAiProviderConfiguration;
import com.ranikunlabs.platform.sharedai.adapters.model.OpenAiProviderProperties;
import com.ranikunlabs.platform.sharedai.adapters.model.SpringAiModelGateway;
import com.ranikunlabs.platform.sharedai.core.ExecutionContext;
import com.ranikunlabs.platform.sharedai.ports.ModelGateway;
import com.ranikunlabs.platform.sharedai.ports.ModelRequest;
import com.ranikunlabs.platform.sharedai.ports.ProductFact;
import com.ranikunlabs.platform.sharedai.ports.ProductToolPort;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.observation.ObservationRegistry;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Local synthetic composition only: its guard is a test fixture, not product authorization. */
@SpringBootTest(classes = PlatformCoreApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"server.address=127.0.0.1", "management.server.port=0", "management.server.address=127.0.0.1",
        "platform.identity.datasource.url=jdbc:postgresql://postgres:5432/platform", "platform.identity.datasource.username=identity",
        "platform.identity.datasource.password=provided-at-runtime", "platform.identity.redis-host=redis", "platform.identity.redis-port=6379",
        "platform.identity.redis-key-prefix=platform:identity:", "platform.identity.auth.enabled=false", "platform.identity.persistence.enabled=false",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
        "platform.shared-ai.foundation.enabled=true", "platform.shared-ai.spring-ai.enabled=false", "platform.shared-ai.http.local-test.enabled=true"})
@ActiveProfiles("test")
class FinanceSyntheticGatewayHttpTest {
    private static final String QUESTION = "가상의 포트폴리오를 분산할 때 무엇을 고려해야 하나요?";
    private static final String REF = "synthetic-request";
    private static final String REQUEST = """
        {"context":{"scope":{"productReference":"finance","tenantReference":"synthetic-tenant","resourceReferences":["synthetic-resource"]},"principalReference":"synthetic-principal","requestReference":"synthetic-request","correlationReference":"synthetic-correlation","authorityReference":"synthetic-authority"},"skillId":"finance.general-analysis@1","query":"가상의 포트폴리오를 분산할 때 무엇을 고려해야 하나요?"}
        """;
    @Value("${local.server.port}") private int port;
    @MockitoBean private ProductToolPort productTool;
    @MockitoBean private ModelGateway gateway;

    @Test void localFinanceShapedRequestUsesGatewayAndCorrelatedEvidence() throws Exception {
        var arrivals = new AtomicInteger();
        var wire = new AtomicReference<String>();
        var contextSeen = new AtomicReference<ExecutionContext>();
        var state = new AtomicInteger(0); // 0 closed, 1 armed, 2 spent
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            arrivals.incrementAndGet();
            wire.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"id\":\"synthetic\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-5.4-mini\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"synthetic interpretation\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var stream = exchange.getResponseBody()) { stream.write(response); }
        });
        server.start();
        try {
            var props = new OpenAiProviderProperties();
            props.setApiKey("synthetic-only"); props.setModel("gpt-5.4-mini"); props.setMaxOutputTokens(1024); props.setTimeout(Duration.ofSeconds(5));
            var factory = new StaticListableBeanFactory(); factory.addBean("observations", ObservationRegistry.NOOP);
            var configured = new OpenAiProviderConfiguration().openAiChatModel(props, factory.getBeanProvider(ObservationRegistry.class));
            assertThat(configured.getOptions().getStore()).isFalse();
            assertThat(configured.getOptions().getMaxRetries()).isZero();
            assertThat(configured.getOptions().getMaxCompletionTokens()).isEqualTo(1024);
            var opts = configured.getOptions().mutate().baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").build();
            var real = new SpringAiModelGateway(ChatClient.builder(OpenAiChatModel.builder().options(opts).build()).build(), "synthetic", "gpt-5.4-mini", null);
            doAnswer(i -> { ExecutionContext c = i.getArgument(0); contextSeen.set(c); return new ProductFact(c.getExecutionReference(), c.getScope(), "synthetic-fact", "synthetic", "fixture", "synthetic"); }).when(productTool).readFact(any(ExecutionContext.class));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            doAnswer(i -> {
                ModelRequest r = i.getArgument(0);
                ExecutionContext c = contextSeen.get();
                if (System.nanoTime() >= deadline || c == null || !REF.equals(c.getRequestReference()) || !QUESTION.equals(r.getQuery()) || !"finance".equals(c.getScope().getProductReference()) || !"synthetic-tenant".equals(c.getScope().getTenantReference()) || !state.compareAndSet(1, 2)) throw new IllegalStateException("synthetic gate denied");
                return real.interpret(r);
            }).when(gateway).interpret(any(ModelRequest.class));
            var client = HttpClient.newHttpClient();
            var endpoint = URI.create("http://127.0.0.1:" + port + "/internal/shared-ai/v1/executions");
            state.set(1); // fixture-only arming, after setup
            var foreign = submit(client, endpoint, REQUEST.replace(REF, "foreign-request"));
            assertTechnicalFailureWithoutResult(foreign);
            assertThat(arrivals.get()).isZero();
            var response = submit(client, endpoint, REQUEST);
            assertThat(response.statusCode()).isEqualTo(200);
            String output = response.body();
            assertThat(JsonPath.<String>read(output, "$.outcome")).isEqualTo("success");
            String execution = JsonPath.read(output, "$.executionReference");
            assertThat(execution).isNotBlank().isEqualTo(contextSeen.get().getExecutionReference());
            assertThat(contextSeen.get().getRequestReference()).isEqualTo(REF);
            assertThat(JsonPath.<String>read(output, "$.evidence.context.executionReference")).isEqualTo(execution);
            assertThat(JsonPath.<String>read(output, "$.evidence.items[0].executionReference")).isEqualTo(execution);
            assertThat(JsonPath.<String>read(output, "$.evidence.items[1].executionReference")).isEqualTo(execution);
            assertThat(JsonPath.<String>read(output, "$.evidence.items[1].sourceReferences[0]")).isEqualTo(JsonPath.<String>read(output, "$.evidence.items[0].evidenceId"));
            var duplicate = submit(client, endpoint, REQUEST);
            assertTechnicalFailureWithoutResult(duplicate);
            assertThat(arrivals.get()).isEqualTo(1);
            assertThat(wire.get()).containsPattern("\\\"store\\\"\\s*:\\s*false").containsPattern("\\\"max_completion_tokens\\\"\\s*:\\s*1024");
        } finally { state.set(0); server.stop(0); }
    }
    private static void assertTechnicalFailureWithoutResult(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        java.util.Map<String, Object> result = JsonPath.read(response.body(), "$");
        assertThat(result).containsEntry("outcome", "technicalFailure").containsEntry("category", "MODEL_FAILURE");
        assertThat(result).doesNotContainKeys("interpretation", "evidence");
    }
    private static HttpResponse<String> submit(HttpClient client, URI endpoint, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
