package com.ranikunlabs.platform.identity.application;

import com.ranikunlabs.platform.identity.application.FinanceReferenceSignupService.InvalidFinanceSignupException;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.CommonAccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.CommonAccountRegistrationPort.NewCommonAccount;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordHashPort;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * DynamoDB 저장소의 Finance 가입(RPL-564). 가입하면 INACTIVE이고, 이메일 인증을 마쳐야 ACTIVE가 된다.
 * 로그인 ID는 정규화한 이메일이다. 입력 규칙은 기존 {@link FinanceReferenceSignupService}와 같다.
 *
 * <p>Finance 약관 동의는 받지 않는다. 처음 로그인할 때 따로 받는다(부록 R.5).
 * 가입도 인증도 Finance 이용 자격이나 Dev AI 자격을 주지 않는다. 자격 부여는 FinanceEntitlementGrantPort의 별도 동작이다.
 * 아직 HTTP에 연결하지 않았다. 인증 요청·확인 경로는 계약에 없다.
 */
public final class FinanceVerifiedSignupService {

    public enum SignupResult { ACCEPTED, INVALID_INPUT }

    private static final Logger LOG = LoggerFactory.getLogger(FinanceVerifiedSignupService.class);

    private final CommonAccountRegistrationPort registration;
    private final PasswordHashPort passwordHash;
    private final CredentialPort credentials;
    private final DevAiEmailVerificationService verification;
    private final ResponseTimeFloor floor;

    /**
     * @param verification {@link #loginId}로 로그인 ID를 정규화하고 Dev AI 자격을 주지 않도록 조립한 인증 서비스
     * @param floor        가입과 인증 확인 각각의 전체에 한 번 적용할 최소 응답 시간
     */
    public FinanceVerifiedSignupService(CommonAccountRegistrationPort registration, PasswordHashPort passwordHash,
                                        CredentialPort credentials, DevAiEmailVerificationService verification,
                                        ResponseTimeFloor floor) {
        this.registration = Objects.requireNonNull(registration);
        this.passwordHash = Objects.requireNonNull(passwordHash);
        this.credentials = Objects.requireNonNull(credentials);
        this.verification = Objects.requireNonNull(verification);
        this.floor = Objects.requireNonNull(floor);
    }

    /** 정규화한 이메일. 가입 규칙에 맞지 않으면 빈 값이다. */
    public static Optional<String> loginId(String rawEmail) {
        try {
            return Optional.of(FinanceReferenceSignupService.normalizeEmail(rawEmail));
        } catch (InvalidFinanceSignupException invalid) {
            return Optional.empty();
        }
    }

    /**
     * 계정을 만들고 인증 코드를 보낸다. 이미 있는 이메일이어도 결과와 처리 순서가 같다. 응답을 잃어 다시 보내도 계정은 하나이고,
     * 코드 재발송은 기존 간격·하루 상한을 따른다. 계정 생성부터 발송까지 하나의 최소 응답 시간을 쓴다.
     */
    public SignupResult signup(String rawEmail, String rawPassword) {
        long start = floor.begin();
        try {
            return signupBody(rawEmail, rawPassword);
        } finally {
            floor.finish(start);
        }
    }

    private SignupResult signupBody(String rawEmail, String rawPassword) {
        String email;
        try {
            email = FinanceReferenceSignupService.normalizeEmail(rawEmail);
            FinanceReferenceSignupService.requirePasswordPolicy(email, rawPassword);
        } catch (InvalidFinanceSignupException invalid) {
            return SignupResult.INVALID_INPUT;
        }
        // 새 계정인지 중복인지는 밖으로 알리지 않는다.
        registration.registerCommon(new NewCommonAccount(
                SecureTokenGenerator.uuidV4(), email, email, passwordHash.hash(rawPassword)));
        verification.requestWithinCallerFloor(email);
        return SignupResult.ACCEPTED;
    }

    /** 코드와 함께 가입할 때 정한 비밀번호도 맞아야 활성화한다. 비밀번호를 정한 사람과 메일을 받은 사람이 같은지 확인하기 위해서다. */
    public ConfirmOutcome confirm(String rawEmail, String rawPassword, String code) {
        long start = floor.begin();
        try {
            return confirmBody(rawEmail, rawPassword, code);
        } finally {
            floor.finish(start);
        }
    }

    private ConfirmOutcome confirmBody(String rawEmail, String rawPassword, String code) {
        Optional<String> email = loginId(rawEmail);
        if (email.isEmpty() || rawPassword == null) {
            return ConfirmOutcome.INVALID_INPUT;
        }
        AuthenticatedIdentity identity;
        try {
            identity = credentials.verify(email.get(), rawPassword);
        } catch (InvalidCredentialsException invalid) {
            // 없는 계정으로 같은 확인 절차를 거친다. 응답과 최소 응답 시간이 같고 실제 계정의 코드 시도 횟수는 쓰지 않는다.
            return verification.confirmWithinCallerFloor(UUID.randomUUID() + "@absent.invalid", code);
        }
        ConfirmOutcome outcome = verification.confirmWithinCallerFloor(email.get(), code);
        if (outcome == ConfirmOutcome.CONFIRMED) {
            try {
                credentials.loginCompleted(identity);
            } catch (AccountStatusStoreException notCleared) {
                // 계정은 이미 활성화됐다. 남은 횟수는 제한을 더 엄격하게 할 뿐이다.
                LOG.warn("login attempt counter reset failed");
            }
        }
        return outcome;
    }
}
