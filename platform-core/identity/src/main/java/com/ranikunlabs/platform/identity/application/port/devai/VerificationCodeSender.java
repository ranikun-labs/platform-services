package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * 인증 코드 발송 포트. 구현은 코드를 로그에 남기지 않는다. 발송 실패는 {@link SendFailedException}이다.
 */
public interface VerificationCodeSender {

    void send(String normalizedEmail, String code, long ttlSeconds) throws SendFailedException;

    final class SendFailedException extends Exception {
        public SendFailedException(String message) {
            super(message);
        }

        public SendFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
