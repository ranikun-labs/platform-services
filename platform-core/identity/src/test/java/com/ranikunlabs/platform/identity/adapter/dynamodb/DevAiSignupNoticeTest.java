package com.ranikunlabs.platform.identity.adapter.dynamodb;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService.Conflict;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService.Created;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.EmailSendQuota;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender;
import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.FLOOR_NANOS;
import static org.assertj.core.api.Assertions.assertThat;

/** 가입 안내 메일(RPL-621): 주소당 하루 1통, 인증 메일과 합산, 새 가입과 같은 응답 시간. */
class DevAiSignupNoticeTest {

    private static final String EMAIL = "notice@example.com";
    private static final String PASSWORD = "correct-horse";

    private final Env env = new Env();

    private String count(String sortKey) {
        var rows = env.db.items(DevAiAuthFlowTest.IDENTITY).stream().filter(i -> i.get("sk").s().equals(sortKey)).toList();
        assertThat(rows).hasSizeLessThanOrEqualTo(1);
        return rows.isEmpty() ? "0" : rows.get(0).get("attemptCount").n();
    }

    @Test
    void oneNoticePerDayIsSentAndRefusedNoticesDoNotUseTheSharedLimit() {
        env.with(services -> {
            var mail = DevMailboxes.of(services);
            services.signup().signup("notice.dev", EMAIL, PASSWORD, DevMailboxes.AGREED);
            for (int i = 0; i < 12; i++) {
                assertThat(services.signup().signup("again" + i + ".dev", EMAIL, PASSWORD, DevMailboxes.AGREED)).isInstanceOf(Conflict.class);
            }
            assertThat(mail.noticeCount(EMAIL)).isEqualTo(1);
            assertThat(count("NOTICESENDS")).isEqualTo("1");
            assertThat(count("CODESENDS")).as("막힌 안내는 합산 한도를 쓰지 않는다").isEqualTo("1");
            for (int i = 0; i < 3; i++) {
                services.verification().request("notice.dev");
                env.clock.now = env.clock.now.plusSeconds(2);
            }
            assertThat(mail.sentCount(EMAIL)).as("보낸 안내 1통은 합산 한도 3통에 들어간다").isEqualTo(2);
        }, "platform.identity.dev-ai-auth.email-send-daily-limit=3");
    }

    @Test
    void aSpentSharedLimitAlsoStopsTheNotice() {
        env.with(services -> {
            services.signup().signup("notice.dev", EMAIL, PASSWORD, DevMailboxes.AGREED);
            services.verification().request("notice.dev");
            assertThat(services.signup().signup("again.dev", EMAIL, PASSWORD, DevMailboxes.AGREED)).isInstanceOf(Conflict.class);
            assertThat(DevMailboxes.of(services).noticeCount(EMAIL)).isZero();
        }, "platform.identity.dev-ai-auth.email-send-daily-limit=1");
    }

    /** 안내는 주소마다 24시간에 한 통이다. */
    @Test
    void anAddressWithoutAnAccountGetsOneNoticePerDay() {
        env.with(services -> {
            var mail = DevMailboxes.of(services);
            services.signup().signup("taken.dev", EMAIL, PASSWORD, DevMailboxes.AGREED);
            var first = env.clock.now;
            services.signup().signup("taken.dev", "new@example.com", PASSWORD, DevMailboxes.AGREED);
            env.clock.now = first.plusSeconds(86_399);
            services.signup().signup("taken.dev", "new@example.com", PASSWORD, DevMailboxes.AGREED);
            assertThat(mail.noticeCount("new@example.com")).as("24시간 1초 전").isEqualTo(1);
            services.signup().signup("taken.dev", "third@example.com", PASSWORD, DevMailboxes.AGREED);
            assertThat(mail.noticeCount("third@example.com")).isEqualTo(1);
            env.clock.now = first.plusSeconds(86_400);
            services.signup().signup("taken.dev", "new@example.com", PASSWORD, DevMailboxes.AGREED);
            assertThat(mail.noticeCount("new@example.com")).as("24시간 뒤").isEqualTo(2);
            assertThat(mail.noticeCount(EMAIL)).isZero();
        });
    }

    /** 모든 가입 응답은 최소 시간을 지킨다. */
    @Test
    void aSlowNoticeTakesExactlyAsLongAsANewSignup() {
        var sends = new AtomicInteger();
        assertThat(took(new AccountRegistrationPort.DuplicateEmail(), email -> true, slow(sends))).isEqualTo(FLOOR_NANOS);
        assertThat(took(new AccountRegistrationPort.DuplicateLoginId(), email -> true, slow(sends))).isEqualTo(FLOOR_NANOS);
        assertThat(sends).hasValue(2);
        assertThat(took(new AccountRegistrationPort.Registered(java.util.UUID.randomUUID()), email -> true, slow(sends)))
                .isEqualTo(FLOOR_NANOS);
        assertThat(took(new AccountRegistrationPort.DuplicateEmail(), email -> false, slow(sends))).isEqualTo(FLOOR_NANOS);
        assertThat(took(new AccountRegistrationPort.DuplicateEmail(), email -> {
            throw new AccountStatusStoreException("down for " + email, null);
        }, slow(sends))).isEqualTo(FLOOR_NANOS);
        assertThat(took(new AccountRegistrationPort.DuplicateEmail(), email -> true, slow(new AtomicInteger(), true)))
                .as("발송 실패").isEqualTo(FLOOR_NANOS);
        assertThat(sends).as("새 가입·한도 도달·저장소 실패는 안내를 보내지 않는다").hasValue(2);
    }

    @Test
    void aFailedNoticeKeepsTheResultAndLogsNoAddressOrLoginId() {
        Logger logger = (Logger) LoggerFactory.getLogger(DevAiSignupService.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            took(new AccountRegistrationPort.DuplicateEmail(), email -> {
                throw new AccountStatusStoreException("down for " + email, null);
            }, slow(new AtomicInteger()));
        } finally {
            logger.detachAppender(events);
        }
        assertThat(events.list).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).isEqualTo("signup notice skipped (AccountStatusStoreException)");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }

    /** 메일 준비가 실패해도 가입 결과는 그대로다(새 가입은 Created, 겹침은 Conflict). */
    @Test
    void aFailingMailPrepareDoesNotChangeTheSignupResult() {
        VerificationCodeSender broken = new VerificationCodeSender() {
            @Override
            public void send(String normalizedEmail, String code, long ttlSeconds) {
            }

            @Override
            public void notifyRegistrationNotCreated(String normalizedEmail) {
            }

            @Override
            public void prepare() {
                throw new IllegalStateException("no client");
            }
        };
        var created = new DevAiSignupService(account -> new AccountRegistrationPort.Registered(java.util.UUID.randomUUID()),
                raw -> "hash", broken, TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0"), env.clock, email -> false,
                new ResponseTimeFloor(1_500, env.timing));
        assertThat(created.signup("prepare.dev", EMAIL, PASSWORD, DevMailboxes.AGREED)).isInstanceOf(Created.class);
        var duplicate = new DevAiSignupService(account -> new AccountRegistrationPort.DuplicateEmail(), raw -> "hash", broken,
                TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0"), env.clock, email -> false,
                new ResponseTimeFloor(1_500, env.timing));
        assertThat(duplicate.signup("prepare.dev", EMAIL, PASSWORD, DevMailboxes.AGREED)).isInstanceOf(Conflict.class);
    }

    private long took(AccountRegistrationPort.RegistrationResult result, EmailSendQuota quota, VerificationCodeSender sender) {
        var signup = new DevAiSignupService(account -> result, raw -> "hash", sender,
                TermsCatalog.parse("1.0|2020-01-01|reagree", "1.0"), env.clock, quota,
                new ResponseTimeFloor(1_500, env.timing));
        long start = env.timing.nanoTime();
        assertThat(signup.signup("notice.dev", EMAIL, PASSWORD, DevMailboxes.AGREED))
                .isInstanceOf(result instanceof AccountRegistrationPort.Registered ? Created.class : Conflict.class);
        return env.timing.nanoTime() - start;
    }

    /** 안내 발송에 가상 시간 700ms가 걸린다. */
    private VerificationCodeSender slow(AtomicInteger sends) {
        return slow(sends, false);
    }

    private VerificationCodeSender slow(AtomicInteger sends, boolean fails) {
        return new VerificationCodeSender() {
            @Override
            public void send(String normalizedEmail, String code, long ttlSeconds) {
                throw new AssertionError("가입은 인증 코드를 보내지 않는다");
            }

            @Override
            public void notifyRegistrationNotCreated(String normalizedEmail) {
                sends.incrementAndGet();
                env.timing.now += 700_000_000L;
                if (fails) {
                    throw new IllegalStateException("send failed");
                }
            }
        };
    }
}
