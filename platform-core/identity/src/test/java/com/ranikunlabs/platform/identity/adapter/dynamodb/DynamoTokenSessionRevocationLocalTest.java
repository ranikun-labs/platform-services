package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import com.ranikunlabs.platform.identity.application.port.TokenSessionStoreException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 규칙: 계정의 폐기 시각(revokedAfter) 이하에 로그인한 일반 세션은 갱신할 수 없다(계약 §3.5, RPL-559).
 * 실제 엔진(DynamoDB Local)과 Identity 역할의 동작(계약 §17.3)만으로 확인한다.
 */
class DynamoTokenSessionRevocationLocalTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final long LOGIN = 1_800_000_000L;
    private static final OffsetDateTime EXP = OffsetDateTime.parse("2030-01-01T00:00:00Z");
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    private final UUID account = UUID.randomUUID();
    private final MovableClock clock = new MovableClock();
    private final String token = "login-" + account;
    private final String next = "next-" + account;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
        server.start();
        client = DynamoDbClient.builder().endpointOverride(URI.create("http://localhost:" + port)).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"))).build();
        client.createTable(b -> b.tableName(IDENTITY).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("pk"), attribute("sk"))
                .keySchema(key("pk", KeyType.HASH), key("sk", KeyType.RANGE)));
        client.createTable(b -> b.tableName(STATUS).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(attribute("accountId")).keySchema(key("accountId", KeyType.HASH)));
    }

    @AfterAll
    static void stop() throws Exception {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    /** 폐기 시각이 로그인과 같은 초이거나 뒤면 찾기와 회전이 모두 거부된다. */
    @ParameterizedTest
    @ValueSource(longs = {0, 1, 3_600})
    void aSessionFromAtOrBeforeTheRevocationTimeIsRefused(long revokedAfterLogin) {
        DynamoTokenSessionAdapter sessions = login();
        RefreshSession session = sessions.findByToken(token).orElseThrow();
        revokeAt(LOGIN + revokedAfterLogin);

        assertThat(sessions.findByToken(token)).isEmpty();
        assertThatThrownBy(() -> sessions.rotate(session, next, EXP)).isInstanceOf(IllegalStateException.class);
        assertThat(sessions.findByToken(next)).isEmpty();
    }

    @Test
    void aSessionFromAfterTheRevocationTimeStillRotates() {
        DynamoTokenSessionAdapter sessions = login();
        revokeAt(LOGIN - 1);

        sessions.rotate(sessions.findByToken(token).orElseThrow(), next, EXP);

        assertThat(sessions.findByToken(next)).isPresent();
    }

    /** 회전은 로그인 시각을 바꾸지 않는다. 폐기 시각보다 늦게 회전한 토큰도 로그인이 그 전이면 거부된다. */
    @Test
    void rotationKeepsTheLoginTimeSoItCannotOutliveARevocation() {
        DynamoTokenSessionAdapter sessions = login();
        clock.now = LOGIN + 1_000;
        sessions.rotate(sessions.findByToken(token).orElseThrow(), next, EXP);
        RefreshSession rotated = sessions.findByToken(next).orElseThrow();

        revokeAt(LOGIN + 500);

        assertThat(sessions.findByToken(next)).isEmpty();
        assertThatThrownBy(() -> sessions.rotate(rotated, "again-" + account, EXP))
                .isInstanceOf(IllegalStateException.class);
        assertThat(sessionRow().get("createdAt")).isEqualTo(AttributeValue.fromN(Long.toString(LOGIN)));
    }

    @Test
    void aNewLoginAfterTheRevocationWorks() {
        DynamoTokenSessionAdapter sessions = login();
        revokeAt(LOGIN + 10);
        clock.now = LOGIN + 11;

        sessions.replaceForAccount(account, next, EXP);
        sessions.rotate(sessions.findByToken(next).orElseThrow(), "again-" + account, EXP);

        assertThat(sessions.findByToken("again-" + account)).isPresent();
        assertThat(sessions.findByToken(token)).isEmpty();
    }

    /** 회전이 행을 읽은 뒤, 쓰기 직전에 폐기나 차단이 끝난 순서. 쓰기 조건이 막아야 한다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRevocationCommittedBetweenTheReadAndTheWriteStopsTheRotation(boolean marker) {
        RefreshSession session = login().findByToken(token).orElseThrow();
        Map<String, AttributeValue> before = sessionRow();
        DynamoTokenSessionAdapter racing = adapter(beforeTransact(() -> {
            if (marker) {
                revokeAt(LOGIN);
            } else {
                putStatus("SUSPENDED", null);
            }
        }));

        assertThatThrownBy(() -> racing.rotate(session, next, EXP)).isInstanceOf(IllegalStateException.class);

        assertThat(sessionRow()).isEqualTo(before);
    }

    @Test
    void concurrentRotationAndRevocationNeverLeaveAUsableToken() throws Exception {
        for (int round = 0; round < 20; round++) {
            DynamoTokenSessionAdapter sessions = login();
            RefreshSession session = sessions.findByToken(token).orElseThrow();
            String rotated = next + "-" + round;
            CountDownLatch start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                List<Future<?>> futures = List.of(
                        pool.submit(() -> {
                            start.await();
                            revokeAt(LOGIN);
                            return null;
                        }),
                        pool.submit(() -> {
                            start.await();
                            try {
                                sessions.rotate(session, rotated, EXP);
                            } catch (IllegalStateException | TokenSessionStoreException refused) {
                                // 폐기가 먼저 끝났거나 경합이 이어졌다.
                            }
                            return null;
                        }));
                start.countDown();
                for (Future<?> future : futures) {
                    future.get();
                }
            }
            assertThat(sessions.findByToken(token)).isEmpty();
            assertThat(sessions.findByToken(rotated)).isEmpty();
        }
    }

    /** 로그인 시각이 없는 옛 행은 폐기 시각과 비교할 수 없다. 갱신을 거부하고, 다시 로그인하면 정상으로 돌아온다. */
    @Test
    void aRowWithoutALoginTimeIsRefusedUntilTheNextLogin() {
        DynamoTokenSessionAdapter sessions = login();
        RefreshSession session = sessions.findByToken(token).orElseThrow();
        client.updateItem(b -> b.tableName(IDENTITY).key(sessionKey()).updateExpression("REMOVE createdAt"));

        assertThat(sessions.findByToken(token)).isEmpty();
        assertThatThrownBy(() -> sessions.rotate(session, next, EXP)).isInstanceOf(IllegalStateException.class);

        sessions.replaceForAccount(account, next, EXP);
        assertThat(sessions.findByToken(next)).isPresent();
    }

    @Test
    void anUnreadableRevocationTimeFailsClosed() {
        DynamoTokenSessionAdapter sessions = login();
        RefreshSession session = sessions.findByToken(token).orElseThrow();
        putStatus("ACTIVE", AttributeValue.fromS("not-a-number"));

        assertThatThrownBy(() -> sessions.findByToken(token)).isInstanceOf(TokenSessionStoreException.class);
        assertThatThrownBy(() -> sessions.rotate(session, next, EXP)).isInstanceOf(IllegalStateException.class);
    }

    private DynamoTokenSessionAdapter login() {
        putStatus("ACTIVE", null);
        DynamoTokenSessionAdapter sessions = adapter(client);
        sessions.replaceForAccount(account, token, EXP);
        return sessions;
    }

    private DynamoTokenSessionAdapter adapter(DynamoDbClient dynamo) {
        return new DynamoTokenSessionAdapter(new IamBoundedDynamoDb(dynamo).client(), IDENTITY, STATUS, clock, 1);
    }

    private void revokeAt(long epochSeconds) {
        client.updateItem(b -> b.tableName(STATUS).key(Map.of("accountId", AttributeValue.fromS(account.toString())))
                .updateExpression("SET revokedAfter = :ra")
                .expressionAttributeValues(Map.of(":ra", AttributeValue.fromN(Long.toString(epochSeconds)))));
    }

    private void putStatus(String status, AttributeValue revokedAfter) {
        Map<String, AttributeValue> row = new HashMap<>(Map.of(
                "accountId", AttributeValue.fromS(account.toString()),
                "accountStatus", AttributeValue.fromS(status), "version", AttributeValue.fromN("1")));
        if (revokedAfter != null) {
            row.put("revokedAfter", revokedAfter);
        }
        client.putItem(b -> b.tableName(STATUS).item(row));
    }

    private Map<String, AttributeValue> sessionKey() {
        return Map.of("pk", AttributeValue.fromS("GSESS#" + account), "sk", AttributeValue.fromS("SESSION"));
    }

    private Map<String, AttributeValue> sessionRow() {
        return client.getItem(b -> b.tableName(IDENTITY).key(sessionKey()).consistentRead(true)).item();
    }

    private static DynamoDbClient beforeTransact(Runnable action) {
        return (DynamoDbClient) Proxy.newProxyInstance(DynamoDbClient.class.getClassLoader(),
                new Class<?>[]{DynamoDbClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("transactWriteItems")) {
                        action.run();
                    }
                    try {
                        return method.invoke(client, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static AttributeDefinition attribute(String name) {
        return AttributeDefinition.builder().attributeName(name).attributeType(ScalarAttributeType.S).build();
    }

    private static KeySchemaElement key(String name, KeyType type) {
        return KeySchemaElement.builder().attributeName(name).keyType(type).build();
    }

    private static final class MovableClock extends Clock {
        private volatile long now = LOGIN;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochSecond(now);
        }
    }
}
