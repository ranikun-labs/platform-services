package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * 인증 코드 발송 포트. 구현은 코드를 로그에 남기지 않는다. 발송 실패는 {@link SendFailedException}이다.
 */
public interface VerificationCodeSender {

    void send(String normalizedEmail, String code, long ttlSeconds) throws SendFailedException;

    /**
     * 첫 발송에만 드는 준비(클라이언트 생성 등)를 결과가 갈리기 전에 미리 끝낸다. 실패해도 가입 결과는 바뀌지 않는다(호출자가 삼킨다).
     * 기본 구현은 아무것도 하지 않는다.
     */
    default void prepare() {
    }

    /**
     * 가입 요청이 계정을 만들지 못했음을 그 이메일 주소로 알린다(이미 쓰이는 이메일이거나 로그인 ID가 겹친 경우). 가입 응답은
     * 이 두 경우를 새 가입과 구분하지 않으므로, 알려야 할 내용은 메일로만 전달한다. 최선 노력이며 실패해도 응답은 같다.
     * 이메일 외의 값은 받지 않는다. 어느 쪽이 겹쳤는지는 본문에도 적지 않는다.
     */
    void notifyRegistrationNotCreated(String normalizedEmail);

    final class SendFailedException extends Exception {
        public SendFailedException(String message) {
            super(message);
        }

        public SendFailedException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
