package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Body;
import software.amazon.awssdk.services.sesv2.model.Content;
import software.amazon.awssdk.services.sesv2.model.Destination;
import software.amazon.awssdk.services.sesv2.model.EmailContent;
import software.amazon.awssdk.services.sesv2.model.Message;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * SES(SesV2Client) 인증 코드 발송. {@code sender=ses}로 명시했을 때만 연결된다(기본은 꺼짐).
 * 발신 주소는 설정 {@code ses-from-address}다. 코드는 메일 본문에만 넣고, 로그·예외 메시지·감사 기록에는 코드와 이메일 평문을
 * 남기지 않는다(실패 로그에는 SDK 예외 종류만 남긴다). 실제 SES 호출 시험은 하지 않았다(DEV E2E 몫).
 * 필요한 IAM 액션은 {@code ses:SendEmail}(발신 ID 리소스 한정)이고 발신 도메인·주소 검증, 샌드박스 해제는 인프라 몫이다.
 */
public final class SesVerificationCodeSender implements VerificationCodeSender {

    private static final Logger LOG = LoggerFactory.getLogger(SesVerificationCodeSender.class);
    private static final String SUBJECT = "Dev AI verification code";
    private static final String TEMPLATE_SUBJECT = "Dev AI 이메일 인증번호 안내";
    private static final Pattern CODE = Pattern.compile("[0-9]{6}");

    private final Supplier<SesV2Client> clientFactory;
    private volatile SesV2Client client;
    private final String fromAddress;
    /** null이면 글자 메일만 보낸다. */
    private final DevAiMailTemplate template;

    /** 글자 메일만 보낸다. */
    public SesVerificationCodeSender(Supplier<SesV2Client> clientFactory, String fromAddress) {
        this(clientFactory, fromAddress, VerificationMailFormat.TEXT);
    }

    /**
     * 클라이언트는 첫 발송 때 만든다(SnapStart init 단계에서 만들거나 지역·자격증명을 읽지 않는다).
     * 메일 서식은 여기서 한 번만 읽고, 읽지 못하면 글자 메일로 보낸다.
     */
    public SesVerificationCodeSender(Supplier<SesV2Client> clientFactory, String fromAddress, VerificationMailFormat format) {
        this(clientFactory, fromAddress, format::load);
    }

    SesVerificationCodeSender(Supplier<SesV2Client> clientFactory, String fromAddress, Supplier<DevAiMailTemplate> templateSource) {
        this.clientFactory = Objects.requireNonNull(clientFactory);
        if (fromAddress == null || fromAddress.isBlank()) {
            throw new IllegalArgumentException("from address is required");
        }
        this.fromAddress = fromAddress;
        this.template = read(templateSource);
    }

    private static DevAiMailTemplate read(Supplier<DevAiMailTemplate> source) {
        try {
            return source.get();
        } catch (RuntimeException failure) {
            LOG.warn("mail template is unusable, sending text mail ({})", failure.getClass().getSimpleName());
            return null;
        }
    }

    @Override
    public void send(String normalizedEmail, String code, long ttlSeconds) throws SendFailedException {
        SendEmailRequest request = SendEmailRequest.builder()
                .fromEmailAddress(fromAddress)
                .destination(Destination.builder().toAddresses(normalizedEmail).build())
                .content(EmailContent.builder().simple(message(code, Math.max(1, ttlSeconds / 60))).build())
                .build();
        try {
            client().sendEmail(request);
        } catch (RuntimeException failure) {
            // 클라이언트 생성 실패까지 포함해 모든 런타임 실패를 같은 SendFailedException으로 바꾼다(기존 계정에서만 500이 나는 차이를 없앤다).
            // SDK 예외 메시지에 수신 주소가 들어갈 수 있어 종류만 남긴다.
            LOG.warn("SES send failed ({})", failure.getClass().getSimpleName());
            throw new SendFailedException("mail send failed");
        }
    }

    /** 보내기 전에 한 통을 정한다. 서식을 채우지 못하면 글자 메일이 그 한 통이다(발송이 실패한 뒤 바꿔 보내지 않는다). */
    private Message message(String code, long minutes) {
        if (template != null) {
            try {
                if (!CODE.matcher(code).matches()) {
                    throw new IllegalArgumentException("unexpected code format");
                }
                return template.fill(TEMPLATE_SUBJECT, Map.of("CODE", code, "MINUTES", Long.toString(minutes)));
            } catch (RuntimeException failure) {
                LOG.warn("mail template could not be filled, sending text mail ({})", failure.getClass().getSimpleName());
            }
        }
        // 코드 외 개인정보를 넣지 않는다.
        String text = "Your verification code is " + code + ". It expires in " + minutes + " minutes.";
        return Message.builder()
                .subject(Content.builder().data(SUBJECT).charset("UTF-8").build())
                .body(Body.builder().text(Content.builder().data(text).charset("UTF-8").build()).build())
                .build();
    }

    private SesV2Client client() {
        SesV2Client value = client;
        if (value == null) {
            synchronized (this) {
                value = client;
                if (value == null) {
                    client = value = clientFactory.get();
                }
            }
        }
        return value;
    }
}
