package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.RegistrationResult;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 가입 때 화면이 보여 준 개인정보 고지 버전 검사(RPL-673). 불일치면 아무것도 만들지 않는다. */
class DevAiSignupNoticeVersionTest {

    private static final String EMAIL = "notice@example.com";

    private final List<NewPasswordAccount> attempts = new ArrayList<>();
    private final VerificationCodeSender mail = mock(VerificationCodeSender.class);

    private DevAiSignupService service(String configuredNotice, RegistrationResult answer) {
        AccountRegistrationPort registration = account -> {
            attempts.add(account);
            return answer;
        };
        return new DevAiSignupService(registration, password -> "hashed", mail,
                TermsCatalog.parse("1.0|2020-01-01|reagree", configuredNotice), Clock.systemUTC(), email -> true,
                new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()));
    }

    @Test
    void aMatchingShownVersionIsRecordedAsShownInTheConsent() {
        var result = service("1.0", new AccountRegistrationPort.Registered(java.util.UUID.randomUUID()))
                .signupWithEmail(EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0", "1.0"));

        assertThat(result).isInstanceOf(DevAiSignupService.EmailSignupAccepted.class);
        assertThat(attempts).hasSize(1);
        assertThat(attempts.get(0).consent().privacyNoticeVersion()).isEqualTo("1.0");
        assertThat(attempts.get(0).consent().termsVersion()).isEqualTo("1.0");
    }

    @Test
    void theShownVersionIsRecordedNotTheConfiguredOne() {
        // 설정이 1.1이고 화면이 1.1을 보여 준 경우에만 통과한다. 기록은 설정이 아니라 요청으로 보인 값이다.
        service("1.1", new AccountRegistrationPort.Registered(java.util.UUID.randomUUID()))
                .signup("person01", EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0", "1.1"));

        assertThat(attempts).hasSize(1);
        assertThat(attempts.get(0).consent().privacyNoticeVersion()).isEqualTo("1.1");
    }

    @Test
    void aMismatchedShownVersionCreatesNothingAndSendsNoMail() throws Exception {
        var svc = service("1.1", new AccountRegistrationPort.Registered(java.util.UUID.randomUUID()));

        assertThat(svc.signupWithEmail(EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0", "1.0")))
                .isInstanceOf(DevAiSignupService.TermsChanged.class);
        assertThat(svc.signup("person01", EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0", "1.0")))
                .isInstanceOf(DevAiSignupService.TermsChanged.class);

        assertThat(attempts).isEmpty();
        // prepare()는 클라이언트 준비일 뿐 발송이 아니다(응답 시간을 맞추려고 결과 전에 호출한다). 발송·안내는 0건이다.
        verify(mail, never()).send(any(), any(), anyLong());
        verify(mail, never()).notifyRegistrationNotCreated(any());
    }

    @Test
    void aMissingFieldIsTheLegacyOneZeroAndRefusedWhenTheConfiguredVersionIsOneOne() {
        assertThat(service("1.1", new AccountRegistrationPort.Registered(java.util.UUID.randomUUID()))
                .signupWithEmail(EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0")))
                .isInstanceOf(DevAiSignupService.TermsChanged.class);
        assertThat(attempts).isEmpty();
    }

    @Test
    void existingAndNewEmailsGetTheSameRefusal() {
        var existing = service("1.1", new AccountRegistrationPort.DuplicateEmail())
                .signupWithEmail(EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0", "1.0"));
        var fresh = service("1.1", new AccountRegistrationPort.Registered(java.util.UUID.randomUUID()))
                .signupWithEmail(EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0", "1.0"));

        assertThat(existing.getClass()).isEqualTo(fresh.getClass());
        assertThat(attempts).isEmpty();
        verify(mail, never()).notifyRegistrationNotCreated(any());
    }
}
