package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.CredentialPort;
import com.ranikunlabs.platform.identity.application.port.AuthenticatedIdentity;
import com.ranikunlabs.platform.identity.application.port.InvalidCredentialsException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccessTokenPort;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory;
import com.ranikunlabs.platform.identity.application.port.devai.FamilyRef;
import com.ranikunlabs.platform.identity.application.port.devai.IssuedDevAiAccessToken;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.OpenResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyPort.RotationResult;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshFamilyStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshMaterial;
import com.ranikunlabs.platform.identity.application.port.devai.RefreshTokenLifetime;
import com.ranikunlabs.platform.identity.application.port.devai.SessionOpening;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.core.DevAiLoginId;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.core.MaskedEmail;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Dev AI 세션 Use Case: 로그인·갱신·로그아웃. 제품 클레임이나 제품 HTTP 호출은 없다.
 * 로그인과 갱신은 ACTIVE + GRANTED(+ 미완료 REVOKE_PENDING# 없음)를 요구한다. 판정은 저장소 Transact가 한다.
 *
 * <p>로그아웃은 현재 refresh family만 폐기한다. 이미 발급된 Access는 즉시 무효화되지 않고 자기 만료(최대 30분)까지
 * 유효하다. 전체 기기 로그아웃·계정 차단·자격 회수는 별개 Use Case다.
 */
public class DevAiSessionService {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiSessionService.class);

    public sealed interface LoginResult permits LoginSuccess, LoginInvalidInput, LoginUnauthenticated, LoginNotGranted, LoginUnavailable {
    }

    /** 원문 refresh는 응답 쿠키에만 쓰고 버린다. toString에는 싣지 않는다. */
    public record LoginSuccess(IssuedDevAiAccessToken access, String refreshToken, long refreshMaxAgeSeconds) implements LoginResult {
        @Override
        public String toString() {
            return "LoginSuccess[redacted]";
        }
    }

    public record LoginInvalidInput() implements LoginResult {
    }

    public record LoginUnauthenticated() implements LoginResult {
    }

    /** {@link #openSession} 전용. 비밀번호 로그인({@link #login})은 이 결과를 돌려주지 않는다. */
    public record LoginNotGranted() implements LoginResult {
    }

    public record LoginUnavailable() implements LoginResult {
    }

    public sealed interface RefreshResult permits RefreshSuccess, RefreshInvalidGrant, RefreshNotGranted, RefreshUnavailable {
    }

    /** @param maskedEmail Google 세션에만 있는 표시용 이메일. 이메일 세션이거나 읽지 못했으면 null이다(갱신은 그대로 성공한다) */
    public record RefreshSuccess(IssuedDevAiAccessToken access, String refreshToken, long refreshMaxAgeSeconds, String maskedEmail)
            implements RefreshResult {
        @Override
        public String toString() {
            return "RefreshSuccess[redacted]";
        }
    }

    /** 토큰 없음·재사용·만료·폐기·계정 거부를 구분하지 않는다. */
    public record RefreshInvalidGrant() implements RefreshResult {
    }

    public record RefreshNotGranted() implements RefreshResult {
    }

    public record RefreshUnavailable() implements RefreshResult {
    }

    public enum LogoutResult { CLOSED, UNAVAILABLE }

    private final CredentialPort credentials;
    private final DevAiEntitlementService entitlement;
    private final RefreshFamilyPort families;
    private final DevAiAccessTokenPort accessTokens;
    private final DevAiAccountDirectory directory;
    private final Clock clock;
    private final ResponseTimeFloor loginFailureFloor;
    /** 이메일 로그인(RPL-673) 기능 스위치. 꺼져 있으면 '@'가 든 입력은 지금과 같이 400이다. */
    private final boolean emailLoginEnabled;

    /** @param loginFailureFloor 비밀번호 로그인 실패(LoginUnauthenticated)에만 쓰는 최소 응답 시간. 성공은 늦추지 않는다. */
    public DevAiSessionService(
            CredentialPort credentials, DevAiEntitlementService entitlement, RefreshFamilyPort families,
            DevAiAccessTokenPort accessTokens, DevAiAccountDirectory directory, Clock clock, ResponseTimeFloor loginFailureFloor) {
        this(credentials, entitlement, families, accessTokens, directory, clock, loginFailureFloor, false);
    }

    /** @param emailLoginEnabled 이메일 로그인 기능 스위치(RPL-673). false면 이메일 입력을 400으로 거부한다. */
    public DevAiSessionService(
            CredentialPort credentials, DevAiEntitlementService entitlement, RefreshFamilyPort families,
            DevAiAccessTokenPort accessTokens, DevAiAccountDirectory directory, Clock clock, ResponseTimeFloor loginFailureFloor,
            boolean emailLoginEnabled) {
        this.emailLoginEnabled = emailLoginEnabled;
        this.directory = Objects.requireNonNull(directory);
        this.credentials = Objects.requireNonNull(credentials);
        this.entitlement = Objects.requireNonNull(entitlement);
        this.families = Objects.requireNonNull(families);
        this.accessTokens = Objects.requireNonNull(accessTokens);
        this.clock = Objects.requireNonNull(clock);
        this.loginFailureFloor = Objects.requireNonNull(loginFailureFloor);
    }

    /**
     * 비밀번호 로그인. 로그인할 수 없는 이유는 구분하지 않고 하나의 결과({@link LoginUnauthenticated})로, 같은 최소 응답 시간
     * 뒤에 돌려준다(RPL-627). 시도 횟수는 세션을 발급한 뒤에만 초기화한다.
     */
    public LoginResult login(String loginId, String password) {
        return login(loginId, password, null);
    }

    /** @param interactionUid 이 로그인을 시작하게 한 연결 요청(형식 검증을 끝낸 값). 일반 로그인은 null. 판정과 응답에는 영향이 없다. */
    public LoginResult login(String loginId, String password, String interactionUid) {
        // '@'가 있으면 이메일 로그인이다. 아이디 규칙에는 '@'가 없어 두 입력은 겹치지 않는다.
        boolean byEmail = loginId != null && loginId.indexOf('@') >= 0;
        Optional<String> normalized = byEmail
                ? (emailLoginEnabled ? DevAiEmail.normalize(loginId) : Optional.empty())
                : DevAiLoginId.normalize(loginId);
        if (normalized.isEmpty() || password == null) {
            return new LoginInvalidInput();
        }
        long start = loginFailureFloor.begin();
        LoginResult result = passwordLogin(normalized.get(), password, interactionUid, byEmail);
        if (result instanceof LoginUnauthenticated) {
            // 이유와 식별자는 남기지 않는다. 실패 로그는 여기 한 곳뿐이다.
            LOG.warn("Identity login failed");
            loginFailureFloor.finish(start);
        }
        return result;
    }

    private LoginResult passwordLogin(String loginId, String password, String interactionUid, boolean byEmail) {
        AuthenticatedIdentity identity;
        try {
            identity = byEmail ? credentials.verifyEmail(loginId, password) : credentials.verify(loginId, password);
        } catch (InvalidCredentialsException invalid) {
            // 자격 판정과 같은 조회를 한 번 한다. 처리량과 저장소 장애 때의 응답(503)을 맞춘다.
            return entitlement.ensureGranted(UUID.randomUUID()) == DevAiEntitlementService.Result.UNAVAILABLE
                    ? new LoginUnavailable() : new LoginUnauthenticated();
        } catch (AccountStatusStoreException | IllegalStateException unavailable) {
            return new LoginUnavailable();
        }
        long verifiedAt = clock.instant().getEpochSecond();
        LoginResult result = openPasswordSession(identity,
                LoginEvidence.password(verifiedAt, interactionUid, SecureTokenGenerator.urlToken()));
        if (result instanceof LoginNotGranted) {
            return new LoginUnauthenticated();
        }
        if (result instanceof LoginSuccess) {
            clearAttempts(identity);
        }
        return result;
    }

    /** 비밀번호를 확인한 뒤 자격증명이 바뀌었으면 세션이 열리지 않는다(부록 P.5). */
    private LoginResult openPasswordSession(AuthenticatedIdentity identity, LoginEvidence login) {
        try {
            return openSession(identity.accountId(), SessionOpening.password(login, identity.credentialVersion()));
        } catch (IllegalStateException versionMissing) {
            return new LoginUnavailable();
        }
    }

    private void clearAttempts(AuthenticatedIdentity identity) {
        try {
            credentials.loginCompleted(identity);
        } catch (AccountStatusStoreException | IllegalStateException notCleared) {
            // 세션은 이미 열렸다. 카운터가 남으면 제한이 더 엄격해질 뿐이라 로그인을 되돌리지 않는다.
            LOG.warn("login attempt counter reset failed");
        }
    }

    /**
     * 이미 신원이 확인된 계정(Google 로그인 등)에 세션을 연다. 자격 판정(ACTIVE + GRANTED)과 refresh family 발급은
     * 이메일 로그인과 같다. 비밀번호 확인만 건너뛴다.
     */
    public LoginResult openSession(UUID accountId) {
        return openSession(accountId, SessionOpening.PLAIN);
    }

    /** @param opening 세션과 함께 기록할 로그인 증거와 감사(부록 M.3·M.4) */
    public LoginResult openSession(UUID accountId, SessionOpening opening) {
        try {
            return openSessionOrDeny(accountId, opening);
        } catch (AccountStatusStoreException | RefreshFamilyStoreException | IllegalStateException unavailable) {
            return new LoginUnavailable();
        }
    }

    private LoginResult openSessionOrDeny(UUID accountId, SessionOpening opening) {
        DevAiEntitlementService.Result entitled = entitlement.ensureGranted(accountId);
        if (entitled == DevAiEntitlementService.Result.UNAVAILABLE) {
            return new LoginUnavailable();
        }
        if (entitled != DevAiEntitlementService.Result.GRANTED) {
            return new LoginNotGranted();
        }
        accessTokens.ensureReady();
        String raw = SecureTokenGenerator.urlToken();
        OpenResult opened = families.open(accountId, RefreshMaterial.fromRawToken(raw), opening);
        return switch (opened) {
            case OpenResult.Opened ok -> new LoginSuccess(
                    accessTokens.issue(accountId, opening.login()), raw, maxAge(ok.absoluteExpiresAt()));
            case OpenResult.AccountDenied ignored -> new LoginNotGranted();
            case OpenResult.EntitlementDenied ignored -> new LoginNotGranted();
            case OpenResult.Unavailable ignored -> new LoginUnavailable();
        };
    }

    public RefreshResult refresh(String presentedRefresh) {
        if (presentedRefresh == null || presentedRefresh.isBlank()) {
            return new RefreshInvalidGrant();
        }
        try {
            accessTokens.ensureReady();
            String raw = SecureTokenGenerator.urlToken();
            RotationResult rotated = families.rotate(RefreshMaterial.fromRawToken(presentedRefresh), RefreshMaterial.fromRawToken(raw));
            return switch (rotated) {
                case RotationResult.Rotated ok -> new RefreshSuccess(
                        accessTokens.issue(ok.accountId(), ok.login()), raw, maxAge(ok.absoluteExpiresAt()),
                        ok.login().isGoogle() ? maskedEmail(ok.accountId()) : null);
                case RotationResult.Reused ignored -> new RefreshInvalidGrant();
                case RotationResult.Invalid ignored -> new RefreshInvalidGrant();
                case RotationResult.AccountDenied ignored -> new RefreshInvalidGrant();
                case RotationResult.EntitlementDenied ignored -> new RefreshNotGranted();
                case RotationResult.Unavailable ignored -> new RefreshUnavailable();
            };
        } catch (AccountStatusStoreException | RefreshFamilyStoreException | IllegalStateException unavailable) {
            return new RefreshUnavailable();
        }
    }

    /** 이미 회전한 뒤라서 표시용 값을 못 읽어도 갱신을 실패로 바꾸지 않는다. 값이 없으면 화면이 연결 해제를 진행하지 않는다. */
    private String maskedEmail(UUID accountId) {
        try {
            return directory.primaryEmail(accountId).map(MaskedEmail::of).filter(masked -> !masked.isEmpty()).orElse(null);
        } catch (AccountStatusStoreException unavailable) {
            LOG.warn("session display email lookup failed");
            return null;
        }
    }

    /** 현재 family만 폐기한다. 알 수 없는 토큰은 이미 닫힌 것으로 보고 CLOSED다(멱등). */
    public LogoutResult logout(String presentedRefresh) {
        if (presentedRefresh == null || presentedRefresh.isBlank()) {
            return LogoutResult.CLOSED;
        }
        try {
            Optional<FamilyRef> family = families.resolveFamily(RefreshMaterial.fromRawToken(presentedRefresh));
            if (family.isPresent()) {
                families.revokeFamily(family.get().accountId(), family.get().familyId(), "LOGOUT");
            }
            return LogoutResult.CLOSED;
        } catch (AccountStatusStoreException | RefreshFamilyStoreException unavailable) {
            return LogoutResult.UNAVAILABLE;
        }
    }

    /** 쿠키 Max-Age: 유휴 30일을 넘지 않고 절대 만료를 넘지 않는다. */
    private long maxAge(long absoluteExpiresAt) {
        long remaining = absoluteExpiresAt - clock.instant().getEpochSecond();
        return Math.max(0, Math.min(RefreshTokenLifetime.IDLE.getSeconds(), remaining));
    }
}
