package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordHashPort;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.core.DevAiInternalLoginId;
import com.ranikunlabs.platform.identity.core.DevAiLoginId;
import com.ranikunlabs.platform.identity.core.DevAiSignupMarker;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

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

    public sealed interface Result permits Created, EmailSignupAccepted, InvalidInput, Conflict, ConsentRequired, TermsChanged, Unavailable {
    }

    public record Created(UUID accountId) implements Result {
    }

    /**
     * 아이디 없는 가입을 받았다. 새 가입과 중복 가입이 같은 결과다(호출자도 구분할 수 없다).
     *
     * @param signupMarker 가입 응답에만 쓰는 표식 원문. 로그에 남기지 않는다
     */
    public record EmailSignupAccepted(String signupMarker) implements Result {
        @Override
        public String toString() {
            return "EmailSignupAccepted[]";
        }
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

    /**
     * 가입자가 이 요청에서 한 확인. 동의한 약관 버전과 화면이 보여 준 고지 버전은 서버의 현재 값과 같아야 한다(RPL-673).
     * 고지 버전은 동의 기록에 그대로 적는다.
     */
    public record Agreement(boolean ageConfirmed, boolean termsAgreed, String termsVersion, String privacyNoticeVersion) {

        /** 고지 버전을 받지 않던 이전 호출 형태. 1.0을 본 것으로 본다. */
        public Agreement(boolean ageConfirmed, boolean termsAgreed, String termsVersion) {
            this(ageConfirmed, termsAgreed, termsVersion, TermsCatalog.LEGACY_SHOWN_NOTICE_VERSION);
        }
    }

    /** 서버가 만든 로그인 ID가 겹쳤을 때 새 값으로 다시 시도하는 횟수. */
    static final int LOGIN_ID_RETRIES = 5;

    private final TermsCatalog terms;
    private final Clock clock;
    private final AccountRegistrationPort registration;
    private final PasswordHashPort passwordHash;
    private final VerificationCodeSender notifier;
    private final EmailSendQuota noticeQuota;
    private final ResponseTimeFloor floor;
    private final Supplier<String> loginIds;

    public DevAiSignupService(AccountRegistrationPort registration, PasswordHashPort passwordHash, VerificationCodeSender notifier,
                              TermsCatalog terms, Clock clock, EmailSendQuota noticeQuota, ResponseTimeFloor floor) {
        this(registration, passwordHash, notifier, terms, clock, noticeQuota, floor, DevAiInternalLoginId::generate);
    }

    /** @param loginIds 서버가 만드는 로그인 ID의 출처. 시험이 충돌을 만들 때만 바꾼다 */
    DevAiSignupService(AccountRegistrationPort registration, PasswordHashPort passwordHash, VerificationCodeSender notifier,
                       TermsCatalog terms, Clock clock, EmailSendQuota noticeQuota, ResponseTimeFloor floor, Supplier<String> loginIds) {
        this.loginIds = Objects.requireNonNull(loginIds);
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

    /** 아이디를 정하지 않는 가입(RPL-673). 로그인 ID는 서버가 만들고 밖으로 내보내지 않는다. 나머지 규칙은 {@link #signup}과 같다. */
    public Result signupWithEmail(String email, String password, Agreement agreement) {
        long start = floor.begin();
        try {
            return emailSignupBody(email, password, agreement);
        } finally {
            floor.finish(start);
        }
    }

    private Result emailSignupBody(String email, String password, Agreement agreement) {
        prepareMail();
        Instant now = clock.instant();
        Optional<Result> refused = refusedByTerms(agreement, now);
        if (refused.isPresent()) {
            return refused.get();
        }
        var normalizedEmail = DevAiEmail.normalize(email);
        if (normalizedEmail.isEmpty() || !passwordAcceptable(password)) {
            return new InvalidInput();
        }
        // 중복이면 이 표식은 어디에도 저장되지 않는다.
        String marker = DevAiSignupMarker.issue();
        String markerHash = DevAiSignupMarker.hash(marker);
        String hashedPassword = passwordHash.hash(password);
        for (int attempt = 0; attempt <= LOGIN_ID_RETRIES; attempt++) {
            var result = registration.register(new NewPasswordAccount(
                    SecureTokenGenerator.uuidV4(), normalizedEmail.get(), loginIds.get(), hashedPassword,
                    consent(agreement, now), markerHash));
            if (result instanceof AccountRegistrationPort.DuplicateLoginId) {
                continue;
            }
            if (result instanceof AccountRegistrationPort.DuplicateEmail) {
                notCreated(normalizedEmail.get());
            }
            return new EmailSignupAccepted(marker);
        }
        throw new AccountStatusStoreException("generated login id kept colliding", null);
    }

    private Result signupBody(String loginId, String email, String password, Agreement agreement) {
        prepareMail();
        Instant now = clock.instant();
        Optional<Result> refused = refusedByTerms(agreement, now);
        if (refused.isPresent()) {
            return refused.get();
        }
        var normalizedLogin = DevAiLoginId.normalize(loginId);
        var normalizedEmail = DevAiEmail.normalize(email);
        if (normalizedLogin.isEmpty() || normalizedEmail.isEmpty() || !passwordAcceptable(password)) {
            return new InvalidInput();
        }
        UUID accountId = SecureTokenGenerator.uuidV4();
        var result = registration.register(new NewPasswordAccount(
                accountId, normalizedEmail.get(), normalizedLogin.get(), passwordHash.hash(password),
                consent(agreement, now)));
        return switch (result) {
            case AccountRegistrationPort.Registered registered -> new Created(registered.accountId());
            case AccountRegistrationPort.DuplicateEmail ignored -> notCreated(normalizedEmail.get());
            case AccountRegistrationPort.DuplicateLoginId ignored -> notCreated(normalizedEmail.get());
        };
    }

    private Optional<Result> refusedByTerms(Agreement agreement, Instant now) {
        return switch (terms.checkSignup(agreement.ageConfirmed(), agreement.termsAgreed(), agreement.termsVersion(),
                agreement.privacyNoticeVersion(), now)) {
            case ACCEPTED -> Optional.empty();
            case CONSENT_REQUIRED -> Optional.of(new ConsentRequired());
            case TERMS_CHANGED -> Optional.of(new TermsChanged());
            case UNAVAILABLE -> Optional.of(new Unavailable());
        };
    }

    private TermsConsent consent(Agreement agreement, Instant now) {
        // 해시는 서버 목록 값이다. 기존 방식이면 비어 있어 기록하지 않는다. 판정을 통과한 값만 여기 온다.
        return new TermsConsent(agreement.termsVersion(), agreement.privacyNoticeVersion(), TermsConsent.EMAIL, true, now.getEpochSecond(),
                terms.termsSha256(agreement.termsVersion()).orElse(null),
                terms.privacySha256(agreement.privacyNoticeVersion()).orElse(null));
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
