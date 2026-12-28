package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.DuplicateEmail;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.DuplicateLoginId;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.Registered;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.RegistrationResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.DevAiSignupMarker;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 서버가 만든 로그인 ID가 겹칠 때의 재시도(RPL-673). */
class DevAiEmailSignupRetryTest {

    private static final String EMAIL = "retry@example.com";

    private final List<NewPasswordAccount> attempts = new ArrayList<>();
    private final VerificationCodeSender mail = mock(VerificationCodeSender.class);

    /** @param answers 몇 번째 시도인지(1부터)를 받아 저장소의 답을 정한다 */
    private DevAiSignupService.Result signup(Function<Integer, RegistrationResult> answers) {
        AccountRegistrationPort registration = account -> {
            attempts.add(account);
            return answers.apply(attempts.size());
        };
        var service = new DevAiSignupService(registration, password -> "hashed", mail, TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0"),
                Clock.systemUTC(), email -> true, new ResponseTimeFloor(1, ResponseTimeFloor.Timing.system()));
        return service.signupWithEmail(EMAIL, "correct-horse", new DevAiSignupService.Agreement(true, true, "1.0"));
    }

    @Test
    void aTakenLoginIdIsReplacedByANewOneUpToFiveTimes() {
        var result = signup(attempt -> attempt <= 5 ? new DuplicateLoginId() : new Registered(attempts.get(5).accountId()));

        assertThat(attempts).hasSize(6);
        assertThat(attempts.stream().map(NewPasswordAccount::loginId).distinct()).hasSize(6);
        String marker = ((DevAiSignupService.EmailSignupAccepted) result).signupMarker();
        assertThat(attempts.get(5).signupMarkerHash()).isEqualTo(DevAiSignupMarker.hash(marker));
        assertThat(result.toString()).doesNotContain(marker);
        verify(mail, never()).notifyRegistrationNotCreated(any());
    }

    @Test
    void afterFiveRetriesTheAnswerIsTheExistingTemporaryFailure() {
        assertThatThrownBy(() -> signup(attempt -> new DuplicateLoginId())).isInstanceOf(AccountStatusStoreException.class);
        assertThat(attempts).hasSize(6);
    }

    @Test
    void aTakenEmailIsNotRetried() {
        assertThat(signup(attempt -> new DuplicateEmail())).isInstanceOf(DevAiSignupService.EmailSignupAccepted.class);
        assertThat(attempts).hasSize(1);
        verify(mail).notifyRegistrationNotCreated(EMAIL);
    }
}
