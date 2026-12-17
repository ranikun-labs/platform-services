package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Body;
import software.amazon.awssdk.services.sesv2.model.Content;
import software.amazon.awssdk.services.sesv2.model.Destination;
import software.amazon.awssdk.services.sesv2.model.EmailContent;
import software.amazon.awssdk.services.sesv2.model.Message;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.util.Objects;

/**
 * SES(SesV2Client) 인증 코드 발송. {@code sender=ses}로 명시했을 때만 연결된다(기본은 꺼짐).
 * 발신 주소는 설정 {@code ses-from-address}다. 코드는 메일 본문에만 넣고, 로그·예외 메시지·감사 기록에는 코드와 이메일 평문을
 * 남기지 않는다(실패 로그에는 SDK 예외 종류만 남긴다). 실제 SES 호출 시험은 하지 않았다(DEV E2E 몫).
 * 필요한 IAM 액션은 {@code ses:SendEmail}(발신 ID 리소스 한정)이고 발신 도메인·주소 검증, 샌드박스 해제는 인프라 몫이다.
 */
public final class SesVerificationCodeSender implements VerificationCodeSender {

    private static final Logger LOG = LoggerFactory.getLogger(SesVerificationCodeSender.class);
    private static final String SUBJECT = "Dev AI verification code";

    private final SesV2Client client;
    private final String fromAddress;

    public SesVerificationCodeSender(SesV2Client client, String fromAddress) {
        this.client = Objects.requireNonNull(client);
        if (fromAddress == null || fromAddress.isBlank()) {
            throw new IllegalArgumentException("from address is required");
        }
        this.fromAddress = fromAddress;
    }

    @Override
    public void send(String normalizedEmail, String code, long ttlSeconds) throws SendFailedException {
        // 문구는 임시다(제품 카피 미정). 코드 외 개인정보를 넣지 않는다.
        String text = "Your verification code is " + code + ". It expires in " + Math.max(1, ttlSeconds / 60) + " minutes.";
        SendEmailRequest request = SendEmailRequest.builder()
                .fromEmailAddress(fromAddress)
                .destination(Destination.builder().toAddresses(normalizedEmail).build())
                .content(EmailContent.builder().simple(Message.builder()
                        .subject(Content.builder().data(SUBJECT).charset("UTF-8").build())
                        .body(Body.builder().text(Content.builder().data(text).charset("UTF-8").build()).build())
                        .build()).build())
                .build();
        try {
            client.sendEmail(request);
        } catch (SdkException failure) {
            // SDK 예외 메시지에 수신 주소가 들어갈 수 있어 종류만 남긴다.
            LOG.warn("SES send failed ({})", failure.getClass().getSimpleName());
            throw new SendFailedException("mail send failed");
        }
    }
}
