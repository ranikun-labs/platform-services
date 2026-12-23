package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 동의 기록 행(부록 O.6). 키: {@code pk = ACCT#<accountId>}, {@code sk = CONSENT_TERMS#<약관 버전>}.
 * 버전마다 한 행이고 덮어쓰지 않는다. 자동 만료(ttl)가 없으므로 계정 삭제 도구가 이 접두를 지워야 한다.
 */
final class DynamoTermsConsent {

    /** 계정 삭제 도구와 맞춘 접두. 바꾸면 도구도 함께 바꿔야 한다. */
    static final String SK_PREFIX = "CONSENT_TERMS#";
    static final String AGE_CONFIRMED_AT = "ageConfirmedAt";

    private DynamoTermsConsent() {
    }

    static Map<String, AttributeValue> key(UUID accountId, String version) {
        return Map.of("pk", s("ACCT#" + accountId), "sk", s(SK_PREFIX + version));
    }

    static TransactWriteItem put(String identityTable, UUID accountId, TermsConsent consent) {
        Map<String, AttributeValue> item = new HashMap<>(key(accountId, consent.termsVersion()));
        item.put("agreedAt", n(consent.at()));
        item.put("privacyNoticeVersion", s(consent.privacyNoticeVersion()));
        item.put("channel", s(consent.channel()));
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
