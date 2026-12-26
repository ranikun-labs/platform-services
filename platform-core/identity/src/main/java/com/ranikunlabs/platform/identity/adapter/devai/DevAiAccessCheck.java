package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.RevokePendingPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;

import java.util.Objects;
import java.util.Optional;

/**
 * Dev AI Access를 받는 모든 경로가 함께 쓰는 확인(계약 부록 P.6). 토큰 검증 뒤 계정 상태를 매번 다시 읽는다. 결과를 저장하지 않는다.
 * 경로마다 판정을 따로 두면 한쪽만 고쳐지므로 여기 한 곳에 둔다.
 */
public final class DevAiAccessCheck {

    private static final String PREFIX = "Bearer ";

    public enum Denial {
        /** Bearer 없음, 토큰 결함, 폐기 시각 이전에 발급된 토큰. 서로 구분하지 않는다. */
        UNAUTHENTICATED,
        /** 계정이 ACTIVE가 아니거나 Dev AI 이용 권한이 없다. */
        NOT_GRANTED,
        /** 서명 키나 저장소를 읽지 못했다. 통과시키지 않는다. */
        UNAVAILABLE
    }

    public sealed interface Result permits Allowed, Denied {
    }

    public record Allowed(DevAiAccessTokenVerifier.Verified token) implements Result {
        @Override
        public String toString() {
            return "Allowed[redacted]";
        }
    }

    public record Denied(Denial reason) implements Result {
    }

    private final DevAiAccessTokenVerifier verifier;
    /** 연결 해제 전용 Access 검증기(부록 O.5). 해제 경로에서만 있고, 그 밖에는 null이라 해제 전용 Access를 받지 않는다. */
    private final DevAiAccessTokenVerifier disconnectOnly;
    private final AccountStatusMirrorPort accountStatus;
    /** null이면 ACTIVE만 본다(연결 해제). */
    private final RevokePendingPort revokePending;

    /** ACTIVE이고 GRANTED이며 미완료 회수 표식이 없고, 두 폐기 시각 뒤에 발급된 토큰만 통과한다. */
    public DevAiAccessCheck(DevAiAccessTokenVerifier verifier, AccountStatusMirrorPort accountStatus, RevokePendingPort revokePending) {
        this(verifier, null, accountStatus, Objects.requireNonNull(revokePending));
    }

    private DevAiAccessCheck(DevAiAccessTokenVerifier verifier, DevAiAccessTokenVerifier disconnectOnly,
                             AccountStatusMirrorPort accountStatus, RevokePendingPort revokePending) {
        this.verifier = Objects.requireNonNull(verifier);
        this.disconnectOnly = disconnectOnly;
        this.accountStatus = Objects.requireNonNull(accountStatus);
        this.revokePending = revokePending;
    }

    /**
     * 연결 해제 핸드오프용: 토큰이 유효하고 계정이 ACTIVE이면 통과한다. 자격(devAiAccess)이 REVOKED이거나 회수 표식이 열려 있어도
     * 막지 않는다. 권한이 회수된 계정이 자기 연결을 끊고 기존 권한을 폐기하는 길을 닫으면 안 되기 때문이다.
     */
    public static DevAiAccessCheck activeAccountOnly(DevAiAccessTokenVerifier verifier, DevAiAccessTokenVerifier disconnectOnly,
                                                     AccountStatusMirrorPort accountStatus) {
        return new DevAiAccessCheck(verifier, disconnectOnly, accountStatus, null);
    }

    /** @param authorization {@code Authorization} 헤더 값 그대로 */
    public Result check(String authorization) {
        if (authorization == null || !authorization.startsWith(PREFIX)) {
            return new Denied(Denial.UNAUTHENTICATED);
        }
        Optional<DevAiAccessTokenVerifier.Verified> verified;
        try {
            verified = verifier.verify(authorization.substring(PREFIX.length()));
            if (verified.isEmpty() && disconnectOnly != null) {
                verified = disconnectOnly.verify(authorization.substring(PREFIX.length()));
            }
        } catch (DevAiAccessTokenVerifier.KeyUnavailableException keyFailure) {
            // 서명 키를 못 읽는 것은 토큰 결함이 아니다. 통과시키지 않고 구분한다.
            return new Denied(Denial.UNAVAILABLE);
        }
        if (verified.isEmpty()) {
            return new Denied(Denial.UNAUTHENTICATED);
        }
        try {
            return checkAccount(verified.get());
        } catch (AccountStatusStoreException unavailable) {
            return new Denied(Denial.UNAVAILABLE);
        }
    }

    private Result checkAccount(DevAiAccessTokenVerifier.Verified token) {
        Optional<AccountStatusMirror> stored = accountStatus.read(token.accountId());
        boolean active = stored.isPresent() && stored.get().status() == AccountStatus.ACTIVE;
        boolean eligible = revokePending == null
                ? active
                : active && stored.get().devAiGranted() && !revokePending.isOpen(token.accountId());
        if (!eligible) {
            return new Denied(Denial.NOT_GRANTED);
        }
        // 계약 부록 P.6: 발급 시각이 폐기 시각 이하이면 거부한다. 연결 해제는 자격이 회수된 이용자도 쓰므로 revokedAfter만 본다.
        boolean accepted = revokePending == null
                ? stored.get().acceptsAccessIssuedAt(token.issuedAt())
                : stored.get().acceptsConsentAccessIssuedAt(token.issuedAt());
        return accepted ? new Allowed(token) : new Denied(Denial.UNAUTHENTICATED);
    }
}
