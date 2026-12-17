package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;

import java.util.Objects;

/**
 * SES 발송 골격. 비활성이 기본이다(sender=ses를 명시하고 {@link MailClient}를 연결해야 한다). AWS SES SDK 의존성은
 * 이 Draft에 추가하지 않았다. 실제 발송 시험은 하지 않았다(NOT_RUN). 발신 주소·도메인 인증·샌드박스 해제는 인프라 Owner 항목이다.
 * 코드는 로그에 남기지 않고, 실패 원인 메시지에도 싣지 않는다.
 */
public final class SesVerificationCodeSender implements VerificationCodeSender {

    /** SES 호출 경계. 구현은 SDK 호출만 하고 본문을 기록하지 않는다. */
    @FunctionalInterface
    public interface MailClient {
        void send(String fromAddress, String toAddress, String subject, String textBody);
    }

    private final MailClient client;
    private final String fromAddress;

    public SesVerificationCodeSender(MailClient client, String fromAddress) {
        this.client = Objects.requireNonNull(client);
        if (fromAddress == null || fromAddress.isBlank()) {
            throw new IllegalArgumentException("from address is required");
        }
        this.fromAddress = fromAddress;
    }

    @Override
    public void send(String normalizedEmail, String code, long ttlSeconds) throws SendFailedException {
        try {
            // 문구는 임시다(제품 카피 미정). 코드 외 개인정보를 넣지 않는다.
            client.send(fromAddress, normalizedEmail, "Dev AI verification code",
                    "Your verification code is " + code + ". It expires in " + (ttlSeconds / 60) + " minutes.");
        } catch (RuntimeException failure) {
            throw new SendFailedException("mail send failed");
        }
    }
}
