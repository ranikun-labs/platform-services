package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** Lookup gates, output, and exit codes. Every dependency is a fake, so no test calls AWS or DynamoDB. */
class DevAiAccountLookupCommandTest {

    private static final String EMAIL = "owner.dev@example.com";
    private static final String HMAC_SECRET_ID = "arn:aws:secretsmanager:ap-northeast-2:123456789012:secret:dev-email-key";
    private static final String HMAC_KEY_ID = "kid1";
    private static final UUID ACCOUNT = UUID.fromString("3f2b8c1e-9d4a-4e6f-8a7b-1c2d3e4f5a6b");
    private static final String DEV_ACCOUNT = "123456789012";
    private static final String ROLE_ARN = "arn:aws:iam::123456789012:role/dev-ai-operator";
    private static final String SESSION_ARN = "arn:aws:sts::123456789012:assumed-role/dev-ai-operator/owner-session";
    private static final String OTHER_ARN = "arn:aws:sts::123456789012:assumed-role/someone-else/s1";
    private static final String[] FIND = {"find-account", "--email", EMAIL};
    private static final Map<String, String> ENV = Map.of(
            DevAiGrantCommand.ENV_ENVIRONMENT, "dev",
            DevAiAccountLookupCommand.ENV_EMAIL_KEY_SECRET_ID, HMAC_SECRET_ID,
            DevAiAccountLookupCommand.ENV_EMAIL_KEY_ID, HMAC_KEY_ID);

    private static final Map<String, String> PARAMS = Map.of(
            TrustedDevTarget.PATH_ACCOUNT_ID, DEV_ACCOUNT,
            TrustedDevTarget.PATH_OPERATOR_ROLE_ARN, ROLE_ARN,
            TrustedDevTarget.PATH_REGION, "ap-northeast-2",
            TrustedDevTarget.PATH_ACCOUNT_STATUS_TABLE, "dev-account-status",
            TrustedDevTarget.PATH_HANDOFF_TABLE, "dev-handoff",
            TrustedDevTarget.PATH_IDENTITY_TABLE, "dev-identity");

    private String caller = SESSION_ARN;
    private String callerAccount = DEV_ACCOUNT;
    private Map<String, String> params = new HashMap<>(PARAMS);
    private Optional<DevAiAccountLookupCommand.EmailLock> lock = Optional.of(new DevAiAccountLookupCommand.EmailLock(ACCOUNT, true));
    private Optional<AccountStatusMirror> status = Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, null, "GRANTED"));
    private RuntimeException lookupFailure;
    private final AtomicBoolean opened = new AtomicBoolean();
    private final List<String> audits = new ArrayList<>();
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    private int run(String... args) {
        return run(ENV, args);
    }

    private int run(Map<String, String> env, String... args) {
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        DevAiAuditPort audit = (operation, accountId, outcome, operator) ->
                audits.add(operation + " " + accountId + " " + outcome + " " + operator);
        var command = new DevAiAccountLookupCommand(
                () -> new CallerIdentityPort.CallerIdentity(caller, callerAccount),
                path -> {
                    String value = params.get(path);
                    if (value == null) {
                        throw new ParameterUnavailableException("missing " + path);
                    }
                    return value;
                },
                audit,
                (target, secretId, keyId) -> {
                    opened.set(true);
                    return new FakePort();
                },
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return command.run(args, env);
    }

    private String stdout() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String stderr() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private void assertNoEmailOrKeyLeak() {
        String all = stdout() + stderr();
        assertThat(all).doesNotContain("owner.dev").doesNotContain("example.com").doesNotContain(HMAC_SECRET_ID);
    }

    @Test
    void foundPrintsOnlyTheAccountIdAndStatusAndRecordsAnAuditLine() {
        assertThat(run(FIND)).isZero();
        assertThat(stdout()).contains("accountId=" + ACCOUNT)
                .contains("accountStatus=ACTIVE")
                .contains("devAiGranted=true")
                .contains("emailVerified=true");
        assertNoEmailOrKeyLeak();
        assertThat(audits).containsExactly("LOOKUP " + ACCOUNT + " FOUND " + SESSION_ARN);
    }

    @Test
    void unverifiedAndNotGrantedAreReportedAsSuch() {
        lock = Optional.of(new DevAiAccountLookupCommand.EmailLock(ACCOUNT, false));
        status = Optional.of(new AccountStatusMirror(AccountStatus.INACTIVE, 1, null, null, null));
        assertThat(run(FIND)).isZero();
        assertThat(stdout()).contains("accountStatus=INACTIVE").contains("devAiGranted=false").contains("emailVerified=false");
    }

    @Test
    void missingStatusRowShowsNoneAndNotGranted() {
        status = Optional.empty();
        assertThat(run(FIND)).isZero();
        assertThat(stdout()).contains("accountStatus=none").contains("devAiGranted=false");
    }

    @Test
    void noMatchExitsFourWithoutEchoingTheEmail() {
        lock = Optional.empty();
        assertThat(run(FIND)).isEqualTo(DevAiAccountLookupCommand.EXIT_NOT_FOUND);
        assertThat(stdout()).startsWith("결과: NOT_FOUND\n").contains("색인 키");
        assertNoEmailOrKeyLeak();
        assertThat(audits).isEmpty();
    }

    @Test
    void badArgumentsExitTwoAndNeverOpenThePort() {
        assertThat(run("find-account", "--email")).isEqualTo(DevAiAccountLookupCommand.EXIT_USAGE);
        assertThat(run("find-account", "--email", "not-an-email")).isEqualTo(DevAiAccountLookupCommand.EXIT_USAGE);
        assertThat(run("grant", "--account-id", ACCOUNT.toString())).isEqualTo(DevAiAccountLookupCommand.EXIT_USAGE);
        assertThat(opened).isFalse();
        assertNoEmailOrKeyLeak();
        assertThat(stderr()).contains("사용법");
    }

    @Test
    void anyGateFailureDeniesBeforeTheSecretOrTableIsTouched() {
        Map<String, String> notDev = new HashMap<>(ENV);
        notDev.put(DevAiGrantCommand.ENV_ENVIRONMENT, "prod");
        assertThat(run(notDev, FIND)).isEqualTo(DevAiAccountLookupCommand.EXIT_DENIED);

        Map<String, String> noSecret = new HashMap<>(ENV);
        noSecret.remove(DevAiAccountLookupCommand.ENV_EMAIL_KEY_SECRET_ID);
        assertThat(run(noSecret, FIND)).isEqualTo(DevAiAccountLookupCommand.EXIT_DENIED);

        caller = OTHER_ARN;
        assertThat(run(FIND)).isEqualTo(DevAiAccountLookupCommand.EXIT_DENIED);
        caller = SESSION_ARN;

        callerAccount = "999999999999";
        assertThat(run(FIND)).isEqualTo(DevAiAccountLookupCommand.EXIT_DENIED);
        callerAccount = DEV_ACCOUNT;

        params.remove(TrustedDevTarget.PATH_IDENTITY_TABLE);
        assertThat(run(FIND)).isEqualTo(DevAiAccountLookupCommand.EXIT_DENIED);

        assertThat(opened).isFalse();
        assertThat(audits).isEmpty();
        assertNoEmailOrKeyLeak();
    }

    @Test
    void aReadFailureIsReportedWithoutItsMessage() {
        lookupFailure = new IllegalStateException("dev-identity table detail " + EMAIL);
        assertThat(run(FIND)).isEqualTo(DevAiAccountLookupCommand.EXIT_FAILED);
        assertThat(stderr()).contains("IllegalStateException");
        assertNoEmailOrKeyLeak();
        assertThat(stderr()).doesNotContain("dev-identity");
    }

    /** Fake read port. It never writes, and it holds only the configured results. */
    private final class FakePort implements DevAiAccountLookupCommand.Port {
        @Override
        public Optional<DevAiAccountLookupCommand.EmailLock> findEmailLock(String normalizedEmail) {
            if (lookupFailure != null) {
                throw lookupFailure;
            }
            assertThat(normalizedEmail).isEqualTo(EMAIL);
            return lock;
        }

        @Override
        public Optional<AccountStatusMirror> readStatus(UUID accountId) {
            return status;
        }

        @Override
        public void close() {
        }
    }
}
