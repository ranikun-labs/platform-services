package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordHashPort;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetCodeHasher;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetMailer;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore.Account;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore.AuditEvent;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetStore.Code;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Dev AI 비밀번호 재설정(인증 계약 부록 P, RPL-631).
 *
 * <p>요청과 확인 모두 계정이 없음, Google 전용, 미인증, 정지·탈퇴를 응답과 최소 응답 시간에서 구분하지 않는다. 503은 요청한 계정과
 * 무관한 사전 확인이 실패했거나, 맞는 코드를 낸 뒤 저장에 실패했을 때만 나온다.
 *
 * <p>최소 응답 시간은 모든 요청에 공통인 준비(저장소·키·메일 확인, 비밀번호 해시)가 끝난 뒤부터 잰다. 준비가 느린 첫 요청에서도
 * 계정별 처리에 쓸 시간이 줄지 않는다. 준비 전에 끝나는 400과 503은 요청 시작부터 잰다.
 *
 * <p>재설정은 정지 해제, 이메일 인증, 이용 자격 부여, 자동 로그인을 하지 않는다.
 */
public class DevAiPasswordResetService {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiPasswordResetService.class);
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");

    /** 부록 P.4의 값. */
    public static final long CODE_TTL_SECONDS = 600;
    public static final int MAX_CODE_ATTEMPTS = 5;

    public enum RequestResult { ACCEPTED, INVALID_INPUT }

    public sealed interface ConfirmResult permits Changed, Rejected, InvalidInput {
    }

    /** @param loginAvailableAfter 새 비밀번호로 로그인할 수 있을 때까지의 초 */
    public record Changed(long loginAvailableAfter) implements ConfirmResult {
    }

    /** 틀림, 만료, 사용됨, 횟수 초과, 대상이 아닌 계정을 구분하지 않는다. */
    public record Rejected() implements ConfirmResult {
    }

    public record InvalidInput() implements ConfirmResult {
    }

    private final PasswordResetStore store;
    private final PasswordResetCodeHasher codes;
    private final PasswordHashPort passwords;
    private final PasswordResetMailer mailer;
    private final Clock clock;
    private final ResponseTimeFloor floor;
    private final int dailyMailLimit;

    /** @param dailyMailLimit 재설정 메일의 하루 전체 한도 */
    public DevAiPasswordResetService(PasswordResetStore store, PasswordResetCodeHasher codes, PasswordHashPort passwords,
                                     PasswordResetMailer mailer, Clock clock, ResponseTimeFloor floor, int dailyMailLimit) {
        if (dailyMailLimit < 1) {
            throw new IllegalArgumentException("daily mail limit must be positive");
        }
        this.store = Objects.requireNonNull(store);
        this.codes = Objects.requireNonNull(codes);
        this.passwords = Objects.requireNonNull(passwords);
        this.mailer = Objects.requireNonNull(mailer);
        this.clock = Objects.requireNonNull(clock);
        this.floor = Objects.requireNonNull(floor);
        this.dailyMailLimit = dailyMailLimit;
    }

    public RequestResult request(String email) {
        long start = floor.begin();
        try {
            Optional<String> normalized = DevAiEmail.normalize(email);
            if (normalized.isEmpty()) {
                return RequestResult.INVALID_INPUT;
            }
            requireDependencies();
            start = floor.begin();
            try {
                sendIfAllowed(normalized.get());
            } catch (RuntimeException failure) {
                logFailure("PASSWORD_RESET_REQUEST_STEP_FAILED", failure);
            }
            return RequestResult.ACCEPTED;
        } finally {
            floor.finish(start);
        }
    }

    private void sendIfAllowed(String email) {
        Instant now = clock.instant();
        Optional<Account> owner = store.activeOwner(email);
        Code previous = owner.filter(Account::hasPassword).flatMap(a -> store.readCode(a.accountId())).orElse(null);
        // 시도 상한에 닿은 코드는 원래 만료 시각까지 다시 보내기로 풀리지 않는다. 발송 한도도 쓰지 않는다.
        boolean live = previous != null && !previous.consumed() && now.getEpochSecond() < previous.expiresAt();
        if (live && previous.attempts() >= MAX_CODE_ATTEMPTS) {
            return;
        }
        // 계정이 없거나 대상이 아닌 이메일도 같은 방식으로 센다.
        if (!store.reserveEmailSend(email, now) || owner.isEmpty() || !dailyMailAllowed(now)) {
            return;
        }
        Account account = owner.get();
        if (!account.hasPassword()) {
            send("PASSWORD_RESET_GOOGLE_NOTICE_FAILED", () -> mailer.sendGoogleNotice(account.email()));
            return;
        }
        String code = newCode();
        Code next = new Code(codes.hash(account.accountId(), account.email(), code),
                now.getEpochSecond() + CODE_TTL_SECONDS, live ? previous.attempts() : 0, false);
        if (store.replaceCode(account.accountId(), previous, next, now)
                && send("PASSWORD_RESET_CODE_MAIL_FAILED",
                        () -> sendCode(account, code))) {
            audit(account.accountId(), AuditEvent.DEV_AI_PASSWORD_RESET_REQUESTED);
        }
    }

    private void sendCode(Account account, String code) throws SendFailedException {
        if (account.loginId() == null) {
            mailer.sendCodeForEmailLogin(account.email(), code, CODE_TTL_SECONDS);
        } else {
            mailer.sendCode(account.email(), account.loginId(), code, CODE_TTL_SECONDS);
        }
    }

    /** 한도의 80%와 100%에 닿으면 운영자 알림용 고정 코드를 남긴다. */
    private boolean dailyMailAllowed(Instant now) {
        Optional<Integer> used = store.reserveDailyMail(dailyMailLimit, now);
        if (used.isEmpty() || used.get() == dailyMailLimit) {
            LOG.error("password reset alert code=PASSWORD_RESET_MAIL_LIMIT_REACHED");
        } else if (used.get() == Math.ceilDiv(dailyMailLimit * 4L, 5)) {
            LOG.warn("password reset alert code=PASSWORD_RESET_MAIL_LIMIT_80_PERCENT");
        }
        return used.isPresent();
    }

    public ConfirmResult confirm(String email, String code, String newPassword) {
        long start = floor.begin();
        try {
            Optional<String> normalized = DevAiEmail.normalize(email);
            if (normalized.isEmpty() || code == null || !CODE.matcher(code).matches()
                    || !DevAiSignupService.passwordAcceptable(newPassword)) {
                return new InvalidInput();
            }
            requireDependencies();
            // 해시 계산은 계정과 코드에 관계없이 항상 한다. 결과에 따라 시간이 달라지지 않게 한다.
            String passwordHash = passwords.hash(newPassword);
            start = floor.begin();
            Optional<Matched> matched = matchOrReject(normalized.get(), code);
            return matched.isEmpty() ? new Rejected() : change(matched.get(), passwordHash);
        } finally {
            floor.finish(start);
        }
    }

    private record Matched(Account account, String codeHash) {
    }

    /** 코드가 맞는지 끝까지 확인하지 못하면 맞은 것으로 처리하지 않는다. */
    private Optional<Matched> matchOrReject(String email, String code) {
        try {
            return match(email, code);
        } catch (RuntimeException failure) {
            logFailure("PASSWORD_RESET_CONFIRM_STEP_FAILED", failure);
            return Optional.empty();
        }
    }

    private Optional<Matched> match(String email, String code) {
        Instant now = clock.instant();
        boolean emailAllowed = store.reserveEmailAttempt(email, now);
        Optional<Account> owner = store.activeOwner(email).filter(Account::hasPassword);
        if (!emailAllowed || owner.isEmpty()) {
            return Optional.empty();
        }
        Account account = owner.get();
        Optional<Code> reserved = store.reserveCodeAttempt(account.accountId(), MAX_CODE_ATTEMPTS, now);
        if (reserved.isEmpty()) {
            return Optional.empty();
        }
        String presented = codes.hash(account.accountId(), account.email(), code);
        if (MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8),
                reserved.get().hash().getBytes(StandardCharsets.UTF_8))) {
            return Optional.of(new Matched(account, presented));
        }
        if (reserved.get().attempts() >= MAX_CODE_ATTEMPTS) {
            audit(account.accountId(), AuditEvent.DEV_AI_PASSWORD_RESET_LOCKED);
        }
        return Optional.empty();
    }

    private ConfirmResult change(Matched matched, String passwordHash) {
        Instant now = clock.instant();
        Optional<Long> loginAvailableAfter = require("PASSWORD_RESET_CHANGE_UNAVAILABLE", () -> store.changePassword(
                new PasswordResetStore.Change(matched.account(), matched.codeHash(), MAX_CODE_ATTEMPTS, passwordHash, now)));
        if (loginAvailableAfter.isEmpty()) {
            return new Rejected();
        }
        // 완료 메일은 발송 한도로 막지 않는다. 실패해도 이미 바뀐 비밀번호를 되돌리지 않는다.
        send("PASSWORD_RESET_CHANGED_MAIL_FAILED", () -> mailer.sendChanged(matched.account().email(), now));
        return new Changed(loginAvailableAfter.get());
    }

    /** 요청한 계정과 무관한 확인. 실패하면 모든 요청이 같은 503으로 끝난다. */
    private void requireDependencies() {
        require("PASSWORD_RESET_STORE_UNAVAILABLE", () -> {
            store.requireAvailable();
            return true;
        });
        require("PASSWORD_RESET_KEY_UNAVAILABLE", () -> codes.hash(UUID.randomUUID(), "", "000000"));
        require("PASSWORD_RESET_MAIL_UNAVAILABLE", () -> {
            mailer.prepare();
            return true;
        });
    }

    @FunctionalInterface
    private interface Mail {
        void send() throws SendFailedException;
    }

    private static boolean send(String failureCode, Mail mail) {
        try {
            mail.send();
            return true;
        } catch (SendFailedException | RuntimeException failure) {
            logFailure(failureCode, failure);
            return false;
        }
    }

    private void audit(UUID accountId, AuditEvent event) {
        try {
            store.audit(accountId, event, clock.instant());
        } catch (RuntimeException failure) {
            logFailure("PASSWORD_RESET_AUDIT_FAILED", failure);
        }
    }

    private static <T> T require(String code, Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException failure) {
            logFailure(code, failure);
            throw new AccountStatusStoreException("password reset dependency is unavailable", null);
        }
    }

    /** 고정 코드와 예외 종류만 남긴다. 메시지와 식별자는 싣지 않는다. */
    private static void logFailure(String code, Exception failure) {
        LOG.error("password reset failure code={} error={}", code, failure.getClass().getSimpleName());
    }

    private static String newCode() {
        // 2^32를 1,000,000으로 나눈 나머지의 치우침은 코드 하나당 0.03% 미만이다. 가입 인증 코드와 같은 방식이다.
        int value = Math.floorMod(ByteBuffer.wrap(SecureTokenGenerator.bytes(4)).getInt(), 1_000_000);
        return String.format("%06d", value);
    }
}
