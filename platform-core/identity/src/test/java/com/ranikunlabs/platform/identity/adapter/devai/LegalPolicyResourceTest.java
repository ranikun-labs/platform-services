package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.core.TermsCatalog;
import com.ranikunlabs.platform.identity.core.TermsCatalog.Check;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 실제 리소스 {@code dev-ai-auth/legal-policy.json}(RPL-393)을 카탈로그 방식으로 읽고, 현재 운영 설정
 * {@code 1.0|2026-12-24|reagree}·처리방침 1.2와 같은 판정을 내는지 비교한다. 빈 목록은 기동 거부로 따로 확인한다.
 */
class LegalPolicyResourceTest {

    private static final Instant DEC_29 = Instant.parse("2026-12-29T00:00:00+09:00");
    private static final Instant DEC_24 = Instant.parse("2026-12-24T00:00:00+09:00");
    private static final Instant DEC_30_0000 = Instant.parse("2026-12-30T00:00:00+09:00");
    private static final Instant DEC_30_1659 = Instant.parse("2026-12-30T16:59:59+09:00");
    private static final Instant DEC_30_1700 = Instant.parse("2026-12-30T17:00:00+09:00");
    private static final Instant DEC_31 = Instant.parse("2026-12-31T00:00:00+09:00");

    private static final TermsCatalog CATALOG = TermsCatalog.of("catalog", "catalog", LegalPolicyFile::readResource);
    private static final TermsCatalog CURRENT_SETTING = TermsCatalog.parse("1.0|2026-12-24|reagree", "1.0");

    @Test
    void theRealFileIsReadInCatalogModeWithTheExpectedDocuments() {
        assertThat(CATALOG.isCatalog()).isTrue();
        assertThat(CATALOG.termsSha256("1.0")).contains("e9e5bcc5a9ee07cd5dd7802b8918a33db40eb0beb36b19eb344eb604f1983c0f");
        assertThat(CATALOG.privacySha256("1.0")).contains("251717739ebc0848acff352ae378baba995d41281abf83e043459ec4029c8f33");
        assertThat(CATALOG.privacySha256("1.1")).contains("45693c8aa198ad82eeea5802dd795484cf5ffb2a15e75b61874e3a6b75814cee");
        assertThat(CATALOG.privacySha256("1.2")).contains("dae5dbcb25a45d7ec539c00dbc6b2218d400c0531afc5fecfe9966779bc4e8e5");
    }

    @Test
    void afterThe2026Dec30SeventeenHourTheCurrentVersionsAreTerms10AndPrivacy12() {
        assertThat(CATALOG.current(DEC_31).orElseThrow().version()).isEqualTo("1.0");
        assertThat(CATALOG.privacyCurrent(DEC_31).orElseThrow().version()).isEqualTo("1.2");
        assertThat(CATALOG.privacyCurrent(DEC_30_1700).orElseThrow().version()).isEqualTo("1.2");
        assertThat(CATALOG.privacyCurrent(DEC_30_1659).orElseThrow().version()).isEqualTo("1.1");
        assertThat(CATALOG.privacyCurrent(DEC_30_0000).orElseThrow().version()).isEqualTo("1.1");
        assertThat(CATALOG.privacyCurrent(DEC_29).orElseThrow().version()).isEqualTo("1.0");
        // 처리방침 1.2 전환 순간: 옛 1.1 화면은 409, 1.2 화면은 통과한다.
        assertThat(CATALOG.checkSignup(true, true, "1.0", "1.1", DEC_30_1700)).isEqualTo(Check.TERMS_CHANGED);
        assertThat(CATALOG.checkSignup(true, true, "1.0", "1.2", DEC_30_1700)).isEqualTo(Check.ACCEPTED);
        assertThat(CATALOG.checkSignup(true, true, "1.0", "1.1", DEC_30_1659)).isEqualTo(Check.ACCEPTED);
    }

    @Test
    void termsAndReagreementMatchTheCurrentSettingForEveryInstant() {
        // 약관 시행 시각 이후(12-24 이상)에 대해 현재 운영 설정과 같은 판정·재동의 결과여야 한다.
        for (Instant now : List.of(DEC_24, DEC_29, DEC_30_0000, DEC_30_1659, DEC_30_1700, DEC_31)) {
            assertThat(CATALOG.current(now).map(TermsCatalog.Version::version))
                    .as(now.toString()).isEqualTo(CURRENT_SETTING.current(now).map(TermsCatalog.Version::version));
            assertThat(CATALOG.stillValid(now)).as(now.toString())
                    .extracting(TermsCatalog.Version::version)
                    .isEqualTo(CURRENT_SETTING.stillValid(now).stream().map(TermsCatalog.Version::version).toList());
            assertThat(CATALOG.check(true, true, "1.0", now)).as(now.toString())
                    .isEqualTo(CURRENT_SETTING.check(true, true, "1.0", now));
        }
        // 1.0 재동의 기준: 기존 동의 기록(CONSENT_TERMS#1.0)이 있으면 다시 묻지 않는다. 기준 버전이 1.0 하나라서 목록이 1.0만 남는다.
        assertThat(CATALOG.stillValid(DEC_31)).extracting(TermsCatalog.Version::version).containsExactly("1.0");
        assertThat(CATALOG.current(DEC_31).orElseThrow().reagreementRequired()).isTrue();
    }

    @Test
    void anEmptyFileIsRefusedAtStartupBeforeAnyDocumentIsPublished() {
        assertThatThrownBy(() -> TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse("{\"documents\":[]}")))
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith("platform.identity.dev-ai-auth");
    }
}
