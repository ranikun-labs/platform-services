package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 고지 버전 필드의 형식 규칙(RPL-673). */
class DevAiAgreementBodyTest {

    private static Map<String, Object> base() {
        Map<String, Object> body = new HashMap<>();
        body.put("ageConfirmed", true);
        body.put("termsAgreed", true);
        body.put("termsVersion", "1.0");
        return body;
    }

    @Test
    void anAbsentFieldMeansTheLegacyOneZero() {
        assertThat(DevAiAgreementBody.from(base()).privacyNoticeVersion()).isEqualTo(TermsCatalog.LEGACY_SHOWN_NOTICE_VERSION);
        assertThat(TermsCatalog.LEGACY_SHOWN_NOTICE_VERSION).isEqualTo("1.0");
    }

    @Test
    void aStringIsKept() {
        Map<String, Object> body = base();
        body.put("privacyNoticeVersion", "1.1");
        assertThat(DevAiAgreementBody.from(body).privacyNoticeVersion()).isEqualTo("1.1");
    }

    @Test
    void aNonStringOrNullIsAFormatError() {
        for (Object bad : new Object[] {null, 1.1, Boolean.TRUE, java.util.List.of("1.1")}) {
            Map<String, Object> body = base();
            body.put("privacyNoticeVersion", bad);
            assertThatThrownBy(() -> DevAiAgreementBody.from(body)).as(String.valueOf(bad))
                    .isInstanceOf(DevAiAuthController.InvalidBodyException.class);
        }
    }

    @Test
    void theFieldIsAKnownAgreementField() {
        assertThat(DevAiAgreementBody.FIELDS).contains("privacyNoticeVersion");
    }
}
