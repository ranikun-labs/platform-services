package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsentPort;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 동의 기록 행의 해시(RPL-393): 카탈로그 방식의 새 행만 해시를 가지고, 기존 행은 해시 없이도 읽힌다. */
class DynamoTermsConsentLegalHashTest {

    private static final String TABLE = "identity";
    private static final String H1 = "a".repeat(64);
    private static final String H2 = "b".repeat(64);

    @Test
    void newRowsInCatalogModeCarryTheServerDocumentHashes() {
        UUID account = UUID.randomUUID();
        TransactWriteItem write = DynamoTermsConsent.put(TABLE, account,
                new TermsConsent("1.1", "1.2", TermsConsent.EMAIL, true, 1_800_000_000L, H1, H2));
        Map<String, AttributeValue> item = write.put().item();
        assertThat(item.get("termsSha256").s()).isEqualTo(H1);
        assertThat(item.get("privacyNoticeSha256").s()).isEqualTo(H2);
        assertThat(item.get("privacyNoticeVersion").s()).isEqualTo("1.2");
        assertThat(item.get("pk").s()).isEqualTo("ACCT#" + account);
        assertThat(item.get("sk").s()).isEqualTo("CONSENT_TERMS#1.1");
    }

    @Test
    void existingFormRowsDoNotGainHashAttributes() {
        TransactWriteItem write = DynamoTermsConsent.put(TABLE, UUID.randomUUID(),
                new TermsConsent("1.0", "1.0", TermsConsent.GOOGLE, false, 1_800_000_000L));
        Map<String, AttributeValue> item = write.put().item();
        assertThat(item).doesNotContainKeys("termsSha256", "privacyNoticeSha256");
        assertThat(item).containsKeys("agreedAt", "privacyNoticeVersion", "channel");
    }

    @Test
    void rowsWithoutHashAreStillReadNormally() {
        DynamoDbClient dynamo = mock(DynamoDbClient.class);
        UUID account = UUID.randomUUID();
        // 해시가 없는 옛 행과 나이 확인이 있는 행을 함께 읽는다.
        when(dynamo.getItem(any(software.amazon.awssdk.services.dynamodb.model.GetItemRequest.class)))
                .thenReturn(GetItemResponse.builder().item(Map.of(
                        "pk", AttributeValue.builder().s("ACCT#" + account).build(),
                        "sk", AttributeValue.builder().s("CONSENT_TERMS#1.0").build(),
                        "agreedAt", AttributeValue.builder().n("1800000000").build())).build())
                .thenReturn(GetItemResponse.builder().build());
        TermsConsentPort consents = new DynamoTermsConsent(dynamo, TABLE);
        List<TermsConsentPort.Stored> found = consents.find(account, List.of("1.0", "1.1"));
        assertThat(found).containsExactly(new TermsConsentPort.Stored("1.0", false));
    }
}
