package com.ranikunlabs.platform.identity.core;

/**
 * 서버가 기록한 로그인 증거(인증 계약 부록 M.3, RPL-557). 세션을 처음 열 때 refresh family에 한 번만 쓰고 Access에 실어 전달한다.
 * 토큰 갱신은 두 값을 바꾸지 않는다.
 *
 * <p>무엇을 최근 인증으로 인정하는지는 이 타입의 {@link #password}·{@link #google}만 정한다. 동의 발급·확정은 증거의 출처를 모르고
 * {@link #allowsConsent}만 본다. 화면이 보낸 값, Access의 iat, 콜백 시각은 증거가 아니다.
 *
 * @param authenticatedAt 연결 동의에 쓸 수 있는 최근 인증 시각(epoch 초). 증거가 없으면 null이고, 로그인은 되지만 연결 동의에는 쓸 수 없다
 * @param interactionUid  이 로그인을 시작하게 한 연결 요청. 연결 없이 한 로그인은 null
 */
public record LoginEvidence(Long authenticatedAt, String interactionUid) {

    /** 증거가 없는 인증(두 값이 없는 이전 Access, 제품 Bearer 등). */
    public static final LoginEvidence NONE = new LoginEvidence(null, null);

    /** 최근 인증으로 인정하는 폭. 동의 토큰 발급과 확정에 같이 쓴다. */
    public static final long WINDOW_SECONDS = 600;
    /** 시계 차이로 인증 시각이 앞설 때의 허용 폭(O-2). 창의 끝은 늘리지 않는다. */
    public static final long FUTURE_SKEW_SECONDS = 10;

    /** 비밀번호 로그인. verifiedAt은 서버가 비밀번호 검증에 성공한 시각이다. */
    public static LoginEvidence password(long verifiedAt, String interactionUid) {
        return new LoginEvidence(verifiedAt, interactionUid);
    }

    /**
     * Google 로그인. 검증된 id_token의 auth_time이 최근 인증 창 안일 때만 증거다(부록 M.2 (2)). 없거나 벗어나면 비워 두고, 계정 선택이나
     * 새 id_token, 콜백 성공으로 대신하지 않는다.
     *
     * @param interactionUid 소비한 state에 저장돼 있던 연결 요청. 웹 로그인이면 null이고 남길 증거도 없다
     */
    public static LoginEvidence google(Long authTime, String interactionUid, long now) {
        if (interactionUid == null) {
            return NONE;
        }
        return new LoginEvidence(authTime != null && isRecent(authTime, now) ? authTime : null, interactionUid);
    }

    /** 인증 시각이 최근 인증 창(-10초 이상 600초 이하) 안인지. */
    private static boolean isRecent(long authenticatedAt, long now) {
        return authenticatedAt <= now + FUTURE_SKEW_SECONDS && authenticatedAt >= now - WINDOW_SECONDS;
    }

    /** 이 로그인으로 연결 요청 requestedInteractionUid에 동의할 수 있는지. 값이 하나라도 없으면 허용하지 않는다. */
    public boolean allowsConsent(String requestedInteractionUid, long now) {
        return interactionUid != null && interactionUid.equals(requestedInteractionUid)
                && authenticatedAt != null && isRecent(authenticatedAt, now);
    }

    @Override
    public String toString() {
        return "LoginEvidence[authenticatedAt=" + authenticatedAt + ", interaction=" + (interactionUid == null ? "none" : "<bound>") + "]";
    }
}
