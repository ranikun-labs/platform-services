package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.OAuthStatePort;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ReturnValue;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link OAuthStatePort}의 DynamoDB 구현(RPL-557). 항목: pk {@code OAUTHSTATE#<sha256(state)>}, sk {@code STATE}, ttl = 만료 시각.
 * consume은 조건부 DeleteItem(ALL_OLD)이라 같은 state는 한 번만 성공한다. 기존 identity 테이블을 재사용하고 새 테이블을 만들지 않는다.
 */
public class DynamoOAuthStateAdapter implements OAuthStatePort {

    static final String PREFIX = "OAUTHSTATE#";
    static final String SORT = "STATE";

    private final DynamoDbClient dynamo;
    private final String identityTable;

    public DynamoOAuthStateAdapter(DynamoDbClient dynamo, String identityTable) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
    }

    @Override
    public void save(String stateHash, OAuthState state) {
        try {
            Map<String, AttributeValue> item = new java.util.HashMap<>();
            item.put("pk", s(PREFIX + stateHash));
            item.put("sk", s(SORT));
            item.put("codeVerifier", s(state.codeVerifier()));
            item.put("nonce", s(state.nonce()));
            // 동의 진입값은 웹 로그인 진입에서 없다. 없는 속성은 쓰지 않는다.
            putIfPresent(item, "consentClientId", state.consentClientId());
            putIfPresent(item, "interactionUid", state.interactionUid());
            putIfPresent(item, "bindingHash", state.bindingHash());
            putIfPresent(item, "scope", state.scope());
            item.put("bindingCookieHash", s(state.bindingCookieHash()));
            item.put("expiresAt", n(state.expiresAt()));
            item.put("ttl", n(state.expiresAt()));
            dynamo.putItem(PutItemRequest.builder().tableName(identityTable).item(item)
                    .conditionExpression("attribute_not_exists(#pk)")
                    .expressionAttributeNames(Map.of("#pk", "pk")).build());
        } catch (ConditionalCheckFailedException duplicate) {
            throw new AccountStatusStoreException("oauth state key collided", duplicate);
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("oauth state write failed", failure);
        }
    }

    @Override
    public Optional<OAuthState> consume(String stateHash, long now) {
        try {
            var response = dynamo.deleteItem(DeleteItemRequest.builder().tableName(identityTable)
                    .key(Map.of("pk", s(PREFIX + stateHash), "sk", s(SORT)))
                    .conditionExpression("attribute_exists(#pk) AND #exp > :now")
                    .expressionAttributeNames(Map.of("#pk", "pk", "#exp", "expiresAt"))
                    .expressionAttributeValues(Map.of(":now", n(now)))
                    .returnValues(ReturnValue.ALL_OLD).build());
            Map<String, AttributeValue> old = response.attributes();
            if (old == null || old.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new OAuthState(
                    old.get("codeVerifier").s(), old.get("nonce").s(), text(old, "consentClientId"),
                    text(old, "interactionUid"), text(old, "bindingHash"), text(old, "scope"),
                    old.get("bindingCookieHash").s(), Long.parseLong(old.get("expiresAt").n())));
        } catch (ConditionalCheckFailedException gone) {
            return Optional.empty();
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("oauth state consume failed", failure);
        } catch (RuntimeException malformed) {
            throw new AccountStatusStoreException("oauth state row is malformed", malformed);
        }
    }

    private static void putIfPresent(Map<String, AttributeValue> item, String name, String value) {
        if (value != null) {
            item.put(name, AttributeValue.builder().s(value).build());
        }
    }

    private static String text(Map<String, AttributeValue> item, String name) {
        AttributeValue value = item.get(name);
        return value == null ? null : value.s();
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
