package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * Dev AI Access 서명 키 공급 포트. 키 값은 환경 변수·설정 파일에 두지 않는다(SnapStart 스냅샷에 고정되지 않도록).
 * 구현은 처음 사용할 때 가져오고(lazy), 스냅샷 init 단계에서 읽지 않는다. 키는 Finance 참조 키·제품 HMAC 키·이메일 HMAC 키와 분리한다.
 */
public interface SigningKeyProvider {

    /** 서명용 바이트(HS256 기준 32바이트 이상). 호출자는 값을 로그·예외 메시지에 싣지 않는다. */
    byte[] signingKey();
}
