package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.port.RefreshSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 일반 세션의 회수를 실제 DynamoDB 엔진(DynamoDB Local)과 Identity 역할의 동작(계약 §17.3)만으로 확인한다. */
class DynamoTokenSessionLocalTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "account-status";
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC);
    private static final OffsetDateTime EXP = OffsetDateTime.parse("2030-01-01T00:00:00Z");
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    private final UUID account = UUID.randomUUID();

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
        createTable(IDENTITY, "pk", "sk");
        createTable(STATUS, "accountId");
    }

    private static void createTable(String name, String... keys) {
        client.createTable(b -> b.tableName(name).billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(java.util.Arrays.stream(keys).map(k -> software.amazon.awssdk.services.dynamodb.model
                        .AttributeDefinition.builder().attributeName(k).attributeType(ScalarAttributeType.S).build()).toList())
                .keySchema(java.util.Arrays.stream(keys).map(k -> software.amazon.awssdk.services.dynamodb.model
                        .KeySchemaElement.builder().attributeName(k).keyType(k.equals(keys[0]) ? KeyType.HASH : KeyType.RANGE)
                        .build()).toList()));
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

    private DynamoTokenSessionAdapter sessions() {
        client.putItem(b -> b.tableName(STATUS).item(Map.of("accountId", AttributeValue.fromS(account.toString()),
                "accountStatus", AttributeValue.fromS("ACTIVE"), "version", AttributeValue.fromN("1"))));
        return new DynamoTokenSessionAdapter(new IamBoundedDynamoDb(client).client(), IDENTITY, STATUS, CLOCK, 1);
    }

    @Test
    void 회수한_토큰은_다시_쓸_수_없고_다시_로그인하면_새_세션만_산다() {
        DynamoTokenSessionAdapter sessions = sessions();
        sessions.deleteForAccount(account);
        sessions.replaceForAccount(account, "local-1", EXP);
        RefreshSession first = sessions.findByToken("local-1").orElseThrow();
        sessions.deleteForAccount(account);

        assertThat(sessions.findByToken("local-1")).isEmpty();
        assertThatThrownBy(() -> sessions.rotate(first, "local-2", EXP)).isInstanceOf(IllegalStateException.class);

        sessions.replaceForAccount(account, "local-3", EXP);
        sessions.delete(first);
        assertThat(sessions.findByToken("local-1")).isEmpty();
        sessions.delete(sessions.findByToken("local-3").orElseThrow());
        assertThat(sessions.findByToken("local-3")).isEmpty();
    }

    @Test
    void 회수와_회전이_겹쳐도_회수_뒤에는_살아_있는_토큰이_없다() throws Exception {
        DynamoTokenSessionAdapter sessions = sessions();
        for (int round = 0; round < 20; round++) {
            String token = "race-" + round;
            sessions.replaceForAccount(account, token, EXP);
            RefreshSession session = sessions.findByToken(token).orElseThrow();
            CountDownLatch start = new CountDownLatch(1);
            try (var pool = Executors.newFixedThreadPool(2)) {
                List<Future<?>> futures = new ArrayList<>();
                futures.add(pool.submit(() -> {
                    start.await();
                    sessions.deleteForAccount(account);
                    return null;
                }));
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        sessions.rotate(session, token + "-next", EXP);
                    } catch (IllegalStateException revokedFirst) {
                        // 회수가 먼저 끝났다.
                    }
                    return null;
                }));
                start.countDown();
                for (Future<?> future : futures) {
                    future.get();
                }
            }
            assertThat(sessions.findByToken(token)).isEmpty();
            assertThat(sessions.findByToken(token + "-next")).isEmpty();
        }
    }
}
