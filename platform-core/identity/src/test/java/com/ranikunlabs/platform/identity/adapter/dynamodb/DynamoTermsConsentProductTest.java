package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsentPort.Stored;
import com.ranikunlabs.platform.identity.core.Product;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 규칙: 동의 기록은 제품마다 따로이고, Dev AI의 키와 필드는 제품이 생기기 전과 같다(부록 O.6, R.5). */
class DynamoTermsConsentProductTest {

    private static final String IDENTITY = "identity";

    private final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk")));
    private final DynamoTermsConsent consents = new DynamoTermsConsent(db, IDENTITY);
    private final UUID account = UUID.randomUUID();

    @Test
    void theSameVersionNameIsStoredAndReadPerProduct() {
        write(new TermsConsent(Product.DEV_HARNESS, "1.0", "1.0", TermsConsent.EMAIL, true, null, 5));
        assertThat(find(Product.DEV_HARNESS)).containsExactly(new Stored("1.0", true));
        assertThat(find(Product.FINANCE_HARNESS)).isEmpty();

        write(new TermsConsent(Product.FINANCE_HARNESS, "1.0", "1.0", TermsConsent.EMAIL, false, null, 6));

        assertThat(find(Product.FINANCE_HARNESS)).containsExactly(new Stored("1.0", false));
        assertThat(db.items(IDENTITY)).extracting(item -> item.get("sk").s())
                .containsExactlyInAnyOrder("CONSENT_TERMS#1.0", "CONSENT_TERMS#FINANCE_HARNESS#1.0");
    }

    @Test
    void onlyAConsentThatConfirmsTheAgeOutsideDevAiKeepsTheMinimumAge() {
        write(new TermsConsent(Product.DEV_HARNESS, "1.0", "1.0", TermsConsent.EMAIL, true, null, 5));
        write(new TermsConsent(Product.FINANCE_HARNESS, "1.0", "1.0", TermsConsent.EMAIL, false, null, 6));
        write(new TermsConsent(Product.FINANCE_HARNESS, "2.0", "1.0", TermsConsent.EMAIL, true, 99, 7));

        assertThat(row("CONSENT_TERMS#1.0"))
                .containsOnlyKeys("pk", "sk", "agreedAt", "privacyNoticeVersion", "channel", "ageConfirmedAt");
        assertThat(row("CONSENT_TERMS#FINANCE_HARNESS#1.0"))
                .containsOnlyKeys("pk", "sk", "agreedAt", "privacyNoticeVersion", "channel");
        assertThat(row("CONSENT_TERMS#FINANCE_HARNESS#2.0").get("ageMinimum").n()).isEqualTo("99");
    }

    @Test
    void theProductIsRequiredAndMustBeSupported() {
        assertThatThrownBy(() -> new TermsConsent(null, "1.0", "1.0", "email", false, null, 5))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new TermsConsent(Product.CARELOG, "1.0", "1.0", "email", false, null, 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TermsConsent(Product.DEV_HARNESS, "1.0", "1.0", "email", true, 99, 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TermsConsent(Product.FINANCE_HARNESS, "1.0", "1.0", "email", true, null, 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> find(Product.CARELOG)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> find(null)).isInstanceOf(NullPointerException.class);
    }

    private List<Stored> find(Product product) {
        return consents.find(product, account, List.of("1.0"));
    }

    private void write(TermsConsent consent) {
        db.transactWriteItems(b -> b.transactItems(DynamoTermsConsent.put(IDENTITY, account, consent)));
    }

    private Map<String, AttributeValue> row(String sk) {
        return db.items(IDENTITY).stream().filter(item -> sk.equals(item.get("sk").s())).findFirst().orElseThrow();
    }
}
