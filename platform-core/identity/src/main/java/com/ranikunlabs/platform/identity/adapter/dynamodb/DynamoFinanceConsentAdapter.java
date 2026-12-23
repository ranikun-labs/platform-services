package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.FinanceConsentWritePort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException.Reason;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.core.Product;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * {@link FinanceConsentWritePort}의 DynamoDB 구현(RPL-559).
 *
 * <p>한 Transact의 항목 순서(고정): [0] 계정이 ACTIVE [1] Finance 자격이 GRANTED [2] 같은 버전의 동의가 없을 때만 쓰기.
 * 앞선 항목의 실패가 우선한다. 그래서 동의가 이미 있어도 자격이 회수됐으면 거절이다.
 */
public class DynamoFinanceConsentAdapter implements FinanceConsentWritePort {

    private static final int CONSENT_INDEX = 2;

    private final String identityTable;
    private final String accountStatusTable;
    private final DynamoTransactions transactions;

    public DynamoFinanceConsentAdapter(DynamoDbClient dynamo, String identityTable, String accountStatusTable,
                                       long conflictRetryDelayMillis) {
        this.identityTable = Objects.requireNonNull(identityTable);
        this.accountStatusTable = Objects.requireNonNull(accountStatusTable);
        this.transactions = new DynamoTransactions(dynamo, conflictRetryDelayMillis);
    }

    @Override
    public Result record(UUID accountId, TermsConsent consent) {
        if (consent.product() != Product.FINANCE_HARNESS) {
            throw new IllegalArgumentException("only Finance consents are written here");
        }
        var outcome = transactions.executeWithRetry(List.of(
                DynamoTransactions.check(accountStatusTable, Map.of("accountId", s(accountId.toString())),
                        "#s = :active", Map.of("#s", "accountStatus"), Map.of(":active", s("ACTIVE"))),
                DynamoTransactions.check(identityTable,
                        Map.of("pk", s("ACCT#" + accountId), "sk", s(DynamoFinanceEnrollmentAdapter.ENTITLEMENT_SK)),
                        "#e = :granted", Map.of("#e", "state"), Map.of(":granted", s("GRANTED"))),
                DynamoTermsConsent.put(identityTable, accountId, consent)), SecureTokenGenerator.uuidV4().toString());
        return switch (outcome) {
            case DynamoTransactions.Committed ignored -> Result.RECORDED;
            case DynamoTransactions.ConditionFailed failed when failed.index() == CONSENT_INDEX -> Result.ALREADY_RECORDED;
            case DynamoTransactions.ConditionFailed ignored -> Result.REFUSED;
            case DynamoTransactions.Conflict ignored ->
                    throw new AccountStatusStoreException(Reason.IDENTITY_TABLE, "finance consent write kept conflicting", null);
        };
    }

    private static AttributeValue s(String value) {
        return AttributeValue.fromS(value);
    }
}
