package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.adapter.devai.LegalPolicyFile;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 가입 동의 기록의 해시(RPL-393). 카탈로그 방식은 서버 목록 값을, 기존 방식은 해시 없음을 남긴다. */
class DevAiSignupConsentHashTest {

    private static final String H1 = "a".repeat(64);
    private static final String H3 = "c".repeat(64);
    private static final String CATALOG = "{\"documents\":["
            + "{\"type\":\"terms\",\"version\":\"1.0\",\"effectiveAt\":\"2026-01-01T00:00:00+09:00\",\"reagree\":true,\"sha256\":\"" + H1 + "\"},"
            + "{\"type\":\"privacy\",\"version\":\"1.1\",\"effectiveAt\":\"2026-01-01T00:00:00+09:00\",\"reagree\":false,\"sha256\":\"" + H3 + "\"}"
            + "]}";

    private final List<NewPasswordAccount> attempts = new ArrayList<>();

    private DevAiSignupService service(TermsCatalog terms) {
        AccountRegistrationPort registration = account -> {
            attempts.add(account);
            return new AccountRegistrationPort.Registered(UUID.randomUUID());
        };
        Clock clock = Clock.fixed(Instant.parse("2026-02-01T00:00:00Z"), ZoneOffset.UTC);
        return new DevAiSignupService(registration, password -> "hashed", mock(VerificationCodeSender.class), terms, clock,
                email -> true, new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()));
    }

    @Test
    void catalogModeRecordsTheServerHashesOfTheVersionsShown() {
        TermsCatalog terms = TermsCatalog.of("catalog", "catalog", () -> LegalPolicyFile.parse(CATALOG));
        var result = service(terms).signupWithEmail("hash@example.com", "correct-horse",
                new DevAiSignupService.Agreement(true, true, "1.0", "1.1"));

        assertThat(result).isInstanceOf(DevAiSignupService.EmailSignupAccepted.class);
        var consent = attempts.get(0).consent();
        assertThat(consent.termsVersion()).isEqualTo("1.0");
        assertThat(consent.privacyNoticeVersion()).isEqualTo("1.1");
        assertThat(consent.termsSha256()).isEqualTo(H1);
        assertThat(consent.privacyNoticeSha256()).isEqualTo(H3);
    }

    @Test
    void existingModeRecordsNoHashes() {
        TermsCatalog terms = TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0");
        service(terms).signupWithEmail("legacy@example.com", "correct-horse",
                new DevAiSignupService.Agreement(true, true, "1.0", "1.0"));

        var consent = attempts.get(0).consent();
        assertThat(consent.termsSha256()).isNull();
        assertThat(consent.privacyNoticeSha256()).isNull();
    }
}
