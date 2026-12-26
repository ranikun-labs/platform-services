package com.ranikunlabs.platform.identity.adapter.devai;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Attachment;
import software.amazon.awssdk.services.sesv2.model.AttachmentContentDisposition;
import software.amazon.awssdk.services.sesv2.model.Message;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 가입 인증 메일의 세 가지 모양을 확인한다. SES 클라이언트는 모의이며 실제 발송은 하지 않는다. */
class SesVerificationMailFormatTest {

    private static final String FROM = "noreply@dev.example.test";
    private static final String TO = "user@example.com";
    private static final String CODE = "048291";

    /** 설정을 추가하기 전에 보내던 요청 그대로다. */
    private static SendEmailRequest textRequest(String code, long minutes) {
        // 인증 코드 메일은 RPL-621의 제한 시간(3초)을 함께 건다. 내용·발신·수신은 그대로다.
        return SendEmailRequest.builder()
                .overrideConfiguration(o -> o.apiCallTimeout(SesVerificationCodeSender.CODE_SEND_TIMEOUT))
                .fromEmailAddress(FROM)
                .destination(to -> to.toAddresses(TO))
                .content(content -> content.simple(message -> message
                        .subject(subject -> subject.data("Dev AI verification code").charset("UTF-8"))
                        .body(body -> body.text(text -> text.charset("UTF-8")
                                .data("Your verification code is " + code + ". It expires in " + minutes + " minutes.")))))
                .build();
    }

    /** 정확히 한 통만 보냈는지도 함께 확인한다. */
    private static SendEmailRequest onlyRequest(SesV2Client client) {
        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(client, times(1)).sendEmail(captor.capture());
        return captor.getValue();
    }

    private static SendEmailRequest send(VerificationMailFormat format, String code, long ttlSeconds) throws Exception {
        return send(format::load, code, ttlSeconds);
    }

    private static SendEmailRequest send(Supplier<DevAiMailTemplate> template, String code, long ttlSeconds) throws Exception {
        SesV2Client client = mock(SesV2Client.class);
        new SesVerificationCodeSender(() -> client, FROM, template).send(TO, code, ttlSeconds);
        return onlyRequest(client);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"text", "TEXT", "htm", "html_image", "html,html-image", "true"})
    void anUnsetOrUnknownSettingSendsTheSameRequestAsBefore(String setting) throws Exception {
        assertThat(send(VerificationMailFormat.of(setting), CODE, 600)).isEqualTo(textRequest(CODE, 10));
    }

    @Test
    void theSettingNamesSelectTheirFormats() {
        assertThat(VerificationMailFormat.of("html")).isEqualTo(VerificationMailFormat.HTML);
        assertThat(VerificationMailFormat.of(" Html-Image ")).isEqualTo(VerificationMailFormat.HTML_IMAGE);
    }

    @ParameterizedTest
    @EnumSource(names = {"HTML", "HTML_IMAGE"})
    void htmlMailCarriesTheSameCodeAndMinutesInBothBodies(VerificationMailFormat format) throws Exception {
        SendEmailRequest request = send(format, CODE, 600);
        Message mail = request.content().simple();
        String html = mail.body().html().data();
        String text = mail.body().text().data();

        assertThat(request.fromEmailAddress()).isEqualTo(FROM);
        assertThat(request.destination().toAddresses()).containsExactly(TO);
        assertThat(mail.subject().data()).isEqualTo("Dev AI 이메일 인증번호 안내");
        assertThat(mail.subject().charset()).isEqualTo("UTF-8");
        assertThat(mail.body().html().charset()).isEqualTo("UTF-8");
        assertThat(mail.body().text().charset()).isEqualTo("UTF-8");
        assertThat(html).containsOnlyOnce(">" + CODE + "<").contains("10분 안에", ">10분<").doesNotContain("{{", TO);
        assertThat(text).containsOnlyOnce("인증번호: " + CODE + "\n").contains("유효시간: 10분").doesNotContain("{{", TO);
    }

    @ParameterizedTest
    @CsvSource({"0,1", "59,1", "60,1", "599,9", "600,10"})
    void minutesAreCountedAsBefore(long ttlSeconds, long minutes) throws Exception {
        assertThat(send(VerificationMailFormat.TEXT, CODE, ttlSeconds)).isEqualTo(textRequest(CODE, minutes));
        assertThat(send(VerificationMailFormat.HTML, CODE, ttlSeconds).content().simple().body().text().data())
                .contains("유효시간: " + minutes + "분");
    }

    @Test
    void theInlineImageUsesTheContentIdTheHtmlRefersTo() throws Exception {
        Message mail = send(VerificationMailFormat.HTML_IMAGE, CODE, 600).content().simple();
        Matcher reference = Pattern.compile("cid:([^\"]+)\"").matcher(mail.body().html().data());
        assertThat(reference.find()).isTrue();
        assertThat(mail.attachments()).hasSize(1);
        Attachment image = mail.attachments().get(0);
        assertThat(image.contentId()).isEqualTo(reference.group(1));
        assertThat(reference.find()).isFalse();
        assertThat(image.contentDisposition()).isEqualTo(AttachmentContentDisposition.INLINE);
        assertThat(image.contentType()).isEqualTo("image/png");
        assertThat(sha256(image.rawContent().asByteArray()))
                .isEqualTo("5e1bd81d8d1d169fb40e7da056a8a515855806743da98f9a2e9a2774a6ed0814");

        Message withoutImage = send(VerificationMailFormat.HTML, CODE, 600).content().simple();
        assertThat(withoutImage.hasAttachments()).isFalse();
        assertThat(withoutImage.body().html().data()).doesNotContain("cid:", "<img");
    }

    @ParameterizedTest
    @CsvSource({
            "verify-code-ko.html, aff9e8cdce4d90789432ffc70568cf01d6a345f6cc586e135c7bb3916fd458de",
            "verify-code-ko-noart.html, 12ed01c94050e1a7eea5634a90a3ee18b680fca92dc93f75bb93bbe660ea8808",
            "verify-code-ko.txt, 40a5a062104923eea8dae779be987d7807bad5a801d1ef76a7f2be1a2dfb8812",
            "devai-verify.png, 5e1bd81d8d1d169fb40e7da056a8a515855806743da98f9a2e9a2774a6ed0814"})
    void theTemplateFilesAreTheDeliveredOnes(String file, String expected) throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/devai-mail/" + file)) {
            assertThat(sha256(in.readAllBytes())).isEqualTo(expected);
        }
    }

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    @Test
    void anUnreadableTemplateOrImageSendsOneTextMail() throws Exception {
        for (Supplier<DevAiMailTemplate> broken : List.<Supplier<DevAiMailTemplate>>of(
                () -> DevAiMailTemplate.load("missing.html", "verify-code-ko.txt"),
                () -> DevAiMailTemplate.load("verify-code-ko-noart.html", "missing.txt"),
                () -> DevAiMailTemplate.load("verify-code-ko.html", "verify-code-ko.txt", "missing.png", "devai-verify"),
                () -> DevAiMailTemplate.load("verify-code-ko.html", "verify-code-ko.txt", "devai-verify.png", "other"),
                () -> DevAiMailTemplate.load("verify-code-ko.html", "verify-code-ko.txt"))) {
            assertThatThrownBy(broken::get).isInstanceOf(IllegalStateException.class);
            assertThat(send(broken, CODE, 600)).isEqualTo(textRequest(CODE, 10));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<p>{{CODE}} {{MINUTES}} {{NAME}}</p>",
            "<p>{{CODE}} {{MINUTES}} {{minutes}}</p>",
            "<p>{{CODE}} {{MINUTES}} {{</p>",
            "<p>{{CODE}}</p>"})
    void aTemplateWithAnUnknownBrokenOrMissingPlaceSendsOneTextMail(String html) throws Exception {
        assertThat(send(() -> new DevAiMailTemplate(html, "{{CODE}} {{MINUTES}}", null), CODE, 600))
                .isEqualTo(textRequest(CODE, 10));
        assertThat(send(() -> new DevAiMailTemplate("{{CODE}} {{MINUTES}}", html, null), CODE, 600))
                .isEqualTo(textRequest(CODE, 10));
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345", "1234567", "12a456", "<b>123"})
    void aCodeThatDoesNotFitTheTemplateSendsOneTextMail(String code) throws Exception {
        assertThat(send(VerificationMailFormat.HTML_IMAGE, code, 600)).isEqualTo(textRequest(code, 10));
    }

    @Test
    void allPlacesAreFilledInOnePassAndHtmlValuesAreEscaped() {
        var template = new DevAiMailTemplate("<p title=\"{{A}}\">{{A}}|{{B}}</p>", "{{A}}|{{B}}", null);

        // 값 안의 자리 표시 글자는 다른 값으로 바뀌지 않고 거부된다. 순서와 무관하다.
        assertThatThrownBy(() -> template.fill("s", Map.of("A", "{{B}}", "B", "2"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> template.fill("s", Map.of("A", "1", "B", "{{A}}"))).isInstanceOf(IllegalArgumentException.class);

        Message markup = template.fill("s", Map.of("A", "\"><b>&'", "B", "$1\\"));
        assertThat(markup.body().html().data())
                .isEqualTo("<p title=\"&quot;&gt;&lt;b&gt;&amp;&#39;\">&quot;&gt;&lt;b&gt;&amp;&#39;|$1\\</p>");
        assertThat(markup.body().text().data()).isEqualTo("\"><b>&'|$1\\");
    }

    @Test
    void fillingRefusesValuesThatDoNotFitWithoutRepeatingThem() {
        DevAiMailTemplate template = VerificationMailFormat.HTML.load();
        for (Map<String, String> values : List.of(
                Map.of("CODE", CODE),
                Map.of("CODE", CODE, "MINUTES", "10", "NAME", "someone"),
                Map.of("CODE", "secret\nline", "MINUTES", "10"),
                Map.of("CODE", "", "MINUTES", "10"))) {
            assertThatThrownBy(() -> template.fill("subject", values))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(CODE).hasMessageNotContaining("secret").hasMessageNotContaining("someone");
        }
    }

    @ParameterizedTest
    @EnumSource
    void aSesFailureIsNotRetriedInAnotherFormatAndLeavesNoCodeOrAddress(VerificationMailFormat format) {
        Logger logger = (Logger) LoggerFactory.getLogger(SesVerificationCodeSender.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            SesV2Client client = mock(SesV2Client.class);
            when(client.sendEmail(any(SendEmailRequest.class)))
                    .thenThrow(AwsServiceException.builder().message("rejected " + TO + " " + CODE).build());
            assertThatThrownBy(() -> new SesVerificationCodeSender(() -> client, FROM, format).send(TO, CODE, 600))
                    .isInstanceOf(SendFailedException.class)
                    .hasNoCause()
                    .hasMessageNotContaining(CODE).hasMessageNotContaining(TO);
            onlyRequest(client);
            assertThat(logs.list).hasSize(1).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain(CODE, TO);
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(logs);
        }
    }

    @Test
    void theTemplateIsReadOnceAtConstructionWithoutCreatingTheClient() throws Exception {
        AtomicInteger clients = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        SesV2Client client = mock(SesV2Client.class);
        Supplier<DevAiMailTemplate> counting = () -> {
            reads.incrementAndGet();
            return VerificationMailFormat.HTML_IMAGE.load();
        };
        var sender = new SesVerificationCodeSender(() -> {
            clients.incrementAndGet();
            return client;
        }, FROM, counting);
        assertThat(reads).hasValue(1);
        assertThat(clients).hasValue(0);
        sender.send(TO, CODE, 600);
        sender.send(TO, CODE, 600);
        assertThat(reads).hasValue(1);
        assertThat(clients).hasValue(1);
    }
}
