package com.ranikunlabs.platform.executionunit.documenthub;

import com.ranikunlabs.platform.documenthub.adapter.ai.DocumentHubAiEntry;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DynamoDocumentHubStore;
import com.ranikunlabs.platform.documenthub.adapter.dynamodb.DynamoRequestLimiter;
import com.ranikunlabs.platform.documenthub.adapter.http.CurrentAccount;
import com.ranikunlabs.platform.documenthub.adapter.http.DocumentHubController;
import com.ranikunlabs.platform.documenthub.adapter.identity.IdentityCurrentAccount;
import com.ranikunlabs.platform.documenthub.application.CategoryService;
import com.ranikunlabs.platform.documenthub.application.DocumentService;
import com.ranikunlabs.platform.documenthub.application.SearchService;
import com.ranikunlabs.platform.documenthub.application.UsageService;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.IdGenerator;
import com.ranikunlabs.platform.documenthub.application.port.PausedWritesStore;
import com.ranikunlabs.platform.documenthub.application.port.RequestLimiter;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.lambda.LambdaClient;

/**
 * 문서 허브만 들어 있는 Lambda 실행 단위(프로필 {@code lambda-document-hub}). Identity, Shared AI, 앱 본체를 가져오지 않는다.
 *
 * <p>이 클래스는 실행 진입점이 아니다. Lambda 핸들러({@code DocumentHubLambdaHandler})가 이 클래스를 넘긴다.
 * 컴포넌트 스캔은 이 패키지로 한정한다. 상위 패키지로 올리면 앱 본체가 이 설정을 가져온다.
 *
 * <p>이 프로필이 활성이 아니면 생성자에서 기동을 멈춘다. 다른 실행 단위 프로필과 함께 켜져도 ExecutionUnitProfileGuard가 막는다.
 * 웹 진입({@link DocumentHubController})과 AI 진입({@link DocumentHubAiEntry})은 별칭으로 나뉘며, 판정은 핸들러가 한다.
 *
 * <p>시간 제한은 기존 모듈 값을 따른다. Identity 확인 8초(IdentityCurrentAccount), DynamoDB 호출 2초(DynamoRequestLimiter).
 */
@SpringBootApplication(excludeName = {
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.DataRedisReactiveAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.DataRedisRepositoriesAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.health.DataRedisHealthContributorAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.health.DataRedisReactiveHealthContributorAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.observation.LettuceObservationAutoConfiguration"
})
public class DocumentHubExecutionUnitConfiguration {

    public static final String PROFILE = "lambda-document-hub";

    /** IdentityCurrentAccount.TIMEOUT과 같은 값. 그 클래스의 상수는 패키지 밖에서 볼 수 없어 여기에 적는다. */
    static final Duration IDENTITY_CALL_TIMEOUT = Duration.ofSeconds(8);
    /** DynamoRequestLimiter의 호출 제한과 같은 값. */
    static final Duration DYNAMO_CALL_TIMEOUT = Duration.ofSeconds(2);

    public DocumentHubExecutionUnitConfiguration(Environment environment) {
        if (!environment.acceptsProfiles(Profiles.of(PROFILE))) {
            throw new IllegalStateException("The document hub unit starts only with profile " + PROFILE + ".");
        }
    }

    @Bean(destroyMethod = "close")
    DynamoDbClient documentHubDynamoDbClient() {
        return DynamoDbClient.builder()
                .overrideConfiguration(override -> override.apiCallTimeout(DYNAMO_CALL_TIMEOUT))
                .build();
    }

    @Bean(destroyMethod = "close")
    LambdaClient documentHubLambdaClient() {
        return LambdaClient.builder()
                .overrideConfiguration(override -> override.apiCallTimeout(IDENTITY_CALL_TIMEOUT)
                        .retryStrategy(retry -> retry.maxAttempts(2)))
                .build();
    }

    @Bean
    DocumentHubUnitSettings documentHubUnitSettings(Environment environment) {
        return DocumentHubUnitSettings.from(environment);
    }

    @Bean
    Clock documentHubClock() {
        return Clock.systemUTC();
    }

    @Bean
    IdGenerator documentHubIdGenerator() {
        return UUID::randomUUID;
    }

    /** 쓰기가 중단되면 DynamoDB에 닿기 전에 거부하는 감싸개를 씌운다. 웹과 AI 진입이 같은 저장소를 쓰므로 둘 다 막힌다. */
    @Bean
    DocumentHubStore documentHubStore(DynamoDbClient dynamo, DocumentHubUnitSettings settings) {
        DocumentHubStore store = new DynamoDocumentHubStore(dynamo, settings.table());
        return settings.writesPaused() ? new PausedWritesStore(store) : store;
    }

    @Bean
    RequestLimiter documentHubRequestLimiter(DynamoDbClient dynamo, DocumentHubUnitSettings settings, Clock clock) {
        return new DynamoRequestLimiter(dynamo, settings.table(), settings.requestLimits(), clock);
    }

    /** 생성 시점에는 연결하지 않는다. 첫 확인 때 클라이언트를 쓴다(SnapStart). */
    @Bean
    CurrentAccount documentHubAccountCheck(LambdaClient lambda, DocumentHubUnitSettings settings) {
        return new IdentityCurrentAccount(settings.identityFunctionName(), () -> lambda);
    }

    @Bean
    CategoryService documentHubCategoryService(DocumentHubStore store, IdGenerator ids, Clock clock,
                                               DocumentHubUnitSettings settings) {
        return new CategoryService(store, ids, clock, settings.limits());
    }

    @Bean
    DocumentService documentHubDocumentService(DocumentHubStore store, IdGenerator ids, Clock clock,
                                               DocumentHubUnitSettings settings) {
        return new DocumentService(store, ids, clock, settings.limits());
    }

    @Bean
    SearchService documentHubSearchService(DocumentHubStore store) {
        return new SearchService(store);
    }

    @Bean
    UsageService documentHubUsageService(DocumentHubStore store, DocumentHubUnitSettings settings) {
        return new UsageService(store, settings.limits());
    }

    @Bean
    DocumentHubController documentHubController(CurrentAccount currentAccount, RequestLimiter limiter,
                                                CategoryService categories, DocumentService documents,
                                                SearchService search, UsageService usage) {
        return new DocumentHubController(currentAccount, limiter, categories, documents, search, usage);
    }

    @Bean
    DocumentHubAiEntry documentHubAiEntry(RequestLimiter limiter, CategoryService categories,
                                          DocumentService documents, SearchService search, UsageService usage,
                                          DocumentHubUnitSettings settings) {
        return new DocumentHubAiEntry(limiter, categories, documents, search, usage, settings.aiEditsEnabled());
    }

    @Bean
    WebMvcConfigurer documentHubCorsConfigurer(DocumentHubUnitSettings settings) {
        return new DocumentHubCorsConfigurer(settings.allowedOrigins());
    }
}
