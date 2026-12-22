package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.devai.LazySecretKeyProvider;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Callback;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.ConsentEntry;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Failed;
import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService.Succeeded;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleTokenExchangePort.GoogleIdToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.EMAIL_SECRET;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.n;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Google 로그인 전체 경로(시작 → 상태 소비 → 계정 확정 → 세션)를 실제 어댑터와 허용된 네 DynamoDB 동작만으로 돌린다(RPL-557).
 * Google 응답만 가짜다. 실제 Google에는 연결하지 않는다.
 */
class DevAiGoogleLoginFlowTest {

    private static final String CLIENT = "google-client";
    private static final String EMAIL = "person@gmail.com";
    private static final String SUB = "google-sub-0001";
    private static final String LOGIN = "person.dev";
    private static final String PASSWORD = "correct-horse";
    private static final ConsentEntry CONNECT = new ConsentEntry("client-42", "uid-A", "a".repeat(64), "read write");

    private final Env env = new Env();
    private final IamBoundedDynamoDb iam = new IamBoundedDynamoDb(env.db);

    static String param(String url, String name) {
        for (String pair : URI.create(url).getRawQuery().split("&")) {
            if (pair.startsWith(name + "=")) {
                return URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("missing " + name);
    }

    private Callback login(DevAiAuthServices services, String sub, ConsentEntry entry, boolean signupEnabled) {
        String[] nonce = new String[1];
        var keyer = new HmacEmailIndexKeyer(LazySecretKeyProvider.forEmailIndex(EMAIL_SECRET, "k1", env.fetcher));
        var service = new GoogleOidcLoginService(new DynamoOAuthStateAdapter(iam.client(), IDENTITY),
                (code, verifier, redirect) -> {
                    long now = env.clock.instant().getEpochSecond();
                    return new GoogleIdToken("https://accounts.google.com", sub, CLIENT, CLIENT, nonce[0], EMAIL, true,
                            now + 600, now, null, now);
                },
                new DynamoGoogleAccountAdapter(iam.client(), IDENTITY, STATUS, env.clock, keyer, 0, signupEnabled),
                services.session(), env.clock, CLIENT, "https://api.example.test/callback", 10);
        var started = service.start(entry);
        nonce[0] = param(started.authorizationUrl(), "nonce");
        return service.complete("code", param(started.authorizationUrl(), "state"), null, started.bindingCookie());
    }

    private static String error(Callback callback) {
        return ((Failed) callback).errorCode();
    }

    private List<Map<String, AttributeValue>> audits(UUID account, String action) {
        return env.db.items(IDENTITY).stream().filter(i -> i.get("pk").s().equals("ACCT#" + account)
                && i.containsKey("action") && i.get("action").s().equals(action)).toList();
    }

    private UUID linkedAccount(String sub) {
        var row = env.db.item(IDENTITY, Map.of("pk", s("EXT#google#" + sub), "sk", s("OWNER")));
        return row == null ? null : UUID.fromString(row.get("accountId").s());
    }

    private Map<String, AttributeValue> emailLock() {
        return env.db.items(IDENTITY).stream()
                .filter(i -> i.get("pk").s().startsWith("EMAIL#") && i.get("sk").s().equals("OWNER")).findFirst().orElseThrow();
    }

    private long families() {
        return env.db.items(IDENTITY).stream().filter(i -> i.get("sk").s().startsWith("RFAM#")).count();
    }

    /** 이메일로 가입만 하고 인증하지 않은 상태. 코드를 돌려준다. */
    private String pendingSignup(DevAiAuthServices services) {
        services.signup().signup(LOGIN, EMAIL, PASSWORD);
        services.verification().request(LOGIN);
        return DevMailboxes.of(services).peek(EMAIL).orElseThrow();
    }

    // ---- 권한·감사 ------------------------------------------------------------------

    @Test
    void theWholeGooglePathStaysWithinTheFourGrantedActions() {
        env.runner().withBean("boundedDynamo", DynamoDbClient.class, iam::client,
                definition -> definition.setPrimary(true)).run(context -> {
            assertThat(context).hasNotFailed();
            DevAiAuthServices services = DevMailboxes.services(context);

            assertThat(login(services, SUB, null, true)).isInstanceOf(Succeeded.class);
            Succeeded connect = (Succeeded) login(services, SUB, CONNECT, true);
            assertThat(connect.entry()).as("완료 이동에 네 값이 그대로 돌아간다").isEqualTo(CONNECT);
            assertThat(services.session().refresh(connect.refreshToken())).isInstanceOf(DevAiSessionService.RefreshSuccess.class);
            env.signupAndVerify(services, "mail.user", "mail.user@example.com");
            assertThat(services.session().login("mail.user", PASSWORD, "uid-A")).isInstanceOf(LoginSuccess.class);

            assertThat(iam.used()).containsExactlyInAnyOrder(
                    IamBoundedDynamoDb.GET, IamBoundedDynamoDb.PUT, IamBoundedDynamoDb.UPDATE, IamBoundedDynamoDb.CHECK);
        });
    }

    @Test
    void signupLoginInUseAndNotGrantedAreAuditedWithoutPersonalOrSecretValues() {
        env.with(services -> {
            assertThat(login(services, SUB, null, true)).isInstanceOf(Succeeded.class);
            UUID account = linkedAccount(SUB);
            assertThat(audits(account, "DEV_AI_GOOGLE_SIGNUP")).hasSize(1);
            assertThat(audits(account, "DEV_AI_GOOGLE_LOGIN")).singleElement()
                    .satisfies(a -> assertThat(a.get("entry").s()).isEqualTo("web"));

            login(services, SUB, CONNECT, true);
            assertThat(audits(account, "DEV_AI_GOOGLE_LOGIN")).hasSize(2)
                    .anySatisfy(a -> assertThat(a.get("entry").s()).isEqualTo("connect"));

            assertThat(error(login(services, "another-sub", CONNECT, true))).isEqualTo("email_in_use");
            assertThat(audits(account, "DEV_AI_GOOGLE_EMAIL_IN_USE")).hasSize(1);

            env.db.setAttribute(STATUS, Map.of("accountId", s(account.toString())), "devAiAccess", s("REVOKED"));
            assertThat(error(login(services, SUB, null, true))).isEqualTo("not_granted");
            assertThat(audits(account, "DEV_AI_GOOGLE_NOT_GRANTED")).hasSize(1);
            assertThat(audits(account, "DEV_AI_GOOGLE_LOGIN")).as("거부된 시도는 로그인으로 남지 않는다").hasSize(2);

            for (String action : new String[] {"DEV_AI_GOOGLE_LOGIN", "DEV_AI_GOOGLE_EMAIL_IN_USE", "DEV_AI_GOOGLE_NOT_GRANTED"}) {
                assertThat(audits(account, action)).allSatisfy(item -> {
                    assertThat(item).containsOnlyKeys("pk", "sk", "action", "at", "result", "entry");
                    assertThat(item.values().stream().map(AttributeValue::s).filter(java.util.Objects::nonNull))
                            .noneMatch(v -> v.contains("@") || v.contains(SUB) || v.contains("another-sub") || v.contains("uid-A"));
                });
            }
        });
    }

    @Test
    void aLoginWhoseAuditCannotBeWrittenOpensNoSession() {
        env.with(services -> {
            login(services, SUB, null, true);
            long families = families();
            env.db.inject(new InMemoryDynamoDb.Fault(InMemoryDynamoDb.FaultKind.THROW_BEFORE_COMMIT,
                    InMemoryDynamoDb.sdkFailure("down"), null));
            assertThat(error(login(services, SUB, null, true))).isEqualTo("general_error");
            assertThat(families()).isEqualTo(families);
            assertThat(audits(linkedAccount(SUB), "DEV_AI_GOOGLE_LOGIN")).hasSize(1);
        });
    }

    // ---- 같은 이메일의 기존 계정 --------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "SUSPENDED"})
    void aVerifiedEmailAccountIsNeverLinkedToGoogle(String status) {
        env.with(services -> {
            env.signupAndVerify(services, LOGIN, EMAIL);
            UUID account = env.accountOf(LOGIN);
            env.db.setAttribute(STATUS, Map.of("accountId", s(account.toString())), "accountStatus", s(status));
            for (boolean open : new boolean[] {true, false}) {
                assertThat(error(login(services, SUB, CONNECT, open))).isEqualTo("email_in_use");
            }
            assertThat(linkedAccount(SUB)).isNull();
            assertThat(emailLock().get("accountId").s()).isEqualTo(account.toString());
            assertThat(families()).isZero();
        });
    }

    @Test
    void anExistingGoogleAccountThatIsSuspendedGetsNoSession() {
        env.with(services -> {
            login(services, SUB, null, true);
            long families = families();
            env.db.setAttribute(STATUS, Map.of("accountId", s(linkedAccount(SUB).toString())), "accountStatus", s("SUSPENDED"));
            assertThat(error(login(services, SUB, null, true))).isEqualTo("not_granted");
            assertThat(families()).isEqualTo(families);
        });
    }

    @Test
    void withSignupClosedNothingIsCreatedOrTakenOver() {
        env.with(services -> {
            assertThat(error(login(services, SUB, null, false))).isEqualTo("general_error");
            assertThat(linkedAccount(SUB)).isNull();
            assertThat(env.db.itemCount(STATUS)).isZero();
            pendingSignup(services);
            assertThat(error(login(services, SUB, null, false))).isEqualTo("general_error");
            assertThat(linkedAccount(SUB)).isNull();
            assertThat(emailLock().get("accountId").s()).isEqualTo(env.accountOf(LOGIN).toString());
        });
    }

    @Test
    void afterATakeoverTheEarlierSignupCannotUseItsPasswordOrCode() {
        env.with(services -> {
            String oldCode = pendingSignup(services);
            UUID earlier = env.accountOf(LOGIN);
            assertThat(login(services, SUB, null, true)).isInstanceOf(Succeeded.class);
            UUID owner = linkedAccount(SUB);
            assertThat(owner).isNotEqualTo(earlier);
            assertThat(audits(earlier, "DEV_AI_GOOGLE_PENDING_TAKEOVER")).hasSize(1);

            assertThat(services.verification().confirm(LOGIN, oldCode)).isNotEqualTo(ConfirmOutcome.CONFIRMED);
            DevAiAuthFlowTest.assertLoginDenied(services, earlier, LOGIN);
            assertThat(emailLock().get("accountId").s()).isEqualTo(owner.toString());
            assertThat(login(services, SUB, null, true)).isInstanceOf(Succeeded.class);
        });
    }

    /** 운영자가 정지·회수했거나 상태를 알 수 없는 가입의 이메일 잠금은 인수하지 않는다(부록 L 인수 제한, M-T24). */
    @ParameterizedTest
    @ValueSource(strings = {"SUSPENDED", "ACTIVE", "ACCESS_REVOKED", "REVOKE_PENDING", "NO_STATUS_ROW"})
    void aPendingLockWhoseOwnerWasBlockedIsNotTakenOver(String condition) {
        env.with(services -> {
            pendingSignup(services);
            UUID earlier = env.accountOf(LOGIN);
            var key = Map.of("accountId", s(earlier.toString()));
            switch (condition) {
                case "ACCESS_REVOKED" -> env.db.setAttribute(STATUS, key, "devAiAccess", s("REVOKED"));
                case "REVOKE_PENDING" -> env.db.putRaw(IDENTITY,
                        Map.of("pk", s("REVOKE_PENDING#" + earlier), "sk", s("REVOKE"), "createdAt", n(1)));
                case "NO_STATUS_ROW" -> env.db.remove(STATUS, key);
                default -> env.db.setAttribute(STATUS, key, "accountStatus", s(condition));
            }
            var lock = emailLock();
            int statusRows = env.db.itemCount(STATUS);

            assertThat(error(login(services, SUB, null, true))).isEqualTo("general_error");

            assertThat(linkedAccount(SUB)).isNull();
            assertThat(emailLock()).isEqualTo(lock);
            assertThat(env.db.itemCount(STATUS)).isEqualTo(statusRows);
            assertThat(audits(earlier, "DEV_AI_GOOGLE_PENDING_TAKEOVER")).isEmpty();
        });
    }

    @Test
    void concurrentSignupsForOneEmailLeaveOneOwner() {
        env.with(services -> {
            int callers = 8;
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Callback>> results = new ArrayList<>();
            try (var pool = Executors.newFixedThreadPool(callers)) {
                for (int i = 0; i < callers; i++) {
                    // 절반은 같은 sub, 절반은 서로 다른 sub다.
                    String sub = i % 2 == 0 ? SUB : "sub-" + i;
                    results.add(pool.submit(() -> {
                        start.await();
                        return login(services, sub, null, true);
                    }));
                }
                start.countDown();
                for (var result : results) {
                    if (result.get() instanceof Failed failed) {
                        assertThat(failed.errorCode()).isEqualTo("email_in_use");
                    }
                }
            }
            assertThat(env.db.itemCount(STATUS)).as("계정은 하나만 생긴다").isEqualTo(1);
            assertThat(env.db.items(IDENTITY).stream().filter(i -> i.get("pk").s().startsWith("EXT#google#"))).hasSize(1);
        });
    }

    @Test
    void emailVerificationAndTakeoverAtTheSameTimeLeaveOneOwner() {
        for (int round = 0; round < 10; round++) {
            DevAiGoogleLoginFlowTest fresh = new DevAiGoogleLoginFlowTest();
            fresh.env.with(services -> {
                String code = fresh.pendingSignup(services);
                UUID earlier = fresh.env.accountOf(LOGIN);
                CountDownLatch start = new CountDownLatch(1);
                try (var pool = Executors.newFixedThreadPool(2)) {
                    var confirm = pool.submit(() -> {
                        start.await();
                        return services.verification().confirm(LOGIN, code);
                    });
                    var google = pool.submit(() -> {
                        start.await();
                        return fresh.login(services, SUB, null, true);
                    });
                    start.countDown();
                    boolean verified = confirm.get() == ConfirmOutcome.CONFIRMED;
                    assertThat(google.get() instanceof Succeeded).isNotEqualTo(verified);
                    UUID owner = verified ? earlier : fresh.linkedAccount(SUB);
                    assertThat(fresh.emailLock().get("accountId").s()).isEqualTo(owner.toString());
                }
            });
        }
    }

    /** 연결 요청 값은 비밀번호 로그인의 판정과 결과에 영향을 주지 않는다. */
    @Test
    void passwordLoginKeepsItsResultWithOrWithoutAConnectionRequest() {
        env.with(services -> {
            env.signupAndVerify(services, LOGIN, EMAIL);
            assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginSuccess.class);
            assertThat(services.session().login(LOGIN, PASSWORD, "uid-A")).isInstanceOf(LoginSuccess.class);
            assertThat(services.session().login(LOGIN, "wrong", "uid-A")).isInstanceOf(DevAiSessionService.LoginUnauthenticated.class);
        });
    }
}
