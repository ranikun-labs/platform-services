package com.ranikunlabs.platform.foundation.dynamo;

import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Committed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.ConditionFailed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Conflict;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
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
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 DynamoDB 엔진(DynamoDB Local 2.5.2, Testcontainers)으로 {@link DynamoTransactions}의 동시성·원자성을 시험한다.
 *
 * <p>이 클래스의 결과는 Mockito로 SDK 응답을 모사한 {@link DynamoTransactionsTest}와 다르다. 실제 엔진이 조건 경합을
 * 어떻게 판정하는지 본다. 결과 이름에 {@code IntegrationTest}를 붙이고 {@code real-engine} 태그를 달아 구분한다.
 *
 * <p>Docker가 없으면 Identity의 DynamoDB Local 시험과 같이 컨테이너 시작에서 실패한다. 건너뛰지 않는다(SKIP은 PASS가 아니다).
 * 자격증명은 DynamoDB Local용 더미 값이고 엔드포인트는 컨테이너 주소로만 간다. 실제 AWS에는 연결하지 않는다.
 *
 * <p>시험하지 않은 것: 같은 ClientRequestToken 재전송의 멱등성. 이 로컬 엔진이 그 규칙을 실제 DynamoDB와 같게
 * 구현하는지 확인하지 못했다. 확인하지 않은 동작을 단언으로 고정하지 않기 위해 빼고 NOT_RUN으로 보고한다.
 */
@Tag("real-engine")
class DynamoDbLocalConcurrencyIntegrationTest {

    /** Identity의 DynamoDB Local 시험과 같은 이미지 버전. */
    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);

    static {
        DYNAMODB.start();
    }

    /** 모든 Future 대기에 거는 상한. 교착이 생기면 무한 대기 대신 실패로 끝난다. */
    private static final long TIMEOUT_SECONDS = 60;
    private static final String TABLE = "foundation-it-" + UUID.randomUUID().toString().replace("-", "");
    private static DynamoDbClient client;

    @BeforeAll
    static void createTable() {
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
        client.createTable(CreateTableRequest.builder()
                .tableName(TABLE)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .build());
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    // ---- (1) 같은 키 경쟁: 성공은 정확히 1건 -----------------------------------------------

    @Test
    void sameKeyRaceCommitsExactlyOneRequestAndStoresTheWinnersItem() throws Exception {
        int contenders = 16;
        String id = "RACE-" + UUID.randomUUID();
        DynamoTransactions tx = new DynamoTransactions(client, 0);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Outcome>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                List<TransactWriteItem> items = List.of(DynamoTransactions.put(TABLE,
                        Map.of("pk", s(id), "sk", s("ITEM"), "owner", s("T" + i)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
                // 요청마다 다른 ClientRequestToken: 같은 토큰이 아니므로 멱등성으로 하나만 남는 경우가 아니다.
                String token = UUID.randomUUID().toString();
                futures.add(pool.submit(() -> {
                    start.await();
                    return tx.executeWithRetry(items, token);
                }));
            }
            start.countDown();
            List<Outcome> outcomes = await(futures);

            long committed = outcomes.stream().filter(o -> o instanceof Committed).count();
            assertThat(committed).as("outcomes=%s", outcomes).isEqualTo(1);
            for (Outcome outcome : outcomes) {
                if (!(outcome instanceof Committed)) {
                    // 조건 실패는 항목 0(단일 항목 요청)이어야 하고, 충돌은 재시도 상한 뒤 Conflict로 남을 수 있다.
                    assertThat(outcome).as("loser outcome").isIn(new ConditionFailed(0), new Conflict());
                }
            }
            int winner = outcomes.indexOf(outcomes.stream().filter(o -> o instanceof Committed).findFirst().orElseThrow());
            Map<String, AttributeValue> stored = client.getItem(GetItemRequest.builder()
                    .tableName(TABLE).key(Map.of("pk", s(id), "sk", s("ITEM"))).consistentRead(true).build()).item();
            assertThat(stored).as("stored item for %s", id).isNotEmpty();
            assertThat(stored.get("owner").s()).isEqualTo("T" + winner);
        } finally {
            close(pool);
        }
    }

    // ---- (2) 버전 비교 갱신: 갱신 횟수 = 최종 버전 증가 -------------------------------------

    @Test
    void versionCompareAndSetLosesNoUpdate() throws Exception {
        int threads = 8;
        int wantedCommitsPerThread = 3;
        int maxAttemptsPerThread = 60;
        String id = "CAS-" + UUID.randomUUID();
        Map<String, AttributeValue> key = Map.of("pk", s(id), "sk", s("VERSION"));
        client.putItem(PutItemRequest.builder().tableName(TABLE)
                .item(Map.of("pk", s(id), "sk", s("VERSION"), "version", n(0))).build());

        DynamoTransactions tx = new DynamoTransactions(client, 0);
        ConcurrentLinkedQueue<Long> committedVersions = new ConcurrentLinkedQueue<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    int committedByThread = 0;
                    for (int attempt = 0; attempt < maxAttemptsPerThread && committedByThread < wantedCommitsPerThread; attempt++) {
                        // 매 시도마다 새로 읽고, 읽은 버전을 조건으로 건다. 실패하면 다시 읽어 시도한다.
                        long expected = readVersion(id);
                        long next = expected + 1;
                        List<TransactWriteItem> items = List.of(DynamoTransactions.update(TABLE, key,
                                "SET #v = :next", "#v = :expected", Map.of("#v", "version"),
                                Map.of(":next", n(next), ":expected", n(expected))));
                        Outcome outcome = tx.executeWithRetry(items, UUID.randomUUID().toString());
                        if (outcome instanceof Committed) {
                            committedVersions.add(next);
                            committedByThread++;
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            await(futures);

            long finalVersion = readVersion(id);
            int committed = committedVersions.size();
            // 0보다 커야 한다. 아무것도 커밋되지 않은 빈 통과를 막는다.
            assertThat(committed).as("committed updates").isPositive();
            // 손실 갱신이 없으면 커밋 횟수 = 최종 버전 증가량이다.
            assertThat(finalVersion).as("final version vs committed=%d", committed).isEqualTo(committed);
            // 각 커밋이 만든 새 버전은 1..committed를 빠짐없이 한 번씩 덮은 것이어야 한다(같은 버전 두 번 커밋 금지).
            List<Long> expectedVersions = LongStream.rangeClosed(1, committed).boxed().toList();
            assertThat(committedVersions.stream().sorted().toList()).isEqualTo(expectedVersions);
        } finally {
            close(pool);
        }
    }

    // ---- (3) 다항목 트랜잭션: 하나라도 실패하면 아무것도 쓰지 않고, 실패 인덱스를 보고한다 ----

    @Test
    void failedItemInMultiItemTransactionWritesNothingAndReportsItsIndex() {
        DynamoTransactions tx = new DynamoTransactions(client, 0);
        String id = "ATOM-" + UUID.randomUUID();
        String a = id + "-a";
        String b = id + "-b";
        String c = id + "-c";

        // 양성 대조: 모든 조건이 맞으면 전부 커밋된다. 아래 실패 시험이 항상 실패만 되는 설정이 아님을 확인한다.
        Outcome positive = tx.execute(List.of(putNew(a), putNew(b)), UUID.randomUUID().toString());
        assertThat(positive).isEqualTo(new Committed());
        assertThat(exists(a)).isTrue();
        assertThat(exists(b)).isTrue();

        // 항목 0·1은 조건 통과, 항목 2는 존재해야 하는데 없다. 원인 인덱스는 2여야 하고 앞선 두 쓰기도 없어야 한다.
        String d = id + "-d";
        String e = id + "-e";
        String f = id + "-f";
        Outcome lastFails = tx.execute(List.of(putNew(d), putNew(e), requireExists(f)), UUID.randomUUID().toString());
        assertThat(lastFails).as("last item fails").isEqualTo(new ConditionFailed(2));
        assertThat(exists(d)).as("d must not be written").isFalse();
        assertThat(exists(e)).as("e must not be written").isFalse();

        // 항목 0이 이미 있으면 0을 보고한다. 뒤 항목은 통과해도 쓰이지 않는다.
        String g = id + "-g";
        String h = id + "-h";
        Outcome firstFails = tx.execute(List.of(putNew(a), putNew(g)), UUID.randomUUID().toString());
        assertThat(firstFails).as("a already exists").isEqualTo(new ConditionFailed(0));
        assertThat(exists(g)).as("g must not be written").isFalse();

        // 여러 항목이 실패하면 요청 순서상 가장 앞선 인덱스(1)를 돌려준다.
        Outcome twoFail = tx.execute(List.of(putNew(h), requireExists(f), requireExists(d)), UUID.randomUUID().toString());
        assertThat(twoFail).as("indices 1 and 2 fail").isEqualTo(new ConditionFailed(1));
        assertThat(exists(h)).as("h must not be written").isFalse();
    }

    // ---- 도우미 ------------------------------------------------------------------------

    private static TransactWriteItem putNew(String id) {
        return DynamoTransactions.put(TABLE, Map.of("pk", s(id), "sk", s("ITEM")),
                "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of());
    }

    private static TransactWriteItem requireExists(String id) {
        return DynamoTransactions.check(TABLE, Map.of("pk", s(id), "sk", s("ITEM")),
                "attribute_exists(#pk)", Map.of("#pk", "pk"), Map.of());
    }

    private static boolean exists(String id) {
        return !client.getItem(GetItemRequest.builder()
                .tableName(TABLE).key(Map.of("pk", s(id), "sk", s("ITEM"))).consistentRead(true).build())
                .item().isEmpty();
    }

    private static long readVersion(String id) {
        Map<String, AttributeValue> item = client.getItem(GetItemRequest.builder()
                .tableName(TABLE).key(Map.of("pk", s(id), "sk", s("VERSION"))).consistentRead(true).build()).item();
        return Long.parseLong(item.get("version").n());
    }

    /** 모든 결과를 상한 시간 안에 받는다. 작업 예외는 ExecutionException으로 그대로 올라와 시험이 실패한다. */
    private static <T> List<T> await(List<Future<T>> futures) throws Exception {
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) {
            results.add(future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));
        }
        return results;
    }

    private static void close(ExecutorService pool) throws InterruptedException {
        pool.shutdownNow();
        if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("executor did not terminate");
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
