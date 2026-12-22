package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * Google 인증 코드 교환 포트(Dev AI Google 로그인, RPL-557). 구현은 token endpoint를 TLS로 직접 호출해 id_token을 받는다.
 * 그래서 id_token 서명은 검증하지 않고 claim만 애플리케이션이 검사한다(서명 라이브러리 추가 없음).
 */
public interface GoogleTokenExchangePort {

    /**
     * @param code         Google이 준 인증 코드(원문, 로그에 싣지 않는다)
     * @param codeVerifier PKCE verifier(원문, 로그에 싣지 않는다)
     * @param redirectUri  인가 요청과 같은 redirect URI
     * @throws GoogleExchangeException 네트워크 실패·비정상 응답·id_token 없음
     */
    GoogleIdToken exchange(String code, String codeVerifier, String redirectUri);

    /**
     * id_token payload의 검사 대상 claim. 값은 응답·로그에 되돌리지 않는다.
     * hd는 Google Workspace 도메인(없으면 null), authTime은 auth_time(없거나 정수가 아니면 null)이다.
     */
    record GoogleIdToken(String iss, String sub, String aud, String azp, String nonce, String email,
                         Boolean emailVerified, Long exp, Long iat, String hd, Long authTime) {
    }

    final class GoogleExchangeException extends RuntimeException {
        public GoogleExchangeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
