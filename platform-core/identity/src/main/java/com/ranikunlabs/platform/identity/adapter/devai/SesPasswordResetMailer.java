package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetMailer;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Destination;
import software.amazon.awssdk.services.sesv2.model.EmailContent;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * SES 재설정 메일(부록 P.7). 발송은 재시도를 포함해 정해진 시간 안에 끊는다. 코드를 제목에 넣지 않고, 바로 바뀌는 링크와
 * 요청에서 받은 값은 넣지 않는다. 예외 메시지에는 수신 주소가 들어갈 수 있어 원인을 싣지 않는다.
 */
public final class SesPasswordResetMailer implements PasswordResetMailer {

    private static final String CODE_SUBJECT = "[Dev AI] 비밀번호 재설정 코드";
    private static final DateTimeFormatter CHANGED_AT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Seoul"));

    private final Supplier<SesV2Client> clientFactory;
    private final String fromAddress;
    private final Duration timeout;
    /** null이면 그 메일은 글자로만 보낸다. */
    private final DevAiMailTemplate codeTemplate;
    private final DevAiMailTemplate emailLoginCodeTemplate;
    private final DevAiMailTemplate googleTemplate;
    private final DevAiMailTemplate changedTemplate;
    private volatile SesV2Client client;

    /** 글자 메일만 보낸다. */
    public SesPasswordResetMailer(Supplier<SesV2Client> clientFactory, String fromAddress, Duration timeout) {
        this(clientFactory, fromAddress, timeout, VerificationMailFormat.TEXT);
    }

    /** 서식은 여기서 한 번만 읽는다. */
    public SesPasswordResetMailer(Supplier<SesV2Client> clientFactory, String fromAddress, Duration timeout, VerificationMailFormat format) {
        this.clientFactory = Objects.requireNonNull(clientFactory);
        this.timeout = Objects.requireNonNull(timeout);
        if (fromAddress == null || fromAddress.isBlank()) {
            throw new IllegalArgumentException("from address is required");
        }
        this.fromAddress = fromAddress;
        this.codeTemplate = DevAiMailTemplate.loadOrNull(format, "password-reset-ko");
        this.emailLoginCodeTemplate = DevAiMailTemplate.loadOrNull(format, "password-reset-email-ko");
        this.googleTemplate = DevAiMailTemplate.loadOrNull(format, "google-notice-ko");
        this.changedTemplate = DevAiMailTemplate.loadOrNull(format, "password-changed-ko");
    }

    /** 클라이언트는 기동(SnapStart init) 때가 아니라 첫 요청에서 만든다. */
    @Override
    public synchronized void prepare() {
        if (client == null) {
            client = clientFactory.get();
        }
    }

    @Override
    public void sendCode(String email, String loginId, String code, long ttlSeconds) throws SendFailedException {
        send(email, CODE_SUBJECT, "로그인 아이디: " + loginId + codeText(code, ttlSeconds), codeTemplate,
                () -> Map.of("LOGIN_ID", DevAiMailTemplate.name(loginId, 255), "CODE", DevAiMailTemplate.code(code),
                        "MINUTES", DevAiMailTemplate.minutes(ttlSeconds / 60)));
    }

    @Override
    public void sendCodeForEmailLogin(String email, String code, long ttlSeconds) throws SendFailedException {
        send(email, CODE_SUBJECT, "로그인 방법: 가입한 이메일로 로그인하세요" + codeText(code, ttlSeconds), emailLoginCodeTemplate,
                () -> Map.of("CODE", DevAiMailTemplate.code(code), "MINUTES", DevAiMailTemplate.minutes(ttlSeconds / 60)));
    }

    private static String codeText(String code, long ttlSeconds) {
        return "\n비밀번호 재설정 코드: " + code + "\n\n"
                + ttlSeconds / 60 + "분 동안 쓸 수 있어요. 새 코드를 받으면 이전 코드는 쓸 수 없어요.\n\n"
                + "직접 요청하지 않았다면 이 메일을 무시하세요. 비밀번호는 바뀌지 않아요. Dev AI는 코드를 물어보지 않아요.";
    }

    @Override
    public void sendGoogleNotice(String email) throws SendFailedException {
        send(email, "[Dev AI] 로그인 방법 안내",
                "이 이메일은 Google로 가입했어요. 비밀번호 없이 \"Google로 계속\"을 눌러 로그인하세요.\n\n"
                        + "직접 요청하지 않았다면 이 메일을 무시하세요.",
                googleTemplate, Map::of);
    }

    @Override
    public void sendChanged(String email, Instant changedAt) throws SendFailedException {
        send(email, "[Dev AI] 비밀번호가 바뀌었어요",
                "비밀번호가 바뀌었어요(" + CHANGED_AT.format(changedAt) + ", 한국 시간). "
                        + "모든 기기에서 로그아웃되고 연결한 AI도 끊었어요. 이미 열려 있던 화면은 최대 30분 동안 보일 수 있어요.\n\n"
                        + "직접 바꾸지 않았다면 바로 비밀번호를 다시 재설정하고 고객 지원에 알려 주세요.",
                changedTemplate, () -> Map.of("CHANGED_AT", CHANGED_AT.format(changedAt)));
    }

    private void send(String email, String subject, String text, DevAiMailTemplate template,
                      Supplier<Map<String, String>> values) throws SendFailedException {
        try {
            prepare();
            client.sendEmail(SendEmailRequest.builder()
                    .fromEmailAddress(fromAddress)
                    .destination(Destination.builder().toAddresses(email).build())
                    .content(EmailContent.builder().simple(DevAiMailTemplate.messageOrText(template, subject, text, values)).build())
                    .overrideConfiguration(call -> call.apiCallTimeout(timeout))
                    .build());
        } catch (RuntimeException failure) {
            throw new SendFailedException("mail send failed: " + failure.getClass().getSimpleName());
        }
    }
}
