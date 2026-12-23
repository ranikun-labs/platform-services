package com.ranikunlabs.platform.identity.application.port.handoff;

/** A handoff request was refused. Each subclass has a fixed meaning so callers can map it safely. */
public class HandoffFailureException extends RuntimeException {

    public enum Reason {
        /** The consent confirmation token is absent, mismatched, bound elsewhere, or already used (contract G4). */
        CONSENT_TOKEN_INVALID,
        /** The consent confirmation token is past its 300-second lifetime (contract G4). */
        CONSENT_TOKEN_EXPIRED,
        INVALID_BINDING,
        INVALID_CLIENT,
        ACCOUNT_NOT_ACTIVE,
        /** Dev AI eligibility is not exactly GRANTED (contract §3.10). Absent, REVOKED, and other values are refused. */
        DEV_AI_NOT_GRANTED,
        /** Access의 발급 시각이 지금 읽은 폐기 시각 이하이거나 없다(부록 P.6). 동의 토큰은 소비하지 않는다. */
        ACCESS_REVOKED,
        /** 이 연결 요청에 쓸 수 있는 최근 로그인이 아니다(부록 M.3). 이유는 응답에서 구분하지 않는다. */
        RECENT_LOGIN_REQUIRED,
        /** Google 로그인이고 연결 요청은 맞지만 유효한 연결 확인이 없다(부록 M.3·M.7). */
        CONNECT_CONFIRMATION_REQUIRED,
        NONCE_COLLISION,
        /** The disconnect feature switch is OFF (contract §10.2.b rollout rule). Nothing is written. */
        DISCONNECT_DISABLED,
        /** disconnectKey is absent or malformed (contract §10.2 (h)). */
        INVALID_DISCONNECT_KEY,
        /** interactionUid is absent or malformed (contract §10.2.b step 2). */
        INVALID_INTERACTION,
        /** The scope is empty or not in the G5 canonical form (contract G5: refused, never repaired). */
        INVALID_SCOPE,
        /** The handoff could not be stored after the consent token was consumed (RPL-447 F5). Not retryable by a 503. */
        HANDOFF_STORE_FAILED,
        /** 서버 시계의 역행·불연속·판독 오류를 감지했거나(계약 G2 (2-a)·(3-a)) 상태를 읽은 뒤 5초를 넘겼다(§5.5). 핸드오프를 쓰지 않는다. */
        CLOCK_UNRELIABLE
    }

    private final Reason reason;

    public HandoffFailureException(Reason reason) {
        super("Identity handoff refused: " + reason);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
