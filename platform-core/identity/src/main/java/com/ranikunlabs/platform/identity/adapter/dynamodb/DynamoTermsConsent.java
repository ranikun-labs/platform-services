package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsentPort;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 동의 기록 행(부록 O.6). 키: {@code pk = ACCT#<accountId>}, {@code sk = CONSENT_TERMS#<약관 버전>}.
 * 버전마다 한 행이고 덮어쓰지 않는다. 자동 만료(ttl)가 없으므로 계정 삭제 도구가 이 접두를 지워야 한다.
 */
public final class DynamoTermsConsent implements TermsConsentPort {

    /** 계정 삭제 도구와 맞춘 접두. 바꾸면 도구도 함께 바꿔야 한다. */
    static final String SK_PREFIX = "CONSENT_TERMS#";
    static final String AGE_CONFIRMED_AT = "ageConfirmedAt";
    static final String TERMS_SHA256 = "termsSha256";
    static final String PRIVACY_SHA256 = "privacyNoticeSha256";

    private final DynamoDbClient dynamo;
    private final String identityTable;

    public DynamoTermsConsent(DynamoDbClient dynamo, String identityTable) {
        this.dynamo = Objects.requireNonNull(dynamo);
        this.identityTable = Objects.requireNonNull(identityTable);
    }

    @Override
    public List<Stored> find(UUID accountId, List<String> versions) {
        List<Stored> found = new ArrayList<>();
        try {
            for (String version : versions) {
                Map<String, AttributeValue> item = dynamo.getItem(GetItemRequest.builder().tableName(identityTable)
                        .key(key(accountId, version)).consistentRead(true).build()).item();
                if (item != null && !item.isEmpty()) {
                    found.add(new Stored(version, item.containsKey(AGE_CONFIRMED_AT)));
                }
            }
        } catch (SdkException failure) {
            throw new AccountStatusStoreException("terms consent read failed", failure);
        }
        return found;
    }

    static Map<String, AttributeValue> key(UUID accountId, String version) {
        return Map.of("pk", s("ACCT#" + accountId), "sk", s(SK_PREFIX + version));
    }

    static TransactWriteItem put(String identityTable, UUID accountId, TermsConsent consent) {
        Map<String, AttributeValue> item = new HashMap<>(key(accountId, consent.termsVersion()));
        item.put("agreedAt", n(consent.at()));
        item.put("privacyNoticeVersion", s(consent.privacyNoticeVersion()));
        item.put("channel", s(consent.channel()));
        // 카탈로그 방식의 새 행만 해시를 가진다. 기존 행은 고치지 않고, 읽는 쪽은 해시를 보지 않는다(RPL-393).
        if (consent.termsSha256() != null) {
            item.put(TERMS_SHA256, s(consent.termsSha256()));
        }
        if (consent.privacyNoticeSha256() != null) {
            item.put(PRIVACY_SHA256, s(consent.privacyNoticeSha256()));
        }
        if (consent.ageConfirmed()) {
            item.put(AGE_CONFIRMED_AT, n(consent.at()));
        }
        return DynamoTransactions.put(identityTable, item, "attribute_not_exists(#pk)", Map.of("#pk", "pk"), Map.of());
    }

    private static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    private static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }
}
