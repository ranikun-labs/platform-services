package com.ranikunlabs.platform.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.documenthub.adapter.http.DocumentHubController;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 문서 허브 웹 진입은 모듈에만 있고 아직 연결하지 않았다. 실제 앱을 띄워 경로가 열리지 않는 것을 확인한다.
 * 연결하는 작업에서 이 시험을 새 조건에 맞게 바꾼다.
 */
@SpringBootTest(
        classes = PlatformCoreApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "platform.identity.account-status.region=ap-northeast-2",
                "platform.identity.account-status.account-status-table=test-account-status",
                "platform.identity.account-status.handoff-table=test-handoff",
                "platform.identity.account-status.clock-skew-seconds=30",
                "platform.identity.account-status.endpoint-override=http://127.0.0.1:9"
        })
@ActiveProfiles("lambda")
class DocumentHubNotExposedTest {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Environment environment;

    @Test
    void theApplicationHasNoDocumentHubBeanOrRoute() {
        assertThat(Arrays.stream(context.getBeanDefinitionNames()).map(context::getType))
                .noneMatch(type -> type != null && type.getName().contains(".documenthub."));
        var mappings = context.getBeansOfType(RequestMappingHandlerMapping.class).values();
        assertThat(mappings).isNotEmpty().allSatisfy(mapping ->
                assertThat(mapping.getHandlerMethods().keySet().toString()).doesNotContain("document-hub"));
    }

    @Test
    void documentHubPathsAnswerLikeAnyUnknownPath() throws Exception {
        String id = "/00000000-0000-4000-8000-000000000000";
        Map<String, List<String>> routes = Map.of(
                "GET", List.of("/categories", "/documents", "/documents" + id, "/documents" + id + "/download",
                        "/usage"),
                "POST", List.of("/categories", "/documents"),
                "PATCH", List.of("/categories" + id, "/documents" + id),
                "DELETE", List.of("/categories" + id, "/documents" + id));
        for (var entry : routes.entrySet()) {
            int unknown = status(entry.getKey(), "/api/v1/no-such-feature");
            assertThat(unknown).isBetween(400, 499);
            for (String path : entry.getValue()) {
                assertThat(status(entry.getKey(), DocumentHubController.BASE + path))
                        .as(entry.getKey() + " " + path).isEqualTo(unknown);
            }
        }
    }

    private int status(String method, String path) throws Exception {
        URI uri = URI.create("http://localhost:" + environment.getProperty("local.server.port") + path);
        HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri)
                .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.body()).doesNotContain("UNAUTHENTICATED");
        return response.statusCode();
    }
}
