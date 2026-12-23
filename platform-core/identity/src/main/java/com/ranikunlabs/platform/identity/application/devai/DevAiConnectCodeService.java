package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeHasher;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeMailer;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeStore;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeStore.Check;
import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeStore.Key;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import com.ranikunlabs.platform.identity.core.LoginEvidence;
import com.ranikunlabs.platform.identity.core.MaskedEmail;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Google 로그인 이용자의 연결 확인(부록 M.7, RPL-557). 가입한 이메일로 받은 코드를 확인하면 같은 로그인, 같은 연결 요청, 같은 앱의
 * 연결 동의에만 600초 동안 쓸 수 있다. 재인증이 아니며 로그인 시각을 바꾸지 않는다.
 *
 * <p>계정 상태, 자격, 토큰 폐기 시각은 이 서비스를 부르기 전에 동의 경로의 Bearer 필터가 확인한다.
 */
public final class DevAiConnectCodeService {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiConnectCodeService.class);

    public static final long CODE_TTL_SECONDS = 300;
    public static final long RESEND_AFTER_SECONDS = 60;
    /** 확인의 효력. 확인 뒤 이 시간 안에만 동의할 수 있다. */
    public static final long VERIFIED_SECONDS = 600;
    public static final int MAX_ATTEMPTS = 5;
    public static final int MAX_SENDS = 3;

    static final String AUDIT_SENT = "DEV_AI_CONNECT_CODE_SENT";
    static final String AUDIT_LOCKED = "DEV_AI_CONNECT_CODE_LOCKED";

    public sealed interface RequestResult permits Sent, AlreadyVerified, Refused {
    }

    public sealed interface ConfirmResult permits Verified, Refused {
    }

    public record Sent(String maskedEmail, long expiresIn, long resendAfter) implements RequestResult {
    }

    public record AlreadyVerified() implements RequestResult {
    }

    public record Verified() implements ConfirmResult {
    }

    public enum Refused implements RequestResult, ConfirmResult {
        /** 로그인 방법, 연결 요청, 시간 가운데 하나가 맞지 않는다. 구분하지 않는다. */
        RECENT_LOGIN_REQUIRED,
        /** 이 연결 요청의 기록이 다른 로그인이나 다른 앱의 것이거나, 확인의 효력이 지났다. */
        RESTART_REQUIRED,
        /** 틀림, 만료, 이미 씀, 다른 앱. 구분하지 않는다. */
        CODE_INVALID,
        LIMITED,
        UNAVAILABLE
    }

    private final ConnectCodeStore store;
    private final ConnectCodeHasher hasher;
    private final ConnectCodeMailer mailer;
    private final Clock clock;

    public DevAiConnectCodeService(ConnectCodeStore store, ConnectCodeHasher hasher, ConnectCodeMailer mailer, Clock clock) {
        this.store = Objects.requireNonNull(store);
        this.hasher = Objects.requireNonNull(hasher);
        this.mailer = Objects.requireNonNull(mailer);
        this.clock = Objects.requireNonNull(clock);
    }

    /** 검사 순서는 계약 M.7.4와 같다. 기존 기록에서 답이 정해지면 뒤의 검사로 넘어가지 않는다. */
    public RequestResult request(UUID accountId, LoginEvidence login, String clientId, String interactionUid, String appName) {
        if (!usable(login, interactionUid)) {
            return Refused.RECENT_LOGIN_REQUIRED;
        }
        Key key = new Key(accountId, interactionUid);
        long now = now();
        Check read = store.find(key).orElse(null);
        RequestResult settled = settledBy(read, login, clientId, now);
        if (settled != null) {
            return settled;
        }
        if (!login.recentGoogle(now)) {
            return Refused.RECENT_LOGIN_REQUIRED;
        }
        if (read != null && (read.attempts() >= MAX_ATTEMPTS || read.sends() >= MAX_SENDS || now - read.lastSentAt() < RESEND_AFTER_SECONDS)) {
            return Refused.LIMITED;
        }
        Optional<String> email = store.verifiedEmail(accountId);
        if (email.isEmpty()) {
            LOG.warn("connect code refused: reason=no_verified_email");
            return Refused.UNAVAILABLE;
        }
        if (store.attemptsExhausted(email.get(), now) || !store.reserveSend(email.get(), now)) {
            return Refused.LIMITED;
        }
        String code = newCode();
        Check next = new Check(clientId, login.ref(), hasher.hash(accountId, interactionUid, clientId, login.ref(), code),
                now + CODE_TTL_SECONDS, read == null ? 0 : read.attempts(), read == null ? 1 : read.sends() + 1, now, null);
        if (!store.saveCode(key, read, next)) {
            // 다른 탭이 먼저 보냈거나 확인을 끝냈다. 이 요청은 메일을 보내지 않는다.
            RequestResult other = settledBy(store.find(key).orElse(null), login, clientId, now);
            return other == null ? Refused.LIMITED : other;
        }
        try {
            mailer.send(email.get(), appName, code, CODE_TTL_SECONDS);
        } catch (SendFailedException failure) {
            LOG.warn("connect code mail failed");
            return Refused.UNAVAILABLE;
        }
        auditQuietly(accountId, AUDIT_SENT, clientId, true, now);
        return new Sent(MaskedEmail.of(email.get()), CODE_TTL_SECONDS, RESEND_AFTER_SECONDS);
    }

    /** 두 횟수를 모두 올린 뒤에만 비교한다. 하나라도 올리지 못하면 맞는 코드라도 확인하지 않는다. */
    public ConfirmResult confirm(UUID accountId, LoginEvidence login, String clientId, String interactionUid, String code) {
        if (!usable(login, interactionUid)) {
            return Refused.RECENT_LOGIN_REQUIRED;
        }
        Key key = new Key(accountId, interactionUid);
        long now = now();
        Check read = store.find(key).orElse(null);
        if (read == null || !read.sameLogin(clientId, login.ref()) || read.verifiedAt() != null || now >= read.codeExpiresAt()) {
            return Refused.CODE_INVALID;
        }
        if (read.attempts() >= MAX_ATTEMPTS) {
            return Refused.LIMITED;
        }
        Optional<String> email = store.verifiedEmail(accountId);
        if (email.isEmpty()) {
            LOG.warn("connect code refused: reason=no_verified_email");
            return Refused.UNAVAILABLE;
        }
        if (!store.raiseAttempts(key, read)) {
            return Refused.CODE_INVALID;
        }
        if (!store.reserveAttempt(email.get(), now)) {
            auditQuietly(accountId, AUDIT_LOCKED, clientId, false, now);
            return Refused.LIMITED;
        }
        String presented = hasher.hash(accountId, interactionUid, clientId, login.ref(), code);
        boolean matches = MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), read.codeHash().getBytes(StandardCharsets.UTF_8));
        if (matches && store.markVerified(key, read, now)) {
            return new Verified();
        }
        if (!matches && read.attempts() + 1 >= MAX_ATTEMPTS) {
            auditQuietly(accountId, AUDIT_LOCKED, clientId, false, now);
        }
        return Refused.CODE_INVALID;
    }

    private static boolean usable(LoginEvidence login, String interactionUid) {
        return login != null && login.isGoogle() && login.ref() != null && login.boundTo(interactionUid);
    }

    private static RequestResult settledBy(Check read, LoginEvidence login, String clientId, long now) {
        if (read == null) {
            return null;
        }
        if (!read.sameLogin(clientId, login.ref())) {
            return Refused.RESTART_REQUIRED;
        }
        if (read.verifiedAt() == null) {
            return null;
        }
        return now - read.verifiedAt() <= VERIFIED_SECONDS ? new AlreadyVerified() : Refused.RESTART_REQUIRED;
    }

    /** 이미 정해진 결과를 감사 실패로 바꾸지 않는다. 고정 코드만 로그에 남긴다(M.7.5). */
    private void auditQuietly(UUID accountId, String action, String clientId, boolean success, long now) {
        try {
            store.audit(accountId, action, clientId, success, now);
        } catch (AccountStatusStoreException failure) {
            LOG.warn("connect code audit failed: action={}", action);
        }
    }

    private static String newCode() {
        return String.format("%06d", Math.floorMod(ByteBuffer.wrap(SecureTokenGenerator.bytes(4)).getInt(), 1_000_000));
    }

    private long now() {
        return clock.instant().getEpochSecond();
    }
}
