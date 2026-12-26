package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordHashPort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.core.DevAiLoginId;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Dev AI 가입(계약 §3.10 가입 원자성). 입력 경계에서 로그인 ID·이메일을 정규화하고, 한 Transact로 유일성 잠금과 계정을 쓴다.
 * 가입 직후 계정은 INACTIVE이고 devAiAccess는 쓰지 않는다. 저장소 장애는 AccountStatusStoreException으로 전파된다(503).
 *
 * <p>중복(이메일·로그인 ID)은 {@link Conflict}로 돌려주지만, HTTP 응답은 새 가입({@link Created})과 같은 모양으로 만든다(Owner 결정:
 * 가입 응답으로 계정 존재를 알리지 않는다). 겹쳤다는 사실은 그 이메일 주소로 가는 안내 메일로만 전달한다.
 * 모든 가입 응답은 인증 요청과 같은 최소 시간을 지킨다(RPL-621).
 */
public class DevAiSignupService {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiSignupService.class);

    /** 최소 길이는 Owner가 정하지 않았다(UNKNOWN). 8은 임시 하한이며 확정 전 활성화하지 않는다. */
    public static final int MIN_PASSWORD_CHARS = 8;
    /** BCrypt 입력 상한. 기존 자격증명 어댑터와 같다. */
    public static final int MAX_PASSWORD_BYTES = 72;

    public sealed interface Result permits Created, InvalidInput, Conflict, ConsentRequired, TermsChanged, Unavailable {
    }

    public record Created(UUID accountId) implements Result {
    }

    public record InvalidInput() implements Result {
    }

    public record Conflict() implements Result {
    }

    /** 연령 확인이나 약관 동의가 없다. */
    public record ConsentRequired() implements Result {
    }

    /** 동의한 약관이 현재 버전이 아니다. */
    public record TermsChanged() implements Result {
    }

    /** 시행 중인 약관이 설정돼 있지 않아 가입을 받을 수 없다. */
    public record Unavailable() implements Result {
    }

    /** 가입자가 이 요청에서 한 확인. 동의한 버전은 화면이 보여 준 값이고 서버의 현재 버전과 같아야 한다. */
    public record Agreement(boolean ageConfirmed, boolean termsAgreed, String termsVersion) {
    }

    private final TermsCatalog terms;
    private final Clock clock;
    private final AccountRegistrationPort registration;
    private final PasswordHashPort passwordHash;
    private final VerificationCodeSender notifier;
    private final EmailSendQuota noticeQuota;
    private final ResponseTimeFloor floor;

    public DevAiSignupService(AccountRegistrationPort registration, PasswordHashPort passwordHash, VerificationCodeSender notifier,
                              TermsCatalog terms, Clock clock, EmailSendQuota noticeQuota, ResponseTimeFloor floor) {
        this.terms = Objects.requireNonNull(terms);
        this.clock = Objects.requireNonNull(clock);
        this.registration = Objects.requireNonNull(registration);
        this.passwordHash = Objects.requireNonNull(passwordHash);
        this.notifier = Objects.requireNonNull(notifier);
        this.noticeQuota = Objects.requireNonNull(noticeQuota);
        this.floor = Objects.requireNonNull(floor);
    }

    /** 동의 확인이 가장 먼저다. 계정을 조회하기 전에 끝나므로 거부 응답은 계정 유무와 무관하다. 모든 응답이 최소 시간을 지킨다. */
    public Result signup(String loginId, String email, String password, Agreement agreement) {
        long start = floor.begin();
        try {
            return signupBody(loginId, email, password, agreement);
        } finally {
            floor.finish(start);
        }
    }

    private Result signupBody(String loginId, String email, String password, Agreement agreement) {
        prepareMail();
        Instant now = clock.instant();
        switch (terms.check(agreement.ageConfirmed(), agreement.termsAgreed(), agreement.termsVersion(), now)) {
            case ACCEPTED -> { }
            case CONSENT_REQUIRED -> {
                return new ConsentRequired();
            }
            case TERMS_CHANGED -> {
                return new TermsChanged();
            }
            case UNAVAILABLE -> {
                return new Unavailable();
            }
        }
        var normalizedLogin = DevAiLoginId.normalize(loginId);
        var normalizedEmail = DevAiEmail.normalize(email);
        if (normalizedLogin.isEmpty() || normalizedEmail.isEmpty() || !passwordAcceptable(password)) {
            return new InvalidInput();
        }
        UUID accountId = SecureTokenGenerator.uuidV4();
        var result = registration.register(new NewPasswordAccount(
                accountId, normalizedEmail.get(), normalizedLogin.get(), passwordHash.hash(password),
                new TermsConsent(agreement.termsVersion(), terms.privacyNoticeVersion(), TermsConsent.EMAIL, true, now.getEpochSecond())));
        return switch (result) {
            case AccountRegistrationPort.Registered registered -> new Created(registered.accountId());
            case AccountRegistrationPort.DuplicateEmail ignored -> notCreated(normalizedEmail.get());
            case AccountRegistrationPort.DuplicateLoginId ignored -> notCreated(normalizedEmail.get());
        };
    }

    /** 결과가 갈리기 전에 메일 준비를 끝낸다. 준비가 실패해도 가입 결과는 바뀌지 않는다. */
    private void prepareMail() {
        try {
            notifier.prepare();
        } catch (RuntimeException failure) {
            LOG.warn("signup mail prepare skipped ({})", failure.getClass().getSimpleName());
        }
    }

    private Result notCreated(String email) {
        try {
            // 안내 한도와, 인증 메일과 함께 쓰는 주소별 하루 한도를 모두 통과해야 보낸다. 한도에 닿았거나 한도를 확인하지 못하면 보내지 않는다.
            if (noticeQuota.reserve(email)) {
                notifier.notifyRegistrationNotCreated(email);
            }
        } catch (RuntimeException failure) {
            // 안내는 최선 노력이다. 실패해도 응답은 새 가입과 같다. 예외 메시지에 주소가 있을 수 있어 종류만 남긴다.
            LOG.warn("signup notice skipped ({})", failure.getClass().getSimpleName());
        }
        return new Conflict();
    }

    /** 비밀번호 재설정도 같은 규칙을 쓴다. */
    static boolean passwordAcceptable(String password) {
        return password != null && password.length() >= MIN_PASSWORD_CHARS
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES;
    }
}
