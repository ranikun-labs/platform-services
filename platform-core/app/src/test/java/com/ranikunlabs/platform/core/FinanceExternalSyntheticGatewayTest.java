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
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "FINANCE_SYNTHETIC_EXTERNAL", matches = "true")
@ActiveProfiles("test")
class FinanceExternalSyntheticGatewayTest {
    private static final String QUERY = "Finance General Analysis\nLens: general-analysis\nQuestion:\n금리와 채권 가격의 관계를 설명해 주세요.\nChecked checklist item IDs:\nOutput format:\nReturn exactly one JSON object with these fields:\nsummary: string\nobservations: non-empty array of strings\nassumptions: non-empty array of strings\nnextChecks: non-empty array of strings\nevidenceNote: string\nDo not include markdown, trade advice, targets, forecasts, or unsupported facts.\n";
    @Value("${local.server.port}") private int port;
    @MockitoBean private ProductToolPort productTool;
    @MockitoBean private ModelGateway gateway;

    @Test void servesOneExternalFinanceSyntheticRequest() throws Exception {
        var arrivals = new AtomicInteger();
        var wire = new AtomicReference<String>();
        var contexts = new java.util.concurrent.ConcurrentHashMap<String, ExecutionContext>();
        var admitted = new AtomicReference<ExecutionContext>();
        var state = new AtomicInteger(0); // 0 closed, 1 armed, 2 spent
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            arrivals.incrementAndGet();
            wire.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = "{\"id\":\"synthetic\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"gpt-5.4-mini\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"summary\\\":\\\"금리가 오르면 채권 가격이 하락할 수 있습니다.\\\",\\\"observations\\\":[\\\"채권 가격의 변동 가능성을 살펴볼 수 있습니다.\\\"],\\\"assumptions\\\":[\\\"조건은 달라질 수 있습니다.\\\"],\\\"nextChecks\\\":[\\\"채권의 만기와 위험을 확인하세요.\\\"],\\\"evidenceNote\\\":\\\"합성 교육 자료\\\"}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}".getBytes(StandardCharsets.UTF_8);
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
            doAnswer(i -> { ExecutionContext c = i.getArgument(0); contexts.put(c.getExecutionReference(), c); return new ProductFact(c.getExecutionReference(), c.getScope(), "synthetic-fact", "synthetic", "fixture", "synthetic"); }).when(productTool).readFact(any(ExecutionContext.class));
            var directory = java.nio.file.Path.of(System.getenv("FINANCE_SYNTHETIC_MARKER_DIR")).toRealPath();
            assertThat(java.nio.file.Files.getPosixFilePermissions(directory)).containsExactlyInAnyOrder(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE);
            var ready = directory.resolve("ready"); var done = directory.resolve("done"); var metadata = directory.resolve("metadata");
            assertThat(java.nio.file.Files.exists(ready) || java.nio.file.Files.exists(done) || java.nio.file.Files.exists(metadata)).isFalse();
            long deadline = System.nanoTime() + Duration.ofMinutes(4).toNanos();
            doAnswer(i -> {
                ModelRequest r = i.getArgument(0); ExecutionContext c = contexts.remove(r.getExecutionReference());
                if (System.nanoTime() >= deadline || c == null || !QUERY.equals(r.getQuery()) ||
                    !"finance".equals(c.getScope().getProductReference()) || !"tenant:browser-test".equals(c.getScope().getTenantReference()) ||
                    !"test-user-rpl-50".equals(c.getPrincipalReference()) || !validReferences(c) || !state.compareAndSet(1, 2))
                    throw new IllegalStateException("synthetic gate denied");
                admitted.set(c);
                return real.interpret(r);
            }).when(gateway).interpret(any(ModelRequest.class));
            try {
                state.set(1);
                java.nio.file.Files.writeString(ready, "http://127.0.0.1:" + port, java.nio.file.StandardOpenOption.CREATE_NEW);
                while (!java.nio.file.Files.exists(done) && System.nanoTime() < deadline) Thread.sleep(100);
                state.set(0);
                assertThat(java.nio.file.Files.exists(done)).isTrue();
                assertThat(arrivals.get()).isEqualTo(1);
                ExecutionContext captured = admitted.get();
                assertThat(captured).isNotNull();
                assertThat(wire.get()).containsPattern("\\\"store\\\"\\s*:\\s*false").containsPattern("\\\"max_completion_tokens\\\"\\s*:\\s*1024");
                String executionReference = captured.getExecutionReference();
                assertThat(executionReference).matches("[A-Za-z0-9:_-]{1,128}");
                var temporary = directory.resolve("metadata.tmp");
                java.nio.file.Files.writeString(temporary, "{\"requestReference\":\"" + captured.getRequestReference() + "\",\"executionReference\":\"" + executionReference + "\",\"providerArrivals\":" + arrivals.get() + "}", java.nio.file.StandardOpenOption.CREATE_NEW);
                java.nio.file.Files.move(temporary, metadata, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally { state.set(0); java.nio.file.Files.deleteIfExists(ready); }
        } finally { state.set(0); server.stop(0); }
    }
    private static boolean validReferences(ExecutionContext c) {
        try {
            java.util.UUID.fromString(c.getRequestReference());
            var refs = c.getScope().getResourceReferences();
            if (refs.size() != 2) return false;
            String question = refs.stream().filter(x -> x.startsWith("question:")).findFirst().orElseThrow();
            String checklist = refs.stream().filter(x -> x.startsWith("checklist:")).findFirst().orElseThrow();
            java.util.UUID.fromString(question.substring("question:".length()));
            java.util.UUID.fromString(checklist.substring("checklist:".length()));
            return c.getCorrelationReference() == null && c.getAuthorityReference() == null;
        } catch (RuntimeException e) { return false; }
    }
}
