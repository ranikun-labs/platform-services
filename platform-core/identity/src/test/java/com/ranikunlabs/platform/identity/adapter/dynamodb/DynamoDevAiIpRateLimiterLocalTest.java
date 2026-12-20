package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.amazonaws.services.dynamodbv2.local.main.ServerRunner;
import com.amazonaws.services.dynamodbv2.local.server.DynamoDBProxyServer;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiIpRateLimiter;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link DynamoDevAiIpRateLimiter}를 실제 DynamoDB 엔진(DynamoDB Local, 인메모리)에 대고 검증한다(RPL-450 MINOR-2).
 * 인메모리 대역이 아니라 실제 조건식 UpdateItem의 동시 판정을 본다. Docker는 필요 없다.
 */
class DynamoDevAiIpRateLimiterLocalTest {

    private static final String TABLE = "identity";
    private static DynamoDBProxyServer server;
    private static DynamoDbClient client;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = ServerRunner.createServerFromCommandLineArgs(new String[] {"-inMemory", "-port", Integer.toString(port)});
        server.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://localhost:" + port))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(CreateTableRequest.builder()
                .tableName(TABLE)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .build());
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

    private static EmailIndexKeyProvider keys() {
        return new EmailIndexKeyProvider() {
            @Override
            public String keyId() {
                return "local-key";
            }

            @Override
            public byte[] hmacKey() {
                return "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
            }
        };
    }

    private static DynamoDevAiIpRateLimiter limiterAt(long epochSecond) {
        return new DynamoDevAiIpRateLimiter(client, TABLE,
                Clock.fixed(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC), keys());
    }

    /** 창 시작에 맞춘 시각(60초 창). 테스트마다 다른 IP를 써서 서로 섞이지 않게 한다. */
    private static final long WINDOW_START = 1_800_000_000L - (1_800_000_000L % 60);

    private static long countOf(String bucket, String address, long windowStart) {
        String pk = "RL#" + bucket + "#" + limiterAt(windowStart).ipKey(address) + "#" + windowStart;
        var item = client.getItem(GetItemRequest.builder().tableName(TABLE)
                .key(Map.of("pk", AttributeValue.builder().s(pk).build(),
                        "sk", AttributeValue.builder().s("COUNT").build()))
                .consistentRead(true).build()).item();
        return item == null || item.isEmpty() ? 0 : Long.parseLong(item.get("count").n());
    }

    @Test
    void concurrentBurstAdmitsExactlyTheLimitAndStoresExactlyTheLimit() throws Exception {
        int limit = 3;
        int threads = 4 * limit;
        for (int round = 0; round < 20; round++) {
            String address = "198.51.100." + (round + 1);
            long now = WINDOW_START + 5;
            DynamoDevAiIpRateLimiter rl = limiterAt(now);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger allowed = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            try {
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        if (rl.check("burst", address, limit, 60).allowed()) {
                            allowed.incrementAndGet();
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> f : futures) {
                    f.get();
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(allowed.get()).as("round %d", round).isEqualTo(limit);
            assertThat(countOf("burst", address, WINDOW_START)).as("round %d", round).isEqualTo(limit);
        }
    }

    @Test
    void windowBoundaryReopensAndPreviousWindowRowsDoNotAffectTheNewWindow() {
        String address = "198.51.100.200";
        DevAiIpRateLimiter first = limiterAt(WINDOW_START + 10);
        assertThat(first.check("window", address, 2, 60).allowed()).isTrue();
        assertThat(first.check("window", address, 2, 60).allowed()).isTrue();
        DevAiIpRateLimiter.Decision denied = first.check("window", address, 2, 60);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isBetween(1L, 60L).isEqualTo(50L);

        // 이전 창 행은 그대로 남아 있어야 하며(TTL은 정리용), 새 창의 카운터에 섞이지 않는다.
        assertThat(countOf("window", address, WINDOW_START)).isEqualTo(2);
        DevAiIpRateLimiter next = limiterAt(WINDOW_START + 61);
        assertThat(next.check("window", address, 2, 60).allowed()).isTrue();
        assertThat(next.check("window", address, 2, 60).allowed()).isTrue();
        assertThat(next.check("window", address, 2, 60).allowed()).isFalse();
        assertThat(countOf("window", address, WINDOW_START + 60)).isEqualTo(2);
        assertThat(countOf("window", address, WINDOW_START)).isEqualTo(2);
    }

    @Test
    void ipv6AddressesInTheSameSlash64ShareOneCounterAndOtherPrefixesDoNotCollide() {
        DevAiIpRateLimiter rl = limiterAt(WINDOW_START + 7);
        assertThat(rl.check("v6", "2001:db8:aa:1::1", 1, 60).allowed()).isTrue();
        assertThat(rl.check("v6", "2001:db8:aa:1:ffff::9", 1, 60).allowed()).isFalse();
        assertThat(rl.check("v6", "2001:db8:aa:2::1", 1, 60).allowed()).isTrue();
    }
}
