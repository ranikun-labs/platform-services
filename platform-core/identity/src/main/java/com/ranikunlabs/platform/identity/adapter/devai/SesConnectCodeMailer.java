package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeMailer;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Body;
import software.amazon.awssdk.services.sesv2.model.Content;
import software.amazon.awssdk.services.sesv2.model.Destination;
import software.amazon.awssdk.services.sesv2.model.EmailContent;
import software.amazon.awssdk.services.sesv2.model.Message;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * SES 연결 확인 메일(부록 M.7.5). 코드는 본문에만 쓴다. 바로 승인되는 링크와 요청에서 받은 값은 넣지 않는다. 발송은 재시도를 포함해
 * 정해진 시간 안에 끊는다. 예외 메시지에는 수신 주소가 들어갈 수 있어 원인을 싣지 않는다.
 */
public final class SesConnectCodeMailer implements ConnectCodeMailer {

    private final Supplier<SesV2Client> clientFactory;
    private final String fromAddress;
    private final Duration timeout;
    private volatile SesV2Client client;

    /** 클라이언트는 기동(SnapStart init) 때가 아니라 첫 발송 때 만든다. */
    public SesConnectCodeMailer(Supplier<SesV2Client> clientFactory, String fromAddress, Duration timeout) {
        this.clientFactory = Objects.requireNonNull(clientFactory);
        this.timeout = Objects.requireNonNull(timeout);
        if (fromAddress == null || fromAddress.isBlank()) {
            throw new IllegalArgumentException("from address is required");
        }
        this.fromAddress = fromAddress;
    }

    @Override
    public void send(String email, String appName, String code, long ttlSeconds) throws SendFailedException {
        String text = appName + "에서 Dev AI 연결을 확인하는 코드예요.\n\n확인 코드: " + code + "\n\n"
                + ttlSeconds / 60 + "분 동안 쓸 수 있어요. 새 코드를 받으면 이전 코드는 쓸 수 없어요.\n\n"
                + "직접 요청하지 않았다면 코드를 입력하거나 다른 사람에게 알려 주지 마세요. 코드를 입력하고 동의하기 전에는 연결되지 않아요.";
        try {
            client().sendEmail(SendEmailRequest.builder()
                    .fromEmailAddress(fromAddress)
                    .destination(Destination.builder().toAddresses(email).build())
                    .content(EmailContent.builder().simple(Message.builder()
                            .subject(content("[Dev AI] 연결 확인 코드"))
                            .body(Body.builder().text(content(text)).build()).build()).build())
                    .overrideConfiguration(call -> call.apiCallTimeout(timeout))
                    .build());
        } catch (RuntimeException failure) {
            throw new SendFailedException("mail send failed: " + failure.getClass().getSimpleName());
        }
    }

    private synchronized SesV2Client client() {
        if (client == null) {
            client = clientFactory.get();
        }
        return client;
    }

    private static Content content(String data) {
        return Content.builder().data(data).charset("UTF-8").build();
    }
}
