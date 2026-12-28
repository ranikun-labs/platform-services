package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.ConfirmResult;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.PendingCode;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.SignupMarker;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeHasher;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.core.DevAiLoginId;
import com.ranikunlabs.platform.identity.core.DevAiSignupMarker;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 이메일 인증 요청·확인. 요청은 계정 존재·상태·쿨다운과 무관하게 같은 결과(ACCEPTED)를 돌려 계정 존재를 드러내지 않는다.
 * 코드 TTL·최대 시도·재전송 간격은 Owner 값이 없어(UNKNOWN) 설정 필수값으로 받는다.
 * 확인에 성공하면 저장소가 계정 활성화와 Open Beta 자격을 한 번에 쓴다(RPL-446). 이 서비스는 자격을 따로 쓰지 않는다.
 */
public class DevAiEmailVerificationService {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiEmailVerificationService.class);

    public static final int CODE_DIGITS = 6;
    /** 표식이 없는 계정의 비교 상대. 어떤 표식의 해시도 아니다(길이만 같다). */
    private static final String NO_MARKER_HASH = "-".repeat(64);
    private static final Pattern CODE = Pattern.compile("[0-9]{" + CODE_DIGITS + "}");

    public enum RequestResult { ACCEPTED, INVALID_INPUT }

    public enum ConfirmOutcome { CONFIRMED, REJECTED, INVALID_INPUT }

    /** 이메일 단위 확인 실패 총량 기본값(RPL-446 보강). 설정 필수값을 늘리지 않으려고 코드에 둔다(배포 변수 추가 없음). */
    public static final int DEFAULT_EMAIL_ATTEMPT_LIMIT = 10;
    public static final long DEFAULT_EMAIL_ATTEMPT_WINDOW_SECONDS = 86_400;

    /**
     * @param attemptLockoutSeconds 계정 코드의 시도 상한에 닿은 뒤 새 코드를 받을 수 없는 시간. 영구 잠금은 없다(Owner 결정: 기본 15분)
     * @param emailAttemptLimit 같은 이메일의 확인 실패 총량 상한(기간 안). 재발급·잠금 해제·재가입과 무관하게 센다
     * @param emailAttemptWindowSeconds 위 총량의 기간(기본 24시간)
     */
    public record Settings(long codeTtlSeconds, int maxAttempts, long resendCooldownSeconds, long attemptLockoutSeconds,
                           int emailAttemptLimit, long emailAttemptWindowSeconds) {
        public Settings {
            if (codeTtlSeconds < 1 || maxAttempts < 1 || resendCooldownSeconds < 1 || attemptLockoutSeconds < 1
                    || emailAttemptLimit < 1 || emailAttemptWindowSeconds < 1) {
                throw new IllegalArgumentException("verification settings must be positive");
            }
        }

        /** 이메일 총량은 코드 기본값(10회·24시간)을 쓴다. */
        public Settings(long codeTtlSeconds, int maxAttempts, long resendCooldownSeconds, long attemptLockoutSeconds) {
            this(codeTtlSeconds, maxAttempts, resendCooldownSeconds, attemptLockoutSeconds,
                    DEFAULT_EMAIL_ATTEMPT_LIMIT, DEFAULT_EMAIL_ATTEMPT_WINDOW_SECONDS);
        }
    }

    private final DevAiAccountDirectory directory;
    private final AccountStatusStorePort status;
    private final EmailVerificationStore store;
    private final EmailSendQuota sendQuota;
    private final VerificationCodeHasher hasher;
    private final VerificationCodeSender sender;
    private final Clock clock;
    private final Settings settings;
    private final ResponseTimeFloor floor;

    public DevAiEmailVerificationService(
            DevAiAccountDirectory directory, AccountStatusStorePort status, EmailVerificationStore store, EmailSendQuota sendQuota,
            VerificationCodeHasher hasher, VerificationCodeSender sender,
            Clock clock, Settings settings, ResponseTimeFloor floor) {
        this.directory = Objects.requireNonNull(directory);
        this.status = Objects.requireNonNull(status);
        this.store = Objects.requireNonNull(store);
        this.sendQuota = Objects.requireNonNull(sendQuota);
        this.hasher = Objects.requireNonNull(hasher);
        this.sender = Objects.requireNonNull(sender);
        this.clock = Objects.requireNonNull(clock);
        this.settings = Objects.requireNonNull(settings);
        this.floor = Objects.requireNonNull(floor);
    }

    /** 확인할 계정과, 그 계정에서 비울 가입 표식의 해시(표식 없이 확인하는 계정은 null). */
    private record Target(UUID accountId, String markerHash) {
    }

    /** 모든 분기를 같은 응답 하한 뒤에 돌려준다(RPL-446). 처리 로직은 {@link #requestBody}에 그대로 둔다. */
    public RequestResult request(String loginId) {
        long start = floor.begin();
        try {
            return requestBody(byLoginId(loginId));
        } finally {
            floor.finish(start);
        }
    }

    /**
     * 아이디 없이 가입한 계정의 코드 요청(RPL-673). 이메일과 가입 표식을 함께 받는다. 표식이 맞지 않으면 그 계정에 아무것도 하지 않고 같은 결과를 돌려준다.
     */
    public RequestResult requestForSignup(String email, String signupMarker) {
        long start = floor.begin();
        try {
            return requestBody(bySignupMarker(email, signupMarker));
        } finally {
            floor.finish(start);
        }
    }

    /** 이용자가 정한 로그인 ID로 계정을 찾는다. 형식이 틀리면 빈 값이다(저장소를 읽지 않는다). */
    private Optional<Supplier<Optional<Target>>> byLoginId(String loginId) {
        return DevAiLoginId.normalize(loginId).map(normalized -> () ->
                require("VERIFICATION_LOOKUP_UNAVAILABLE", () -> directory.accountIdByLoginId(normalized))
                        .map(id -> new Target(id, null)));
    }

    /** 이메일 소유 계정을 찾고, 그 계정의 표식과 맞을 때만 돌려준다. 형식이 틀리면 빈 값이다(저장소를 읽지 않는다). */
    private Optional<Supplier<Optional<Target>>> bySignupMarker(String email, String signupMarker) {
        if (!DevAiSignupMarker.wellFormed(signupMarker)) {
            return Optional.empty();
        }
        return DevAiEmail.normalize(email).map(normalized -> () -> {
            Optional<UUID> owner = require("VERIFICATION_LOOKUP_UNAVAILABLE", () -> directory.accountIdByEmail(normalized));
            // 계정이 없어도 같은 읽기와 비교를 한다.
            UUID id = owner.orElseGet(UUID::randomUUID);
            var stored = require("VERIFICATION_MARKER_READ_UNAVAILABLE", () -> store.readSignupMarker(id));
            boolean same = DevAiSignupMarker.matches(stored.map(SignupMarker::markerHash).orElse(NO_MARKER_HASH), signupMarker);
            boolean live = stored.isPresent() && clock.instant().getEpochSecond() < stored.get().expiresAt();
            return owner.isPresent() && same && live
                    ? Optional.of(new Target(id, stored.get().markerHash())) : Optional.empty();
        });
    }

    private RequestResult requestBody(Optional<Supplier<Optional<Target>>> lookup) {
        if (lookup.isEmpty()) {
            return RequestResult.INVALID_INPUT;
        }
        requireDependencies();
        Optional<Target> target = lookup.get().get();
        if (target.isEmpty()) {
            return RequestResult.ACCEPTED;
        }
        try {
            return issueAndSend(target.get().accountId());
        } catch (RuntimeException failure) {
            // 계정별 단계의 실패는 발송 실패와 같이 다룬다. 응답은 같고 운영자는 로그의 코드로 안다.
            logFailure("VERIFICATION_REQUEST_STEP_FAILED", failure);
            return RequestResult.ACCEPTED;
        }
    }

    private RequestResult issueAndSend(UUID id) {
        AccountStatusMirror stored = status.read(id).orElse(null);
        if (stored == null || stored.status() != AccountStatus.INACTIVE) {
            return RequestResult.ACCEPTED;
        }
        long now = clock.instant().getEpochSecond();
        Optional<PendingCode> existing = store.read(id);
        if (existing.isPresent() && now < existing.get().issuedAt() + settings.resendCooldownSeconds()) {
            return RequestResult.ACCEPTED;
        }
        // 이메일 잠금을 다른 계정이 인수했으면 이 옛 계정에는 메일을 보내지 않는다(응답은 같다).
        Optional<String> email = directory.ownsEmailLock(id) ? directory.primaryEmail(id) : Optional.empty();
        if (email.isEmpty()) {
            return RequestResult.ACCEPTED;
        }
        // 같은 이메일의 확인 실패 총량이 상한에 닿았으면 계정 상태와 무관하게 새 코드를 내지 않는다(응답은 같다).
        if (store.emailAttemptsExhausted(email.get(), now, settings.emailAttemptLimit(), settings.emailAttemptWindowSeconds())) {
            return RequestResult.ACCEPTED;
        }
        int carried = existing.map(PendingCode::attempts).orElse(0);
        long lastAttemptAt = existing.map(PendingCode::lastAttemptAt).orElse(0L);
        int written = carried;
        if (carried >= settings.maxAttempts()) {
            // 상한에 닿은 계정은 임시 제한 시간 동안 재발급으로 풀리지 않는다(새 코드도, 시도 횟수 초기화도 없다). 응답은 같다.
            // 제한은 상한에 닿은 시도 시각에서 시작해 고정이며, 그 뒤 들어오는 요청으로 늘어나지 않는다.
            if (now < lastAttemptAt + settings.attemptLockoutSeconds()) {
                return RequestResult.ACCEPTED;
            }
            written = 0;
            lastAttemptAt = 0;
        }
        // 이 주소로 보낼 수 있는 하루 발송 수를 먼저 예약한다(RPL-450). 새 코드를 쓰기 전이라 상한에 닿아도 기존 코드는 그대로 유효하다.
        // 이후 코드 쓰기나 발송이 실패해도 예약은 되돌리지 않는다. 응답은 같다.
        if (!sendQuota.reserve(email.get())) {
            return RequestResult.ACCEPTED;
        }
        String code = newCode();
        if (!store.issue(id, hasher.hash(id, code), now, now + settings.codeTtlSeconds(), carried, written, lastAttemptAt,
                existing.map(PendingCode::issuedAt).orElse(null))) {
            return RequestResult.ACCEPTED;
        }
        try {
            sender.send(email.get(), code, settings.codeTtlSeconds());
        } catch (VerificationCodeSender.SendFailedException failure) {
            // 발송 실패도 202로 통일한다(계정 존재 여부가 응답 코드로 드러나지 않게). 실패는 내부 로그에만 남기고 이메일은 싣지 않는다.
            LOG.warn("verification code delivery failed accountRef={}", AccountStatusCommandService.accountRef(id));
            return RequestResult.ACCEPTED;
        }
        return RequestResult.ACCEPTED;
    }

    /** 확인도 같은 응답 하한을 쓴다. 잠금·시도 판정 순서는 {@link #confirmBody}에서 바꾸지 않는다. */
    public ConfirmOutcome confirm(String loginId, String code) {
        long start = floor.begin();
        try {
            return confirmBody(byLoginId(loginId), code);
        } finally {
            floor.finish(start);
        }
    }

    /** 아이디 없이 가입한 계정의 코드 확인(RPL-673). 표식이 맞지 않으면 시도 횟수를 쓰지 않고 거절한다. */
    public ConfirmOutcome confirmForSignup(String email, String signupMarker, String code) {
        long start = floor.begin();
        try {
            return confirmBody(bySignupMarker(email, signupMarker), code);
        } finally {
            floor.finish(start);
        }
    }

    private ConfirmOutcome confirmBody(Optional<Supplier<Optional<Target>>> lookup, String code) {
        if (lookup.isEmpty() || code == null || !CODE.matcher(code).matches()) {
            return ConfirmOutcome.INVALID_INPUT;
        }
        requireDependencies();
        Optional<Target> target = lookup.get().get();
        if (target.isEmpty()) {
            return ConfirmOutcome.REJECTED;
        }
        UUID id = target.get().accountId();
        Optional<String> matched = matchCodeOrReject(id, code);
        if (matched.isEmpty()) {
            return ConfirmOutcome.REJECTED;
        }
        // 맞는 코드를 낸 요청만 여기에 온다. 저장 실패는 503으로 알려 같은 코드로 다시 시도할 수 있게 한다.
        return require("VERIFICATION_CONFIRM_WRITE_UNAVAILABLE",
                () -> store.confirm(id, matched.get(), settings.maxAttempts(), target.get().markerHash())) == ConfirmResult.CONFIRMED
                ? ConfirmOutcome.CONFIRMED : ConfirmOutcome.REJECTED;
    }

    /** 코드가 맞는지 끝까지 확인하지 못하면 통과시키지 않고 일반 거절과 같이 다룬다. */
    private Optional<String> matchCodeOrReject(UUID id, String code) {
        try {
            return matchCode(id, code);
        } catch (RuntimeException failure) {
            logFailure("VERIFICATION_CONFIRM_STEP_FAILED", failure);
            return Optional.empty();
        }
    }

    /** 시도를 예약하고 코드를 비교한다. 맞으면 저장용 해시, 아니면 빈 값이다. */
    private Optional<String> matchCode(UUID id, String code) {
        PendingCode pending = store.read(id).orElse(null);
        long now = clock.instant().getEpochSecond();
        if (pending == null || now >= pending.expiresAt() || pending.attempts() >= settings.maxAttempts()) {
            return Optional.empty();
        }
        // 비교 전에 시도를 원자적으로 예약한다. 동시 요청이 같은 attempts를 읽어도 상한 이상은 통과하지 못한다.
        if (!store.reserveAttempt(id, settings.maxAttempts(), now)) {
            return Optional.empty();
        }
        // 같은 이메일의 실패 총량을 계정 시도와 같은 시점(비교 전)에 올린다. 계정을 바꿔도(재발급·재가입) 이 총량은 이어진다.
        Optional<String> email = directory.primaryEmail(id);
        if (email.isEmpty() || !store.reserveEmailAttempt(email.get(), now, settings.emailAttemptLimit(),
                settings.emailAttemptWindowSeconds())) {
            return Optional.empty();
        }
        String presented = hasher.hash(id, code);
        if (!MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), pending.codeHash().getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        return Optional.of(presented);
    }

    /**
     * 두 경로가 쓰는 저장소와 키를 요청마다 같은 방식으로 먼저 확인한다(RPL-627). 요청한 계정과 무관한 임의의 ID를 쓰므로 결과는
     * 장애에만 달려 있고, 하나라도 쓸 수 없으면 모든 요청이 같은 503으로 끝난다. 쓰기 확인은 없는 행의 조건부 쓰기라 아무것도 남기지 않는다.
     */
    private void requireDependencies() {
        UUID probe = UUID.randomUUID();
        require("VERIFICATION_STATUS_STORE_UNAVAILABLE", () -> status.read(probe));
        require("VERIFICATION_STORE_READ_UNAVAILABLE", () -> store.read(probe));
        require("VERIFICATION_STORE_WRITE_UNAVAILABLE",
                () -> store.reserveAttempt(probe, settings.maxAttempts(), clock.instant().getEpochSecond()));
        require("VERIFICATION_KEY_UNAVAILABLE", () -> hasher.hash(probe, "0".repeat(CODE_DIGITS)));
    }

    private static <T> T require(String code, Supplier<T> call) {
        try {
            return call.get();
        } catch (RuntimeException failure) {
            logFailure(code, failure);
            throw new AccountStatusStoreException("verification dependency is unavailable", null);
        }
    }

    /** 고정 코드와 예외 종류만 남긴다. 메시지와 식별자는 싣지 않는다. */
    private static void logFailure(String code, RuntimeException failure) {
        LOG.error("verification failure code={} error={} cause={}", code, failure.getClass().getSimpleName(),
                failure.getCause() == null ? "none" : failure.getCause().getClass().getSimpleName());
    }

    private static String newCode() {
        int value = Math.floorMod(java.nio.ByteBuffer.wrap(SecureTokenGenerator.bytes(4)).getInt(), 1_000_000);
        return String.format("%0" + CODE_DIGITS + "d", value);
    }
}
