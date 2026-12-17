package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort.WriteResult;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 단일 항목 요청(UpdateItem·PutItem) 경로의 빈 식 맵 회귀 시험. Transact 헬퍼 밖의 경로도 실제 엔진과 같은 규칙을 따라야 한다.
 * 가짜 DynamoDB가 빈 names/values를 거부하므로, 이 경로가 빈 맵을 실으면 시험이 실패한다.
 */
class SingleItemExpressionMapsTest {

    private static final String IDENTITY = "identity";
    private static final String STATUS = "acct-status";
    private static final long NOW = 1_800_000_000L;

    private final InMemoryDynamoDb db = new InMemoryDynamoDb(
            Map.of(IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId")));
    private final DynamoAccountStatusStoreAdapter store = new DynamoAccountStatusStoreAdapter(
            db, STATUS, IDENTITY, Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));

    @Test
    void singleUpdateAndPutPathsOmitEmptyMaps() {
        UUID account = UUID.randomUUID();
        db.putRaw(STATUS, Map.of(
                "accountId", s(account.toString()), "accountStatus", s("ACTIVE"),
                "version", n(1), "devAiAccess", s("GRANTED")));

        // 단일 UpdateItem 경로(devAiAccess 회수).
        WriteResult revoked = store.revokeDevAi(account,
                new AccountStatusMirror(AccountStatus.ACTIVE, 1, null, null, "GRANTED"), 2, 0);
        assertThat(revoked).as("revoke=%s", revoked).isEqualTo(WriteResult.COMMITTED);

        // 단일 PutItem 경로(회수 표식 생성), 이어서 같은 표식의 재개방 UpdateItem 경로.
        store.markRevokePending(account);
        store.markRevokePending(account);
        assertThat(db.item(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"))))
                .as("pending marker after reopen").doesNotContainKey("resolvedAt");
    }

    @Test
    void fakeRejectsEmptyValuesOnSingleUpdateLikeTheEngine() {
        assertThatThrownBy(() -> db.updateItem(UpdateItemRequest.builder()
                .tableName(STATUS)
                .key(Map.of("accountId", s(UUID.randomUUID().toString())))
                .updateExpression("SET #v = :v")
                .conditionExpression("attribute_exists(#v)")
                .expressionAttributeNames(Map.of("#v", "version"))
                .expressionAttributeValues(Map.of())
                .build()))
                .isInstanceOf(DynamoDbException.class)
                .hasMessageContaining("ExpressionAttributeValues must not be empty");
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
