package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.SesV2ClientBuilder;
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
 * SES(SesV2Client) 인증 코드·가입 안내 발송. {@code sender=ses}로 명시했을 때만 연결된다(기본은 꺼짐).
 * 발신 주소는 설정 {@code ses-from-address}다. 코드는 메일 본문에만 넣고, 로그·예외 메시지·감사 기록에는 코드와 이메일 평문을
 * 남기지 않는다(실패 로그에는 SDK 예외 종류만 남긴다). 실제 SES 호출 시험은 하지 않았다(DEV E2E 몫).
 * 필요한 IAM 액션은 {@code ses:SendEmail}(발신 ID 리소스 한정)이고 발신 도메인·주소 검증, 샌드박스 해제는 인프라 몫이다.
 */
public final class SesVerificationCodeSender implements VerificationCodeSender {

    private static final Logger LOG = LoggerFactory.getLogger(SesVerificationCodeSender.class);
    private static final String SUBJECT = "Dev AI verification code";
    static final String NOTICE_SUBJECT = "[Dev AI] 새 계정이 만들어지지 않았습니다";

    /**
     * 인증 메일 호출의 전체 제한 시간(재시도 포함). 끊기면 사용자가 60초를 기다려 다시 요청해야 하므로, 복원 직후 첫 호출의
     * 자격 증명 조회와 TLS 연결까지 여유를 둔다. DEV에서 실제 시간을 재기 전의 값이다.
     */
    static final Duration CODE_SEND_TIMEOUT = Duration.ofSeconds(3);
    /** 가입 안내 호출의 전체 제한 시간. 최선 노력 메일이라 기본 최소 응답 시간(1.5초) 안에서 끝낸다. */
    static final Duration NOTICE_SEND_TIMEOUT = Duration.ofSeconds(1);
    /** 끊긴 연결이나 일시적 거부는 한 번만 다시 보낸다. 제한 시간 초과는 다시 보내지 않는다(이미 접수된 메일의 중복 방지). */
    static final int MAX_ATTEMPTS = 2;

    private final Supplier<SesV2Client> clientFactory;
    private volatile SesV2Client client;
    private final String fromAddress;
    private final String webOrigin;

    /** 클라이언트는 첫 발송 때 만든다(SnapStart init 단계에서 만들거나 지역·자격증명을 읽지 않는다). */
    public SesVerificationCodeSender(Supplier<SesV2Client> clientFactory, String fromAddress) {
        this(clientFactory, fromAddress, "");
    }

    /** 기본 클라이언트. 지역과 자격 증명은 실행 환경에서 SDK가 찾는다. */
    public static SesV2Client createClient() {
        return clientBuilder().build();
    }

    static SesV2ClientBuilder clientBuilder() {
        return SesV2Client.builder().overrideConfiguration(o -> o.retryStrategy(
                AwsRetryStrategy.standardRetryStrategy().toBuilder().maxAttempts(MAX_ATTEMPTS).build()));
    }

    /** @param webOrigin 가입 안내에 넣을 웹 주소. 비어 있거나 https 주소가 아니면 링크 없이 보낸다. */
    public SesVerificationCodeSender(Supplier<SesV2Client> clientFactory, String fromAddress, String webOrigin) {
        this.clientFactory = Objects.requireNonNull(clientFactory);
        if (fromAddress == null || fromAddress.isBlank()) {
            throw new IllegalArgumentException("from address is required");
        }
        this.fromAddress = fromAddress;
        this.webOrigin = webOrigin != null && webOrigin.startsWith("https://") && !webOrigin.contains("*") ? webOrigin : "";
    }

    @Override
    public void send(String normalizedEmail, String code, long ttlSeconds) throws SendFailedException {
        // 문구는 임시다(제품 카피 미정). 코드 외 개인정보를 넣지 않는다.
        String text = "Your verification code is " + code + ". It expires in " + Math.max(1, ttlSeconds / 60) + " minutes.";
        deliver(normalizedEmail, SUBJECT, text, CODE_SEND_TIMEOUT);
    }

    /** 문구에는 로그인 ID도, 이메일과 로그인 ID 중 어느 쪽이 겹쳤는지도 적지 않는다. */
    @Override
    public void notifyRegistrationNotCreated(String normalizedEmail) {
        String text = "이 이메일 주소로 Dev AI 가입 요청이 있었지만, 새 계정은 만들어지지 않았습니다.\n\n"
                + "이미 가입하셨다면 로그인해 주세요. 처음이시라면 다른 아이디로 다시 가입해 주세요.\n"
                + "가입 후 이메일 인증을 마치지 않았다면, 로그인을 시도하면 나오는 '이메일 인증을 아직 마치지 않았나요?'에서 "
                + "인증번호를 다시 받거나 잠시 뒤 다시 시도해 주세요.\n"
                + (webOrigin.isEmpty() ? "" : webOrigin + "\n")
                + "\n본인이 요청하지 않았다면 이 메일을 무시하셔도 됩니다.\n";
        try {
            deliver(normalizedEmail, NOTICE_SUBJECT, text, NOTICE_SEND_TIMEOUT);
        } catch (SendFailedException alreadyLogged) {
            // 안내는 최선 노력이다. 실패 종류는 deliver가 남겼다.
        }
    }

    private void deliver(String normalizedEmail, String subject, String text, Duration timeout) throws SendFailedException {
        SendEmailRequest request = SendEmailRequest.builder()
                .overrideConfiguration(o -> o.apiCallTimeout(timeout))
                .fromEmailAddress(fromAddress)
                .destination(Destination.builder().toAddresses(normalizedEmail).build())
                .content(EmailContent.builder().simple(Message.builder()
                        .subject(Content.builder().data(subject).charset("UTF-8").build())
                        .body(Body.builder().text(Content.builder().data(text).charset("UTF-8").build()).build())
                        .build()).build())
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
