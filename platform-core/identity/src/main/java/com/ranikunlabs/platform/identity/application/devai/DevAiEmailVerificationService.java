package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStorePort;
import com.ranikunlabs.platform.identity.application.port.devai.DevAiAccountDirectory;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.ConfirmResult;
import com.ranikunlabs.platform.identity.application.port.devai.EmailVerificationStore.PendingCode;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeHasher;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.DevAiLoginId;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 이메일 인증 요청·확인. 요청은 계정 존재·상태·쿨다운과 무관하게 같은 결과(ACCEPTED)를 돌려 계정 존재를 드러내지 않는다.
 * 코드 TTL·최대 시도·재전송 간격은 Owner 값이 없어(UNKNOWN) 설정 필수값으로 받는다.
 * 확인에 성공하면 저장소가 계정 활성화와 Open Beta 자격을 한 번에 쓴다(RPL-446). 이 서비스는 자격을 따로 쓰지 않는다.
 */
public class DevAiEmailVerificationService {

    private static final Logger LOG = LoggerFactory.getLogger(DevAiEmailVerificationService.class);

    public static final int CODE_DIGITS = 6;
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

    /** 모든 분기를 같은 응답 하한 뒤에 돌려준다(RPL-446). 처리 로직은 {@link #requestBody}에 그대로 둔다. */
    public RequestResult request(String loginId) {
        long start = floor.begin();
        try {
            return requestBody(loginId);
        } finally {
            floor.finish(start);
        }
    }

    private RequestResult requestBody(String loginId) {
        Optional<String> normalized = DevAiLoginId.normalize(loginId);
        if (normalized.isEmpty()) {
            return RequestResult.INVALID_INPUT;
        }
        Optional<UUID> accountId = directory.accountIdByLoginId(normalized.get());
        if (accountId.isEmpty()) {
            return RequestResult.ACCEPTED;
        }
        UUID id = accountId.get();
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
            return confirmBody(loginId, code);
        } finally {
            floor.finish(start);
        }
    }

    private ConfirmOutcome confirmBody(String loginId, String code) {
        Optional<String> normalized = DevAiLoginId.normalize(loginId);
        if (normalized.isEmpty() || code == null || !CODE.matcher(code).matches()) {
            return ConfirmOutcome.INVALID_INPUT;
        }
        Optional<UUID> accountId = directory.accountIdByLoginId(normalized.get());
        if (accountId.isEmpty()) {
            return ConfirmOutcome.REJECTED;
        }
        UUID id = accountId.get();
        PendingCode pending = store.read(id).orElse(null);
        long now = clock.instant().getEpochSecond();
        if (pending == null || now >= pending.expiresAt() || pending.attempts() >= settings.maxAttempts()) {
            return ConfirmOutcome.REJECTED;
        }
        // 비교 전에 시도를 원자적으로 예약한다. 동시 요청이 같은 attempts를 읽어도 상한 이상은 통과하지 못한다.
        if (!store.reserveAttempt(id, settings.maxAttempts(), now)) {
            return ConfirmOutcome.REJECTED;
        }
        // 같은 이메일의 실패 총량을 계정 시도와 같은 시점(비교 전)에 올린다. 계정을 바꿔도(재발급·재가입) 이 총량은 이어진다.
        Optional<String> email = directory.primaryEmail(id);
        if (email.isEmpty() || !store.reserveEmailAttempt(email.get(), now, settings.emailAttemptLimit(),
                settings.emailAttemptWindowSeconds())) {
            return ConfirmOutcome.REJECTED;
        }
        String presented = hasher.hash(id, code);
        if (!MessageDigest.isEqual(presented.getBytes(StandardCharsets.UTF_8), pending.codeHash().getBytes(StandardCharsets.UTF_8))) {
            return ConfirmOutcome.REJECTED;
        }
        if (store.confirm(id, presented, settings.maxAttempts()) != ConfirmResult.CONFIRMED) {
            return ConfirmOutcome.REJECTED;
        }
        return ConfirmOutcome.CONFIRMED;
    }

    private static String newCode() {
        int value = Math.floorMod(java.nio.ByteBuffer.wrap(SecureTokenGenerator.bytes(4)).getInt(), 1_000_000);
        return String.format("%0" + CODE_DIGITS + "d", value);
    }
}
