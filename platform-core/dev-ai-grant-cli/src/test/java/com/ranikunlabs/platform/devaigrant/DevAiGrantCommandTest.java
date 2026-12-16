package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Operator gate and exit codes. Every dependency is a fake, so no test calls AWS or a database. */
class DevAiGrantCommandTest {

    private static final String ACCOUNT = "3f2b8c1e-9d4a-4e6f-8a7b-1c2d3e4f5a6b";
    private static final String DEV_ACCOUNT = "123456789012";
    private static final String ROLE_ARN = "arn:aws:sts::123456789012:assumed-role/dev-ai-operator";
    private static final String SESSION_ARN = ROLE_ARN + "/owner-session";
    private static final String OTHER_ARN = "arn:aws:sts::123456789012:assumed-role/someone-else/s1";
    /** The env variable that the old code read. It must have no effect now. */
    private static final String ENV_OPERATOR_ARNS = "DEV_AI_GRANT_OPERATOR_ARNS";

    /** A complete test target. The real built-in target is still a placeholder, see the test below. */
    static final TrustedDevTarget TARGET = new TrustedDevTarget(
            DEV_ACCOUNT,
            Set.of(ROLE_ARN),
            "ap-northeast-2",
            "dev-aurora.cluster-test.ap-northeast-2.rds.amazonaws.com",
            "identity",
            "dev-account-status",
            "dev-handoff");

    private static final String[] GRANT_ARGS = {"grant", "--account-id", ACCOUNT};

    private FakeCaller caller;
    private FakeExecutor executor;
    private FakeAudit audit;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    private DevAiGrantCommand command() {
        return command(TARGET);
    }

    private DevAiGrantCommand command(TrustedDevTarget target) {
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        return new DevAiGrantCommand(caller, executor, audit, target,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private void setUp() {
        caller = new FakeCaller(SESSION_ARN, DEV_ACCOUNT);
        executor = new FakeExecutor(GrantResult.COMPLETED);
        audit = new FakeAudit();
    }

    private static Map<String, String> allowedEnv() {
        Map<String, String> env = new HashMap<>();
        env.put(DevAiGrantCommand.ENV_ENVIRONMENT, "dev");
        env.put(DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED, "true");
        return env;
    }

    @Test
    void invalidArgumentsExitWithUsageCodeAndNeverCallAnything() {
        setUp();

        assertThat(command().run(new String[] {"grant", "--account-id", "not-a-uuid"}, allowedEnv()))
                .isEqualTo(DevAiGrantCommand.EXIT_USAGE);
        assertThat(command().run(new String[] {"grant", "--account-id", "1-1-1-1-1"}, allowedEnv()))
                .isEqualTo(DevAiGrantCommand.EXIT_USAGE);
        assertThat(command().run(new String[] {"revoke", "--account-id", ACCOUNT}, allowedEnv()))
                .isEqualTo(DevAiGrantCommand.EXIT_USAGE);
        assertThat(command().run(new String[] {"grant"}, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_USAGE);
        assertThat(caller.calls).isZero();
        assertThat(executor.calls).isZero();
        assertThat(audit.records).isEmpty();
    }

    @Test
    void unverifiedPrincipalIsDeniedBeforeAnyGrant() {
        setUp();
        caller.failure = new IllegalStateException("sts unavailable");

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_PRINCIPAL|-");
    }

    @Test
    void malformedPrincipalIsDeniedBeforeAnyGrant() {
        setUp();
        caller = new FakeCaller("not an arn\nINJECTED=1", DEV_ACCOUNT);

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_PRINCIPAL|-");
    }

    @Test
    void principalOutsideTheAllowlistIsDeniedAndAuditedWithItsVerifiedArn() {
        setUp();
        caller = new FakeCaller(OTHER_ARN, DEV_ACCOUNT);

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_PRINCIPAL|" + OTHER_ARN);
    }

    @Test
    void envAllowlistCannotAddAnOperatorArn() {
        // RPL-447 PS100-R2-M01: the operator allowlist is fixed in code. An env value must not widen it.
        setUp();
        caller = new FakeCaller(OTHER_ARN, DEV_ACCOUNT);
        Map<String, String> env = allowedEnv();
        env.put(ENV_OPERATOR_ARNS, ROLE_ARN + "," + OTHER_ARN);

        assertThat(command().run(GRANT_ARGS, env)).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_PRINCIPAL|" + OTHER_ARN);
    }

    @Test
    void stsAccountOtherThanTheDevAccountIsDeniedBeforeAnyGrant() {
        setUp();
        caller = new FakeCaller(SESSION_ARN, "999999999999");

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_TARGET|" + SESSION_ARN);
    }

    @Test
    void unfilledBuiltInTargetFailsClosedForEveryCaller() {
        // The built-in DEV values are placeholders until a reviewed PR fills them. Every run is refused until then.
        setUp();
        caller = new FakeCaller(SESSION_ARN, "PLACEHOLDER_DEV_ACCOUNT_ID");

        assertThat(command(TrustedDevTarget.BUILT_IN).run(GRANT_ARGS, allowedEnv()))
                .isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_CONFIG|" + SESSION_ARN);
    }

    @Test
    void emptyOperatorRoleListDeniesEvenForAnOtherwiseValidPrincipal() {
        setUp();
        TrustedDevTarget noRoles = new TrustedDevTarget(DEV_ACCOUNT, Set.of(), TARGET.region(), TARGET.auroraHost(),
                TARGET.auroraDatabase(), TARGET.accountStatusTable(), TARGET.handoffTable());

        assertThat(command(noRoles).run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_CONFIG|" + SESSION_ARN);
    }

    @Test
    void prodAndUnknownEnvironmentsAreDenied() {
        setUp();
        for (String environment : new String[] {"prod", "production", "PROD", "staging", ""}) {
            Map<String, String> env = allowedEnv();
            env.put(DevAiGrantCommand.ENV_ENVIRONMENT, environment);
            assertThat(command().run(GRANT_ARGS, env)).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        }
        Map<String, String> unset = allowedEnv();
        unset.remove(DevAiGrantCommand.ENV_ENVIRONMENT);
        assertThat(command().run(GRANT_ARGS, unset)).isEqualTo(DevAiGrantCommand.EXIT_DENIED);

        assertThat(executor.calls).isZero();
        assertThat(audit.records).hasSize(6).allMatch(record -> record.startsWith("DENIED_ENVIRONMENT|"));
    }

    @Test
    void featureOffIsDenied() {
        setUp();
        Map<String, String> env = allowedEnv();
        env.put(DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED, "false");

        assertThat(command().run(GRANT_ARGS, env)).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(executor.calls).isZero();
        assertThat(audit.records).containsExactly("DENIED_FEATURE_OFF|" + SESSION_ARN);
    }

    @Test
    void targetMismatchFromTheExecutorIsDeniedAndAuditedWithoutAGrant() {
        // The executor checks Aurora and DynamoDB before the write. A mismatch maps to DENIED_TARGET, exit 3.
        setUp();
        executor.failure = new TargetMismatchException("Aurora 호스트가 DEV 대상과 다르다고 확인되어 거부합니다.");

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_DENIED);
        assertThat(audit.records).containsExactly("DENIED_TARGET|" + SESSION_ARN);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("Aurora 호스트");
    }

    @Test
    void completedGrantExitsZeroAndPassesTheVerifiedOperatorAndTarget() {
        setUp();

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_OK);
        assertThat(executor.calls).isEqualTo(1);
        assertThat(executor.lastOperator).isEqualTo(SESSION_ARN);
        assertThat(executor.lastTarget).isEqualTo(TARGET);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("결과: COMPLETED");
    }

    @Test
    void noOpExitsZeroWithoutAnyExtraWriteFlag() {
        setUp();
        executor.result = GrantResult.NO_OP;

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_OK);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("결과: NO_OP");
    }

    @Test
    void refusedAndAlertAreNonZeroAndNeverReportedAsGranted() {
        setUp();
        executor.result = GrantResult.REFUSED;
        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_NOT_GRANTED);

        executor.result = GrantResult.ALERT_MIRROR_NOT_GRANTED;
        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_NOT_GRANTED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("ALERT_MIRROR_NOT_GRANTED").doesNotContain("COMPLETED");
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("GRANTED로 보고하지 않습니다");
    }

    @Test
    void mirrorOnlyGrantedRefusalExitsNonZeroAndIsNeverReportedAsGranted() {
        // RPL-447: a mirror/Aurora state mismatch must end with a non-zero exit code and no GRANTED report.
        setUp();
        executor.result = GrantResult.REFUSED_MIRROR_ONLY_GRANTED;

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_NOT_GRANTED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("REFUSED_MIRROR_ONLY_GRANTED").doesNotContain("COMPLETED");
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("GRANTED로 보고하지 않습니다");
    }

    @Test
    void executorFailureExitsNonZeroAndPrintsNoAccountId() {
        setUp();
        executor.failure = new IllegalStateException("aurora down for " + ACCOUNT);

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_NOT_GRANTED);
        String printed = out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
        assertThat(printed).contains("IllegalStateException").doesNotContain(ACCOUNT);
    }

    @Test
    void successOutputNeverContainsTheRawAccountId() {
        setUp();

        command().run(GRANT_ARGS, allowedEnv());
        String printed = out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
        assertThat(printed).doesNotContain(ACCOUNT).doesNotContain(ACCOUNT.replace("-", ""));
    }

    @Test
    void assumedRoleSessionMatchesTheRoleAllowlistEntry() {
        setUp();
        caller = new FakeCaller("arn:aws:sts::123456789012:assumed-role/dev-ai-operator/another-session", DEV_ACCOUNT);

        assertThat(command().run(GRANT_ARGS, allowedEnv())).isEqualTo(DevAiGrantCommand.EXIT_OK);
        assertThat(executor.lastOperator)
                .isEqualTo("arn:aws:sts::123456789012:assumed-role/dev-ai-operator/another-session");
    }

    @Test
    void roleLevelKeepsNonAssumedRoleArnsUnchanged() {
        assertThat(DevAiGrantCommand.roleLevel(SESSION_ARN)).isEqualTo(ROLE_ARN);
        assertThat(DevAiGrantCommand.roleLevel("arn:aws:iam::123456789012:user/operator")).isEqualTo(
                "arn:aws:iam::123456789012:user/operator");
        assertThat(DevAiGrantCommand.roleLevel(ROLE_ARN)).isEqualTo(ROLE_ARN);
    }

    @Test
    void parseAccountIdAcceptsOnlyCanonicalUuidText() {
        assertThat(DevAiGrantCommand.parseAccountId(GRANT_ARGS)).contains(UUID.fromString(ACCOUNT));
        assertThat(DevAiGrantCommand.parseAccountId(new String[] {"grant", "--account-id", "3f2b8c1e9d4a4e6f8a7b1c2d3e4f5a6b"}))
                .isEmpty();
        assertThat(DevAiGrantCommand.parseAccountId(new String[] {"grant", "--account-id=" + ACCOUNT})).isEmpty();
        assertThat(DevAiGrantCommand.parseAccountId(null)).isEmpty();
    }

    /** Stands in for STS. Counts calls so that a test can show the principal check ran first. */
    static final class FakeCaller implements CallerIdentityPort {
        final String arn;
        final String account;
        int calls;
        RuntimeException failure;

        FakeCaller(String arn, String account) {
            this.arn = arn;
            this.account = account;
        }

        @Override
        public CallerIdentity currentCaller() {
            calls++;
            if (failure != null) {
                throw failure;
            }
            return new CallerIdentity(arn, account);
        }
    }

    static final class FakeExecutor implements GrantExecutor {
        GrantResult result;
        RuntimeException failure;
        int calls;
        String lastOperator;
        TrustedDevTarget lastTarget;

        FakeExecutor(GrantResult result) {
            this.result = result;
        }

        @Override
        public GrantResult grant(UUID accountId, String operator, TrustedDevTarget target) {
            calls++;
            lastOperator = operator;
            lastTarget = target;
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    static final class FakeAudit implements DevAiAuditPort {
        final List<String> records = new ArrayList<>();

        @Override
        public void record(String operation, UUID accountId, String outcome, String operator) {
            records.add(outcome + "|" + (operator == null ? "-" : operator));
        }
    }
}
