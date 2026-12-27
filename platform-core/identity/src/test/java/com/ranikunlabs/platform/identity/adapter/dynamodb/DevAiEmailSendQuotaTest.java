package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.RequestResult;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.EMAIL_SECRET;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 이메일 주소별 하루 발송 상한(RPL-450). */
class DevAiEmailSendQuotaTest {

    private static final String LOGIN = "quota.dev";
    private static final String EMAIL = "quota@example.com";
    private static final String PASSWORD = "correct-horse";
    private static final String LONG_CODE = "platform.identity.dev-ai-auth.code-ttl-seconds=200000";

    private final Env env = new Env();

    private void request(DevAiAuthServices services, String loginId) {
        env.clock.now = env.clock.now.plusSeconds(2);
        assertThat(services.verification().request(loginId)).isEqualTo(RequestResult.ACCEPTED);
    }

    private Map<String, AttributeValue> codeRow(String loginId) {
        return env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + env.accountOf(loginId)), "sk", s("EMAILCODE")));
    }

    private List<Map<String, AttributeValue>> sendRows() {
        return env.db.items(IDENTITY).stream().filter(i -> i.get("sk").s().equals("CODESENDS")).toList();
    }

    @Test
    void theTenthMailIsSentTheEleventhIsNotAndTheLastCodeStillWorks() {
        env.with(services -> {
            services.signup().signup(LOGIN, EMAIL, PASSWORD, DevMailboxes.AGREED);
            var mail = DevMailboxes.of(services);
            for (int i = 1; i <= 10; i++) {
                request(services, LOGIN);
                assertThat(mail.sentCount(EMAIL)).isEqualTo(i);
            }
            var before = codeRow(LOGIN);

            request(services, LOGIN);

            assertThat(mail.sentCount(EMAIL)).isEqualTo(10);
            assertThat(codeRow(LOGIN)).as("기존 코드는 그대로다").isEqualTo(before);
            assertThat(sendRows()).singleElement().satisfies(row -> {
                assertThat(row.get("attemptCount").n()).isEqualTo("10");
                assertThat(row.get("pk").s()).startsWith("EMAIL#k1#").doesNotContain("quota").doesNotContain("@");
                assertThat(row).containsOnlyKeys("pk", "sk", "windowStart", "attemptCount", "ttl");
            });
            assertThat(services.verification().confirm(LOGIN, mail.peek(EMAIL).orElseThrow())).isEqualTo(ConfirmOutcome.CONFIRMED);
        }, LONG_CODE);
    }

    @Test
    void theLimitEndsExactlyTwentyFourHoursAfterTheFirstSend() {
        env.with(services -> {
            services.signup().signup(LOGIN, EMAIL, PASSWORD, DevMailboxes.AGREED);
            var mail = DevMailboxes.of(services);
            request(services, LOGIN);
            var first = env.clock.now;
            request(services, LOGIN);
            env.clock.now = first.plusSeconds(86_399 - 2);
            request(services, LOGIN);
            assertThat(mail.sentCount(EMAIL)).as("24시간 1초 전").isEqualTo(2);
            env.clock.now = first.plusSeconds(86_400 - 2);
            request(services, LOGIN);
            assertThat(mail.sentCount(EMAIL)).as("24시간 뒤").isEqualTo(3);
            assertThat(sendRows().get(0).get("attemptCount").n()).isEqualTo("1");
        }, "platform.identity.dev-ai-auth.email-send-daily-limit=2", LONG_CODE);
    }

    @Test
    void accountsWithTheSameEmailShareTheCountAndOtherEmailsDoNot() {
        env.with(services -> {
            var mail = DevMailboxes.of(services);
            services.signup().signup("first.dev", EMAIL, PASSWORD, DevMailboxes.AGREED);
            request(services, "first.dev");
            // 가입 대기 시간이 지나 같은 이메일로 다른 계정이 가입한다.
            env.clock.now = env.clock.now.plusSeconds(61);
            services.signup().signup("second.dev", EMAIL, PASSWORD, DevMailboxes.AGREED);
            assertThat(env.accountOf("second.dev")).isNotEqualTo(env.accountOf("first.dev"));
            request(services, "second.dev");
            assertThat(mail.sentCount(EMAIL)).isEqualTo(2);
            request(services, "second.dev");
            assertThat(mail.sentCount(EMAIL)).isEqualTo(2);

            services.signup().signup("other.dev", "other@example.com", PASSWORD, DevMailboxes.AGREED);
            request(services, "other.dev");
            assertThat(mail.sentCount("other@example.com")).isEqualTo(1);
        }, "platform.identity.dev-ai-auth.email-send-daily-limit=2", "platform.identity.dev-ai-auth.pending-window-seconds=60");
    }

    @Test
    void requestsThatDoNotSendUseNoSlot() {
        env.with(services -> {
            services.signup().signup(LOGIN, EMAIL, PASSWORD, DevMailboxes.AGREED);
            request(services, LOGIN);
            services.verification().request(LOGIN);
            services.verification().request("nobody.dev");
            assertThat(sendRows()).singleElement().satisfies(row -> assertThat(row.get("attemptCount").n()).isEqualTo("1"));
        });
    }

    /** 응답 하한도 상한에 닿은 요청과 보낸 요청이 같다. */
    @Test
    void aCappedRequestLooksLikeASentOneIncludingTheFloor() {
        env.with(services -> {
            services.signup().signup(LOGIN, EMAIL, PASSWORD, DevMailboxes.AGREED);
            env.clock.now = env.clock.now.plusSeconds(2);
            long start = env.timing.nanoTime();
            var sent = services.verification().request(LOGIN);
            long sentTook = env.timing.nanoTime() - start;
            env.clock.now = env.clock.now.plusSeconds(2);
            start = env.timing.nanoTime();
            var capped = services.verification().request(LOGIN);
            assertThat(capped).isEqualTo(sent);
            assertThat(env.timing.nanoTime() - start).isEqualTo(sentTook).isPositive();
            assertThat(DevMailboxes.of(services).sentCount(EMAIL)).isEqualTo(1);
        }, "platform.identity.dev-ai-auth.email-send-daily-limit=1");
    }

    @Test
    void concurrentReservationsNeverExceedTheLimit() throws Exception {
        var quota = new DynamoEmailSendQuota(env.db, IDENTITY, email -> "k1#x", env.clock, 10);
        var pool = Executors.newFixedThreadPool(32);
        try {
            var start = new CountDownLatch(1);
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return quota.reserve(EMAIL);
                }));
            }
            start.countDown();
            int granted = 0;
            for (var f : futures) {
                granted += f.get() ? 1 : 0;
            }
            assertThat(granted).isEqualTo(10);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void aStorageFailureInTheQuotaIsReportedAsAStoreFailure() {
        DynamoDbClient broken = mock(DynamoDbClient.class);
        when(broken.updateItem(any(UpdateItemRequest.class))).thenThrow(InMemoryDynamoDb.sdkFailure("down"));
        assertThatThrownBy(() -> new DynamoEmailSendQuota(broken, IDENTITY, email -> "k1#x", env.clock, 10).reserve(EMAIL))
                .isInstanceOf(AccountStatusStoreException.class).hasMessageNotContaining(EMAIL);
    }

    /** 같은 저장소 위에 발송기와 발송 상한만 바꿔 끼운 서비스. */
    private DevAiEmailVerificationService service(VerificationCodeSender sender, EmailSendQuota quota) {
        var hmac = new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex(EMAIL_SECRET, "k1", env.fetcher));
        return new DevAiEmailVerificationService(new DynamoDevAiAccountDirectory(env.db, IDENTITY, hmac),
                new DynamoAccountStatusStoreAdapter(env.db, STATUS, IDENTITY, env.clock),
                new DynamoEmailVerificationAdapter(env.db, IDENTITY, STATUS, env.clock, hmac), quota, hmac, sender, env.clock,
                new DevAiEmailVerificationService.Settings(600, 3, 1, 900), new ResponseTimeFloor(1_500, env.timing));
    }

    private interface OnSend {
        void run() throws VerificationCodeSender.SendFailedException;
    }

    private static VerificationCodeSender sender(OnSend onSend) {
        return new VerificationCodeSender() {
            @Override
            public void send(String normalizedEmail, String code, long ttlSeconds) throws SendFailedException {
                onSend.run();
            }

            @Override
            public void notifyRegistrationNotCreated(String normalizedEmail) {
            }
        };
    }

    @Test
    void whenTheQuotaStoreFailsNothingIsSentAndTheExistingCodeIsKept() {
        env.with(services -> {
            services.signup().signup(LOGIN, EMAIL, PASSWORD, DevMailboxes.AGREED);
            request(services, LOGIN);
            var before = codeRow(LOGIN);
            env.clock.now = env.clock.now.plusSeconds(2);
            var sends = new AtomicInteger();
            var broken = service(sender(sends::incrementAndGet), email -> {
                throw new AccountStatusStoreException("down", null);
            });
            assertThat(broken.request(LOGIN)).isEqualTo(RequestResult.ACCEPTED);
            assertThat(sends).hasValue(0);
            assertThat(codeRow(LOGIN)).isEqualTo(before);
        });
    }

    @Test
    void failedDeliveriesCountTowardTheLimitAndTheLogHasNoRawAccountIdOrEmail() {
        env.with(services -> {
            services.signup().signup(LOGIN, EMAIL, PASSWORD, DevMailboxes.AGREED);
            var attempts = new AtomicInteger();
            var failing = service(sender(() -> {
                attempts.incrementAndGet();
                throw new VerificationCodeSender.SendFailedException("ses down", null);
            }), new DynamoEmailSendQuota(env.db, IDENTITY, email -> "k1#x", env.clock, 2));
            Logger logger = (Logger) LoggerFactory.getLogger(DevAiEmailVerificationService.class);
            var events = new ListAppender<ILoggingEvent>();
            events.start();
            logger.addAppender(events);
            try {
                for (int i = 0; i < 3; i++) {
                    env.clock.now = env.clock.now.plusSeconds(2);
                    assertThat(failing.request(LOGIN)).isEqualTo(RequestResult.ACCEPTED);
                }
            } finally {
                logger.detachAppender(events);
            }
            assertThat(attempts).hasValue(2);
            assertThat(events.list).hasSize(2).allSatisfy(event -> assertThat(event.getFormattedMessage())
                    .containsPattern("accountRef=[0-9a-f]{32}$")
                    .doesNotContain(env.accountOf(LOGIN).toString()).doesNotContain(EMAIL));
        });
    }

    @Test
    void theLimitDefaultsToTenAndZeroIsRefusedAtStartup() {
        env.runner().run(context -> assertThat(context.getBean(com.ranikunlabs.platform.identity.DevAiAuthProperties.class)
                .emailSendDailyLimit()).isEqualTo(10));
        env.runner("platform.identity.dev-ai-auth.email-send-daily-limit=0").run(context -> assertThat(context).hasFailed());
    }
}
