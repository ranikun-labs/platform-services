package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.DevAiAuthConfiguration.DevAiAuthServices;
import com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.Env;
import com.ranikunlabs.platform.identity.adapter.dynamodb.InMemoryDynamoDb.Fault;
import com.ranikunlabs.platform.identity.adapter.dynamodb.InMemoryDynamoDb.FaultKind;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RevokeResult;
import com.ranikunlabs.platform.identity.application.devai.DevAiEmailVerificationService.ConfirmOutcome;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginNotGranted;
import com.ranikunlabs.platform.identity.application.devai.DevAiSessionService.LoginSuccess;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.devai.GoogleAccountPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.IDENTITY;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.STATUS;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.n;
import static com.ranikunlabs.platform.identity.adapter.dynamodb.DevAiAuthFlowTest.s;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Open Beta 자격(RPL-446): 검증을 마친 신규 계정만 자동으로 받고, 회수가 항상 이긴다. */
class DevAiOpenBetaEntitlementTest {

    private static final String LOGIN = "beta.dev";
    private static final String EMAIL = "beta@gmail.com";
    private static final String PASSWORD = "correct-horse";

    private final Env env = new Env();

    /** 가입하고 코드까지 받은 상태(인증 전). 코드를 돌려준다. */
    private String signupAndRequest(DevAiAuthServices services) {
        services.signup().signup(LOGIN, EMAIL, PASSWORD);
        services.verification().request(LOGIN);
        return DevMailboxes.of(services).peek(EMAIL).orElseThrow();
    }

    private Map<String, AttributeValue> statusKey() {
        return Map.of("accountId", s(env.accountOf(LOGIN).toString()));
    }

    private Map<String, AttributeValue> pendingKey() {
        return Map.of("pk", s("REVOKE_PENDING#" + env.accountOf(LOGIN)), "sk", s("REVOKE"));
    }

    private void openRevokePending() {
        env.db.setAttribute(IDENTITY, pendingKey(), "createdAt", n(1));
    }

    private AccountStatusCommandService revoker() {
        return new AccountStatusCommandService(
                new DynamoAccountStatusStoreAdapter(env.db, STATUS, IDENTITY, env.clock), env.clock, 30);
    }

    private List<Map<String, AttributeValue>> audits(UUID account) {
        return env.db.items(IDENTITY).stream()
                .filter(i -> i.get("pk").s().equals("ACCT#" + account) && i.get("sk").s().startsWith("AUDIT#")).toList();
    }

    private void assertNothingWritten() {
        UUID account = env.accountOf(LOGIN);
        assertThat(env.status(account).get("accountStatus").s()).isEqualTo("INACTIVE");
        assertThat(env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + account), "sk", s("EMAILCODE")))).doesNotContainKey("consumedAt");
        assertThat(audits(account)).noneMatch(i -> i.get("action").s().equals("EMAIL_VERIFIED"));
        assertThat(env.db.items(IDENTITY).stream()
                .filter(i -> i.get("pk").s().startsWith("EMAIL#") && i.get("sk").s().equals("OWNER")))
                .isNotEmpty().noneMatch(i -> i.containsKey("verifiedAt"));
    }

    @Test
    void verificationGrantsInTheSameWriteAndTheAuditSaysItWasAutomatic() {
        env.with(services -> {
            String code = signupAndRequest(services);
            assertThat(services.session().login(LOGIN, PASSWORD)).as("인증 전").isInstanceOf(LoginNotGranted.class);
            UUID account = env.accountOf(LOGIN);
            assertThat(env.status(account)).doesNotContainKey("devAiAccess");
            long version = Long.parseLong(env.status(account).get("version").n());
            int transacts = env.db.transactCalls();

            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);

            assertThat(env.db.transactCalls()).isEqualTo(transacts + 1);
            assertThat(env.status(account).get("accountStatus").s()).isEqualTo("ACTIVE");
            assertThat(env.status(account).get("devAiAccess").s()).isEqualTo("GRANTED");
            assertThat(env.status(account).get("version").n()).isEqualTo(Long.toString(version + 1));
            var verified = audits(account).stream().filter(i -> i.get("action").s().equals("EMAIL_VERIFIED")).toList();
            assertThat(verified).hasSize(1);
            assertThat(verified.get(0)).containsOnlyKeys("pk", "sk", "action", "at", "reason");
            assertThat(verified.get(0).get("reason").s()).isEqualTo("OPEN_BETA_AUTO_GRANT");
            assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginSuccess.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "SOMETHING_ELSE"})
    void anExistingValueIsKeptWhileTheEmailIsStillVerified(String existing) {
        env.with(services -> {
            String code = signupAndRequest(services);
            env.db.setAttribute(STATUS, statusKey(), "devAiAccess", s(existing));

            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);

            assertVerifiedWithoutGrant(services);
            assertThat(env.status(env.accountOf(LOGIN)).get("devAiAccess").s()).isEqualTo(existing);
        });
    }

    @Test
    void anOpenRevokePendingMarkerVerifiesTheEmailButGivesNoAccess() {
        env.with(services -> {
            String code = signupAndRequest(services);
            openRevokePending();

            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);

            assertVerifiedWithoutGrant(services);
            assertThat(env.status(env.accountOf(LOGIN))).doesNotContainKey("devAiAccess");
            // 표식이 사라져도 나중에 자격이 생기지 않는다(값 자체가 없다).
            env.db.remove(IDENTITY, pendingKey());
            assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginNotGranted.class);
        });
    }

    private void assertVerifiedWithoutGrant(DevAiAuthServices services) {
        UUID account = env.accountOf(LOGIN);
        assertThat(env.status(account).get("accountStatus").s()).isEqualTo("ACTIVE");
        assertThat(audits(account)).anyMatch(i -> i.get("action").s().equals("EMAIL_VERIFIED"));
        assertThat(audits(account)).noneMatch(i -> i.containsKey("reason"));
        assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginNotGranted.class);
    }

    private String attempts() {
        return env.db.item(IDENTITY, Map.of("pk", s("ACCT#" + env.accountOf(LOGIN)), "sk", s("EMAILCODE"))).get("attempts").n();
    }

    /** 첫 Transact 직전에 다른 쓰기가 끼어든다. 같은 요청에서 다시 읽어 인증만 완료하고 자격은 주지 않는다. */
    private void raceOnce(Runnable concurrentWrite, String expectedAccess) {
        env.with(services -> {
            String code = signupAndRequest(services);
            env.db.inject(new Fault(FaultKind.CONFLICT, null, concurrentWrite));

            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);

            assertThat(attempts()).as("재판정은 시도 횟수를 올리지 않는다").isEqualTo("1");
            assertVerifiedWithoutGrant(services);
            assertThat(env.status(env.accountOf(LOGIN)).get("devAiAccess"))
                    .isEqualTo(expectedAccess == null ? null : s(expectedAccess));
        });
    }

    @Test
    void aRevokeBetweenReadAndWriteIsRejudgedAndWins() {
        raceOnce(() -> assertThat(revoker().revokeDevAi(env.accountOf(LOGIN))).isEqualTo(RevokeResult.REVOKED), "REVOKED");
    }

    @Test
    void aValueThatAppearsWithoutAVersionChangeIsNotOverwritten() {
        raceOnce(() -> env.db.setAttribute(STATUS, statusKey(), "devAiAccess", s("REVOKED")), "REVOKED");
    }

    @Test
    void aRevokeMarkerThatOpensBetweenReadAndWriteIsRejudgedAndWins() {
        raceOnce(this::openRevokePending, null);
    }

    @Test
    void aSuspensionBetweenReadAndWriteIsRejectedLikeAWrongCode() {
        env.with(services -> {
            String code = signupAndRequest(services);
            env.db.inject(new Fault(FaultKind.CONFLICT, null,
                    () -> env.db.setAttribute(STATUS, statusKey(), "accountStatus", s("SUSPENDED"))));

            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.REJECTED);

            assertThat(env.status(env.accountOf(LOGIN)).get("accountStatus").s()).isEqualTo("SUSPENDED");
            assertThat(env.status(env.accountOf(LOGIN))).doesNotContainKey("devAiAccess");
        });
    }

    @Test
    void aSecondRaceStopsAsUnavailableWithoutWritingAndTheCodeStaysUsable() {
        env.with(services -> {
            String code = signupAndRequest(services);
            int before = env.db.transactCalls();
            Runnable bumpVersion = () -> env.db.setAttribute(STATUS, statusKey(), "version",
                    n(Long.parseLong(env.status(env.accountOf(LOGIN)).get("version").n()) + 1));
            // 첫 판정: 충돌 뒤 재전송이 조건 실패. 재판정: 다시 충돌 뒤 조건 실패. 세 번째 판정은 없다.
            env.db.inject(new Fault(FaultKind.CONFLICT, null, () -> {
                bumpVersion.run();
                env.db.inject(new Fault(FaultKind.COMMIT_THEN_THROW, null, null));
                env.db.inject(new Fault(FaultKind.CONFLICT, null, bumpVersion));
            }));

            assertThatThrownBy(() -> services.verification().confirm(LOGIN, code)).isInstanceOf(AccountStatusStoreException.class);

            assertThat(env.db.transactCalls()).isEqualTo(before + 4);
            assertThat(attempts()).isEqualTo("1");
            assertNothingWritten();
            assertThat(env.status(env.accountOf(LOGIN))).doesNotContainKey("devAiAccess");
            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
        });
    }

    @Test
    void aWrongCodeIsNeverRejudged() {
        env.with(services -> {
            String code = signupAndRequest(services);
            int before = env.db.transactCalls();
            assertThat(services.verification().confirm(LOGIN, code.equals("000000") ? "000001" : "000000"))
                    .isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(env.db.transactCalls()).isEqualTo(before);
            // 해시 비교 뒤 다른 요청이 코드를 먼저 소비한 경우도 한 번만 쓰고 거부한다.
            env.db.inject(new Fault(FaultKind.CONFLICT, null, () -> env.db.setAttribute(IDENTITY,
                    Map.of("pk", s("ACCT#" + env.accountOf(LOGIN)), "sk", s("EMAILCODE")), "consumedAt", n(1))));
            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.REJECTED);
            assertThat(env.db.transactCalls()).isEqualTo(before + 2);
            assertThat(env.status(env.accountOf(LOGIN)).get("accountStatus").s()).isEqualTo("INACTIVE");
        });
    }

    @Test
    void aFailedTransactionLeavesNoPartialWriteAndTheSameCodeWorksLater() {
        env.with(services -> {
            String code = signupAndRequest(services);
            env.db.inject(new Fault(FaultKind.THROW_BEFORE_COMMIT, InMemoryDynamoDb.sdkFailure("down"), null));

            assertThatThrownBy(() -> services.verification().confirm(LOGIN, code)).isInstanceOf(AccountStatusStoreException.class);

            assertNothingWritten();
            assertThat(env.status(env.accountOf(LOGIN))).doesNotContainKey("devAiAccess");
            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginSuccess.class);
        });
    }

    @Test
    void aSuspendedAccountCannotUseItsCodeToBecomeActiveOrGranted() {
        env.with(services -> {
            String code = signupAndRequest(services);
            env.db.setAttribute(STATUS, statusKey(), "accountStatus", s("SUSPENDED"));

            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.REJECTED);

            assertThat(env.status(env.accountOf(LOGIN)).get("accountStatus").s()).isEqualTo("SUSPENDED");
            assertThat(env.status(env.accountOf(LOGIN))).doesNotContainKey("devAiAccess");
            assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginNotGranted.class);
        });
    }

    // ---- 운영자 회수(CLI가 쓰는 revokeDevAiByOperator)와 인증의 순서 -----------------------

    private OperatorRevokeResult operatorRevoke() {
        return revoker().revokeDevAiByOperator(env.accountOf(LOGIN),
                "arn:aws:sts::123456789012:assumed-role/ops/session-1", "승인 티켓 기준 회수");
    }

    private long revokeAudits() {
        return audits(env.accountOf(LOGIN)).stream().filter(i -> i.get("action").s().equals("DEV_AI_REVOKE")).count();
    }

    @Test
    void anOperatorRevokeBeforeVerificationIsRecordedAndSurvivesTheVerification() {
        env.with(services -> {
            String code = signupAndRequest(services);

            assertThat(operatorRevoke()).isEqualTo(OperatorRevokeResult.REVOKED);
            assertThat(env.status(env.accountOf(LOGIN)).get("accountStatus").s()).isEqualTo("INACTIVE");
            assertThat(revokeAudits()).isEqualTo(1);
            assertThat(operatorRevoke()).as("멱등").isEqualTo(OperatorRevokeResult.ALREADY_REVOKED);
            assertThat(revokeAudits()).isEqualTo(1);

            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            assertVerifiedAndRevoked(services);
        });
    }

    @Test
    void anOperatorRevokeInsideTheVerificationWinsWhicheverCommitsFirst() {
        env.with(services -> {
            String code = signupAndRequest(services);
            // 인증이 읽은 뒤 쓰기 전에 회수가 먼저 커밋된다.
            env.db.inject(new Fault(FaultKind.CONFLICT, null,
                    () -> assertThat(operatorRevoke()).isEqualTo(OperatorRevokeResult.REVOKED)));
            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            assertVerifiedAndRevoked(services);
        });
    }

    @Test
    void aVerificationInsideTheOperatorRevokeIsStillRevoked() {
        env.with(services -> {
            String code = signupAndRequest(services);
            // 회수가 값 없음을 읽은 뒤 쓰기 전에 인증이 먼저 커밋되어 GRANTED가 된다. 회수는 다시 읽어 이긴다.
            env.db.inject(new Fault(FaultKind.CONFLICT, null, () -> {
                assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
                assertThat(env.status(env.accountOf(LOGIN)).get("devAiAccess").s()).isEqualTo("GRANTED");
            }));
            assertThat(operatorRevoke()).isEqualTo(OperatorRevokeResult.REVOKED);
            assertThat(revokeAudits()).isEqualTo(1);
            assertThat(env.status(env.accountOf(LOGIN)).get("devAiAccess").s()).isEqualTo("REVOKED");
            assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginNotGranted.class);
        });
    }

    @Test
    void anOperatorRevokeOfAnEmptyValueAlsoClosesAnOpenMarker() {
        env.with(services -> {
            String code = signupAndRequest(services);
            openRevokePending();

            assertThat(operatorRevoke()).isEqualTo(OperatorRevokeResult.REVOKED);

            assertThat(env.db.item(IDENTITY, pendingKey())).containsKey("resolvedAt");
            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            assertVerifiedAndRevoked(services);
        });
    }

    private void assertVerifiedAndRevoked(DevAiAuthServices services) {
        UUID account = env.accountOf(LOGIN);
        assertThat(env.status(account).get("accountStatus").s()).isEqualTo("ACTIVE");
        assertThat(env.status(account).get("devAiAccess").s()).isEqualTo("REVOKED");
        assertThat(revokeAudits()).isEqualTo(1);
        assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginNotGranted.class);
    }

    // ---- Google 가입 -------------------------------------------------------------

    private DynamoGoogleAccountAdapter google() {
        return new DynamoGoogleAccountAdapter(env.db, IDENTITY, STATUS, env.clock, email -> "k1#test", 0);
    }

    @Test
    void aNewVerifiedGoogleAccountIsCreatedWithAccess() {
        UUID account = UUID.randomUUID();
        assertThat(google().resolve("sub-1", EMAIL, account, 1_000L, true)).isEqualTo(new GoogleAccountPort.Created(account));
        assertThat(env.status(account).get("accountStatus").s()).isEqualTo("ACTIVE");
        assertThat(env.status(account).get("devAiAccess").s()).isEqualTo("GRANTED");
        assertThat(audits(account)).singleElement().satisfies(audit -> {
            assertThat(audit).containsOnlyKeys("pk", "sk", "action", "at", "reason");
            assertThat(audit.get("action").s()).isEqualTo("DEV_AI_GOOGLE_SIGNUP");
            assertThat(audit.get("reason").s()).isEqualTo("OPEN_BETA_AUTO_GRANT");
        });
    }

    @Test
    void anExistingGoogleAccountLoginNeverGainsAccess() {
        UUID account = UUID.randomUUID();
        google().resolve("sub-1", EMAIL, account, 1_000L, true);
        // Open Beta 이전에 만들어진 계정: ACTIVE이고 값이 없다.
        var legacy = Map.of("accountId", s(account.toString()), "accountStatus", s("ACTIVE"), "version", n(1));
        env.db.putRaw(STATUS, legacy);
        assertThat(google().resolve("sub-1", EMAIL, UUID.randomUUID(), 2_000L, true)).isEqualTo(new GoogleAccountPort.Linked(account));
        assertThat(env.status(account)).isEqualTo(legacy);
    }

    @Test
    void googleSignupNeverOverwritesAnExistingStatusRow() {
        UUID account = UUID.randomUUID();
        var revoked = Map.of("accountId", s(account.toString()), "accountStatus", s("ACTIVE"), "version", n(3), "devAiAccess", s("REVOKED"));
        env.db.putRaw(STATUS, revoked);
        assertThatThrownBy(() -> google().resolve("sub-1", EMAIL, account, 1_000L, true)).isInstanceOf(AccountStatusStoreException.class);
        assertThat(env.status(account)).isEqualTo(revoked);
        assertThat(env.db.items(IDENTITY)).isEmpty();
    }

    @Test
    void googleSignupIsRefusedWhileARevokeMarkerIsOpen() {
        UUID account = UUID.randomUUID();
        env.db.putRaw(IDENTITY, Map.of("pk", s("REVOKE_PENDING#" + account), "sk", s("REVOKE"), "createdAt", n(1)));
        assertThatThrownBy(() -> google().resolve("sub-1", EMAIL, account, 1_000L, true)).isInstanceOf(AccountStatusStoreException.class);
        assertThat(env.status(account)).isNull();
        assertThat(env.db.itemCount(IDENTITY)).isEqualTo(1);
    }

    /** 가입 스위치를 꺼도 이미 받은 코드로는 인증을 끝낼 수 있고, 그 계정은 자격도 받는다. */
    @Test
    void withTheSignupSwitchOffAnAlreadySentCodeStillVerifiesAndGrants() {
        env.with(services -> {
            String code = signupAndRequest(services);
            assertThat(services.verification().confirm(LOGIN, code)).isEqualTo(ConfirmOutcome.CONFIRMED);
            assertThat(services.session().login(LOGIN, PASSWORD)).isInstanceOf(LoginSuccess.class);
        }, "platform.identity.dev-ai-auth.signup-enabled=false");
    }
}
