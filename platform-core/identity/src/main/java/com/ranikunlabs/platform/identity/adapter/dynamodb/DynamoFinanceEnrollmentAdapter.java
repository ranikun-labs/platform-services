package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.FinanceReferenceEnrollmentPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException.Reason;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Finance 이용 자격 읽기(인증 계약 부록 M.2, RPL-564). 항목: pk {@code ACCT#<accountId>}, sk {@code ENT#FINANCE_HARNESS}.
 *
 * <p>{@code state}가 정확히 {@code GRANTED}일 때만 참이다. 항목 없음, 속성 없음, 회수, 모르는 값은 모두 거짓이다. ConsistentRead로
 * 읽고, 읽지 못하면 {@link AccountStatusStoreException}으로 끝낸다. 계정 상태는 여기서 보지 않는다(호출하는 구성이 함께 확인한다).
 * 이 클래스는 자격을 쓰지 않는다.
 */
public class DynamoFinanceEnrollmentAdapter implements FinanceReferenceEnrollmentPort {

    static final String ENTITLEMENT_SK = "ENT#FINANCE_HARNESS";

    private final DynamoDbClient dynamo;
    private final String identityTable;

    public DynamoFinanceEnrollmentAdapter(DynamoDbClient dynamo, String identityTable) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
    }

    @Override
    public boolean isFinanceEnrolled(UUID accountId) {
        try {
            AttributeValue state = dynamo.getItem(GetItemRequest.builder()
                    .tableName(identityTable)
                    .key(Map.of("pk", AttributeValue.fromS("ACCT#" + accountId), "sk", AttributeValue.fromS(ENTITLEMENT_SK)))
                    .consistentRead(true)
                    .build()).item().get("state");
            return state != null && "GRANTED".equals(state.s());
        } catch (SdkException failure) {
            throw new AccountStatusStoreException(Reason.IDENTITY_TABLE, "finance entitlement read failed", failure);
        }
    }
}
