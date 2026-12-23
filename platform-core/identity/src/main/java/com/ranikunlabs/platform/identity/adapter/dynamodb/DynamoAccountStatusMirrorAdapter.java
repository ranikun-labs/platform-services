package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException.Reason;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * DynamoDB adapter for the {@code account-status} mirror (contract §17.2.a). Every write is a single
 * item operation with a condition, and no write sets a {@code ttl} attribute. Reads are ConsistentRead.
 * Storage failures become {@link AccountStatusStoreException}. A failed condition becomes
 * {@code false}.
 */
public class DynamoAccountStatusMirrorAdapter implements AccountStatusMirrorPort {

    static final String KEY = "accountId";
    private static final String STATUS = "accountStatus";
    private static final String VERSION = "version";
    private static final String REVOKED_AFTER = "revokedAfter";
    private static final String MCP_REVOKED_AFTER = "mcpRevokedAfter";
    private static final String UPDATED_AT = "updatedAt";
    /** Dev AI eligibility copy (contract §3.10, §17.2.a). Only the dev AI write path sets it. */
    private static final String DEV_AI_ACCESS = "devAiAccess";

    private final DynamoDbClient dynamo;
    private final String tableName;
    private final Clock clock;

    public DynamoAccountStatusMirrorAdapter(DynamoDbClient dynamo, String tableName, Clock clock) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.tableName = Objects.requireNonNull(tableName);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public Optional<AccountStatusMirror> read(UUID accountId) {
        Map<String, AttributeValue> item;
        try {
            item = dynamo.getItem(GetItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(KEY, s(accountId)))
                    .consistentRead(true)
                    .build()).item();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException(Reason.STATUS_TABLE, "account-status read failed", failure);
        }
        if (item == null || item.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new AccountStatusMirror(
                    AccountStatus.valueOf(item.get(STATUS).s()),
                    Long.parseLong(item.get(VERSION).n()),
                    optionalNumber(item, REVOKED_AFTER),
                    optionalNumber(item, MCP_REVOKED_AFTER),
                    optionalString(item, DEV_AI_ACCESS)));
        } catch (RuntimeException malformed) {
            // Unknown status or missing attribute: unusable data is treated as a storage failure (fail-closed).
            throw new AccountStatusStoreException(Reason.MALFORMED_ITEM, "account-status item is malformed", malformed);
        }
    }

    @Override
    public boolean createIfAbsent(UUID accountId, AccountStatusMirror next) {
        Map<String, AttributeValue> item = new HashMap<>();
        item.put(KEY, s(accountId));
        item.put(STATUS, AttributeValue.builder().s(next.status().name()).build());
        item.put(VERSION, n(next.version()));
        if (next.revokedAfter() != null) {
            item.put(REVOKED_AFTER, n(next.revokedAfter()));
        }
        if (next.mcpRevokedAfter() != null) {
            item.put(MCP_REVOKED_AFTER, n(next.mcpRevokedAfter()));
        }
        item.put(UPDATED_AT, n(clock.instant().getEpochSecond()));
        try {
            dynamo.putItem(PutItemRequest.builder()
                    .tableName(tableName)
                    .item(item)
                    .conditionExpression("attribute_not_exists(#k)")
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(Map.of("#k", KEY)))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException conflict) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("account-status create failed", failure);
        }
    }

    @Override
    public boolean replaceIfUnchanged(UUID accountId, AccountStatusMirror expected, AccountStatusMirror next) {
        Map<String, String> names = new HashMap<>(Map.of(
                "#s", STATUS, "#v", VERSION, "#ra", REVOKED_AFTER, "#mra", MCP_REVOKED_AFTER, "#u", UPDATED_AT,
                "#um", DynamoAccountStatusStoreAdapter.UPDATED_AT_MICROS));
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":status", AttributeValue.builder().s(next.status().name()).build());
        values.put(":newV", n(next.version()));
        values.put(":newRA", n(next.revokedAfter()));
        values.put(":newMRA", n(next.mcpRevokedAfter()));
        values.put(":now", n(clock.instant().getEpochSecond()));
        values.put(":readV", n(expected.version()));

        String condition = "#v = :readV AND " + markerCondition("#ra", ":readRA", expected.revokedAfter(), values)
                + " AND " + markerCondition("#mra", ":readMRA", expected.mcpRevokedAfter(), values);
        String update = "REMOVE #um SET #s = :status, #v = :newV, #ra = :newRA, #mra = :newMRA, #u = :now";
        if (next.devAiAccess() != null) {
            // Written in the same single conditional UpdateItem only when the writer sets it (O-6 (c): REVOKED).
            names.put("#d", DEV_AI_ACCESS);
            values.put(":newD", AttributeValue.builder().s(next.devAiAccess()).build());
            update += ", #d = :newD";
        }

        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(KEY, s(accountId)))
                    .updateExpression(update)
                    .conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException conflict) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("account-status conditional update failed", failure);
        }
    }

    @Override
    public boolean activateIfSuspended(UUID accountId, long readVersion, long nextVersion) {
        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(KEY, s(accountId)))
                    .updateExpression("REMOVE #um SET #s = :active, #v = :nextV, #u = :now")
                    .conditionExpression("#s = :suspended AND #v = :readV")
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(Map.of("#s", STATUS, "#v", VERSION, "#u", UPDATED_AT, "#um", DynamoAccountStatusStoreAdapter.UPDATED_AT_MICROS)))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(Map.of(
                            ":active", AttributeValue.builder().s(AccountStatus.ACTIVE.name()).build(),
                            ":suspended", AttributeValue.builder().s(AccountStatus.SUSPENDED.name()).build(),
                            ":readV", n(readVersion),
                            ":nextV", n(nextVersion),
                            ":now", n(clock.instant().getEpochSecond()))))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException mismatch) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("account-status activate failed", failure);
        }
    }

    @Override
    public boolean replaceDevAiIfUnchanged(
            UUID accountId,
            AccountStatusMirror expected,
            String nextDevAiAccess,
            long nextVersion,
            Long nextMcpRevokedAfter
    ) {
        Map<String, String> names = new HashMap<>(Map.of(
                "#d", DEV_AI_ACCESS, "#v", VERSION, "#s", STATUS,
                "#ra", REVOKED_AFTER, "#mra", MCP_REVOKED_AFTER, "#u", UPDATED_AT,
                "#um", DynamoAccountStatusStoreAdapter.UPDATED_AT_MICROS));
        Map<String, AttributeValue> values = new HashMap<>();
        values.put(":dev", AttributeValue.builder().s(nextDevAiAccess).build());
        values.put(":newV", n(nextVersion));
        values.put(":expStatus", AttributeValue.builder().s(expected.status().name()).build());
        values.put(":readV", n(expected.version()));
        values.put(":now", n(clock.instant().getEpochSecond()));

        String update = "REMOVE #um SET #d = :dev, #v = :newV, #u = :now";
        if (nextMcpRevokedAfter != null) {
            values.put(":newMRA", n(nextMcpRevokedAfter));
            update += ", #mra = :newMRA";
        }
        String condition = "#v = :readV AND #s = :expStatus AND "
                + markerCondition("#ra", ":readRA", expected.revokedAfter(), values)
                + " AND " + markerCondition("#mra", ":readMRA", expected.mcpRevokedAfter(), values);

        try {
            dynamo.updateItem(UpdateItemRequest.builder()
                    .tableName(tableName)
                    .key(Map.of(KEY, s(accountId)))
                    .updateExpression(update)
                    .conditionExpression(condition)
                    .expressionAttributeNames(DynamoRequestMaps.nullIfEmpty(names))
                    .expressionAttributeValues(DynamoRequestMaps.nullIfEmpty(values))
                    .build());
            return true;
        } catch (ConditionalCheckFailedException conflict) {
            return false;
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("account-status dev AI update failed", failure);
        }
    }

    private static String optionalString(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    /** Absent expected marker means {@code attribute_not_exists}; otherwise the stored value must match. */
    private static String markerCondition(String name, String placeholder, Long expected, Map<String, AttributeValue> values) {
        if (expected == null) {
            return "attribute_not_exists(" + name + ")";
        }
        values.put(placeholder, n(expected));
        return "(attribute_not_exists(" + name + ") OR " + name + " = " + placeholder + ")";
    }

    private static Long optionalNumber(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : Long.parseLong(value.n());
    }

    private static AttributeValue s(UUID accountId) {
        return AttributeValue.builder().s(accountId.toString()).build();
    }

    private static AttributeValue n(long value) {
        return AttributeValue.builder().n(Long.toString(value)).build();
    }

    private static AttributeValue n(Long value) {
        return AttributeValue.builder().n(value.toString()).build();
    }
}
