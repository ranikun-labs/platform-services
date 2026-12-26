package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration;
import com.ranikunlabs.platform.identity.application.devai.ResponseTimeFloor;
import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.InMemorySecretFetcher;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DynamoRefreshTokenAdapterTest.MutableClock;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.RequestResult;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.RefreshSuccess;
import com.ranikunlabs.platform.identity.application.devai.DevAiSignupService;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dev AI 인증 흐름 시험(RPL-446). 실제 어댑터를 메모리 DynamoDB({@link InMemoryDynamoDb})로 조립해 설정 클래스까지 통과시킨다.
 * 비밀 키는 시험 안에서 무작위로 만든다(고정 키 없음). 실제 엔진(DynamoDB Local)·SES·Secrets Manager는 이 파일의 범위 밖이다.
 */
class DevAiAuthFlowTest {

    static final String IDENTITY = "identity";
    static final String STATUS = "acct-status";
    static final String SIGNING_SECRET = "secret/signing";
    static final String EMAIL_SECRET = "secret/email";
    static final String ISSUER = "urn:test:issuer";
    static final String AUDIENCE = "test-audience";

    static final String[] BASE = {
            "platform.identity.store=dynamodb",
            "platform.identity.account-status.enabled=true",
            "platform.identity.account-status.region=ap-northeast-2",
            "platform.identity.account-status.account-status-table=" + STATUS,
            "platform.identity.account-status.handoff-table=test-handoff",
            "platform.identity.account-status.clock-skew-seconds=30",
            "platform.identity.dev-ai-auth.enabled=true",
            "platform.identity.dev-ai-auth.environment=test",
            "platform.identity.dev-ai-auth.identity-table=" + IDENTITY,
            "platform.identity.dev-ai-auth.issuer=" + ISSUER,
            "platform.identity.dev-ai-auth.audience=" + AUDIENCE,
            "platform.identity.dev-ai-auth.signing-secret-id=" + SIGNING_SECRET,
            "platform.identity.dev-ai-auth.email-key-secret-id=" + EMAIL_SECRET,
            "platform.identity.dev-ai-auth.email-key-id=k1",
            "platform.identity.dev-ai-auth.allowed-origins[0]=https://fe.example.test",
            "platform.identity.dev-ai-auth.sender=dev",
                            "platform.identity.dev-ai-auth.terms=1.0|2020-01-01|reagree",
                            "platform.identity.dev-ai-auth.privacy-notice-version=1.0",
            "platform.identity.dev-ai-auth.pending-window-seconds=86400",
            "platform.identity.dev-ai-auth.code-ttl-seconds=600",
            "platform.identity.dev-ai-auth.max-attempts=3",
            "platform.identity.dev-ai-auth.resend-cooldown-seconds=1",
            "spring.profiles.active=test"
    };

    /** 시험 하나가 쓰는 환경. */
    static final class Env {
        final MutableClock clock = new MutableClock(Instant.now());
        final VirtualTiming timing = new VirtualTiming();
        final InMemoryDynamoDb db = new InMemoryDynamoDb(Map.of(IDENTITY, List.of("pk", "sk"), STATUS, List.of("accountId")));
        final byte[] signingKey = SecureTokenGenerator.bytes(48);
        final byte[] emailKey = SecureTokenGenerator.bytes(48);
        final AtomicInteger fetches = new AtomicInteger();
        final LazySecretKeyProvider.SecretFetcher fetcher = id -> {
            fetches.incrementAndGet();
            return new InMemorySecretFetcher().put(SIGNING_SECRET, signingKey).put(EMAIL_SECRET, emailKey).fetch(id);
        };

        ApplicationContextRunner runner(String... extra) {
            return new ApplicationContextRunner()
                    .withUserConfiguration(DevAiAuthConfiguration.class)
                    .withBean(DynamoDbClient.class, () -> db)
                    .withBean(PasswordEncoder.class, () -> new BCryptPasswordEncoder(4))
                    .withBean(Clock.class, () -> clock)
                    .withBean(ResponseTimeFloor.Timing.class, () -> timing)
                    .withBean(LazySecretKeyProvider.SecretFetcher.class, () -> fetcher)
                    .withPropertyValues(BASE)
                    .withPropertyValues(extra);
        }

        /** 마지막 단계의 오류를 숨기지 않도록 예외는 그대로 던진다. */
        void with(ThrowingBody body, String... extra) {
            runner(extra).run(context -> {
                assertThat(context).hasNotFailed();
                try {
                    body.run(DevMailboxes.services(context));
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            });
        }

        String signupAndVerify(DevAiAuthServices s, String loginId, String email) {
            assertThat(s.signup().signup(loginId, email, "correct-horse", DevMailboxes.AGREED)).isInstanceOf(DevAiSignupService.Created.class);
            assertThat(s.verification().request(loginId)).isEqualTo(RequestResult.ACCEPTED);
            String code = DevMailboxes.of(s).peek(email.toLowerCase()).orElseThrow();
            assertThat(s.verification().confirm(loginId, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            return code;
        }

        UUID accountOf(String loginId) {
            return UUID.fromString(db.item(IDENTITY, Map.of("pk", s("LOGIN#" + loginId), "sk", s("OWNER"))).get("accountId").s());
        }

        Map<String, AttributeValue> status(UUID account) {
            return db.item(STATUS, Map.of("accountId", s(account.toString())));
        }
    }

    interface ThrowingBody {
        void run(DevAiAuthServices services) throws Exception;
    }

    static AttributeValue s(String v) {
        return AttributeValue.builder().s(v).build();
    }

    static AttributeValue n(long v) {
        return AttributeValue.builder().n(Long.toString(v)).build();
    }

    /** 비밀번호 로그인은 통일된 실패로 끝나고, 그 이유가 자격 거부임은 세션 열기로 따로 확인한다(RPL-627). */
    static void assertLoginDenied(DevAiAuthServices services, UUID account, String loginId) {
        assertThat(services.session().login(loginId, "correct-horse")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
        assertThat(services.session().openSession(account)).isInstanceOf(DevAiSessionService.LoginNotGranted.class);
    }

    // ---- 정상 흐름 ---------------------------------------------------------------

    @Test
    void signupVerifyLoginRefreshLogoutThenRefreshIsRejected() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "Alice.Dev", "Alice@Example.com");
            UUID account = env.accountOf("alice.dev");
            assertThat(env.status(account).get("accountStatus").s()).isEqualTo("ACTIVE");
            // Open Beta: 이메일 인증을 마치면 운영자 승인 없이 자격이 있고 바로 로그인된다(RPL-446).
            assertThat(env.status(account).get("devAiAccess").s()).isEqualTo("GRANTED");

            var login = services.session().login("ALICE.dev", "correct-horse");
            assertThat(login).isInstanceOf(LoginSuccess.class);
            LoginSuccess ok = (LoginSuccess) login;
            assertThat(ok.refreshMaxAgeSeconds()).isEqualTo(30L * 86_400);

            var refreshed = services.session().refresh(ok.refreshToken());
            assertThat(refreshed).isInstanceOf(RefreshSuccess.class);
            String second = ((RefreshSuccess) refreshed).refreshToken();
            assertThat(second).isNotEqualTo(ok.refreshToken());

            assertThat(services.session().logout(second)).isEqualTo(DevAiSessionService.LogoutResult.CLOSED);
            assertThat(services.session().refresh(second)).isInstanceOf(DevAiSessionService.RefreshInvalidGrant.class);
            // 같은 쿠키로 다시 로그아웃해도 멱등이다.
            assertThat(services.session().logout(second)).isEqualTo(DevAiSessionService.LogoutResult.CLOSED);
        });
    }

    @Test
    void accessTokenHasOnlyTheDevAiClaimsAndLivesExactly30Minutes() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "bob.dev", "bob@example.com");
            LoginSuccess ok = (LoginSuccess) services.session().login("bob.dev", "correct-horse");
            Claims claims = Jwts.parser().verifyWith(Keys.hmacShaKeyFor(env.signingKey)).build()
                    .parseSignedClaims(ok.access().value()).getPayload();
            assertThat(claims.keySet()).containsExactlyInAnyOrder("iss", "aud", "sub", "jti", "iat", "exp", "login_at", "login_method", "login_ref");
            assertThat(claims.getIssuer()).isEqualTo(ISSUER);
            assertThat(claims.getAudience()).containsExactly(AUDIENCE);
            assertThat(claims.getSubject()).isEqualTo(env.accountOf("bob.dev").toString());
            assertThat(claims.getExpiration().getTime() - claims.getIssuedAt().getTime()).isEqualTo(1_800_000L);
            assertThat(claims.getSubject()).doesNotContain("@");
        });
    }

    // ---- 키·평문 ---------------------------------------------------------------

    @Test
    void secretsAreNotReadAtStartupAndEmailIsNeverPartOfAnIndexKey() {
        Env env = new Env();
        env.runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(env.fetches.get()).as("키는 기동 때 읽지 않는다(SnapStart)").isZero();
            DevAiAuthServices s = DevMailboxes.services(context);
            env.signupAndVerify(s, "carol.dev", "carol@example.com");
            assertThat(env.fetches.get()).isPositive();
            for (var item : env.db.items(IDENTITY)) {
                String pk = item.get("pk").s();
                if (pk.startsWith("EMAIL#")) {
                    assertThat(pk).doesNotContain("carol").doesNotContain("@").startsWith("EMAIL#k1#");
                    // 이메일 단위 실패 총량 행(CODEATTEMPTS)은 같은 pk를 쓰므로 잠금(OWNER) 행에만 verifiedAt을 본다.
                    if ("OWNER".equals(item.get("sk").s())) {
                        assertThat(item.get("verifiedAt")).as("인증 뒤 잠금에 verifiedAt").isNotNull();
                    }
                }
                if (item.containsKey("action")) {
                    // 감사 항목에는 이메일 평문이 없다(accountId로 식별).
                    assertThat(item.values().stream().map(AttributeValue::s).toList()).noneMatch(v -> v != null && v.contains("@"));
                }
            }
            assertThat(env.db.allStringValues()).noneMatch(v -> v.equals("correct-horse"));
        });
    }

    // ---- 중복·인증 코드 ----------------------------------------------------------

    @Test
    void duplicateLoginIdOrEmailIsOneIndistinguishableConflict() {
        Env env = new Env();
        env.with(services -> {
            assertThat(services.signup().signup("dave.dev", "dave@example.com", "correct-horse", DevMailboxes.AGREED))
                    .isInstanceOf(DevAiSignupService.Created.class);
            assertThat(services.signup().signup("DAVE.dev", "other@example.com", "correct-horse", DevMailboxes.AGREED))
                    .isInstanceOf(DevAiSignupService.Conflict.class);
            assertThat(services.signup().signup("dave.two", " Dave@Example.com ", "correct-horse", DevMailboxes.AGREED))
                    .isInstanceOf(DevAiSignupService.Conflict.class);
            // 겹침은 응답으로 알리지 않고 그 이메일 주소로 가는 안내로만 전달한다. 새 가입에는 안내가 없다.
            assertThat(DevMailboxes.of(services).noticeCount("other@example.com")).isEqualTo(1);
            assertThat(DevMailboxes.of(services).noticeCount("dave@example.com")).isEqualTo(1);
            assertThat(DevMailboxes.of(services).noticeCount("never@example.com")).isZero();
            // 겹친 요청은 계정도 코드도 만들지 않는다.
            assertThat(services.verification().request("dave.two")).isEqualTo(RequestResult.ACCEPTED);
            assertThat(DevMailboxes.of(services).sentCount("dave@example.com")).isZero();
            assertThat(services.signup().signup("x", "x@example.com", "correct-horse", DevMailboxes.AGREED))
                    .isInstanceOf(DevAiSignupService.InvalidInput.class);
            assertThat(services.signup().signup("erin.dev", "no-at-sign", "correct-horse", DevMailboxes.AGREED))
                    .isInstanceOf(DevAiSignupService.InvalidInput.class);
        });
    }

    @Test
    void wrongCodesExhaustAttemptsAndThenEvenTheRightCodeIsRejected() {
        Env env = new Env();
        env.with(services -> {
            services.signup().signup("fay.dev", "fay@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("fay.dev");
            String right = DevMailboxes.of(services).peek("fay@example.com").orElseThrow();
            String wrong = right.equals("000000") ? "000001" : "000000";
            for (int i = 0; i < 3; i++) {
                assertThat(services.verification().confirm("fay.dev", wrong)).isEqualTo(ConfirmOutcome.REJECTED);
            }
            assertThat(services.verification().confirm("fay.dev", right)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(env.status(env.accountOf("fay.dev")).get("accountStatus").s()).isEqualTo("INACTIVE");
            // 인증 전에는 로그인도 거부된다.
            assertLoginDenied(services, env.accountOf("fay.dev"), "fay.dev");
        });
    }

    @Test
    void expiredCodeIsRejectedAndRequestForUnknownAccountLooksTheSame() {
        Env env = new Env();
        env.with(services -> {
            services.signup().signup("gus.dev", "gus@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("gus.dev");
            String code = DevMailboxes.of(services).peek("gus@example.com").orElseThrow();
            env.clock.now = env.clock.now.plusSeconds(601);
            assertThat(services.verification().confirm("gus.dev", code)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(services.verification().request("nobody.dev")).isEqualTo(RequestResult.ACCEPTED);
            assertThat(DevMailboxes.of(services).peek("nobody@example.com")).isEmpty();
        });
    }

    // ---- refresh 재사용·상태 ------------------------------------------------------

    @Test
    void reusedRefreshRevokesTheWholeFamily() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "hal.dev", "hal@example.com");
            LoginSuccess login = (LoginSuccess) services.session().login("hal.dev", "correct-horse");
            String r2 = ((RefreshSuccess) services.session().refresh(login.refreshToken())).refreshToken();
            // 이미 소비된 r1을 다시 낸다(탈취 시나리오). Grace는 없다.
            assertThat(services.session().refresh(login.refreshToken())).isInstanceOf(DevAiSessionService.RefreshInvalidGrant.class);
            // 정당한 최신 토큰도 같은 Family라 폐기됐다.
            assertThat(services.session().refresh(r2)).isInstanceOf(DevAiSessionService.RefreshInvalidGrant.class);
        });
    }

    @Test
    void idleExpiryAfter30DaysRejectsRefresh() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "ivy.dev", "ivy@example.com");
            LoginSuccess login = (LoginSuccess) services.session().login("ivy.dev", "correct-horse");
            env.clock.now = env.clock.now.plusSeconds(30L * 86_400 + 1);
            assertThat(services.session().refresh(login.refreshToken())).isInstanceOf(DevAiSessionService.RefreshInvalidGrant.class);
        });
    }

    @Test
    void suspendedAccountCannotRefreshOrLogin() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "jon.dev", "jon@example.com");
            LoginSuccess login = (LoginSuccess) services.session().login("jon.dev", "correct-horse");
            UUID account = env.accountOf("jon.dev");
            env.db.setAttribute(STATUS, Map.of("accountId", s(account.toString())), "accountStatus", s("SUSPENDED"));
            assertThat(services.session().refresh(login.refreshToken())).isInstanceOf(DevAiSessionService.RefreshInvalidGrant.class);
            assertLoginDenied(services, env.accountOf("jon.dev"), "jon.dev");
        });
    }

    @Test
    void wrongPasswordIsUnauthenticatedAndNeverIssuesAFamily() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "kim.dev", "kim@example.com");
            long before = env.db.items(IDENTITY).stream().filter(i -> i.get("sk").s().startsWith("RFAM#")).count();
            assertThat(services.session().login("kim.dev", "wrong-password")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
            assertThat(services.session().login("ghost.dev", "wrong-password")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
            long after = env.db.items(IDENTITY).stream().filter(i -> i.get("sk").s().startsWith("RFAM#")).count();
            assertThat(after).isEqualTo(before);
        });
    }

    // ---- 자격 복구·회수 ----------------------------------------------------------

    @Test
    void revokedAccountIsNeverRegranted() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "lee.dev", "lee@example.com");
            UUID account = env.accountOf("lee.dev");
            Map<String, AttributeValue> key = Map.of("accountId", s(account.toString()));
            env.db.setAttribute(STATUS, key, "devAiAccess", s("REVOKED"));
            long versionBefore = Long.parseLong(env.status(account).get("version").n());

            assertLoginDenied(services, env.accountOf("lee.dev"), "lee.dev");
            assertThat(env.status(account).get("devAiAccess").s()).isEqualTo("REVOKED");
            assertThat(Long.parseLong(env.status(account).get("version").n())).isEqualTo(versionBefore);
        });
    }

    @Test
    void legacyOpenGrantPendingMarkerNeverGrantsAutomatically() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "max.dev", "max@example.com");
            UUID account = env.accountOf("max.dev");
            // 과거에 남은 미완료 표식이 있어도 로그인은 부여하지 않는다(RPL-446). 표식은 읽지도 닫지도 않는다.
            env.db.putRaw(STATUS, Map.of("accountId", s(account.toString()), "accountStatus", s("ACTIVE"), "version", n(5)));
            env.db.putRaw(IDENTITY, Map.of("pk", s("GRANT_PENDING#" + account), "sk", s("GRANT"), "createdAt", n(1)));

            assertLoginDenied(services, env.accountOf("max.dev"), "max.dev");
            assertThat(env.status(account)).doesNotContainKey("devAiAccess");
            assertThat(env.status(account).get("version").n()).isEqualTo("5");
            assertThat(env.db.item(IDENTITY, Map.of("pk", s("GRANT_PENDING#" + account), "sk", s("GRANT"))))
                    .doesNotContainKey("resolvedAt");
        });
    }

    @Test
    void accountWithoutAMarkerIsNotGrantedByRecovery() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "nan.dev", "nan@example.com");
            UUID account = env.accountOf("nan.dev");
            // Carelog·Finance 가입 계정 흉내: ACTIVE이고 값도 표식도 없다.
            env.db.putRaw(STATUS, Map.of("accountId", s(account.toString()), "accountStatus", s("ACTIVE"), "version", n(5)));
            env.db.remove(IDENTITY, Map.of("pk", s("GRANT_PENDING#" + account), "sk", s("GRANT")));

            assertLoginDenied(services, env.accountOf("nan.dev"), "nan.dev");
            assertThat(env.status(account)).doesNotContainKey("devAiAccess");
        });
    }

    @Test
    void openRevokePendingBlocksLoginAndRefresh() {
        Env env = new Env();
        env.with(services -> {
            env.signupAndVerify(services, "oli.dev", "oli@example.com");
            LoginSuccess login = (LoginSuccess) services.session().login("oli.dev", "correct-horse");
            UUID account = env.accountOf("oli.dev");
            env.db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"), "createdAt", n(1)));
            assertThat(services.session().refresh(login.refreshToken())).isInstanceOf(DevAiSessionService.RefreshNotGranted.class);
            assertLoginDenied(services, env.accountOf("oli.dev"), "oli.dev");
        });
    }

    // ---- 기동 조건 ---------------------------------------------------------------

    // ---- 검수 지적 반영: 시도 상한·재발급·잠금 인수·프로필 가드 ----------------------------

    @Test
    void concurrentWrongConfirmsNeverExceedTheAttemptCapAndTheRightCodeStaysRejected() {
        Env env = new Env();
        env.with(services -> {
            services.signup().signup("ken.dev", "ken@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("ken.dev");
            String right = DevMailboxes.of(services).peek("ken@example.com").orElseThrow();
            String wrong = right.equals("000000") ? "000001" : "000000";
            int threads = 16;
            var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
            var start = new java.util.concurrent.CountDownLatch(1);
            var futures = new java.util.ArrayList<java.util.concurrent.Future<ConfirmOutcome>>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return services.verification().confirm("ken.dev", wrong);
                }));
            }
            start.countDown();
            for (var f : futures) {
                assertThat(f.get()).isEqualTo(ConfirmOutcome.REJECTED);
            }
            pool.shutdown();
            UUID account = env.accountOf("ken.dev");
            var row = env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE")));
            // 상한(3)을 넘겨 올라가지 않고, 상한까지는 정확히 예약됐다.
            assertThat(row.get("attempts").n()).isEqualTo("3");
            assertThat(services.verification().confirm("ken.dev", right)).isEqualTo(ConfirmOutcome.REJECTED);
        });
    }

    @Test
    void reissueDoesNotResetTheAccumulatedAttempts() {
        Env env = new Env();
        env.with(services -> {
            services.signup().signup("lia.dev", "lia@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("lia.dev");
            String first = DevMailboxes.of(services).peek("lia@example.com").orElseThrow();
            String wrong = first.equals("000000") ? "000001" : "000000";
            services.verification().confirm("lia.dev", wrong);
            services.verification().confirm("lia.dev", wrong);
            env.clock.now = env.clock.now.plusSeconds(5);
            assertThat(services.verification().request("lia.dev")).isEqualTo(RequestResult.ACCEPTED);
            UUID account = env.accountOf("lia.dev");
            var row = env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE")));
            assertThat(row.get("attempts").n()).as("재발급 뒤에도 누적 2").isEqualTo("2");
            String second = DevMailboxes.of(services).peek("lia@example.com").orElseThrow();
            String wrong2 = second.equals("000000") ? "000001" : "000000";
            services.verification().confirm("lia.dev", wrong2);
            assertThat(services.verification().confirm("lia.dev", second)).isEqualTo(ConfirmOutcome.REJECTED);
            env.clock.now = env.clock.now.plusSeconds(5);
            assertThat(services.verification().request("lia.dev")).isEqualTo(RequestResult.ACCEPTED);
            assertThat(env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE"))).get("attempts").n()).isEqualTo("3");
        });
    }

    @Test
    void attemptCapIsATemporaryLockThatReissueCannotLiftAndItEndsAfterTheConfiguredTime() {
        Env env = new Env();
        env.with(services -> {
            var mailbox = DevMailboxes.of(services);
            services.signup().signup("mia.dev", "mia@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("mia.dev");
            String first = mailbox.peek("mia@example.com").orElseThrow();
            String wrong = first.equals("000000") ? "000001" : "000000";
            for (int i = 0; i < 3; i++) {
                assertThat(services.verification().confirm("mia.dev", wrong)).isEqualTo(ConfirmOutcome.REJECTED);
            }
            assertThat(mailbox.sentCount("mia@example.com")).isEqualTo(1);
            // 제한 중에는 맞는 코드도 거부된다.
            assertThat(services.verification().confirm("mia.dev", first)).isEqualTo(ConfirmOutcome.REJECTED);
            // 재발급을 반복해도(쿨다운 뒤) 새 코드가 나가지 않고 시도 횟수도 풀리지 않는다. 응답은 같다.
            UUID account = env.accountOf("mia.dev");
            for (int i = 0; i < 5; i++) {
                env.clock.now = env.clock.now.plusSeconds(60);
                assertThat(services.verification().request("mia.dev")).isEqualTo(RequestResult.ACCEPTED);
                assertThat(env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE"))).get("attempts").n()).isEqualTo("3");
            }
            assertThat(mailbox.sentCount("mia@example.com")).as("제한 중 재발급 우회 불가").isEqualTo(1);
            // 마지막 시도 + 899초까지 계속 막힌다(위 반복으로 300초가 지났다).
            env.clock.now = env.clock.now.plusSeconds(899 - 300);
            services.verification().request("mia.dev");
            assertThat(mailbox.sentCount("mia@example.com")).isEqualTo(1);
            // 900초가 지나면 새 코드를 받을 수 있고 횟수는 0부터 다시 센다.
            env.clock.now = env.clock.now.plusSeconds(2);
            services.verification().request("mia.dev");
            assertThat(mailbox.sentCount("mia@example.com")).isEqualTo(2);
            assertThat(env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE"))).get("attempts").n()).isEqualTo("0");
            String second = mailbox.peek("mia@example.com").orElseThrow();
            assertThat(services.verification().confirm("mia.dev", second)).isEqualTo(ConfirmOutcome.CONFIRMED);
        });
    }

    @Test
    void attemptLockoutEndsExactlyAtTheConfiguredSecondAfterTheCapAttempt() {
        Env env = new Env();
        env.with(services -> {
            var mailbox = DevMailboxes.of(services);
            services.signup().signup("olga.dev", "olga@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("olga.dev");
            String first = mailbox.peek("olga@example.com").orElseThrow();
            String wrong = first.equals("000000") ? "000001" : "000000";
            // 상한에 닿은 시도 시각 T. 제한은 T + 900초에 끝난다(시도 뒤 재발급 요청으로 늘어나지 않는다).
            for (int i = 0; i < 3; i++) {
                assertThat(services.verification().confirm("olga.dev", wrong)).isEqualTo(ConfirmOutcome.REJECTED);
            }
            long capAt = env.clock.now.getEpochSecond();
            env.clock.now = env.clock.now.plusSeconds(100);
            services.verification().request("olga.dev");
            env.clock.now = env.clock.now.plusSeconds(799); // T + 899: 만료 직전
            services.verification().request("olga.dev");
            assertThat(mailbox.sentCount("olga@example.com")).as("만료 직전 재발급 거부").isEqualTo(1);
            assertThat(env.clock.now.getEpochSecond() - capAt).isEqualTo(899L);
            env.clock.now = env.clock.now.plusSeconds(1); // T + 900: 만료 시점
            services.verification().request("olga.dev");
            assertThat(mailbox.sentCount("olga@example.com")).as("만료 직후 재발급 허용").isEqualTo(2);
            String second = mailbox.peek("olga@example.com").orElseThrow();
            assertThat(services.verification().confirm("olga.dev", second)).isEqualTo(ConfirmOutcome.CONFIRMED);
        });
    }

    /** 같은 이메일의 확인 실패 10회를 쓴다: 계정 상한 3회씩 3라운드(9회) + 4라운드 첫 시도(10회). 마지막 시도 뒤 코드는 살아 있다. */
    private static void spendEmailCap(Env env, DevAiAuthServices services, String loginId, String email) {
        var mailbox = DevMailboxes.of(services);
        for (int round = 0; round < 3; round++) {
            services.verification().request(loginId);
            String code = mailbox.peek(email).orElseThrow();
            for (int i = 0; i < 3; i++) {
                assertThat(services.verification().confirm(loginId, wrongOf(code))).isEqualTo(ConfirmOutcome.REJECTED);
            }
            env.clock.now = env.clock.now.plusSeconds(901); // 계정 임시 제한(900초) 해제
        }
        services.verification().request(loginId);
        String code = mailbox.peek(email).orElseThrow();
        assertThat(services.verification().confirm(loginId, wrongOf(code))).isEqualTo(ConfirmOutcome.REJECTED);
    }

    private static String wrongOf(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    @Test
    void emailCapHoldsAcrossReissueAndLockoutSoAnEleventhGuessIsNeverCheckedOrSent() {
        Env env = new Env();
        env.with(services -> {
            var mailbox = DevMailboxes.of(services);
            services.signup().signup("nora.dev", "nora@example.com", "correct-horse", DevMailboxes.AGREED);
            spendEmailCap(env, services, "nora.dev", "nora@example.com");
            assertThat(mailbox.sentCount("nora@example.com")).isEqualTo(4);
            String last = mailbox.peek("nora@example.com").orElseThrow();
            // 11번째: 맞는 코드도 거부된다.
            assertThat(services.verification().confirm("nora.dev", last)).isEqualTo(ConfirmOutcome.REJECTED);
            // 계정 제한이 풀리고 재발급을 반복해도 새 코드가 나가지 않는다. 응답은 같다.
            for (int i = 0; i < 3; i++) {
                env.clock.now = env.clock.now.plusSeconds(901);
                assertThat(services.verification().request("nora.dev")).isEqualTo(RequestResult.ACCEPTED);
            }
            assertThat(mailbox.sentCount("nora@example.com")).as("상한 뒤 재발급 불가").isEqualTo(4);
            assertThat(services.verification().confirm("nora.dev", last)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(env.status(env.accountOf("nora.dev")).get("accountStatus").s()).isEqualTo("INACTIVE");
        });
    }

    @Test
    void reSignupAfterPendingExpiryInheritsTheEmailCountSoTakeoverCannotResetIt() {
        Env env = new Env();
        env.with(services -> {
            var mailbox = DevMailboxes.of(services);
            services.signup().signup("pia.dev", "pia@example.com", "correct-horse", DevMailboxes.AGREED);
            // 가입 대기 1시간 안에 9회 사용(계정 제한을 넘을 때마다 시간을 넘긴다)
            for (int round = 0; round < 3; round++) {
                services.verification().request("pia.dev");
                String code = mailbox.peek("pia@example.com").orElseThrow();
                for (int i = 0; i < 3; i++) {
                    services.verification().confirm("pia.dev", wrongOf(code));
                }
                env.clock.now = env.clock.now.plusSeconds(901);
            }
            // 가입 대기 만료 뒤 같은 이메일로 새 로그인 ID 재가입(잠금 인수)
            env.clock.now = env.clock.now.plusSeconds(3_600 - 3 * 901 + 1);
            assertThat(services.signup().signup("quinn.dev", "pia@example.com", "correct-horse", DevMailboxes.AGREED))
                    .isInstanceOf(DevAiSignupService.Created.class);
            services.verification().request("quinn.dev");
            assertThat(mailbox.sentCount("pia@example.com")).as("10번째 시도 전 한 번은 허용").isEqualTo(4);
            String code = mailbox.peek("pia@example.com").orElseThrow();
            assertThat(services.verification().confirm("quinn.dev", wrongOf(code))).isEqualTo(ConfirmOutcome.REJECTED);
            // 이제 총량 10회째. 재가입한 계정도 맞는 코드는 거부되고, 재발급으로도 새 코드가 나가지 않는다.
            assertThat(services.verification().confirm("quinn.dev", code)).isEqualTo(ConfirmOutcome.REJECTED);
            env.clock.now = env.clock.now.plusSeconds(901);
            services.verification().request("quinn.dev");
            assertThat(mailbox.sentCount("pia@example.com")).as("재가입 뒤에도 카운터 이어짐").isEqualTo(4);
        }, "platform.identity.dev-ai-auth.pending-window-seconds=3600");
    }

    @Test
    void emailCapEndsAfterTwentyFourHoursAndTheNextWindowStartsFromZero() {
        Env env = new Env();
        env.with(services -> {
            var mailbox = DevMailboxes.of(services);
            services.signup().signup("rhea.dev", "rhea@example.com", "correct-horse", DevMailboxes.AGREED);
            long windowStart = env.clock.now.getEpochSecond(); // 첫 확인 시도 시각(기간 시작)과 같은 쪽으로 맞춘다
            spendEmailCap(env, services, "rhea.dev", "rhea@example.com");
            env.clock.now = Instant.ofEpochSecond(windowStart + 86_399);
            services.verification().request("rhea.dev");
            assertThat(mailbox.sentCount("rhea@example.com")).as("24시간 안에는 막힘").isEqualTo(4);
            env.clock.now = Instant.ofEpochSecond(windowStart + 86_400); // 기간 끝
            services.verification().request("rhea.dev");
            assertThat(mailbox.sentCount("rhea@example.com")).as("기간이 끝나면 새 코드").isEqualTo(5);
            String code = mailbox.peek("rhea@example.com").orElseThrow();
            assertThat(services.verification().confirm("rhea.dev", code)).isEqualTo(ConfirmOutcome.CONFIRMED);
        });
    }

    @Test
    void lockoutLengthIsConfigurableAndDefaultsToFifteenMinutes() {
        Env env = new Env();
        env.with(services -> {
            services.signup().signup("ned.dev", "ned@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("ned.dev");
            String wrong = DevMailboxes.of(services).peek("ned@example.com").orElseThrow().equals("000000") ? "000001" : "000000";
            for (int i = 0; i < 3; i++) {
                services.verification().confirm("ned.dev", wrong);
            }
            env.clock.now = env.clock.now.plusSeconds(11);
            services.verification().request("ned.dev");
            assertThat(DevMailboxes.of(services).sentCount("ned@example.com")).isEqualTo(1);
            env.clock.now = env.clock.now.plusSeconds(10);
            services.verification().request("ned.dev");
            assertThat(DevMailboxes.of(services).sentCount("ned@example.com")).isEqualTo(2);
        }, "platform.identity.dev-ai-auth.attempt-lockout-seconds=20");
        env.runner("platform.identity.dev-ai-auth.attempt-lockout-seconds=0").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("attempt-lockout-seconds");
        });
        assertThat(defaults().attemptLockoutSeconds()).isEqualTo(900L);
        // 로그인 잠금 상한 1일: 86401은 기동 거부, 86400은 허용(실패 카운터 TTL보다 길어지지 않게 한다).
        env.runner("platform.identity.dev-ai-auth.login-lockout-seconds=86401").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("login-lockout-seconds");
        });
        env.runner("platform.identity.dev-ai-auth.login-lockout-seconds=86400").run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void tokenClockSkewDefaultsToTenPerContractO2AndNeverExceedsThirty() {
        Env env = new Env();
        // 계약 O-2(2026-12-10 Owner 결정) = 10초. 구현 기본값도 10이어야 한다.
        assertThat(defaults().tokenClockSkewSeconds()).isEqualTo(10L);
        assertThat(com.ranikunlabs.platform.identity.DevAiAuthProperties.DEFAULT_TOKEN_CLOCK_SKEW_SECONDS).isEqualTo(10L);
        assertThat(com.ranikunlabs.platform.identity.DevAiAuthProperties.MAX_TOKEN_CLOCK_SKEW_SECONDS).isEqualTo(30L);
        env.runner("platform.identity.dev-ai-auth.token-clock-skew-seconds=31").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("token-clock-skew-seconds");
        });
        env.runner("platform.identity.dev-ai-auth.token-clock-skew-seconds=-1").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("token-clock-skew-seconds");
        });
        env.runner("platform.identity.dev-ai-auth.token-clock-skew-seconds=30").run(context -> assertThat(context).hasNotFailed());
        env.runner("platform.identity.dev-ai-auth.token-clock-skew-seconds=10").run(context -> assertThat(context).hasNotFailed());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new com.ranikunlabs.platform.identity.adapter.devai.DevAiAccessTokenVerifier(
                () -> new byte[48], "iss", "aud", java.time.Clock.systemUTC(), 31)).isInstanceOf(IllegalArgumentException.class);
    }

    /** 최소 응답 시간 기본값(1.5초)의 나노초. */
    static final long FLOOR_NANOS = 1_500_000_000L;

    /** 가상 시계: 대기만 시간을 움직인다. 실제로 기다리지 않는다. */
    static final class VirtualTiming implements ResponseTimeFloor.Timing {
        long now;
        int sleeps;

        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public void sleepNanos(long nanos) {
            sleeps++;
            now += nanos;
        }
    }

    @Test
    void everyVerificationRequestBranchReturnsOnlyAfterTheSameFloor() {
        Env env = new Env();
        env.with(services -> {
            services.signup().signup("pia.dev", "pia@example.com", "correct-horse", DevMailboxes.AGREED);
            long start = env.timing.now;
            services.verification().request("nobody.dev");
            assertThat(env.timing.now - start).as("없는 ID").isEqualTo(FLOOR_NANOS);
            start = env.timing.now;
            services.verification().request("pia.dev");
            assertThat(env.timing.now - start).as("INACTIVE 발송").isEqualTo(FLOOR_NANOS);
            start = env.timing.now;
            services.verification().request("pia.dev");
            assertThat(env.timing.now - start).as("쿨다운 중").isEqualTo(FLOOR_NANOS);
            String code = DevMailboxes.of(services).peek("pia@example.com").orElseThrow();
            assertThat(services.verification().confirm("pia.dev", code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            start = env.timing.now;
            services.verification().request("pia.dev");
            assertThat(env.timing.now - start).as("ACTIVE").isEqualTo(FLOOR_NANOS);
        });
    }

    @Test
    void everyVerificationConfirmBranchReturnsOnlyAfterTheSameFloor() {
        Env env = new Env();
        env.with(services -> {
            services.signup().signup("qui.dev", "qui@example.com", "correct-horse", DevMailboxes.AGREED);
            services.verification().request("qui.dev");
            String real = DevMailboxes.of(services).peek("qui@example.com").orElseThrow();
            String wrong = real.equals("000000") ? "000001" : "000000";
            long start = env.timing.now;
            services.verification().confirm("nobody.dev", wrong);
            assertThat(env.timing.now - start).as("없는 ID").isEqualTo(FLOOR_NANOS);
            start = env.timing.now;
            services.verification().confirm("qui.dev", wrong);
            assertThat(env.timing.now - start).as("틀린 코드").isEqualTo(FLOOR_NANOS);
            start = env.timing.now;
            services.verification().confirm("qui.dev", "not-a-code");
            assertThat(env.timing.now - start).as("형식 오류").isEqualTo(FLOOR_NANOS);
        });
    }

    @Test
    void aBranchSlowerThanTheFloorIsReturnedAtOnceWithoutExtraWait() {
        VirtualTiming timing = new VirtualTiming();
        ResponseTimeFloor floor = new ResponseTimeFloor(1_500, timing);
        long start = floor.begin();
        timing.now += 2_000_000_000L; // 처리 자체가 2초 걸렸다
        floor.finish(start);
        assertThat(timing.sleeps).as("이미 넘었으면 더 기다리지 않는다").isZero();
        assertThat(timing.now - start).isEqualTo(2_000_000_000L);
    }

    @Test
    void verificationFloorDefaultsToOneAndAHalfSecondsAndIsBounded() {
        assertThat(defaults().verificationMinResponseMillis()).isEqualTo(1_500L);
        Env env = new Env();
        env.runner("platform.identity.dev-ai-auth.verification-min-response-millis=0").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("verification-min-response-millis");
        });
        env.runner("platform.identity.dev-ai-auth.verification-min-response-millis=10001").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("verification-min-response-millis");
        });
        env.runner("platform.identity.dev-ai-auth.verification-min-response-millis=10000").run(context -> assertThat(context).hasNotFailed());
    }

    private static com.ranikunlabs.platform.identity.DevAiAuthProperties defaults() {
        return new com.ranikunlabs.platform.identity.DevAiAuthProperties(true, "dev", "t", "i", "a", "s", "e", "k",
                java.util.List.of("https://o"), null, "dev", null, 1L, 1L, 1, 1L, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void cooldownOfZeroIsRefusedAtStartup() {
        Env env = new Env();
        env.runner("platform.identity.dev-ai-auth.resend-cooldown-seconds=0").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("resend-cooldown-seconds");
        });
    }

    @Test
    void staleOldPendingAccountGetsNoMailAfterAnotherAccountTookTheEmailLock() {
        Env env = new Env();
        env.with(services -> {
            assertThat(services.signup().signup("max.dev", "same@example.com", "correct-horse", DevMailboxes.AGREED)).isInstanceOf(DevAiSignupService.Created.class);
            env.clock.now = env.clock.now.plusSeconds(86_400 + 5);
            assertThat(services.signup().signup("max.two", "same@example.com", "correct-horse", DevMailboxes.AGREED)).isInstanceOf(DevAiSignupService.Created.class);
            assertThat(services.verification().request("max.dev")).isEqualTo(RequestResult.ACCEPTED);
            assertThat(DevMailboxes.of(services).peek("same@example.com")).isEmpty();
            assertThat(services.verification().request("max.two")).isEqualTo(RequestResult.ACCEPTED);
            String code = DevMailboxes.of(services).peek("same@example.com").orElseThrow();
            assertThat(services.verification().confirm("max.dev", code)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(services.verification().confirm("max.two", code)).isEqualTo(ConfirmOutcome.CONFIRMED);
        });
    }

    @Test
    void devMailboxRequiresEveryActiveProfileToBeDevLocalOrTestAndRejectsProdLikeNames() {
        Env env = new Env();
        for (String bad : new String[] {"preprod", "prod-eu", "staging", "live"}) {
            env.runner().withInitializer(c -> c.getEnvironment().setActiveProfiles("test", bad)).run(context -> {
                assertThat(context).as(bad).hasFailed();
                assertThat(context.getStartupFailure()).hasStackTraceContaining("dev, local, or test");
            });
        }
        env.runner().withInitializer(c -> c.getEnvironment().setActiveProfiles("local", "dev"))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void signingKeyAndEmailKeyWithTheSameValueFailOnFirstUse() {
        byte[] same = SecureTokenGenerator.bytes(48);
        var signing = LazySecretKeyProvider.forSigning("sig", id -> same.clone());
        var email = LazySecretKeyProvider.forEmailIndex("mail", "k1", id -> same.clone());
        LazySecretKeyProvider.requireDistinct(signing, email);
        org.assertj.core.api.Assertions.assertThatThrownBy(signing::signingKey).isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(email::hmacKey).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void lambdaIsANeutralProfileSoTheEnvironmentValueAndThePlatformLabelDecideDevVersusProd() {
        Env env = new Env();
        // lambda + environment=dev + PLATFORM_ENVIRONMENT=dev(대소문자·공백 무시): DEV Lambda는 기동한다.
        env.runner("PLATFORM_ENVIRONMENT= DEV ").withInitializer(c -> c.getEnvironment().setActiveProfiles("lambda"))
                .run(context -> assertThat(context).hasNotFailed());
        // lambda + environment=dev + PLATFORM_ENVIRONMENT=prod: 거부된다.
        env.runner("PLATFORM_ENVIRONMENT=prod").withInitializer(c -> c.getEnvironment().setActiveProfiles("lambda"))
                .run(context -> assertThat(context).hasFailed());
        // lambda + environment=dev + PLATFORM_ENVIRONMENT 없음: 거부된다.
        env.runner().withInitializer(c -> c.getEnvironment().setActiveProfiles("lambda")).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("PLATFORM_ENVIRONMENT=dev");
        });
        // PLATFORM_ENVIRONMENT=staging 같은 dev 아닌 값도 거부된다.
        env.runner("PLATFORM_ENVIRONMENT=staging").withInitializer(c -> c.getEnvironment().setActiveProfiles("lambda"))
                .run(context -> assertThat(context).hasFailed());
        // 다른 표지 어디에든 prod 계열이 있으면 PLATFORM_ENVIRONMENT=dev여도, 명시 test 프로필이어도 거부된다.
        for (String label : new String[] {"platform.environment", "platform.metrics.environment", "PLATFORM_ENVIRONMENT"}) {
            for (String prod : new String[] {"prod", "prd", "production", "live", " PROD "}) {
                env.runner("PLATFORM_ENVIRONMENT=dev", label + "=" + prod)
                        .withInitializer(c -> c.getEnvironment().setActiveProfiles("lambda"))
                        .run(context -> assertThat(context).as(label + "=" + prod).hasFailed());
                env.runner(label + "=" + prod).run(context -> assertThat(context).as("test profile " + label + "=" + prod).hasFailed());
            }
        }
        // lambda + environment=prod: 거부된다.
        env.runner("platform.identity.dev-ai-auth.environment=prod", "PLATFORM_ENVIRONMENT=dev")
                .withInitializer(c -> c.getEnvironment().setActiveProfiles("lambda")).run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasStackTraceContaining("dev, local, or test");
                });
        // lambda + prod 계열 프로필: 거부된다.
        for (String prod : new String[] {"prod-eu", "prod", "preprod", "prd", "live"}) {
            env.runner("PLATFORM_ENVIRONMENT=dev").withInitializer(c -> c.getEnvironment().setActiveProfiles("lambda", prod)).run(context -> {
                assertThat(context).as(prod).hasFailed();
                assertThat(context.getStartupFailure()).hasStackTraceContaining("dev, local, or test");
            });
        }
        // 명시 test 프로필이어도 값이 있는 표지가 dev·local·test가 아니면(staging, release 등) 거부된다.
        for (String label : new String[] {"PLATFORM_ENVIRONMENT", "platform.environment", "platform.metrics.environment"}) {
            for (String other : new String[] {"staging", "release"}) {
                env.runner(label + "=" + other).run(context -> assertThat(context).as(label + "=" + other).hasFailed());
            }
        }
        // 값이 있는 표지가 dev·local·test면 대소문자·공백이 달라도 기동한다.
        env.runner("platform.environment= Local ", "platform.metrics.environment=TEST").run(context -> assertThat(context).hasNotFailed());
        // 명시 test 프로필이면 PLATFORM_ENVIRONMENT가 없어도 기동한다(로컬·시험).
        env.runner().run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void devOnlyMailboxRefusesToStartInProdEnvironmentOrProdProfile() {
        Env env = new Env();
        env.runner("platform.identity.dev-ai-auth.environment=prod").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("dev, local, or test");
        });
        env.runner().withInitializer(c -> c.getEnvironment().addActiveProfile("prod")).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("dev, local, or test");
        });
    }

    @Test
    void noBeansWhenDisabledOrWhenStoreIsNotDynamodb() {
        Env env = new Env();
        env.runner("platform.identity.dev-ai-auth.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(DevAiAuthServices.class));
        env.runner("platform.identity.store=jpa")
                .run(context -> assertThat(context).doesNotHaveBean(DevAiAuthServices.class));
    }

    @Test
    void startupFailsWhenRequiredValuesAreMissingOrKeysShareASecret() {
        Env env = new Env();
        env.runner("platform.identity.dev-ai-auth.issuer=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("issuer is required");
        });
        // 없는 ID 카운터 키의 출처(이메일 HMAC 키)가 없으면 기동을 거부한다(무작위 키로 대체하지 않는다).
        env.runner("platform.identity.dev-ai-auth.email-key-secret-id=").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("email-key-secret-id is required");
        });
        env.runner("platform.identity.dev-ai-auth.email-key-secret-id=" + SIGNING_SECRET).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("must differ");
        });
    }
}
