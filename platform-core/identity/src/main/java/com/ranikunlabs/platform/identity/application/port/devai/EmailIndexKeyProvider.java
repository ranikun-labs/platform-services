package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * 이메일 인덱스 HMAC 키 공급 포트(DEC-167). 서명 키와 분리한다. 키 값은 환경 변수에 두지 않고, 구현은 처음 사용할 때
 * 가져온다(lazy). keyId는 회전 때 pk를 구분하기 위한 값이며 키 값이 아니다. keyId 형식·회전 주기는 UNKNOWN이다.
 */
public interface EmailIndexKeyProvider {

    String keyId();

    byte[] hmacKey();
}
