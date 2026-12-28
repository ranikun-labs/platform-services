package com.ranikunlabs.platform.identity.adapter.devai;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Message;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;

import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 재설정 코드, 변경 알림, Google 안내, 연결 확인 메일의 모양을 확인한다. SES 클라이언트는 모의이며 실제 발송은 하지 않는다. */
class SesDevAiMailFormatTest {

    private static final String FROM = "noreply@dev.example.test";
    private static final String TO = "user@example.com";
    private static final String CODE = "048291";
    private static final Duration TIMEOUT = Duration.ofMillis(900);
    private static final Instant CHANGED = Instant.parse("2026-12-23T15:30:00Z");

    interface Send {
        void with(SesV2Client client, VerificationMailFormat format) throws SendFailedException;
    }

    /** 메일 하나와, 서식을 추가하기 전에 보내던 제목과 글자 본문. */
    record Mail(String name, Send send, String subject, String text) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static Mail reset(String loginId, String code, long ttlSeconds) {
        return new Mail("reset", (client, format) -> new SesPasswordResetMailer(() -> client, FROM, TIMEOUT, format)
                .sendCode(TO, loginId, code, ttlSeconds), "[Dev AI] 비밀번호 재설정 코드",
                "로그인 아이디: " + loginId + "\n비밀번호 재설정 코드: " + code + "\n\n" + ttlSeconds / 60
                        + "분 동안 쓸 수 있어요. 새 코드를 받으면 이전 코드는 쓸 수 없어요.\n\n"
                        + "직접 요청하지 않았다면 이 메일을 무시하세요. 비밀번호는 바뀌지 않아요. Dev AI는 코드를 물어보지 않아요.");
    }

    private static Mail connect(String appName, String code, long ttlSeconds) {
        return new Mail("connect", (client, format) -> new SesConnectCodeMailer(() -> client, FROM, TIMEOUT, format)
                .send(TO, appName, code, ttlSeconds), "[Dev AI] 연결 확인 코드",
                appName + "에서 Dev AI 연결을 확인하는 코드예요.\n\n확인 코드: " + code + "\n\n" + ttlSeconds / 60
                        + "분 동안 쓸 수 있어요. 새 코드를 받으면 이전 코드는 쓸 수 없어요.\n\n"
                        + "직접 요청하지 않았다면 코드를 입력하거나 다른 사람에게 알려 주지 마세요. 코드를 입력하고 동의하기 전에는 연결되지 않아요.");
    }

    private static Mail google() {
        return new Mail("google", (client, format) -> new SesPasswordResetMailer(() -> client, FROM, TIMEOUT, format)
                .sendGoogleNotice(TO), "[Dev AI] 로그인 방법 안내",
                "이 이메일은 Google로 가입했어요. 비밀번호 없이 \"Google로 계속\"을 눌러 로그인하세요.\n\n직접 요청하지 않았다면 이 메일을 무시하세요.");
    }

    private static Mail changed() {
        return new Mail("changed", (client, format) -> new SesPasswordResetMailer(() -> client, FROM, TIMEOUT, format)
                .sendChanged(TO, CHANGED), "[Dev AI] 비밀번호가 바뀌었어요",
                "비밀번호가 바뀌었어요(2026-12-24 00:30, 한국 시간). 모든 기기에서 로그아웃되고 연결한 AI도 끊었어요. "
                        + "이미 열려 있던 화면은 최대 30분 동안 보일 수 있어요.\n\n"
                        + "직접 바꾸지 않았다면 바로 비밀번호를 다시 재설정하고 고객 지원에 알려 주세요.");
    }

    /** 서버가 아이디를 만든 계정의 재설정 메일(RPL-673). */
    private static Mail resetForEmailLogin(String code, long ttlSeconds) {
        return new Mail("resetForEmailLogin", (client, format) -> new SesPasswordResetMailer(() -> client, FROM, TIMEOUT, format)
                .sendCodeForEmailLogin(TO, code, ttlSeconds), "[Dev AI] 비밀번호 재설정 코드",
                "로그인 방법: 가입한 이메일로 로그인하세요\n비밀번호 재설정 코드: " + code + "\n\n" + ttlSeconds / 60
                        + "분 동안 쓸 수 있어요. 새 코드를 받으면 이전 코드는 쓸 수 없어요.\n\n"
                        + "직접 요청하지 않았다면 이 메일을 무시하세요. 비밀번호는 바뀌지 않아요. Dev AI는 코드를 물어보지 않아요.");
    }

    static List<Mail> mails() {
        return List.of(reset("alice", CODE, 600), resetForEmailLogin(CODE, 600), changed(), google(), connect("Test App", CODE, 300));
    }

    private static SendEmailRequest textRequest(Mail mail) {
        return SendEmailRequest.builder()
                .fromEmailAddress(FROM)
                .destination(to -> to.toAddresses(TO))
                .content(content -> content.simple(message -> message
                        .subject(subject -> subject.data(mail.subject()).charset("UTF-8"))
                        .body(body -> body.text(text -> text.data(mail.text()).charset("UTF-8")))))
                .overrideConfiguration(call -> call.apiCallTimeout(TIMEOUT))
                .build();
    }

    /** 정확히 한 통만 보냈는지도 함께 확인한다. */
    private static SendEmailRequest onlyRequest(SesV2Client client) {
        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(client, times(1)).sendEmail(captor.capture());
        return captor.getValue();
    }

    private static SendEmailRequest sent(Mail mail, VerificationMailFormat format) throws Exception {
        SesV2Client client = mock(SesV2Client.class);
        mail.send().with(client, format);
        return onlyRequest(client);
    }

    private static String html(Mail mail) throws Exception {
        return sent(mail, VerificationMailFormat.HTML).content().simple().body().html().data();
    }

    @ParameterizedTest
    @MethodSource("mails")
    void anUnsetOrUnknownSettingSendsTheSameRequestAsBefore(Mail mail) throws Exception {
        for (String setting : new String[]{null, "", "text", "htm"}) {
            assertThat(sent(mail, VerificationMailFormat.of(setting))).isEqualTo(textRequest(mail));
        }
    }

    @ParameterizedTest
    @MethodSource("mails")
    void bothHtmlFormatsSendTheSameMailWithoutAnImageAndKeepTheRestOfTheRequest(Mail mail) throws Exception {
        SendEmailRequest request = sent(mail, VerificationMailFormat.HTML);
        assertThat(sent(mail, VerificationMailFormat.HTML_IMAGE)).isEqualTo(request);

        Message message = request.content().simple();
        assertThat(message.hasAttachments()).isFalse();
        assertThat(message.subject()).isEqualTo(textRequest(mail).content().simple().subject());
        assertThat(message.body().html().charset()).isEqualTo("UTF-8");
        assertThat(message.body().text().charset()).isEqualTo("UTF-8");
        assertThat(message.body().html().data()).startsWith("<!doctype html>").doesNotContain("{{", "cid:", "<img", TO);
        assertThat(message.body().text().data()).startsWith("Dev AI\n").doesNotContain("{{", "http", TO);
        assertThat(request.toBuilder().content(textRequest(mail).content()).build()).isEqualTo(textRequest(mail));
    }

    /** 아이디 줄만 로그인 방법 안내로 바뀌고 나머지는 기존 재설정 메일과 같다. */
    @Test
    void theEmailLoginResetMailDiffersOnlyInTheLoginLine() throws Exception {
        var body = sent(resetForEmailLogin(CODE, 600), VerificationMailFormat.HTML).content().simple().body();
        var existing = sent(reset("alice", CODE, 600), VerificationMailFormat.HTML).content().simple().body();
        assertThat(body.text().data()).contains("로그인 방법: 가입한 이메일로 로그인하세요\n").doesNotContain("아이디")
                .isEqualTo(existing.text().data().replace("로그인 아이디: alice", "로그인 방법: 가입한 이메일로 로그인하세요"));
        assertThat(body.html().data()).doesNotContain("아이디")
                .isEqualTo(existing.html().data().replace("로그인 아이디", "로그인 방법").replace(">alice<", ">가입한 이메일로 로그인하세요<"));
    }

    @Test
    void theResetMailHasItsValuesAndTheWarningInBothBodies() throws Exception {
        Message mail = sent(reset("alice", CODE, 600), VerificationMailFormat.HTML).content().simple();
        assertThat(mail.body().text().data()).contains("재설정 코드: " + CODE + "\n", "로그인 아이디: alice\n", "유효시간: 10분",
                "Dev AI는 코드를 물어보지 않아요.");
        assertThat(mail.body().html().data()).containsOnlyOnce(">" + CODE + "<").containsOnlyOnce(">alice<")
                .contains("10분 동안", ">10분");
        assertThat(mail.body().html().data().replaceAll("<[^>]+>", "")).contains("Dev AI는 코드를 물어보지 않아요.");
    }

    @Test
    void theConnectMailHasItsValuesInBothBodies() throws Exception {
        Message mail = sent(connect("Test App", CODE, 300), VerificationMailFormat.HTML).content().simple();
        assertThat(mail.body().text().data()).contains("Test App에서", "연결할 앱: Test App\n", "확인 코드: " + CODE + "\n", "유효시간: 5분");
        assertThat(mail.body().html().data()).containsOnlyOnce(">" + CODE + "<").contains("Test App", "5분");
    }

    @Test
    void theChangedMailHasTheKoreanTimeAndTheGoogleNoticeHasNoCode() throws Exception {
        Message mail = sent(changed(), VerificationMailFormat.HTML).content().simple();
        assertThat(mail.body().text().data()).contains("2026-12-24 00:30(한국 시간)", "최대 30분");
        assertThat(mail.body().html().data()).contains("2026-12-24 00:30");
        Message notice = sent(google(), VerificationMailFormat.HTML).content().simple();
        assertThat(notice.body().text().data()).contains("Google로 계속").doesNotContain("코드");
        assertThat(notice.body().html().data()).contains("Google로 계속").doesNotContain("코드");
    }

    @Test
    void theLoginIdAndAppNameAreEscapedOnlyInHtml() throws Exception {
        String value = "<b>&\"'$1\\";
        String escaped = "&lt;b&gt;&amp;&quot;&#39;$1\\";
        for (Mail mail : List.of(reset(value, CODE, 600), connect(value, CODE, 300))) {
            assertThat(html(mail)).contains(escaped).doesNotContain(value);
            assertThat(sent(mail, VerificationMailFormat.HTML).content().simple().body().text().data())
                    .contains(value).doesNotContain(escaped);
        }
    }

    static List<Mail> mailsThatDoNotFit() {
        return List.of(
                connect("a".repeat(61), CODE, 300), connect("Test\nApp", CODE, 300), connect("Test" + (char) 0x85 + "App", CODE, 300),
                connect("Test" + (char) 0x2028 + "App", CODE, 300), connect(" ", CODE, 300), connect(null, CODE, 300),
                connect("{{CODE}}", CODE, 300), connect("Test App", "12345", 300), connect("Test App", CODE, 59),
                reset("a".repeat(256), CODE, 600), reset("al\rice", CODE, 600), reset(null, CODE, 600),
                reset("alice", "12a456", 600), reset("alice", CODE, 0),
                resetForEmailLogin("12a456", 600), resetForEmailLogin(CODE, 0));
    }

    @ParameterizedTest
    @MethodSource("mailsThatDoNotFit")
    void aValueThatDoesNotFitSendsOneTextMail(Mail mail) throws Exception {
        assertThat(sent(mail, VerificationMailFormat.HTML)).isEqualTo(textRequest(mail));
    }

    @Test
    void theLongestNamesStillFit() throws Exception {
        assertThat(html(connect("가".repeat(60), CODE, 300))).contains("가".repeat(60));
        assertThat(html(reset("a".repeat(255), CODE, 600))).contains("a".repeat(255));
    }

    @Test
    void anUnreadableTemplateMeansATextMessage() {
        assertThat(DevAiMailTemplate.loadOrNull(VerificationMailFormat.HTML, "missing")).isNull();
        Message message = DevAiMailTemplate.messageOrText(null, "subject", "text", Map::of);
        assertThat(message.body().text().data()).isEqualTo("text");
        assertThat(message.body().html()).isNull();
    }

    @ParameterizedTest
    @EnumSource
    void aSesFailureIsNotRetriedAndTheErrorHasNoValues(VerificationMailFormat format) {
        for (Mail mail : mails()) {
            SesV2Client client = mock(SesV2Client.class);
            when(client.sendEmail(any(SendEmailRequest.class)))
                    .thenThrow(AwsServiceException.builder().message("rejected " + TO + " " + CODE).build());
            assertThatThrownBy(() -> mail.send().with(client, format)).isInstanceOf(SendFailedException.class).hasNoCause()
                    .hasMessageNotContaining(CODE).hasMessageNotContaining(TO);
            onlyRequest(client);
        }
    }

    @Test
    void theFallbackLogHasNoValues() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(DevAiMailTemplate.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            sent(reset("al\nice", CODE, 600), VerificationMailFormat.HTML);
            assertThat(logs.list).hasSize(1).allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain(CODE, TO, "ice");
                assertThat(event.getThrowableProxy()).isNull();
            });
        } finally {
            logger.detachAppender(logs);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void constructionDoesNotCreateTheClient(boolean connect) {
        AtomicInteger clients = new AtomicInteger();
        Supplier<SesV2Client> factory = () -> {
            clients.incrementAndGet();
            return mock(SesV2Client.class);
        };
        if (connect) {
            new SesConnectCodeMailer(factory, FROM, TIMEOUT, VerificationMailFormat.HTML);
        } else {
            new SesPasswordResetMailer(factory, FROM, TIMEOUT, VerificationMailFormat.HTML);
        }
        assertThat(clients).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({
            "password-reset-ko.html, 699e9bbb66feb06be672bb26251d8fe6c952a80086e604eeae3c52a6fc30750b",
            "password-reset-ko.txt, ade5b87e3ec16870f96436fa76147e65c165f2f6cf9f76affdae5cffd68f855b",
            "password-changed-ko.html, 3fb94f5034e20c6545f7083801a9a858b234b04b995f77300c97afb8d2437d20",
            "password-changed-ko.txt, 502d432f2b9046f0ce67487f7f922acfcecf6bd997631c931846354f365b191e",
            "google-notice-ko.html, 71062f9dd44818329cbc0fcc8639eeba39fa2753f46a938932d4a5ef1a4681c3",
            "google-notice-ko.txt, cacce1e54e366c72b31aa74d22b8d7ca64685ff82a7146a8f0207fc8e62dd822",
            "connect-code-ko.html, 5611967e89acfd11e445ecc552e439303d6a019e334ccc7eee904a352c5097d3",
            "connect-code-ko.txt, 0d6154d8833820e68ccf35953081e997268ca319de92a8cd4fc5a8ae239f3048"})
    void theTemplateFilesAreTheDeliveredOnes(String file, String expected) throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/devai-mail/" + file)) {
            assertThat(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes()))).isEqualTo(expected);
        }
    }
}
