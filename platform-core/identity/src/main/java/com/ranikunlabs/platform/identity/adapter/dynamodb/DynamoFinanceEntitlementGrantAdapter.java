package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.port.FinanceEntitlementGrantPort;
import com.ranikunlabs.platform.identity.application.port.FinanceRevocationHistoryPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link FinanceEntitlementGrantPort}의 DynamoDB 구현(RPL-564).
 *
 * <p>한 Transact의 항목 순서(고정): [0] 계정이 ACTIVE인지 확인 [1] 자격 항목이 없을 때만 GRANTED로 생성 [2] 감사(실행 주체와 사유 포함).
 * 자격 항목이 하나라도 있으면 상태와 상관없이 쓰지 않는다. 항목이 없어도 회수된 적이 없음을 확인했을 때만 쓴다(부록 M.4).
 */
public class DynamoFinanceEntitlementGrantAdapter implements FinanceEntitlementGrantPort {

    /** 새로 부여한 자격의 출처. 이전한 행의 출처(finance-reference)와 구분한다. */
    public static final String GRANT_SOURCE = "operator";
    static final String AUDIT_ACTION = "FINANCE_ENTITLEMENT_GRANT";

    private static final int ACCOUNT_INDEX = 0;
    private static final int ENTITLEMENT_INDEX = 1;

    private final DynamoDbClient dynamo;
    private final String identityTable;
    private final String accountStatusTable;
    private final FinanceRevocationHistoryPort history;
    private final Clock clock;
    private final DynamoTransactions transactions;

    public DynamoFinanceEntitlementGrantAdapter(
            DynamoDbClient dynamo, String identityTable, String accountStatusTable, FinanceRevocationHistoryPort history,
            Clock clock, long conflictRetryDelayMillis) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.history = Objects.requireNonNull(history);
        this.clock = Objects.requireNonNull(clock);
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
    }

    @Override
    public Result grant(UUID accountId, String operator, String reason) {
        // 운영자 회수와 같은 규칙으로 먼저 검사한다. 세션 이름에 이메일이 든 ARN도 감사에 남기지 않는다.
        if (!DevAiAccessService.isValidOperator(operator) || operator.indexOf('@') >= 0) {
            throw new IllegalArgumentException("operator must be a verified principal ARN without an email address");
        }
        String checkedReason = AccountStatusCommandService.checkReason(reason);
        FinanceRevocationHistoryPort.Result revocation = history.check(accountId);
        if (revocation == FinanceRevocationHistoryPort.Result.REVOKED) {
            return Result.REFUSED;
        }
        if (revocation != FinanceRevocationHistoryPort.Result.CONFIRMED_NOT_REVOKED) {
            return Result.HISTORY_UNCONFIRMED;
        }
        String account = "ACCT#" + accountId;
        long now = clock.instant().getEpochSecond();
        List<TransactWriteItem> items = List.of(
                DynamoTransactions.check(accountStatusTable, Map.of("accountId", s(accountId.toString())),
                        "#s = :active", Map.of("#s", "accountStatus"), Map.of(":active", s("ACTIVE"))),
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(account), "sk", s(DynamoFinanceEnrollmentAdapter.ENTITLEMENT_SK),
                                "state", s("GRANTED"), "grantedAt", n(now), "source", s(GRANT_SOURCE)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()),
                DynamoTransactions.put(identityTable, Map.of(
                                "pk", s(account), "sk", s(DynamoAuditKeys.sk(now)), "action", s(AUDIT_ACTION), "at", n(now),
                                "actor", s(operator), "reason", s(checkedReason)),
                        "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of()));
        return switch (transactions.executeWithRetry(items, SecureTokenGenerator.uuidV4().toString())) {
            case DynamoTransactions.Committed ignored -> Result.GRANTED;
            case DynamoTransactions.ConditionFailed failed when failed.index() == ACCOUNT_INDEX -> Result.ACCOUNT_NOT_ACTIVE;
            case DynamoTransactions.ConditionFailed failed when failed.index() == ENTITLEMENT_INDEX -> existing(account);
            case DynamoTransactions.ConditionFailed ignored ->
                    throw new AccountStatusStoreException("finance grant audit key collided", null);
            // 같은 계정의 부여가 겹쳤다. 다른 요청이 끝냈으면 그 결과를 따른다.
            case DynamoTransactions.Conflict ignored -> existing(account);
        };
    }

    private Result existing(String account) {
        Map<String, AttributeValue> item;
        try {
            item = dynamo.getItem(GetItemRequest.builder().tableName(identityTable)
                    .key(Map.of("pk", s(account), "sk", s(DynamoFinanceEnrollmentAdapter.ENTITLEMENT_SK)))
                    .consistentRead(true).build()).item();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("finance entitlement read failed", failure);
        }
        if (item == null || item.isEmpty()) {
            throw new AccountStatusStoreException("finance grant kept conflicting", null);
        }
        return s("GRANTED").equals(item.get("state")) ? Result.ALREADY_GRANTED : Result.REFUSED;
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }

    private static AttributeValue n(long value) {
        return AttributeValue.fromN(Long.toString(value));
    }
}
