package com.ranikunlabs.platform.foundation.dynamo;

import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Committed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.ConditionFailed;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Conflict;
import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions.Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 DynamoDB 엔진(DynamoDB Local 2.5.2, Testcontainers)으로 {@link DynamoTransactions}의 동시성·원자성을 시험한다.
 *
 * <p>이 클래스의 결과는 Mockito로 SDK 응답을 모사한 {@link DynamoTransactionsTest}와 다르다. 클래스 이름이
 * {@code IntegrationTest}로 끝나고 {@code real-engine} 태그가 붙어 있어 로그와 리포트에서 구분된다.
 *
 * <p>경합이 실제로 일어났는지 확인한다. 참가자는 준비가 모두 끝난 뒤 한꺼번에 출발하고, 같은 버전을 모두 읽은 뒤에만 쓴다.
 * 그래서 한 라운드에서 탈락자(조건 실패 또는 충돌)가 실제로 생긴다. 커밋 수와 탈락 수는 표준 출력으로 남긴다.
 *
 * <p>충돌 경로(TransactionConflict와 재시도)는 이 클래스에서 확인하지 않는다. 충돌은 Mockito 시험
 * ({@link DynamoTransactionsTest})에서만 모사한다. DynamoDB Local이 충돌 예외를 던지지 않는다는 AWS 문서 기준을
 * 따른 것이며, 이 저장소에서 그 문서를 다시 확인하지는 않았다. 따라서 여기서 "충돌이 실엔진에서 재현됐다"고 읽으면 안 된다.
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

    /** 준비 대기·출발 대기·Future 대기에 거는 상한. 교착이 생기면 무한 대기 대신 실패로 끝난다. */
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

    // ---- (1) 같은 키 경쟁: 16 참가자, 서로 다른 토큰 ----------------------------------------

    @Test
    void sameKeyRaceCommitsExactlyOneRequestAndStoresTheWinnersItem() throws Exception {
        int contenders = 16;
        String id = "RACE-" + UUID.randomUUID();
        DynamoTransactions tx = new DynamoTransactions(client, 0);
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        try {
            StartGate gate = new StartGate(contenders);
            List<Future<Outcome>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                List<TransactWriteItem> items = List.of(DynamoTransactions.put(TABLE,
                        Map.of("pk", s(id), "sk", s("ITEM"), "owner", s("T" + i)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
                // 요청마다 다른 ClientRequestToken. 같은 토큰의 멱등성이 아니라 조건 경합만 본다.
                String token = UUID.randomUUID().toString();
                futures.add(pool.submit(() -> {
                    gate.arrive();
                    return tx.executeWithRetry(items, token);
                }));
            }
            gate.openWhenAllReady();
            List<Outcome> outcomes = await(futures);

            int committed = countCommitted(outcomes);
            report("same-key race", committed, contenders - committed);
            assertExactlyOneWinnerAndDefinedLosers(outcomes, contenders, "same-key race");
            int winner = outcomes.indexOf(new Committed());
            Map<String, AttributeValue> stored = client.getItem(GetItemRequest.builder()
                    .tableName(TABLE).key(Map.of("pk", s(id), "sk", s("ITEM"))).consistentRead(true).build()).item();
            assertThat(stored).as("stored item for %s", id).isNotEmpty();
            assertThat(stored.get("owner").s()).isEqualTo("T" + winner);
        } finally {
            close(pool);
        }
    }

    // ---- (2) 같은 버전을 모두 읽은 뒤 쓰기: 라운드마다 정확히 1건 -----------------------------

    /**
     * 참가자 8명이 같은 버전(0)을 모두 읽고, 전원이 읽은 뒤에야 조건부 갱신을 보낸다. 첫 커밋이 버전을 1로 올리면
     * 나머지 쓰기는 조건을 만족하지 못해 탈락한다. 이 라운드는 참가자 수를 고정하고 쓰기 순서와 무관하게 같은 결과가 나온다.
     *
     * <p>0건 커밋은 충돌이 재시도 상한(3회)을 모두 소진한 경우에만 생긴다. 그 경우 이 시험은 실패로 드러난다. 조용히 통과시키지 않는다.
     */
    @Test
    void sameVersionReadThenWriteRoundsCommitExactlyOneEachRound() throws Exception {
        int contenders = 8;
        int rounds = 5;
        DynamoTransactions tx = new DynamoTransactions(client, 0);
        int totalCommitted = 0;
        int totalLosers = 0;
        for (int round = 1; round <= rounds; round++) {
            String id = "ROUND-" + UUID.randomUUID();
            Map<String, AttributeValue> key = Map.of("pk", s(id), "sk", s("VERSION"));
            client.putItem(PutItemRequest.builder().tableName(TABLE)
                    .item(Map.of("pk", s(id), "sk", s("VERSION"), "version", n(0))).build());
            ExecutorService pool = Executors.newFixedThreadPool(contenders);
            try {
                StartGate gate = new StartGate(contenders);
                CyclicBarrier allRead = new CyclicBarrier(contenders);
                List<Future<Outcome>> futures = new ArrayList<>();
                for (int i = 0; i < contenders; i++) {
                    futures.add(pool.submit(() -> {
                        gate.arrive();
                        long seen = readVersion(id);
                        // 전원이 읽은 뒤에만 쓴다. 읽기와 쓰기 사이의 경합을 라운드 단위로 고정한다.
                        allRead.await(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                        List<TransactWriteItem> items = List.of(DynamoTransactions.update(TABLE, key,
                                "SET #v = :next", "#v = :seen", Map.of("#v", "version"),
                                Map.of(":next", n(seen + 1), ":seen", n(seen))));
                        return tx.executeWithRetry(items, UUID.randomUUID().toString());
                    }));
                }
                gate.openWhenAllReady();
                List<Outcome> outcomes = await(futures);

                int committed = countCommitted(outcomes);
                report("same-version round " + round, committed, contenders - committed);
                assertExactlyOneWinnerAndDefinedLosers(outcomes, contenders, "same-version round " + round);
                assertThat(readVersion(id)).as("round %d final version", round).isEqualTo(1);
                totalCommitted += committed;
                totalLosers += contenders - committed;
            } finally {
                close(pool);
            }
        }
        report("same-version rounds total (rounds=" + rounds + ")", totalCommitted, totalLosers);
        // 탈락자가 모든 라운드에서 실제로 생겼는지 확인한다. 경합이 일어나지 않았다면 이 시험은 의미가 없다.
        assertThat(totalLosers).as("losers across rounds").isEqualTo(rounds * (contenders - 1));
    }

    // ---- (3) 버전 비교 갱신: 갱신 횟수 = 최종 버전 증가 -------------------------------------

    /**
     * 스레드마다 최대 60번 시도해 3번 커밋을 목표로 한다. 커밋 수와 탈락 수는 스케줄에 따라 달라지므로 그 값을 단언하지 않는다.
     * 단언은 손실 갱신이 없다는 불변식뿐이다. 경합 증명은 위 라운드 시험이 맡는다.
     */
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
        AtomicInteger losers = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            StartGate gate = new StartGate(threads);
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    gate.arrive();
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
                        } else {
                            losers.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            gate.openWhenAllReady();
            await(futures);

            long finalVersion = readVersion(id);
            int committed = committedVersions.size();
            report("version CAS (scheduling-dependent)", committed, losers.get());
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

    // ---- (4) 다항목 트랜잭션: 하나라도 실패하면 아무것도 쓰지 않고, 실패 인덱스를 보고한다 ----

    @Test
    void failedItemInMultiItemTransactionWritesNothingAndReportsItsIndex() {
        DynamoTransactions tx = new DynamoTransactions(client, 0);
        String id = "ATOM-" + UUID.randomUUID();
        String a = id + "-a";
        String b = id + "-b";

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
        Outcome firstFails = tx.execute(List.of(putNew(a), putNew(g)), UUID.randomUUID().toString());
        assertThat(firstFails).as("a already exists").isEqualTo(new ConditionFailed(0));
        assertThat(exists(g)).as("g must not be written").isFalse();

        // 여러 항목이 실패하면 요청 순서상 가장 앞선 인덱스(1)를 돌려준다.
        String h = id + "-h";
        Outcome twoFail = tx.execute(List.of(putNew(h), requireExists(f), requireExists(d)), UUID.randomUUID().toString());
        assertThat(twoFail).as("indices 1 and 2 fail").isEqualTo(new ConditionFailed(1));
        assertThat(exists(h)).as("h must not be written").isFalse();
    }

    // ---- 도우미 ------------------------------------------------------------------------

    /**
     * 모든 참가자가 준비된 뒤 한꺼번에 출발시키는 관문. 준비 대기와 출발 대기 모두 상한이 있다.
     * 참가자는 {@link #arrive()}로 준비를 알리고 출발을 기다린다. 메인은 {@link #openWhenAllReady()}로 전원 준비를 확인한 뒤 연다.
     */
    private static final class StartGate {
        private final CountDownLatch ready;
        private final CountDownLatch go = new CountDownLatch(1);

        StartGate(int participants) {
            this.ready = new CountDownLatch(participants);
        }

        void arrive() throws InterruptedException {
            ready.countDown();
            if (!go.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("start gate was not opened");
            }
        }

        void openWhenAllReady() throws InterruptedException {
            if (!ready.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("not every contender became ready");
            }
            go.countDown();
        }
    }

    private static int countCommitted(List<Outcome> outcomes) {
        return (int) outcomes.stream().filter(o -> o instanceof Committed).count();
    }

    /** 커밋은 정확히 1건, 나머지는 정의된 실패(조건 실패 항목 0 또는 충돌)만 허용한다. 예외나 두 번째 커밋은 실패다. */
    private static void assertExactlyOneWinnerAndDefinedLosers(List<Outcome> outcomes, int contenders, String label) {
        assertThat(outcomes).as("%s: one outcome per contender", label).hasSize(contenders);
        assertThat(countCommitted(outcomes)).as("%s: committed outcomes in %s", label, outcomes).isEqualTo(1);
        for (Outcome outcome : outcomes) {
            if (!(outcome instanceof Committed)) {
                assertThat(outcome).as("%s: loser outcome", label).isIn(new ConditionFailed(0), new Conflict());
            }
        }
    }

    /** 표준 출력에 커밋·탈락 수를 남긴다. CI 로그에서 경합이 실제로 일어났는지 확인하는 근거다. */
    private static void report(String label, int committed, int losers) {
        System.out.printf("[real-engine] %s: committed=%d losers=%d%n", label, committed, losers);
    }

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

    /**
     * 실행기를 정리한다. 여기서 던지는 예외가 시험 본문의 원래 실패를 가리지 않도록 예외를 밖으로 내보내지 않는다.
     * 종료되지 않으면 표준 출력에 경고만 남긴다.
     */
    private static void close(ExecutorService pool) {
        pool.shutdownNow();
        try {
            if (!pool.awaitTermination(10, TimeUnit.SECONDS)) {
                System.out.println("[real-engine] WARNING: executor did not terminate within 10s");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static AttributeValue s(String value) {
        return AttributeValue.builder().s(value).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }
}
