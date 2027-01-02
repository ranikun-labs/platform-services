package com.ranikunlabs.platform.foundation.outbox.dynamodb;

import com.ranikunlabs.platform.foundation.dynamo.DynamoTransactions;
import com.ranikunlabs.platform.foundation.outbox.AppendOutcome;
import com.ranikunlabs.platform.foundation.outbox.OutboxEvent;
import com.ranikunlabs.platform.foundation.outbox.OutboxPolicy;
import com.ranikunlabs.platform.foundation.outbox.OutboxRelayPort;
import com.ranikunlabs.platform.foundation.outbox.testkit.OutboxContractSuite;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.ranikunlabs.platform.foundation.outbox.ClaimedEvent;
import org.junit.jupiter.api.Tag;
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
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DynamoDB Local(Testcontainers)에서 Outbox TCK를 돌린다. Docker가 없으면 컨테이너 기동에서 실패한다(건너뛰지 않는다).
 * 테스트마다 새 테이블을 만들어 서로의 임대·기록이 섞이지 않게 한다.
 */
@Tag("real-engine")
class DynamoOutboxContractIntegrationTest extends OutboxContractSuite {

    private static final GenericContainer<?> DYNAMODB =
            new GenericContainer<>(DockerImageName.parse("amazon/dynamodb-local:2.5.2")).withExposedPorts(8000);
    private static final String DUE_INDEX = "outbox-due";
    private static DynamoDbClient client;

    @BeforeAll
    static void start() {
        DYNAMODB.start();
        client = DynamoDbClient.builder()
                .endpointOverride(URI.create("http://" + DYNAMODB.getHost() + ":" + DYNAMODB.getMappedPort(8000)))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
                .build();
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        DYNAMODB.stop();
    }

    @Override
    protected Subject newSubject(OutboxPolicy policy) {
        String table = createTable();
        DynamoOutboxAdapter adapter = adapterOver(table, policy);
        return new Subject() {
            @Override
            public OutboxRelayPort relay() {
                return adapter;
            }

            @Override
            public void appendInTransaction(List<OutboxEvent> events) {
                List<TransactWriteItem> items = new java.util.ArrayList<>();
                events.forEach(e -> adapter.stage(items, e));
                // 결과 해석: ConditionFailed면 중복이므로 전체 거부로 바꾼다.
                DynamoTransactions.Outcome outcome = new DynamoTransactions(client, 0)
                        .execute(items, UUID.randomUUID().toString());
                if (outcome instanceof DynamoTransactions.ConditionFailed) {
                    throw new com.ranikunlabs.platform.foundation.outbox.OutboxConflictException(
                            "eventId already present in transaction");
                }
                if (!(outcome instanceof DynamoTransactions.Committed)) {
                    throw new IllegalStateException("unexpected outcome " + outcome);
                }
            }

            @Override
            public AppendOutcome appendIdempotent(OutboxEvent event) {
                return adapter.appendIdempotent(event);
            }
        };
    }

    private static final Instant NOW = Instant.parse("2026-12-22T00:00:00.000Z");
    private static final OutboxPolicy POLICY =
            new OutboxPolicy(3, List.of(Duration.ofSeconds(10)), Duration.ofSeconds(30));
    private static final int SHARDS = 4;

    /** 새 테이블을 만든다(TCK와 같은 색인 모양). */
    private static String createTable() {
        String table = "outbox-it-" + UUID.randomUUID().toString().replace("-", "");
        client.createTable(CreateTableRequest.builder()
                .tableName(table)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(
                        AttributeDefinition.builder().attributeName("pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("sk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("gsi_pk").attributeType(ScalarAttributeType.S).build(),
                        AttributeDefinition.builder().attributeName("gsi_sk").attributeType(ScalarAttributeType.S).build())
                .keySchema(
                        KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("sk").keyType(KeyType.RANGE).build())
                .globalSecondaryIndexes(GlobalSecondaryIndex.builder()
                        .indexName(DUE_INDEX)
                        .keySchema(
                                KeySchemaElement.builder().attributeName("gsi_pk").keyType(KeyType.HASH).build(),
                                KeySchemaElement.builder().attributeName("gsi_sk").keyType(KeyType.RANGE).build())
                        .projection(Projection.builder().projectionType(ProjectionType.ALL).build())
                        .build())
                .build());
        return table;
    }

    private static DynamoOutboxAdapter adapterOver(String table, OutboxPolicy policy) {
        return new DynamoOutboxAdapter(client, table, DUE_INDEX, SHARDS, policy, new DynamoOutboxAdapter.OutboxObserver() {
            @Override public void itemSkipped(String key, RuntimeException cause) { }
            @Override public void quarantineFailed(String key, RuntimeException cause) { }
            @Override public void pageLimitReached(int pagesRead, int claimedSoFar) { }
            @Override public void claimStopped(RuntimeException cause, int claimedSoFar) { }
        });
    }

    // ---- 격리·복구 회귀 (실제 엔진에서만 조건식이 평가된다) ----------------------------------

    /** 밀리초 없는 due_at으로 복구한 건은 release 뒤 실제로 임대돼야 한다(예전에는 영영 임대되지 않았다). */
    @Test
    void aReleasedItemWithAMillisecondLessDueAtIsClaimedAfterRelease() {
        String table = createTable();
        DynamoOutboxAdapter adapter = adapterOver(table, POLICY);
        putRaw(table, rawItem("Q", 1, dueShard("Q"), false));
        assertThat(adapter.claimDue(NOW, 10, "relay-1")).isEmpty(); // 손상 항목은 격리된다

        // 운영자가 원본을 채우고 due_at을 밀리초 없이 적는다.
        client.updateItem(UpdateItemRequest.builder()
                .tableName(table)
                .key(keyOf("Q"))
                .updateExpression("SET #p = :p, #d = :d")
                .expressionAttributeNames(Map.of("#p", "payload", "#d", "due_at"))
                .expressionAttributeValues(Map.of(":p", s("{}"), ":d", s("2026-12-21T23:00:01Z")))
                .build());

        assertThat(adapter.releaseQuarantined("Q")).isTrue();
        assertThat(adapter.claimDue(NOW, 10, "relay-1")).extracting(ClaimedEvent::eventId).containsExactly("Q");
    }

    /** 손상 항목은 격리되고, 같은 샤드의 뒤 정상 건은 한 호출 안에서 임대된다. */
    @Test
    void aCorruptItemIsQuarantinedAndTheHealthyItemBehindItIsLeased() {
        String table = createTable();
        DynamoOutboxAdapter adapter = adapterOver(table, POLICY);
        String shard = dueShard("C");
        putRaw(table, rawItem("C", 1, shard, false));
        putRaw(table, rawItem("H", 2, shard, true));

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 1, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("H");
        assertThat(adapter.listQuarantined(null, 10).keys()).containsExactly("OUTBOX#C");
    }

    /** 실제 GSI에서 격리 목록을 한 건씩 순회한다. */
    @Test
    void quarantinedListingContinuesAcrossRealIndexPages() {
        String table = createTable();
        DynamoOutboxAdapter adapter = adapterOver(table, POLICY);
        putRaw(table, rawItem("Q1", 1, dueShard("Q1"), false));
        putRaw(table, rawItem("Q2", 2, dueShard("Q2"), false));
        assertThat(adapter.claimDue(NOW, 10, "relay-1")).isEmpty();

        DynamoOutboxAdapter.QuarantinedPage first = adapter.listQuarantined(null, 1);
        assertThat(first.keys()).containsExactly("OUTBOX#Q1");
        assertThat(first.nextCursor()).isNotNull();
        DynamoOutboxAdapter.QuarantinedPage second = adapter.listQuarantined(first.nextCursor(), 1);
        assertThat(second.keys()).containsExactly("OUTBOX#Q2");
        if (second.nextCursor() != null) {
            DynamoOutboxAdapter.QuarantinedPage end = adapter.listQuarantined(second.nextCursor(), 1);
            assertThat(end.keys()).isEmpty();
            assertThat(end.nextCursor()).isNull();
        }
    }

    /** 같은 샤드 앞쪽의 임대 불가 항목(모르는 상태값) 30건 뒤의 정상 건도 실제 색인 페이지를 넘어 한 호출 안에서 임대된다. */
    @Test
    void thirtyUnclaimableItemsInFrontOfAHealthyItemDoNotHideItFromTheSameShard() {
        String table = createTable();
        DynamoOutboxAdapter adapter = adapterOver(table, POLICY);
        String shard = "DUE#0";
        for (int i = 1; i <= 30; i++) {
            Map<String, AttributeValue> item = rawItem("U" + i, i, shard, true);
            item.put("status", s("FUTURE_STATUS"));
            putRaw(table, item);
        }
        putRaw(table, rawItem("H", 31, shard, true));

        List<ClaimedEvent> claimed = adapter.claimDue(NOW, 1, "relay-1");

        assertThat(claimed).extracting(ClaimedEvent::eventId).containsExactly("H");
    }

    private static String dueShard(String eventId) {
        return "DUE#" + Math.floorMod(eventId.hashCode(), SHARDS);
    }

    private static Map<String, AttributeValue> rawItem(String id, int index, String shard, boolean withPayload) {
        String due = String.format("2026-12-21T23:00:%02d.000Z", index);
        Map<String, AttributeValue> item = new HashMap<>();
        item.put("pk", s("OUTBOX#" + id));
        item.put("sk", s("META"));
        item.put("event_id", s(id));
        item.put("event_type", s("notification.requested"));
        item.put("partition_key", s("account-1"));
        if (withPayload) {
            item.put("payload", s("{}"));
        }
        item.put("created_at", s("2026-12-21T23:00:00.000Z"));
        item.put("status", s("PENDING"));
        item.put("attempt", n(0));
        item.put("fence", n(0));
        item.put("due_at", s(due));
        item.put("gsi_pk", s(shard));
        item.put("gsi_sk", s(due + "#" + id));
        return item;
    }

    private static void putRaw(String table, Map<String, AttributeValue> item) {
        client.putItem(PutItemRequest.builder().tableName(table).item(item).build());
    }

    private static Map<String, AttributeValue> keyOf(String id) {
        return Map.of("pk", s("OUTBOX#" + id), "sk", s("META"));
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
