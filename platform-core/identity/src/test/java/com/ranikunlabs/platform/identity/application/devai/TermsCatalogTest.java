package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.core.TermsCatalog;
import com.ranikunlabs.platform.identity.core.TermsCatalog.Check;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TermsCatalogTest {

    private static final TermsCatalog TERMS = TermsCatalog.parse(
            "1.0|2026-01-01|reagree;1.1|2026-02-01|notice;2.0|2026-03-01|reagree;2.1|2026-04-01|notice", "1.0");

    private static Instant kst(String date) {
        return Instant.parse(date + "T00:00:00+09:00");
    }

    @Test
    void theCurrentVersionStartsAtMidnightInKoreaOnItsEffectiveDate() {
        assertThat(TERMS.current(kst("2026-01-01").minusSeconds(1))).isEmpty();
        assertThat(TERMS.current(kst("2026-01-01")).orElseThrow().version()).isEqualTo("1.0");
        assertThat(TERMS.current(kst("2026-02-01").minusSeconds(1)).orElseThrow().version()).isEqualTo("1.0");
        assertThat(TERMS.current(kst("2026-02-01")).orElseThrow().version()).isEqualTo("1.1");
    }

    @Test
    void consentStaysValidUntilAChangeThatNeedsReagreementTakesEffect() {
        assertThat(TERMS.stillValid(kst("2026-02-10"))).extracting(TermsCatalog.Version::version).containsExactly("1.0", "1.1");
        assertThat(TERMS.stillValid(kst("2026-03-01"))).extracting(TermsCatalog.Version::version).containsExactly("2.0");
        assertThat(TERMS.stillValid(kst("2026-04-01"))).extracting(TermsCatalog.Version::version).containsExactly("2.0", "2.1");
    }

    @Test
    void bothConfirmationsAndTheCurrentVersionAreRequired() {
        Instant now = kst("2026-02-10");
        assertThat(TERMS.check(true, true, "1.1", now)).isEqualTo(Check.ACCEPTED);
        assertThat(TERMS.check(false, true, "1.1", now)).isEqualTo(Check.CONSENT_REQUIRED);
        assertThat(TERMS.check(true, false, "1.1", now)).isEqualTo(Check.CONSENT_REQUIRED);
        for (String other : new String[] {"1.0", "2.0", "9", "", null}) {
            assertThat(TERMS.check(true, true, other, now)).isEqualTo(Check.TERMS_CHANGED);
        }
        assertThat(TERMS.check(true, true, "1.0", kst("2025-12-31"))).isEqualTo(Check.UNAVAILABLE);
        assertThat(TermsCatalog.EMPTY.check(true, true, "1.0", now)).isEqualTo(Check.UNAVAILABLE);
    }

    @Test
    void aSignupAlsoNeedsTheShownNoticeVersionToMatchTheConfiguredOne() {
        Instant now = kst("2026-02-10");
        assertThat(TERMS.checkSignup(true, true, "1.1", "1.0", now)).isEqualTo(Check.ACCEPTED);
        assertThat(TERMS.checkSignup(true, true, "1.1", "1.1", now)).isEqualTo(Check.TERMS_CHANGED);
        assertThat(TERMS.checkSignup(true, true, "1.0", "1.0", now)).isEqualTo(Check.TERMS_CHANGED);
        assertThat(TERMS.checkSignup(false, true, "1.1", "1.1", now)).isEqualTo(Check.CONSENT_REQUIRED);
        assertThat(TERMS.checkSignup(true, true, "1.1", "1.0", kst("2025-12-31"))).isEqualTo(Check.UNAVAILABLE);
        // 재동의 경로의 판정은 고지 버전을 보지 않는다.
        assertThat(TERMS.check(true, true, "1.1", now)).isEqualTo(Check.ACCEPTED);
    }

    @Test
    void malformedSettingsAreRefusedAtStartup() {
        assertThat(TermsCatalog.parse(null, " ").isEmpty()).isTrue();
        for (String bad : new String[] {"1.0", "1.0|2026-01-01", "1.0|2026-02-30|reagree", "1.0|2026-01-01|yes", "|2026-01-01|reagree",
                "1.0|2026-01-01|reagree;", "1.0|2026-01-01|reagree;1.0|2026-02-01|notice", "1.1|2026-02-01|reagree;1.0|2026-01-01|notice",
                "a b|2026-01-01|reagree"}) {
            assertThatThrownBy(() -> TermsCatalog.parse(bad, "1.0")).as(bad).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> TermsCatalog.parse("1.0|2026-01-01|reagree", "")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> TermsCatalog.parse("", "1.0")).isInstanceOf(IllegalStateException.class);
    }
}
