package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory;
import com.ranikunlabs.platform.identity.application.port.devai.DisconnectAccessPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Kind;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleSignupPendingPort.Pending;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import com.ranikunlabs.platform.identity.application.port.devai.SessionOpening;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsent;
import com.ranikunlabs.platform.identity.application.port.devai.TermsConsentPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.core.MaskedEmail;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Google 이용자의 연령 확인과 약관 동의(부록 O). 신규 이용자는 여기서 확인을 마쳐야 계정이 생긴다. 기존 이용자는 재동의가 필요한 약관일
 * 때만 온다. 콜백({@link GoogleOidcLoginService})은 대기를 만들 뿐 계정도 세션도 만들지 않는다.
 *
 * <p>거부 로그에는 고정 코드만 남긴다. 이메일, sub, 쿠키 값은 남기지 않는다. 저장소 장애는 AccountStatusStoreException으로 전파된다(503).
 */
public class GoogleSignupService {

    public static final long PENDING_SECONDS = 600;

    private static final Logger LOG = LoggerFactory.getLogger(GoogleSignupService.class);

    /** 확인 화면에 보일 값. 전체 이메일과 식별자는 넣지 않는다. */
    public record View(Kind kind, String maskedEmail, String termsVersion, boolean ageRequired, long expiresIn) {
    }

    public sealed interface Result permits Confirmed, ConsentRequired, TermsChanged, Expired, EmailInUse, TakeoverRefused,
            NotGranted, Unavailable {
    }

    /** 원문 refresh는 응답 쿠키에만 쓴다. */
    public record Confirmed(IssuedDevAiAccessToken access, String refreshToken, long refreshMaxAgeSeconds, ConsentEntry entry)
            implements Result {
        @Override
        public String toString() {
            return "Confirmed[redacted]";
        }
    }

    public record ConsentRequired() implements Result {
    }

    public record TermsChanged() implements Result {
    }

    /** 쿠키나 대기가 없거나, 만료됐거나, 이미 쓰였다. 이유를 구분하지 않는다. */
    public record Expired() implements Result {
    }

    public record EmailInUse(ConsentEntry entry) implements Result {
    }

    public record TakeoverRefused() implements Result {
    }

    public record NotGranted() implements Result {
    }

    /** 가입이 닫혔거나, 시행 중인 약관이 없거나, 계정은 만들었지만 세션을 열지 못했다. */
    public record Unavailable() implements Result {
    }

    private final GoogleSignupPendingPort pendings;
    private final GoogleAccountPort accounts;
    private final TermsConsentPort consents;
    private final TermsCatalog terms;
    private final AccountStatusMirrorPort accountStatus;
    private final RevokePendingPort revokePending;
    private final DevAiAccountDirectory directory;
    private final DevAiSessionService session;
    private final DisconnectAccessPort disconnectAccess;
    private final Clock clock;

    public GoogleSignupService(GoogleSignupPendingPort pendings, GoogleAccountPort accounts, TermsConsentPort consents, TermsCatalog terms,
                               AccountStatusMirrorPort accountStatus, RevokePendingPort revokePending, DevAiAccountDirectory directory,
                               DevAiSessionService session, DisconnectAccessPort disconnectAccess, Clock clock) {
        this.pendings = Objects.requireNonNull(pendings);
        this.accounts = Objects.requireNonNull(accounts);
        this.consents = Objects.requireNonNull(consents);
        this.terms = Objects.requireNonNull(terms);
        this.accountStatus = Objects.requireNonNull(accountStatus);
        this.revokePending = Objects.requireNonNull(revokePending);
        this.directory = Objects.requireNonNull(directory);
        this.session = Objects.requireNonNull(session);
        this.disconnectAccess = Objects.requireNonNull(disconnectAccess);
        this.clock = Objects.requireNonNull(clock);
    }

    // ---- 콜백이 쓴다 -------------------------------------------------------------------

    /** 유효한 동의 기록이 없으면 true다. 시행 중인 약관이 없을 때도 true이며, 그때는 확인도 끝낼 수 없다(fail-closed). */
    boolean needsAgreement(UUID accountId) {
        List<String> valid = terms.stillValid(clock.instant()).stream().map(TermsCatalog.Version::version).toList();
        return valid.isEmpty() || consents.find(accountId, valid).isEmpty();
    }

    /** ACTIVE와 GRANTED이고, 회수 진행 표식이 없고, 이 인증 뒤에 폐기되지 않았다. */
    boolean usable(UUID accountId, long authenticatedAt) {
        Optional<AccountStatusMirror> stored = accountStatus.read(accountId);
        return stored.isPresent() && stored.get().status() == AccountStatus.ACTIVE && stored.get().devAiGranted()
                && before(stored.get().revokedAfter(), authenticatedAt) && before(stored.get().mcpRevokedAfter(), authenticatedAt)
                && !revokePending.isOpen(accountId);
    }

    /** @return 브라우저 쿠키에만 둘 원문 */
    String openSignup(String sub, String normalizedEmail, ConsentEntry entry) {
        return save(Kind.SIGNUP, sub, normalizedEmail, null, entry);
    }

    String openReagreement(UUID accountId, ConsentEntry entry) {
        return save(Kind.REAGREEMENT, null, null, accountId, entry);
    }

    private String save(Kind kind, String sub, String email, UUID accountId, ConsentEntry entry) {
        String raw = SecureTokenGenerator.urlToken();
        long now = clock.instant().getEpochSecond();
        pendings.save(GoogleOidcLoginService.sha256Hex(raw), new Pending(kind, sub, email, accountId,
                entry == null ? null : entry.clientId(), entry == null ? null : entry.interactionUid(),
                entry == null ? null : entry.bindingHash(), entry == null ? null : entry.scope(), now, now + PENDING_SECONDS));
        return raw;
    }

    // ---- 확인 화면이 쓴다 ----------------------------------------------------------------

    /** 상태를 바꾸지 않는다. 비어 있으면 처음부터 다시 시작해야 한다. */
    public Optional<View> view(String cookie) {
        Instant now = clock.instant();
        Pending pending = find(cookie, now).orElse(null);
        if (pending == null) {
            return Optional.empty();
        }
        String email = pending.kind() == Kind.SIGNUP ? pending.email() : directory.primaryEmail(pending.accountId()).orElse("");
        return Optional.of(new View(pending.kind(), MaskedEmail.of(email),
                terms.current(now).map(TermsCatalog.Version::version).orElse(""), ageRequired(pending, now),
                pending.expiresAt() - now.getEpochSecond()));
    }

    /** 고지 버전을 받지 않던 이전 호출 형태. 1.0을 본 것으로 본다. */
    public Result confirm(String cookie, boolean ageConfirmed, boolean termsAgreed, String termsVersion) {
        return confirm(cookie, ageConfirmed, termsAgreed, termsVersion, TermsCatalog.LEGACY_SHOWN_NOTICE_VERSION);
    }

    /**
     * 신규 가입은 화면이 보여 준 고지 버전이 서버 설정과 같아야 한다(RPL-673). 재동의는 고지 버전을 보지 않고 기록도 바꾸지 않는다.
     */
    public Result confirm(String cookie, boolean ageConfirmed, boolean termsAgreed, String termsVersion, String shownNoticeVersion) {
        Instant now = clock.instant();
        Pending pending = find(cookie, now).orElse(null);
        if (pending == null) {
            return refused("signup_expired", new Expired());
        }
        boolean ageRequired = ageRequired(pending, now);
        boolean signup = pending.kind() == Kind.SIGNUP;
        var judged = signup
                ? terms.checkSignup(ageConfirmed || !ageRequired, termsAgreed, termsVersion, shownNoticeVersion, now)
                : terms.check(ageConfirmed || !ageRequired, termsAgreed, termsVersion, now);
        switch (judged) {
            case ACCEPTED -> { }
            case CONSENT_REQUIRED -> {
                return refused("signup_consent_required", new ConsentRequired());
            }
            case TERMS_CHANGED -> {
                return refused("terms_changed", new TermsChanged());
            }
            case UNAVAILABLE -> {
                return refused("terms_unavailable", new Unavailable());
            }
        }
        // 재동의도 기록하는 처리방침은 이 요청의 시각으로 정한다(RPL-393). 판정을 통과했으므로 시행 중인 처리방침이 있다.
        String recordedNotice = signup ? shownNoticeVersion
                : terms.privacyCurrent(now).orElseThrow(() -> new IllegalStateException("no privacy notice in effect")).version();
        TermsConsent consent = new TermsConsent(termsVersion, recordedNotice, TermsConsent.GOOGLE, ageRequired,
                now.getEpochSecond(), terms.termsSha256(termsVersion).orElse(null), terms.privacySha256(recordedNotice).orElse(null));
        return pending.kind() == Kind.SIGNUP ? signUp(cookie, pending, consent) : reagree(cookie, pending, consent);
    }

    private Result signUp(String cookie, Pending pending, TermsConsent consent) {
        ConsentEntry entry = entryOf(pending);
        return switch (accounts.confirmSignup(GoogleOidcLoginService.sha256Hex(cookie), pending.sub(), pending.email(),
                SecureTokenGenerator.uuidV4(), consent.at(), consent)) {
            case GoogleAccountPort.Created created -> open(created.accountId(), pending, entry);
            case GoogleAccountPort.PendingGone ignored -> refused("signup_expired", new Expired());
            case GoogleAccountPort.EmailInUse inUse -> {
                audit(inUse.accountId(), GoogleOidcLoginService.AUDIT_EMAIL_IN_USE, entry);
                yield refused("email_in_use", new EmailInUse(entry));
            }
            case GoogleAccountPort.SignupClosed ignored -> refused("signup_closed", new Unavailable());
            case GoogleAccountPort.TakeoverRefused ignored -> refused("takeover_refused", new TakeoverRefused());
        };
    }

    private Result reagree(String cookie, Pending pending, TermsConsent consent) {
        ConsentEntry entry = entryOf(pending);
        return switch (pendings.confirmReagreement(GoogleOidcLoginService.sha256Hex(cookie), pending.accountId(), pending.authenticatedAt(),
                consent, GoogleOidcLoginService.entryKind(entry), consent.at())) {
            case DONE -> open(pending.accountId(), pending, entry);
            case EXPIRED -> refused("signup_expired", new Expired());
            case NOT_GRANTED -> {
                audit(pending.accountId(), GoogleOidcLoginService.AUDIT_NOT_GRANTED, entry);
                yield refused("not_granted", new NotGranted());
            }
        };
    }

    /** 세션은 기존 로그인과 같은 판정으로 연다. 열지 못해도 만든 계정과 동의 기록은 남고, 다시 로그인하면 된다. */
    private Result open(UUID accountId, Pending pending, ConsentEntry entry) {
        var opening = new SessionOpening(// 로그인 완료 시각은 저장해 둔 콜백 시각이다. 확인 화면에서 보낸 시간만큼 늘어나지 않는다.
                LoginEvidence.google(pending.authenticatedAt(), pending.interactionUid(), SecureTokenGenerator.urlToken()),
                new SessionOpening.Audit(GoogleOidcLoginService.AUDIT_LOGIN, GoogleOidcLoginService.entryKind(entry), null));
        return switch (session.openSession(accountId, opening)) {
            case DevAiSessionService.LoginSuccess ok -> new Confirmed(ok.access(), ok.refreshToken(), ok.refreshMaxAgeSeconds(), entry);
            case DevAiSessionService.LoginNotGranted ignored -> {
                audit(accountId, GoogleOidcLoginService.AUDIT_NOT_GRANTED, entry);
                yield refused("not_granted", new NotGranted());
            }
            default -> refused("session_unavailable", new Unavailable());
        };
    }

    /**
     * 재동의하지 않고 AI 연결만 끊으려는 이용자에게 해제 전용 Access를 준다(부록 O.5). 대기를 소비하지 않으므로 이어서 동의할 수도 있다.
     * 신규 가입 대기, 정지·회수된 계정, 이 인증 뒤에 폐기된 계정에는 주지 않는다. 감사를 남기지 못하면 발급하지 않는다.
     *
     * @return 비어 있으면 대기가 없거나 재동의 대기가 아니다
     */
    public Optional<DisconnectGrant> disconnectAccess(String cookie) {
        Instant now = clock.instant();
        Pending pending = find(cookie, now).filter(p -> p.kind() == Kind.REAGREEMENT).orElse(null);
        if (pending == null) {
            return Optional.empty();
        }
        if (!usable(pending.accountId(), pending.authenticatedAt())) {
            return Optional.of(new DisconnectGrant(null));
        }
        pendings.recordDisconnectAccess(pending.accountId(), GoogleOidcLoginService.entryKind(entryOf(pending)), now.getEpochSecond());
        return Optional.of(new DisconnectGrant(disconnectAccess.issue(pending.accountId(), pending.authenticatedAt(),
                Instant.ofEpochSecond(pending.expiresAt()))));
    }

    /** access가 null이면 이용할 수 없는 계정이다. */
    public record DisconnectGrant(IssuedDevAiAccessToken access) {
    }

    private Optional<Pending> find(String cookie, Instant now) {
        return cookie == null || cookie.isBlank() ? Optional.empty()
                : pendings.find(GoogleOidcLoginService.sha256Hex(cookie), now.getEpochSecond());
    }

    /** 신규는 항상, 재동의는 확인 기록이 하나도 없을 때만 묻는다. */
    private boolean ageRequired(Pending pending, Instant now) {
        return pending.kind() == Kind.SIGNUP || consents.find(pending.accountId(),
                        terms.effective(now).stream().map(TermsCatalog.Version::version).toList())
                .stream().noneMatch(TermsConsentPort.Stored::ageConfirmed);
    }

    private void audit(UUID accountId, String action, ConsentEntry entry) {
        try {
            accounts.recordRefusal(accountId, action, GoogleOidcLoginService.entryKind(entry), clock.instant().getEpochSecond());
        } catch (RuntimeException notRecorded) {
            LOG.warn("google signup audit failed: action={}", action);
        }
    }

    private static Result refused(String reason, Result result) {
        LOG.info("google signup refused: reason={}", reason);
        return result;
    }

    private static ConsentEntry entryOf(Pending pending) {
        return pending.consentClientId() == null ? null
                : new ConsentEntry(pending.consentClientId(), pending.interactionUid(), pending.bindingHash(), pending.scope());
    }

    private static boolean before(Long marker, long authenticatedAt) {
        return marker == null || marker < authenticatedAt;
    }
}
