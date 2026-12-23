package com.ranikunlabs.platform.identity.core;

/**
 * 서버가 기록한 로그인 값(인증 계약 부록 M.3·M.7.2, RPL-557). 세션을 처음 열 때 refresh family에 한 번만 쓰고 Access에 실어 전달한다.
 * 토큰 갱신은 값을 바꾸거나 채우지 않는다. 화면이 보낸 값과 Access의 iat은 쓰지 않는다.
 *
 * <p>비밀번호 로그인은 {@link #recentPassword}로, Google 로그인은 별도의 연결 확인(부록 M.7)으로 연결 동의를 판정한다. 로그인 방법은
 * {@link #method}로만 구분하고 다른 값이 비어 있다는 사실로 추정하지 않는다.
 *
 * @param method          {@link #PASSWORD} 또는 {@link #GOOGLE}. 없거나 모르는 값이면 연결 동의를 거부한다
 * @param authenticatedAt 비밀번호 검증에 성공한 시각(epoch 초). Google 로그인은 비워 둔다
 * @param interactionUid  이 로그인을 시작하게 한 연결 요청. 연결 없이 한 로그인은 null
 * @param ref             로그인마다 만드는 난수. 연결 확인과 동의가 같은 로그인인지 확인한다
 * @param completedAt     Google 콜백을 끝낸 서버 시각(epoch 초). 재인증 증거로 쓰지 않는다. 비밀번호 로그인은 null
 */
public record LoginEvidence(String method, Long authenticatedAt, String interactionUid, String ref, Long completedAt) {

    public static final String PASSWORD = "password";
    public static final String GOOGLE = "google";

    /** 기록이 없는 인증(이 값들이 없는 이전 Access, 제품 Bearer 등). */
    public static final LoginEvidence NONE = new LoginEvidence(null, null, null, null, null);

    /** 최근으로 인정하는 폭. 동의 토큰 발급과 확정, Google 로그인 뒤의 코드 요청과 연결 해제에 같이 쓴다. */
    public static final long WINDOW_SECONDS = 600;
    /** 시계 차이로 기록 시각이 앞설 때의 허용 폭(O-2). 창의 끝은 늘리지 않는다. */
    public static final long FUTURE_SKEW_SECONDS = 10;

    /** @param verifiedAt 서버가 비밀번호 검증에 성공한 시각 */
    public static LoginEvidence password(long verifiedAt, String interactionUid, String ref) {
        return new LoginEvidence(PASSWORD, verifiedAt, interactionUid, ref, null);
    }

    /** @param completedAt 콜백을 끝낸 시각. 가입 확인이나 재동의를 거친 로그인도 저장해 둔 콜백 시각을 넘긴다 */
    public static LoginEvidence google(long completedAt, String interactionUid, String ref) {
        return new LoginEvidence(GOOGLE, null, interactionUid, ref, completedAt);
    }

    public boolean isPassword() {
        return PASSWORD.equals(method);
    }

    public boolean isGoogle() {
        return GOOGLE.equals(method);
    }

    /** 이 연결 요청으로 시작한 로그인인지. 연결 없이 한 로그인은 어느 요청에도 묶이지 않는다. */
    public boolean boundTo(String requestedInteractionUid) {
        return interactionUid != null && interactionUid.equals(requestedInteractionUid);
    }

    /** 최근의 비밀번호 로그인인지. */
    public boolean recentPassword(long now) {
        return isPassword() && isRecent(authenticatedAt, now);
    }

    /** 방금 끝낸 Google 로그인인지. 코드 요청과 연결 해제의 상한이다. */
    public boolean recentGoogle(long now) {
        return isGoogle() && isRecent(completedAt, now);
    }

    private static boolean isRecent(Long at, long now) {
        return at != null && at <= now + FUTURE_SKEW_SECONDS && at >= now - WINDOW_SECONDS;
    }

    @Override
    public String toString() {
        return "LoginEvidence[method=" + method + ", authenticatedAt=" + authenticatedAt + ", completedAt=" + completedAt
                + ", interaction=" + (interactionUid == null ? "none" : "<bound>") + "]";
    }
}
