package com.ranikunlabs.platform.identity;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.adapter.devai.InMemorySecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.http.FinanceReferenceAuthController;
import com.ranikunlabs.platform.identity.adapter.devai.DevVerificationMailbox;
import com.ranikunlabs.platform.identity.application.FinanceVerifiedSignupService;
import com.ranikunlabs.platform.identity.application.FinanceVerifiedSignupService.SignupResult;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.FinanceEntitlementGrantPort;
import com.ranikunlabs.platform.identity.application.port.FinanceRevocationHistoryPort;
import jakarta.persistence.EntityManagerFactory;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import javax.sql.DataSource;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Finance 로그인이 PostgreSQL 모드와 DynamoDB 모드에서 같은 판정과 응답을 내는지 실제 구성과 필터 체인으로 비교한다(RPL-564).
 * PostgreSQL은 Testcontainers, DynamoDB는 DynamoDB Local이다. 합성 데이터만 쓰고 실제 AWS에는 연결하지 않는다.
 */
class FinanceReferenceStoreParityTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final String PASSWORD = "Synthetic-Pass123";
    private static final String HASH = new BCryptPasswordEncoder(4).encode(PASSWORD);
    private static final String UNAUTHORIZED = "Invalid credentials.";

    private static final String[] FINANCE = {
            "spring.profiles.active=finance-reference",
            "PLATFORM_ENVIRONMENT=dev",
            "platform.identity.finance-reference.enabled=true",
            "platform.identity.finance-reference.dev-dual-auth.enabled=true",
            "platform.identity.finance-reference.jwt.signing-key=Finance-Reference-Test-Only-Public-Dummy-Key-2026",
            "platform.identity.finance-reference.jwt.issuer=urn:ranikunlabs:identity:finance:reference",
            "platform.identity.finance-reference.jwt.audience=finance-journal-reference",
            "platform.identity.finance-reference.jwt.access-token-ttl-seconds=300"};
    private static final String NO_RELATIONAL_AUTOCONFIG = "spring.autoconfigure.exclude="
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration,"
            + "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration,"
            + "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,"
            + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration";

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final Map<String, String> SAVED_PROPERTIES = new HashMap<>();
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;
    private static String endpoint;

    @EnableAutoConfiguration
    @Configuration(proxyBeanMethods = false)
    @Import(IdentityModuleConfiguration.class)
    static class Application {
    }

    /** 밖에서 보이는 응답. 매번 달라지는 토큰과 만료 시각만 가린다. */
    record Seen(int status, String body, Map<String, List<Object>> headers) {
    }

    /** @param status 계정 상태  @param enrolled Finance 이용 자격이 있는지 */
    record Account(UUID id, String loginId, String status, boolean enrolled) {
    }

    private interface Body {
        void run(MockMvc mvc, WebApplicationContext context) throws Exception;
    }

    @BeforeAll
    static void start() throws Exception {
        POSTGRES.start();
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA identity AUTHORIZATION CURRENT_USER");
        }
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        endpoint = "http://localhost:" + port;
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
        server.start();
        client = DynamoDbClient.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build();
        // 구성이 만드는 실제 클라이언트가 DynamoDB Local의 같은 데이터를 보도록 합성 자격 증명을 준다.
        for (String name : List.of("aws.accessKeyId", "aws.secretAccessKey")) {
            SAVED_PROPERTIES.put(name, System.getProperty(name));
            System.setProperty(name, "local");
        }
    }

    @AfterAll
    static void stop() throws Exception {
        SAVED_PROPERTIES.forEach((name, value) -> {
            if (value == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, value);
            }
        });
        client.close();
        server.stop();
        POSTGRES.stop();
    }

    @Test
    void 같은_입력이면_두_저장소가_같은_응답을_낸다() {
        List<Account> accounts = List.of(
                account("active@example.test", "ACTIVE", true),
                account("not-enrolled@example.test", "ACTIVE", false),
                account("inactive@example.test", "INACTIVE", true),
                account("suspended@example.test", "SUSPENDED", true),
                account("withdrawn@example.test", "WITHDRAWN", true));
        Map<String, String> requests = new LinkedHashMap<>();
        accounts.forEach(a -> requests.put(a.loginId(), body(a.loginId(), PASSWORD)));
        requests.put("대소문자와 공백", body("  Active@Example.TEST ", PASSWORD));
        requests.put("틀린 비밀번호", body("active@example.test", "Wrong-Pass456"));
        requests.put("없는 계정", body("nobody@example.test", PASSWORD));
        requests.put("72바이트를 넘는 비밀번호", body("active@example.test", "x".repeat(73)));
        requests.put("추가 필드", "{\"userId\":\"a@b.test\",\"password\":\"x\",\"extra\":1}");
        requests.put("깨진 본문", "{");

        Map<String, Seen> relational = new LinkedHashMap<>();
        jpa((mvc, context) -> {
            assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
            seedPostgres(accounts);
            for (var request : requests.entrySet()) {
                relational.put(request.getKey(), login(mvc, request.getValue()));
            }
        });
        Map<String, Seen> dynamo = new LinkedHashMap<>();
        dynamo((mvc, context) -> {
            accounts.forEach(FinanceReferenceStoreParityTest::seedDynamo);
            for (var request : requests.entrySet()) {
                dynamo.put(request.getKey(), login(mvc, request.getValue()));
            }
        });

        assertThat(dynamo).isEqualTo(relational);
        assertThat(dynamo).extractingByKeys("active@example.test", "대소문자와 공백").allSatisfy(ok -> {
            assertThat(ok.status()).isEqualTo(200);
            assertThat(ok.body()).contains("\"sub\":\"" + accounts.get(0).id() + "\"");
        });
        // 거부는 이유와 상관없이 완전히 같은 응답이다.
        assertThat(Set.of(dynamo.get("not-enrolled@example.test"))).containsExactly(dynamo.get("없는 계정"));
        assertThat(List.of("inactive@example.test", "suspended@example.test", "withdrawn@example.test", "틀린 비밀번호", "없는 계정"))
                .allSatisfy(name -> assertThat(dynamo.get(name)).as(name).isEqualTo(dynamo.get("not-enrolled@example.test")));
        assertThat(dynamo.get("없는 계정").status()).isEqualTo(401);
        assertThat(dynamo.get("없는 계정").body()).contains(UNAUTHORIZED);
        assertThat(dynamo.get("깨진 본문").status()).isEqualTo(400);
    }

    @Test
    void DynamoDB_모드는_데이터베이스_없이_뜨고_관계형_Bean이_없다() {
        dynamo((mvc, context) -> {
            assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
            assertThat(context.getBeansOfType(EntityManagerFactory.class)).isEmpty();
            assertThat(context.getBeansOfType(org.flywaydb.core.Flyway.class)).isEmpty();
            assertThat(context.getBeansOfType(FinanceReferenceAuthController.class)).hasSize(1);
        });
    }

    @Test
    void 자격이_정확히_부여_상태가_아니면_거부한다() {
        dynamo((mvc, context) -> {
            Account account = account("ent@example.test", "ACTIVE", true);
            seedDynamo(account);
            assertThat(login(mvc, body(account.loginId(), PASSWORD)).status()).isEqualTo(200);

            for (AttributeValue state : Arrays.asList(AttributeValue.fromS("REVOKED"), AttributeValue.fromS("granted"),
                    AttributeValue.fromS("LATER"), AttributeValue.fromBool(true), null)) {
                putEntitlement(account.id(), state);
                assertThat(login(mvc, body(account.loginId(), PASSWORD)).status()).as("state=%s", state).isEqualTo(401);
            }
            putEntitlement(account.id(), AttributeValue.fromS("GRANTED"));
            client.deleteItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(account.id()))));
            assertThat(login(mvc, body(account.loginId(), PASSWORD)).status()).as("상태 행 없음").isEqualTo(401);
        });
    }

    @Test
    void 설정으로_고른_계정도_자격이_없으면_거부한다() {
        Account selected = account("selected@example.test", "ACTIVE", false);
        dynamo((mvc, context) -> {
            seedDynamo(selected);
            assertThat(login(mvc, body(selected.loginId(), PASSWORD)).status()).isEqualTo(401);
        }, "platform.identity.finance-reference.selected-account-ids=" + selected.id());
    }

    @Test
    void 상태나_자격을_읽지_못하면_503이고_통과시키지_않는다() {
        dynamo((mvc, context) -> {
            Account account = account("outage@example.test", "ACTIVE", true);
            seedDynamo(account);
            client.updateItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(account.id())))
                    .updateExpression("SET accountStatus = :s").expressionAttributeValues(Map.of(":s", AttributeValue.fromS("BANNED"))));
            assertUnavailable(login(mvc, body(account.loginId(), PASSWORD)));

            client.deleteTable(b -> b.tableName(STATUS));
            assertUnavailable(login(mvc, body(account.loginId(), PASSWORD)));

            client.deleteTable(b -> b.tableName(IDENTITY));
            assertUnavailable(login(mvc, body(account.loginId(), PASSWORD)));
        });
    }

    @Test
    void 키를_읽지_못하면_503이다() {
        createTables();
        runner(dynamoProperties()).withBean(LazySecretKeyProvider.SecretFetcher.class, InMemorySecretFetcher::new)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertUnavailable(login(mvc((WebApplicationContext) context.getSourceApplicationContext()),
                            body("a@example.test", PASSWORD)));
                });
    }

    /** 응답을 잃어 같은 로그인을 다시 보내도 결과가 같고, 로그인은 상태·자격·잠금을 바꾸지 않는다. */
    @Test
    void 로그인을_다시_보내도_되고_로그인_실패_횟수_말고는_쓰지_않는다() {
        dynamo((mvc, context) -> {
            Account account = account("retry@example.test", "ACTIVE", true);
            seedDynamo(account);
            Map<String, AttributeValue> lock = Map.of("pk", AttributeValue.fromS("EMAIL#synthetic#index"), "sk", AttributeValue.fromS("OWNER"),
                    "accountId", s(account.id()), "legacyUnverified", AttributeValue.fromBool(true));
            client.putItem(b -> b.tableName(IDENTITY).item(lock));
            List<Map<String, AttributeValue>> before = dump();

            Seen first = login(mvc, body(account.loginId(), PASSWORD));
            Seen second = login(mvc, body(account.loginId(), PASSWORD));

            assertThat(first.status()).isEqualTo(200);
            assertThat(second).isEqualTo(first);
            assertThat(dump()).containsExactlyInAnyOrderElementsOf(before);
            assertThat(client.getItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(account.id())))).item())
                    .doesNotContainKeys("devAiAccess");
        });
    }

    @Test
    void 실패_기록은_한_줄이고_로그에_식별자와_비밀값이_없다() {
        dynamo((mvc, context) -> {
            Account account = account("private@example.test", "ACTIVE", true);
            seedDynamo(account);
            Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
            ListAppender<ILoggingEvent> logs = new ListAppender<>();
            logs.start();
            root.addAppender(logs);
            try {
                String token = raw(mvc, body(account.loginId(), PASSWORD)).getContentAsString()
                        .replaceAll("(?s).*\"accessToken\":\"([^\"]+)\".*", "$1");
                raw(mvc, body(account.loginId(), "Wrong-Pass456"));
                List<String> lines = new ArrayList<>(logs.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
                assertThat(lines).filteredOn("Identity login failed"::equals).hasSize(1);
                assertThat(String.join("\n", lines)).doesNotContain(account.loginId(), account.id().toString(), PASSWORD, "Wrong-Pass456", token);
            } finally {
                root.detachAppender(logs);
            }
        });
    }

    @Test
    void 자격이_없거나_정지된_계정의_시도도_실패_횟수로_남는다() {
        dynamo((mvc, context) -> {
            Account notEnrolled = account("no-ent@example.test", "ACTIVE", false);
            Account suspended = account("stopped@example.test", "SUSPENDED", true);
            Account ok = account("fine@example.test", "ACTIVE", true);
            for (Account account : List.of(notEnrolled, suspended, ok)) {
                seedDynamo(account);
                login(mvc, body(account.loginId(), PASSWORD));
                login(mvc, body(account.loginId(), PASSWORD));
            }
            assertThat(failures(notEnrolled)).isEqualTo(2);
            assertThat(failures(suspended)).isEqualTo(2);
            assertThat(failures(ok)).as("성공하면 되돌린다").isZero();
        });
    }

    @Test
    void 거부는_이유와_상관없이_같은_최소_시간_뒤에_한_줄만_기록하고_돌려준다() {
        dynamo((mvc, context) -> {
            Account ok = account("floor@example.test", "ACTIVE", true);
            Account notEnrolled = account("floor-no-ent@example.test", "ACTIVE", false);
            Account suspended = account("floor-stopped@example.test", "SUSPENDED", true);
            List.of(ok, notEnrolled, suspended).forEach(FinanceReferenceStoreParityTest::seedDynamo);
            TIMING.slept.clear();
            assertThat(login(mvc, body(ok.loginId(), PASSWORD)).status()).isEqualTo(200);
            assertThat(TIMING.slept).as("성공은 기다리지 않는다").isEmpty();
            List<String> lines = logsOf(() -> {
                for (String request : List.of(body(ok.loginId(), "Wrong-Pass456"), body("nobody@example.test", PASSWORD),
                        body(notEnrolled.loginId(), PASSWORD), body(suspended.loginId(), PASSWORD))) {
                    assertThat(login(mvc, request).status()).isEqualTo(401);
                }
            });
            assertThat(TIMING.slept).containsExactly(1500L, 1500L, 1500L, 1500L);
            assertThat(lines).filteredOn("Identity login failed"::equals).hasSize(4);
        });
    }

    /** 비밀번호가 틀려도 상태와 자격을 조회하므로, 그 저장소가 죽었을 때 응답이 비밀번호 정오에 따라 갈리지 않는다. */
    @Test
    void 저장소_장애의_응답은_비밀번호가_맞는지_드러내지_않는다() {
        dynamo((mvc, context) -> {
            Account account = account("oracle@example.test", "ACTIVE", true);
            seedDynamo(account);
            client.deleteTable(b -> b.tableName(STATUS));
            Seen right = login(mvc, body(account.loginId(), PASSWORD));
            assertUnavailable(right);
            assertThat(login(mvc, body(account.loginId(), "Wrong-Pass456"))).isEqualTo(right);
            assertThat(login(mvc, body("nobody@example.test", PASSWORD))).isEqualTo(right);
        });
    }

    @Test
    void 서비스를_쓸_수_없을_때_고정된_원인_코드_한_줄만_남긴다() {
        dynamo((mvc, context) -> {
            Account account = account("reason@example.test", "ACTIVE", true);
            seedDynamo(account);
            putStatus(account.id(), "BANNED");
            assertReason(mvc, account, "MALFORMED_ITEM");
            client.deleteTable(b -> b.tableName(STATUS));
            assertReason(mvc, account, "STATUS_TABLE");
            client.deleteTable(b -> b.tableName(IDENTITY));
            assertReason(mvc, account, "IDENTITY_TABLE");
        });
        createTables();
        run(runner(dynamoProperties()).withBean(LazySecretKeyProvider.SecretFetcher.class, InMemorySecretFetcher::new),
                (mvc, context) -> assertReason(mvc, account("reason@example.test", "ACTIVE", true), "KEY"));
    }

    @Test
    void DynamoDB_모드는_명시적인_DEV_표식이_없으면_기동하지_않는다() {
        String selected = "platform.identity.finance-reference.selected-account-ids=" + UUID.randomUUID();
        String[] unmarked = Arrays.stream(dynamoProperties())
                .filter(p -> !p.startsWith("PLATFORM_ENVIRONMENT=") && !p.contains("dev-dual-auth")).toArray(String[]::new);
        bare(unmarked).withPropertyValues(selected).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("requires the configured dev deployment environment");
        });
        bare(unmarked).withPropertyValues(selected, "PLATFORM_ENVIRONMENT=staging")
                .run(context -> assertThat(context).hasFailed());
        bare(unmarked).withPropertyValues(selected, "PLATFORM_ENVIRONMENT=dev")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void 아직_지원하지_않는_조합은_기동을_거부한다() {
        Map<String, String> refused = Map.of(
                "platform.identity.finance-reference.signup.enabled=true", "platform.identity.finance-reference.enabled",
                "platform.identity.general-path.enabled=false", "platform.identity.finance-reference.enabled",
                "platform.identity.auth.enabled=true", "platform.identity.auth.enabled",
                "platform.identity.carelog-registration.enabled=true", "platform.identity.carelog-registration.enabled",
                "platform.identity.shared-signup.enabled=true", "platform.identity.shared-signup.enabled");
        refused.forEach((property, named) -> {
            Map<String, Object> environment = Arrays.stream(dynamoProperties()).map(p -> p.split("=", 2))
                    .collect(Collectors.toMap(p -> p[0], p -> p[1], (a, b) -> b));
            environment.put(property.split("=")[0], property.split("=")[1]);
            var mock = new org.springframework.mock.env.MockEnvironment();
            environment.forEach((name, value) -> mock.setProperty(name, (String) value));
            assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> new IdentityDynamoStoreConfiguration()
                    .identityDynamoStoreReadiness(accountStatusProperties(), mock))).as(property)
                    .hasMessageContaining("cannot be combined with relational-only compositions").hasMessageContaining(named);
        });
        runner(dynamoProperties()).withPropertyValues("platform.identity.finance-reference.signup.enabled=true")
                .run(context -> assertThat(context).hasFailed());
        runner(dynamoProperties()).withPropertyValues("platform.identity.general-path.enabled=false")
                .run(context -> assertThat(context).hasFailed());
        runner(dynamoProperties()).withPropertyValues("PLATFORM_ENVIRONMENT=production")
                .run(context -> assertThat(context).hasFailed());
    }

    // ---- Finance 최초 이용 동의(부록 R.5) -------------------------------------------------

    @Test
    void 약관이_없으면_로그인과_동의가_누구에게나_같은_503이고_시도를_쓰지_않는다() {
        dynamo((mvc, context) -> {
            Account account = account("closed@example.test", "ACTIVE", true);
            seedDynamo(account);
            Seen closed = login(mvc, body(account.loginId(), PASSWORD));
            assertThat(closed.status()).isEqualTo(503);
            assertThat(closed.body()).contains("finance_terms_unavailable");
            for (String login : List.of(account.loginId(), "nobody@example.test")) {
                assertThat(login(mvc, body(login, "Wrong-Pass456"))).isEqualTo(closed);
                assertThat(consent(mvc, consentBody(login, PASSWORD, true, "1.0"))).isEqualTo(closed);
            }
            assertThat(identityItems("LOGINFAIL")).isEmpty();
        }, "platform.identity.finance-reference.terms=", "platform.identity.finance-reference.privacy-notice-version=");
        runner(dynamoProperties()).withPropertyValues("platform.identity.finance-reference.terms=1.0|not-a-date|reagree")
                .run(context -> assertThat(context).as("형식이 틀린 목록").hasFailed());
    }

    @Test
    void 동의가_없으면_403으로_버전을_알리고_동의하면_같은_요청에서_로그인된다() {
        dynamo((mvc, context) -> {
            Account account = account("first@example.test", "ACTIVE", true);
            seedDynamo(account);
            client.deleteItem(b -> b.tableName(IDENTITY).key(Map.of("pk", AttributeValue.fromS("ACCT#" + account.id()),
                    "sk", AttributeValue.fromS("CONSENT_TERMS#FINANCE_HARNESS#1.0"))));
            Seen required = login(mvc, body(account.loginId(), PASSWORD));
            assertThat(required.status()).isEqualTo(403);
            assertThat(required.body()).contains("finance_consent_required", "\"termsVersion\":\"1.0\"").doesNotContain("accessToken");
            assertThat(required.headers().get("Cache-Control")).isEqualTo(List.of("no-store"));

            Seen agreed = consent(mvc, consentBody(account.loginId(), PASSWORD, true, "1.0"));
            assertThat(agreed.status()).isEqualTo(200);
            assertThat(agreed).isEqualTo(login(mvc, body(account.loginId(), PASSWORD)));
        });
    }

    @Test
    void 동의_요청의_거절은_계정과_비밀번호를_드러내지_않는다() {
        dynamo((mvc, context) -> {
            Account ok = account("agree@example.test", "ACTIVE", true);
            Account notEnrolled = account("agree-no-ent@example.test", "ACTIVE", false);
            List.of(ok, notEnrolled).forEach(FinanceReferenceStoreParityTest::seedDynamo);
            Set<Seen> unchecked = new java.util.HashSet<>();
            Set<Seen> changed = new java.util.HashSet<>();
            Set<Seen> rejected = new java.util.HashSet<>();
            rejected.add(login(mvc, body("nobody@example.test", PASSWORD)));
            for (String[] who : new String[][] {{ok.loginId(), PASSWORD}, {ok.loginId(), "Wrong-Pass456"},
                    {notEnrolled.loginId(), PASSWORD}, {"nobody@example.test", PASSWORD}}) {
                unchecked.add(consent(mvc, consentBody(who[0], who[1], false, "1.0")));
                changed.add(consent(mvc, consentBody(who[0], who[1], true, "0.9")));
            }
            TIMING.slept.clear();
            for (String request : List.of(consentBody(ok.loginId(), "Wrong-Pass456", true, "1.0"),
                    consentBody(notEnrolled.loginId(), PASSWORD, true, "1.0"),
                    consentBody("nobody@example.test", PASSWORD, true, "1.0"))) {
                rejected.add(consent(mvc, request));
            }
            assertThat(TIMING.slept).as("로그인과 같은 최소 응답 시간").containsExactly(1500L, 1500L, 1500L);
            assertThat(unchecked).singleElement().extracting(Seen::status).isEqualTo(400);
            assertThat(changed).singleElement().extracting(Seen::status).isEqualTo(409);
            assertThat(rejected).singleElement().extracting(Seen::status).isEqualTo(401);
        });
    }

    @Test
    void 동의_요청은_정해진_모양만_받고_PostgreSQL_저장소에는_경로가_없다() {
        dynamo((mvc, context) -> {
            for (String bad : List.of(body("a@example.test", PASSWORD), "{",
                    "{\"userId\":\"a@b.test\",\"password\":\"x\",\"termsAgreed\":\"true\",\"termsVersion\":\"1.0\"}",
                    "{\"userId\":\"a@b.test\",\"password\":\"x\",\"termsAgreed\":true,\"termsVersion\":null}",
                    "{\"userId\":\"a@b.test\",\"password\":\"x\",\"termsAgreed\":true,\"termsVersion\":\"1.0\",\"age\":20}")) {
                assertThat(consent(mvc, bad).status()).as(bad).isEqualTo(400);
            }
            assertThat(login(mvc, consentBody("a@b.test", "x", true, "1.0")).status()).as("로그인의 모양은 그대로").isEqualTo(400);
        });
        jpa((mvc, context) -> {
            assertThat(context.getBeansOfType(
                    com.ranikunlabs.platform.identity.adapter.http.FinanceReferenceConsentController.class)).isEmpty();
            assertThat(consent(mvc, consentBody("a@example.test", PASSWORD, true, "1.0")).status()).isEqualTo(404);
        });
    }

    private static String consentBody(String loginId, String password, boolean agreed, String version) {
        return "{\"userId\":\"" + loginId + "\",\"password\":\"" + password + "\",\"termsAgreed\":" + agreed
                + ",\"termsVersion\":\"" + version + "\"}";
    }

    private static Seen consent(MockMvc mvc, String json) throws Exception {
        return seen(raw(mvc, com.ranikunlabs.platform.identity.adapter.http.FinanceReferenceConsentController.PATH, json));
    }

    // ---- 가입, 이메일 인증, 자격 부여 ----------------------------------------------------

    private static final String OPERATOR = "arn:aws:sts::123456789012:assumed-role/ops/tester";
    private static final String REASON = "synthetic beta approval";
    private static final String[] SIGNUP = {
            "platform.identity.finance-reference.verified-signup.enabled=true",
            "platform.identity.dev-ai-auth.code-ttl-seconds=600",
            "platform.identity.dev-ai-auth.max-attempts=5",
            "platform.identity.dev-ai-auth.resend-cooldown-seconds=60"};

    private interface SignupBody {
        void run(MockMvc mvc, FinanceVerifiedSignupService signup, FinanceEntitlementGrantPort grants,
                 DevVerificationMailbox mailbox) throws Exception;
    }

    private static void signup(SignupBody body) {
        signup(account -> FinanceRevocationHistoryPort.Result.CONFIRMED_NOT_REVOKED, body);
    }

    /** @param history 회수 이력 확인. null이면 구현이 없는 구성이다. */
    private static void signup(FinanceRevocationHistoryPort history, SignupBody body) {
        createTables();
        DevVerificationMailbox mailbox = new DevVerificationMailbox();
        var configured = runner(dynamoProperties()).withPropertyValues(SIGNUP);
        if (history != null) {
            configured = configured.withBean(FinanceRevocationHistoryPort.class, () -> history);
        }
        run(configured.withBean(DevVerificationMailbox.class, () -> mailbox)
                .withBean(LazySecretKeyProvider.SecretFetcher.class,
                        () -> new InMemorySecretFetcher().put("test-email-key-secret", new byte[32])),
                (mvc, context) -> body.run(mvc, context.getBean(FinanceVerifiedSignupService.class),
                        context.getBean(FinanceEntitlementGrantPort.class), mailbox));
    }

    private static List<Map<String, AttributeValue>> identityItems(String sk) {
        return client.scan(b -> b.tableName(IDENTITY).consistentRead(true)).items().stream()
                .filter(item -> sk.equals(item.get("sk").s())).toList();
    }

    private static Map<String, AttributeValue> onlyStatus() {
        List<Map<String, AttributeValue>> rows = client.scan(b -> b.tableName(STATUS).consistentRead(true)).items();
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private static UUID onlyAccount() {
        return UUID.fromString(onlyStatus().get("accountId").s());
    }

    @Test
    void 가입은_INACTIVE이고_인증하면_ACTIVE이며_자격은_따로_부여해야_로그인된다() {
        signup((mvc, signup, grants, mailbox) -> {
            String email = "new@example.test";
            assertThat(signup.signup("  New@Example.test ", PASSWORD)).isEqualTo(SignupResult.ACCEPTED);
            assertThat(onlyStatus().get("accountStatus").s()).isEqualTo("INACTIVE");
            assertThat(login(mvc, body(email, PASSWORD)).status()).isEqualTo(401);
            assertThat(grants.grant(onlyAccount(), OPERATOR, REASON)).isEqualTo(FinanceEntitlementGrantPort.Result.ACCOUNT_NOT_ACTIVE);

            String code = mailbox.peek(email).orElseThrow();
            String wrong = code.equals("000000") ? "000001" : "000000";
            assertThat(signup.confirm(email, PASSWORD, wrong)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(signup.confirm(email, PASSWORD, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            assertThat(signup.confirm(email, PASSWORD, code)).as("코드는 한 번만 쓴다").isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(onlyStatus().get("accountStatus").s()).isEqualTo("ACTIVE");
            assertThat(onlyStatus()).as("제품 가입은 Dev AI 자격을 주지 않는다").doesNotContainKey("devAiAccess");
            assertThat(identityItems("ENT#FINANCE_HARNESS")).as("인증만으로 자격을 주지 않는다").isEmpty();
            assertThat(login(mvc, body(email, PASSWORD)).status()).isEqualTo(401);

            assertThat(grants.grant(onlyAccount(), OPERATOR, REASON)).isEqualTo(FinanceEntitlementGrantPort.Result.GRANTED);
            Map<String, AttributeValue> item = identityItems("ENT#FINANCE_HARNESS").get(0);
            assertThat(item.get("state").s()).isEqualTo("GRANTED");
            assertThat(item.get("source").s()).isEqualTo("operator");
            assertThat(item).doesNotContainKey("revokedAt");
            assertThat(dump()).as("가입, 인증, 자격 부여는 어떤 제품의 동의도 남기지 않는다")
                    .noneMatch(row -> row.containsKey("sk") && row.get("sk").s().startsWith("CONSENT_TERMS#"));
            assertThat(login(mvc, body(email, PASSWORD)).status()).as("동의 전").isEqualTo(403);
            putFinanceConsent(onlyAccount());
            assertThat(login(mvc, body(email, PASSWORD)).status()).isEqualTo(200);

            assertThat(grants.grant(onlyAccount(), OPERATOR, REASON)).isEqualTo(FinanceEntitlementGrantPort.Result.ALREADY_GRANTED);
            assertThat(identityItems("ENT#FINANCE_HARNESS")).containsExactly(item);
            assertThat(onlyStatus()).doesNotContainKey("devAiAccess");
        });
    }

    @Test
    void 가입_입력이_규칙에_맞지_않으면_아무것도_쓰지_않는다() {
        signup((mvc, signup, grants, mailbox) -> {
            for (String[] in : new String[][] {{"no-at-sign", PASSWORD}, {null, PASSWORD}, {"a@example.test", "short1"},
                    {"a@example.test", "onlyletterslong"}, {"a@example.test", null}, {"a@example.test", "a1" + "x".repeat(71)}}) {
                assertThat(signup.signup(in[0], in[1])).isEqualTo(SignupResult.INVALID_INPUT);
            }
            assertThat(client.scan(b -> b.tableName(IDENTITY)).items()).isEmpty();
        });
    }

    @Test
    void 동시에_또는_다시_가입해도_계정과_메일은_하나다() {
        signup((mvc, signup, grants, mailbox) -> {
            String email = "race@example.test";
            var results = concurrently(8, () -> signup.signup(email, PASSWORD));
            assertThat(results).containsOnly(SignupResult.ACCEPTED);
            assertThat(signup.signup(email, PASSWORD)).as("응답 유실 뒤 재시도").isEqualTo(SignupResult.ACCEPTED);

            onlyAccount();
            assertThat(identityItems("PROFILE")).hasSize(1);
            assertThat(identityItems("CRED#PASSWORD")).hasSize(1);
            assertThat(mailbox.sentCount(email)).isEqualTo(1);
            assertThat(signup.confirm(email, PASSWORD, mailbox.peek(email).orElseThrow())).isEqualTo(ConfirmOutcome.CONFIRMED);

            var before = dump();
            assertThat(signup.signup(email, "Another-Pass789")).as("이미 있는 계정도 같은 결과").isEqualTo(SignupResult.ACCEPTED);
            assertThat(dump()).containsExactlyInAnyOrderElementsOf(before);
        });
    }

    @Test
    void 코드가_맞아도_가입할_때의_비밀번호가_아니면_활성화하지_않는다() {
        signup((mvc, signup, grants, mailbox) -> {
            String email = "owner@example.test";
            signup.signup(email, PASSWORD);
            signup.signup(email, "Another-Pass789");
            String code = mailbox.peek(email).orElseThrow();

            assertThat(signup.confirm(email, "Another-Pass789", code)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(onlyStatus().get("accountStatus").s()).isEqualTo("INACTIVE");
            assertThat(identityItems("EMAILCODE").get(0).get("attempts").n()).as("코드 시도를 쓰지 않는다").isEqualTo("0");
            assertThat(signup.confirm(email, PASSWORD, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
        });
    }

    @Test
    void 회수된_자격과_모르는_상태는_다시_부여되지_않고_동시_부여는_한_번만_쓴다() {
        signup((mvc, signup, grants, mailbox) -> {
            Account account = account("grant@example.test", "ACTIVE", false);
            seedDynamo(account);
            var results = concurrently(8, () -> grants.grant(account.id(), OPERATOR, REASON));
            assertThat(results).filteredOn(FinanceEntitlementGrantPort.Result.GRANTED::equals).hasSize(1);
            assertThat(results).containsOnly(FinanceEntitlementGrantPort.Result.GRANTED,
                    FinanceEntitlementGrantPort.Result.ALREADY_GRANTED);

            for (String state : List.of("REVOKED", "LATER")) {
                putEntitlement(account.id(), AttributeValue.fromS(state));
                var before = dump();
                assertThat(grants.grant(account.id(), OPERATOR, REASON)).isEqualTo(FinanceEntitlementGrantPort.Result.REFUSED);
                assertThat(dump()).containsExactlyInAnyOrderElementsOf(before);
            }
            assertThat(login(mvc, body(account.loginId(), PASSWORD)).status()).isEqualTo(401);

            for (String status : List.of("SUSPENDED", "WITHDRAWN", "INACTIVE")) {
                Account stopped = account(status.toLowerCase() + "@example.test", status, false);
                seedDynamo(stopped);
                assertThat(grants.grant(stopped.id(), OPERATOR, REASON)).isEqualTo(FinanceEntitlementGrantPort.Result.ACCOUNT_NOT_ACTIVE);
            }
            assertThat(grants.grant(UUID.randomUUID(), OPERATOR, REASON)).isEqualTo(FinanceEntitlementGrantPort.Result.ACCOUNT_NOT_ACTIVE);
        });
    }

    @Test
    void 부여하면_실행_주체와_사유가_감사에_남는다() {
        signup((mvc, signup, grants, mailbox) -> {
            Account account = account("audit@example.test", "ACTIVE", false);
            seedDynamo(account);

            assertThat(grants.grant(account.id(), OPERATOR, "  " + REASON + " ")).isEqualTo(FinanceEntitlementGrantPort.Result.GRANTED);

            assertThat(client.scan(b -> b.tableName(IDENTITY).consistentRead(true)).items())
                    .filteredOn(item -> item.get("sk").s().startsWith("AUDIT#")).singleElement().satisfies(audit -> {
                        assertThat(audit.get("action").s()).isEqualTo("FINANCE_ENTITLEMENT_GRANT");
                        assertThat(audit).containsKeys("actor", "reason");
                        assertThat(audit.get("actor").s()).isEqualTo(OPERATOR);
                        assertThat(audit.get("reason").s()).isEqualTo(REASON);
                        assertThat(audit.toString()).doesNotContain(account.loginId());
                    });
        });
    }

    @Test
    void 실행_주체나_사유가_없거나_이메일이_들어_있으면_부여하지_않는다() {
        signup((mvc, signup, grants, mailbox) -> {
            Account account = account("refused@example.test", "ACTIVE", false);
            seedDynamo(account);
            var before = dump();
            for (String[] in : new String[][] {{null, REASON}, {"", REASON}, {"tester", REASON},
                    {"arn:aws:sts::123456789012:assumed-role/ops/tester@example.test", REASON},
                    {OPERATOR, null}, {OPERATOR, "  "}, {OPERATOR, "for user@example.test"}, {OPERATOR, "a\nb"},
                    {OPERATOR, "x".repeat(201)}}) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> grants.grant(account.id(), in[0], in[1]))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThat(dump()).containsExactlyInAnyOrderElementsOf(before);
        });
    }

    /** 새 이메일과 이미 있는 이메일은 저장 시간이 다르다. 가입 전체가 하나의 최소 응답 시간을 쓰므로 걸린 시간은 같다. */
    @Test
    void 가입에_걸린_시간은_이메일이_이미_있는지와_상관없이_같다() {
        createTables();
        DevVerificationMailbox mailbox = new DevVerificationMailbox();
        run(runner(dynamoProperties()).withPropertyValues(SIGNUP)
                .withBean(DevVerificationMailbox.class, () -> mailbox)
                .withBean(org.springframework.beans.factory.config.BeanPostProcessor.class, () -> new RegistrationDelay())
                .withBean(LazySecretKeyProvider.SecretFetcher.class,
                        () -> new InMemorySecretFetcher().put("test-email-key-secret", new byte[32])), (mvc, context) -> {
            var signup = context.getBean(FinanceVerifiedSignupService.class);
            for (String email : List.of("timed@example.test", "timed@example.test", "other@example.test", "no-at-sign")) {
                TIMING.slept.clear();
                long start = TIMING.nanoTime();
                signup.signup(email, PASSWORD);
                assertThat((TIMING.nanoTime() - start) / 1_000_000).isEqualTo(1500);
                assertThat(TIMING.slept).hasSize(1);
            }
            assertThat(mailbox.sentCount("timed@example.test")).isEqualTo(1);
        });
    }

    /** 비밀번호 확인에 걸린 시간은 결과에 따라 다르다. 확인 전체가 하나의 최소 응답 시간을 쓰므로 응답 시간에 더해지지 않는다. */
    @Test
    void 인증_확인에_걸린_시간은_비밀번호_확인_시간과_상관없이_같다() {
        createTables();
        DevVerificationMailbox mailbox = new DevVerificationMailbox();
        run(runner(dynamoProperties()).withPropertyValues(SIGNUP)
                .withBean(DevVerificationMailbox.class, () -> mailbox)
                .withBean(org.springframework.beans.factory.config.BeanPostProcessor.class, () -> new PasswordCheckDelay())
                .withBean(LazySecretKeyProvider.SecretFetcher.class,
                        () -> new InMemorySecretFetcher().put("test-email-key-secret", new byte[32])), (mvc, context) -> {
            var signup = context.getBean(FinanceVerifiedSignupService.class);
            String email = "confirm@example.test";
            signup.signup(email, PASSWORD);
            String code = mailbox.peek(email).orElseThrow();
            String wrong = code.equals("000000") ? "000001" : "000000";
            Object[][] cases = {
                    {email, "Wrong-Pass456", code, ConfirmOutcome.REJECTED},
                    {"nobody@example.test", PASSWORD, code, ConfirmOutcome.REJECTED},
                    {email, PASSWORD, wrong, ConfirmOutcome.REJECTED},
                    {email, null, code, ConfirmOutcome.INVALID_INPUT},
                    {email, PASSWORD, code, ConfirmOutcome.CONFIRMED}};
            for (Object[] in : cases) {
                TIMING.slept.clear();
                long start = TIMING.nanoTime();
                assertThat(signup.confirm((String) in[0], (String) in[1], (String) in[2])).isEqualTo(in[3]);
                assertThat((TIMING.nanoTime() - start) / 1_000_000).isEqualTo(1500);
                assertThat(TIMING.slept).hasSize(1);
            }
        });
    }

    /** 비밀번호가 맞으면 40ms, 아니면 400ms가 걸린 것으로 만든다. */
    private static final class PasswordCheckDelay implements org.springframework.beans.factory.config.BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(Object bean, String name) {
            if (!(bean instanceof CredentialPort real)) {
                return bean;
            }
            return java.lang.reflect.Proxy.newProxyInstance(CredentialPort.class.getClassLoader(),
                    new Class<?>[] {CredentialPort.class}, (proxy, method, args) -> {
                        boolean check = method.getName().equals("verify");
                        try {
                            Object result = method.invoke(real, args);
                            TIMING.advanceMillis(check ? 40 : 0);
                            return result;
                        } catch (java.lang.reflect.InvocationTargetException failure) {
                            TIMING.advanceMillis(check ? 400 : 0);
                            throw failure.getCause();
                        }
                    });
        }
    }

    /** 계정을 새로 만들면 40ms, 이미 있으면 400ms가 걸린 것으로 만든다. */
    private static final class RegistrationDelay implements org.springframework.beans.factory.config.BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(Object bean, String name) {
            if (!(bean instanceof AccountRegistrationPort real)) {
                return bean;
            }
            return (AccountRegistrationPort) account -> {
                var result = real.register(account);
                TIMING.advanceMillis(result instanceof AccountRegistrationPort.Registered ? 40 : 400);
                return result;
            };
        }
    }

    @Test
    void 회수된_적이_있으면_자격_항목이_없어도_부여하지_않는다() {
        assertNothingGranted(account -> FinanceRevocationHistoryPort.Result.REVOKED, FinanceEntitlementGrantPort.Result.REFUSED);
    }

    @Test
    void 회수_이력을_확인하지_못하면_자격_항목이_없어도_부여하지_않는다() {
        assertNothingGranted(account -> FinanceRevocationHistoryPort.Result.UNCONFIRMED,
                FinanceEntitlementGrantPort.Result.HISTORY_UNCONFIRMED);
        assertNothingGranted(account -> null, FinanceEntitlementGrantPort.Result.HISTORY_UNCONFIRMED);
        assertNothingGranted(null, FinanceEntitlementGrantPort.Result.HISTORY_UNCONFIRMED);
    }

    private static void assertNothingGranted(FinanceRevocationHistoryPort history, FinanceEntitlementGrantPort.Result expected) {
        signup(history, (mvc, signup, grants, mailbox) -> {
            Account account = account("history@example.test", "ACTIVE", false);
            seedDynamo(account);
            var before = dump();

            assertThat(grants.grant(account.id(), OPERATOR, REASON)).isEqualTo(expected);

            assertThat(dump()).containsExactlyInAnyOrderElementsOf(before);
            assertThat(login(mvc, body(account.loginId(), PASSWORD)).status()).isEqualTo(401);
        });
    }

    /** 계약 부록 L: 로그인 ID 잠금은 그대로 둔다. 바꾸는 방법은 O-29에서 정하며 가입 경로를 열기 전에 끝내야 한다. */
    @Test
    void 인증_전_잠금이_만료돼도_로그인_ID_잠금과_기존_가입은_그대로다() {
        signup((mvc, signup, grants, mailbox) -> {
            String email = "late@example.test";
            signup.signup(email, PASSWORD);
            Map<String, AttributeValue> lock = new HashMap<>(identityItems("OWNER").stream()
                    .filter(item -> item.get("pk").s().startsWith("EMAIL#")).findFirst().orElseThrow());
            lock.put("pendingExpiresAt", AttributeValue.fromN("1"));
            client.putItem(b -> b.tableName(IDENTITY).item(lock));
            var before = dump();

            assertThat(signup.signup(email, "Another-Pass789")).isEqualTo(SignupResult.ACCEPTED);

            assertThat(dump()).containsExactlyInAnyOrderElementsOf(before);
        });
    }

    @Test
    void 가입은_기본으로_꺼져_있고_필요한_조건이_없으면_기동하지_않는다() {
        dynamo((mvc, context) -> {
            assertThat(context.getBeansOfType(FinanceVerifiedSignupService.class)).isEmpty();
            assertThat(context.getBeansOfType(FinanceEntitlementGrantPort.class)).isEmpty();
        });
        runner(dynamoProperties()).withPropertyValues(SIGNUP).run(context -> assertThat(context).as("발송 구현 없음").hasFailed());
        var ready = runner(dynamoProperties()).withPropertyValues(SIGNUP)
                .withBean(DevVerificationMailbox.class, DevVerificationMailbox::new);
        ready.run(context -> assertThat(context).hasNotFailed());
        ready.withPropertyValues("platform.identity.dev-ai-auth.max-attempts=0").run(context -> assertThat(context).hasFailed());
        ready.withPropertyValues("platform.identity.finance-reference.signup.enabled=true")
                .run(context -> assertThat(context).as("공개 가입 경로는 아직 열 수 없다").hasFailed());
        jpaRunner().withPropertyValues(SIGNUP).withBean(DevVerificationMailbox.class, DevVerificationMailbox::new)
                .run(context -> assertThat(context).as("PostgreSQL 모드").hasFailed());
    }

    private static <T> List<T> concurrently(int count, java.util.concurrent.Callable<T> action) throws Exception {
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(count)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return action.call();
                }));
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (var future : futures) {
                out.add(future.get());
            }
            return out;
        }
    }

    private static void assertReason(MockMvc mvc, Account account, String reason) throws Exception {
        List<String> lines = logsOf(() -> assertUnavailable(login(mvc, body(account.loginId(), PASSWORD))));
        assertThat(lines).filteredOn(line -> line.startsWith("Finance login unavailable"))
                .containsExactly("Finance login unavailable (reason=" + reason + ")");
        assertThat(String.join("\n", lines)).doesNotContain(account.loginId(), account.id().toString(), PASSWORD);
    }

    private interface Action {
        void run() throws Exception;
    }

    private static List<String> logsOf(Action action) throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        root.addAppender(logs);
        try {
            action.run();
            return new ArrayList<>(logs.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            root.detachAppender(logs);
        }
    }

    private static long failures(Account account) {
        return Long.parseLong(client.getItem(b -> b.tableName(IDENTITY).consistentRead(true)
                .key(Map.of("pk", AttributeValue.fromS("ACCT#" + account.id()), "sk", AttributeValue.fromS("LOGINFAIL"))))
                .item().get("failCount").n());
    }

    private static void putStatus(UUID id, String status) {
        client.updateItem(b -> b.tableName(STATUS).key(Map.of("accountId", s(id)))
                .updateExpression("SET accountStatus = :s").expressionAttributeValues(Map.of(":s", AttributeValue.fromS(status))));
    }

    // ---- 도우미 ----------------------------------------------------------------------

    private static void jpa(Body body) {
        run(jpaRunner(), body);
    }

    private static WebApplicationContextRunner jpaRunner() {
        return runner(
                "platform.identity.datasource.url=" + POSTGRES.getJdbcUrl(),
                "platform.identity.datasource.username=" + POSTGRES.getUsername(),
                "platform.identity.datasource.password=" + POSTGRES.getPassword(),
                "platform.identity.redis-host=127.0.0.1",
                "platform.identity.redis-port=6379",
                "platform.identity.redis-key-prefix=test:finance-parity:");
    }

    private static void dynamo(Body body, String... extra) {
        createTables();
        run(runner(dynamoProperties()).withPropertyValues(extra)
                .withBean(LazySecretKeyProvider.SecretFetcher.class,
                        () -> new InMemorySecretFetcher().put("test-email-key-secret", new byte[32])), body);
    }

    private static String[] dynamoProperties() {
        List<String> all = new ArrayList<>(List.of(FINANCE));
        all.addAll(List.of(
                NO_RELATIONAL_AUTOCONFIG,
                "platform.identity.store=dynamodb",
                "platform.identity.finance-reference.terms=1.0|2020-01-01|reagree",
                "platform.identity.finance-reference.privacy-notice-version=1.0",
                "platform.identity.general-path.enabled=true",
                "platform.identity.account-status.enabled=true",
                "platform.identity.account-status.region=us-east-1",
                "platform.identity.account-status.account-status-table=" + STATUS,
                "platform.identity.account-status.handoff-table=handoff",
                "platform.identity.account-status.clock-skew-seconds=10",
                "platform.identity.account-status.endpoint-override=" + endpoint,
                "platform.identity.dev-ai-auth.identity-table=" + IDENTITY,
                "platform.identity.dev-ai-auth.email-key-secret-id=test-email-key-secret",
                "platform.identity.dev-ai-auth.email-key-id=k1",
                "platform.identity.dev-ai-auth.pending-window-seconds=600"));
        return all.toArray(String[]::new);
    }

    private static IdentityAccountStatusProperties accountStatusProperties() {
        return new IdentityAccountStatusProperties(true, "us-east-1", STATUS, "handoff", 10L, endpoint);
    }

    /** 최소 응답 시간을 실제로 기다리지 않고 기록만 한다. */
    private static final class RecordedTiming implements ResponseTimeFloor.Timing {
        private long now;

        synchronized void advanceMillis(long millis) {
            now += millis * 1_000_000;
        }

        private final List<Long> slept = new ArrayList<>();

        @Override
        public synchronized long nanoTime() {
            return now;
        }

        @Override
        public synchronized void sleepNanos(long nanos) {
            slept.add(nanos / 1_000_000);
            now += nanos;
        }
    }

    private static final RecordedTiming TIMING = new RecordedTiming();

    private static WebApplicationContextRunner runner(String... properties) {
        return bare(FINANCE).withPropertyValues(properties);
    }

    private static WebApplicationContextRunner bare(String... properties) {
        return new WebApplicationContextRunner().withUserConfiguration(Application.class)
                .withBean(ResponseTimeFloor.Timing.class, () -> TIMING)
                .withBean(tools.jackson.databind.ObjectMapper.class, () -> tools.jackson.databind.json.JsonMapper.builder().build())
                .withPropertyValues(properties);
    }

    private static void run(WebApplicationContextRunner runner, Body body) {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            WebApplicationContext web = (WebApplicationContext) context.getSourceApplicationContext();
            body.run(mvc(web), web);
        });
    }

    private static MockMvc mvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }

    private static String body(String loginId, String password) {
        return "{\"userId\":\"" + loginId + "\",\"password\":\"" + password + "\"}";
    }

    private static MockHttpServletResponse raw(MockMvc mvc, String json) throws Exception {
        return raw(mvc, FinanceReferenceAuthController.PATH, json);
    }

    private static MockHttpServletResponse raw(MockMvc mvc, String path, String json) throws Exception {
        return mvc.perform(post(path).servletPath(path)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andReturn().getResponse();
    }

    private static Seen login(MockMvc mvc, String json) throws Exception {
        return seen(raw(mvc, json));
    }

    private static Seen seen(MockHttpServletResponse response) throws Exception {
        Map<String, List<Object>> headers = new TreeMap<>();
        response.getHeaderNames().forEach(name -> headers.put(name, List.copyOf(response.getHeaderValues(name))));
        headers.remove("Content-Length");
        String body = response.getContentAsString();
        if (response.getStatus() == 200) {
            String token = body.replaceAll("(?s).*\"accessToken\":\"([^\"]+)\".*", "$1");
            String claims = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8)
                    .replaceAll("\"(iat|exp)\":\\d+", "\"$1\":0");
            body = body.replace(token, claims).replaceAll("\\d{4}-\\d\\d-\\d\\dT[0-9:.]+Z?", "TIME");
        }
        return new Seen(response.getStatus(), body.replaceAll("\\d{4}-\\d\\d-\\d\\dT[0-9:.]+Z?", "TIME"), headers);
    }

    private static void assertUnavailable(Seen seen) {
        assertThat(seen.status()).isEqualTo(503);
        assertThat(seen.body()).contains("identity_verification_unavailable");
    }

    private static Account account(String loginId, String status, boolean enrolled) {
        return new Account(UUID.randomUUID(), loginId, status, enrolled);
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void seedPostgres(List<Account> accounts) throws SQLException {
        try (Connection connection = connect()) {
            for (Account a : accounts) {
                update(connection, "INSERT INTO identity.platform_accounts (id, status, primary_email, created_at, updated_at) "
                        + "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a.id(), a.status(), a.loginId());
                update(connection, "INSERT INTO identity.password_credentials (account_id, login_id, password_hash, created_at, updated_at) "
                        + "VALUES (?, ?, ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a.id(), a.loginId(), HASH);
                if (a.enrolled()) {
                    update(connection, "INSERT INTO identity.external_identities (account_id, provider, provider_subject, created_at, updated_at) "
                            + "VALUES (?, 'finance-reference', ?, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
                            a.id(), a.id().toString());
                }
            }
        }
    }

    private static void update(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                statement.setObject(i + 1, values[i]);
            }
            statement.executeUpdate();
        }
    }

    private static void seedDynamo(Account a) {
        client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", AttributeValue.fromS("LOGIN#" + a.loginId()),
                "sk", AttributeValue.fromS("OWNER"), "accountId", s(a.id()))));
        client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", AttributeValue.fromS("ACCT#" + a.id()),
                "sk", AttributeValue.fromS("CRED#PASSWORD"), "loginId", AttributeValue.fromS(a.loginId()),
                "passwordHash", AttributeValue.fromS(HASH), "credentialRevision", AttributeValue.fromN("1"))));
        client.putItem(b -> b.tableName(STATUS).item(Map.of("accountId", s(a.id()),
                "accountStatus", AttributeValue.fromS(a.status()), "version", AttributeValue.fromN("1"))));
        putFinanceConsent(a.id());
        if (a.enrolled()) {
            putEntitlement(a.id(), AttributeValue.fromS("GRANTED"));
        }
    }

    private static void putFinanceConsent(UUID id) {
        client.putItem(b -> b.tableName(IDENTITY).item(Map.of("pk", AttributeValue.fromS("ACCT#" + id),
                "sk", AttributeValue.fromS("CONSENT_TERMS#FINANCE_HARNESS#1.0"), "agreedAt", AttributeValue.fromN("1700000000"),
                "privacyNoticeVersion", AttributeValue.fromS("1.0"), "channel", AttributeValue.fromS("email"))));
    }

    private static void putEntitlement(UUID id, AttributeValue state) {
        Map<String, AttributeValue> item = new HashMap<>(Map.of("pk", AttributeValue.fromS("ACCT#" + id),
                "sk", AttributeValue.fromS("ENT#FINANCE_HARNESS"), "grantedAt", AttributeValue.fromN("1700000000"),
                "source", AttributeValue.fromS("finance-reference")));
        if (state != null) {
            item.put("state", state);
        }
        client.putItem(b -> b.tableName(IDENTITY).item(item));
    }

    /** 로그인 실패 횟수 행을 뺀 두 테이블의 모든 항목. */
    private static List<Map<String, AttributeValue>> dump() {
        List<Map<String, AttributeValue>> items = new ArrayList<>(client.scan(b -> b.tableName(IDENTITY).consistentRead(true)).items());
        items.removeIf(item -> "LOGINFAIL".equals(item.get("sk").s()));
        items.addAll(client.scan(b -> b.tableName(STATUS).consistentRead(true)).items());
        return items;
    }

    private static AttributeValue s(UUID id) {
        return AttributeValue.fromS(id.toString());
    }

    private static void createTables() {
        client.listTables().tableNames().forEach(name -> client.deleteTable(b -> b.tableName(name)));
        client.createTable(b -> b.tableName(IDENTITY).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("pk"), attribute("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)));
        client.createTable(b -> b.tableName(STATUS).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("accountId")).keySchema(key("accountId", KeyType.HASH)));
    }

    private static AttributeDefinition attribute(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }
}
