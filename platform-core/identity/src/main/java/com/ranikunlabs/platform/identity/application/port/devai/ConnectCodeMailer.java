package com.ranikunlabs.platform.identity.application.port.devai;

/** 연결 확인 메일(부록 M.7.5). 구현은 코드와 수신 주소를 로그나 예외에 남기지 않는다. */
public interface ConnectCodeMailer {

    /** @param appName 고정 표에 있는 앱 이름. 요청에서 받은 값을 넘기지 않는다 */
    void send(String email, String appName, String code, long ttlSeconds) throws VerificationCodeSender.SendFailedException;
}
