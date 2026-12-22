package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Revoke CLI: argument and reason checks, confirm mode without writes, result exit codes, and no echo of input. */
class DevAiRevokeCommandTest {

    private static final String ACCOUNT = "3f2b8c1e-9d4a-4e6f-8a7b-1c2d3e4f5a6b";
    private static final String REASON = "승인 티켓 DEV-1 기준 회수";
    private static final String EMAIL_LIKE_REASON_FREE = "reason-without-at-sign";
    private static final String[] REVOKE_ARGS = {"revoke", "--account-id", ACCOUNT, "--reason", REASON};
    private static final String[] EXECUTE_ARGS = {"revoke", "--account-id", ACCOUNT, "--reason", REASON, "--execute"};

    private DevAiGrantCommandTest.FakeCaller caller;
    private FakeRevokeExecutor executor;
    private DevAiGrantCommandTest.FakeAudit audit;
    private DevAiGrantCommandTest.FakeParameters parameters;
    private ByteArrayOutputStream out;
    private ByteArrayOutputStream err;

    private void setUp() {
        caller = new DevAiGrantCommandTest.FakeCaller("arn:aws:sts::123456789012:assumed-role/dev-ai-operator/owner-session",
                "123456789012");
        executor = new FakeRevokeExecutor();
        audit = new DevAiGrantCommandTest.FakeAudit();
        parameters = new DevAiGrantCommandTest.FakeParameters(new HashMap<>(DevAiGrantCommandTest.DYNAMO_VALUES));
    }

    private DevAiRevokeCommand command() {
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        return new DevAiRevokeCommand(caller, executor, audit, parameters,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private static Map<String, String> env() {
        Map<String, String> env = new HashMap<>();
        env.put(StoreMode.ENV_IDENTITY_STORE, "dynamodb");
        env.put(DevAiGrantCommand.ENV_ENVIRONMENT, "dev");
        env.put(DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED, "true");
        return env;
    }

    private String allOutput() {
        return out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void invalidArgumentsAndReasonsExitWithUsageAndNeverReachTheExecutor() {
        setUp();
        String[][] badArgs = {
                {"revoke", "--account-id", "not-a-uuid", "--reason", REASON},
                {"revoke", "--account-id", ACCOUNT, "--reason"},
                {"revoke", "--account-id", ACCOUNT, "--reason", REASON, "--force"},
                {"revoke", "--account-id", ACCOUNT, "--reason", "  "},
                {"revoke", "--account-id", ACCOUNT, "--reason", "a@b.c"},
                {"revoke", "--account-id", ACCOUNT, "--reason", "줄\u2028바꿈"},
                {"revoke", "--account-id", ACCOUNT, "--reason", "x\u202Ey"},
                {"revoke", "--account-id", ACCOUNT, "--reason", "가".repeat(201)},
        };
        for (String[] args : badArgs) {
            assertThat(command().run(args, env())).as("args %s", String.join(" ", args))
                    .isEqualTo(DevAiRevokeCommand.EXIT_USAGE);
        }
        assertThat(caller.calls).isZero();
        assertThat(executor.inspects + executor.revokes).isZero();
    }

    @Test
    void confirmModeReadsOnceAndWritesNothing() {
        setUp();
        executor.row = Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 2, null, null, "GRANTED"));

        assertThat(command().run(REVOKE_ARGS, env())).isEqualTo(DevAiRevokeCommand.EXIT_REVOKED);
        assertThat(executor.inspects).isEqualTo(1);
        assertThat(executor.revokes).isZero();
        assertThat(audit.records).isEmpty();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("accountId=" + ACCOUNT, "devAiGranted=true");
    }

    @Test
    void confirmModeDistinguishesRevokedFromNeverGrantedAndSaysNothingWasWritten() {
        setUp();
        executor.row = Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, null, "REVOKED"));
        assertThat(command().run(REVOKE_ARGS, env())).isEqualTo(DevAiRevokeCommand.EXIT_ALREADY_REVOKED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("이미 회수됨", "쓰지 않았습니다");

        setUp();
        executor.row = Optional.of(new AccountStatusMirror(AccountStatus.ACTIVE, 3, null, null, null));
        assertThat(command().run(REVOKE_ARGS, env())).isEqualTo(DevAiRevokeCommand.EXIT_NOT_GRANTED);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("부여 기록 없음", "쓰지 않았습니다", "--execute");
        assertThat(executor.revokes).isZero();
        assertThat(audit.records).isEmpty();
    }

    @Test
    void confirmModeTargetMismatchIsDeniedAndAudited() {
        setUp();
        executor.inspectFailure = new TargetMismatchException("mismatch");

        assertThat(command().run(REVOKE_ARGS, env())).isEqualTo(DevAiRevokeCommand.EXIT_DENIED);
        assertThat(audit.records).containsExactly("DENIED_TARGET|" + caller.arn);
    }

    @Test
    void executeWritesOneGrantStyleAuditLinePerResult() {
        setUp();
        executor.result = OperatorRevokeResult.REVOKED;
        command().run(EXECUTE_ARGS, env());
        assertThat(audit.records).containsExactly("COMPLETED|" + caller.arn);

        setUp();
        executor.failure = new AccountStatusMirrorConflictException(3);
        command().run(EXECUTE_ARGS, env());
        assertThat(audit.records).containsExactly("CONFLICT|" + caller.arn);
    }

    @Test
    void confirmModeForMissingAccountIsNotFoundAndWritesNothing() {
        setUp();
        executor.row = Optional.empty();

        assertThat(command().run(REVOKE_ARGS, env())).isEqualTo(DevAiRevokeCommand.EXIT_NOT_FOUND);
        assertThat(executor.revokes).isZero();
    }

    @Test
    void executeMapsEachResultToItsOwnExitCode() {
        assertThat(exitFor(OperatorRevokeResult.REVOKED, null)).isEqualTo(DevAiRevokeCommand.EXIT_REVOKED);
        assertThat(exitFor(OperatorRevokeResult.ALREADY_REVOKED, null)).isEqualTo(DevAiRevokeCommand.EXIT_ALREADY_REVOKED);
        assertThat(exitFor(OperatorRevokeResult.NOT_FOUND, null)).isEqualTo(DevAiRevokeCommand.EXIT_NOT_FOUND);
        assertThat(exitFor(OperatorRevokeResult.NOT_GRANTED, null)).isEqualTo(DevAiRevokeCommand.EXIT_NOT_GRANTED);
        assertThat(exitFor(null, new AccountStatusMirrorConflictException(3))).isEqualTo(DevAiRevokeCommand.EXIT_CONFLICT);
        assertThat(exitFor(null, new AccountStatusStoreException("timeout", null))).isEqualTo(DevAiRevokeCommand.EXIT_FAILED);
    }

    private int exitFor(OperatorRevokeResult result, RuntimeException failure) {
        setUp();
        executor.result = result;
        executor.failure = failure;
        return command().run(EXECUTE_ARGS, env());
    }

    @Test
    void executePassesTheVerifiedOperatorAndTheReasonOnlyToTheServiceCall() {
        setUp();
        executor.result = OperatorRevokeResult.REVOKED;

        assertThat(command().run(EXECUTE_ARGS, env())).isEqualTo(DevAiRevokeCommand.EXIT_REVOKED);
        assertThat(executor.revokes).isEqualTo(1);
        assertThat(executor.lastReason).isEqualTo(REASON);
        assertThat(executor.lastOperator).isEqualTo(caller.arn);
    }

    @Test
    void outputNeverEchoesTheReasonOrAnEmailAddress() {
        setUp();
        executor.result = OperatorRevokeResult.REVOKED;
        command().run(EXECUTE_ARGS, env());
        executor.failure = new AccountStatusStoreException("timeout", null);
        command().run(EXECUTE_ARGS, env());

        assertThat(allOutput()).doesNotContain(REASON).doesNotContain("@").doesNotContain(EMAIL_LIKE_REASON_FREE);
    }

    @Test
    void wrongStoreModeIsDeniedBeforeAnyTargetRead() {
        setUp();
        Map<String, String> env = env();
        env.put(StoreMode.ENV_IDENTITY_STORE, "jpa");

        assertThat(command().run(REVOKE_ARGS, env)).isEqualTo(DevAiRevokeCommand.EXIT_DENIED);
        assertThat(parameters.requested).isEmpty();
        assertThat(executor.inspects + executor.revokes).isZero();
        assertThat(audit.records).hasSize(1);
    }

    @Test
    void wrongEnvironmentIsDeniedAndNeverWrites() {
        setUp();
        Map<String, String> env = env();
        env.put(DevAiGrantCommand.ENV_ENVIRONMENT, "prod");

        assertThat(command().run(EXECUTE_ARGS, env)).isEqualTo(DevAiRevokeCommand.EXIT_DENIED);
        assertThat(executor.revokes).isZero();
    }

    private static final class FakeRevokeExecutor implements RevokeExecutor {
        Optional<AccountStatusMirror> row = Optional.empty();
        OperatorRevokeResult result = OperatorRevokeResult.REVOKED;
        RuntimeException failure;
        RuntimeException inspectFailure;
        int inspects;
        int revokes;
        String lastOperator;
        String lastReason;

        @Override
        public Optional<AccountStatusMirror> inspect(UUID accountId, TrustedDevTarget target) {
            inspects++;
            if (inspectFailure != null) {
                throw inspectFailure;
            }
            return row;
        }

        @Override
        public OperatorRevokeResult revoke(UUID accountId, String operator, String reason, TrustedDevTarget target) {
            revokes++;
            lastOperator = operator;
            lastReason = reason;
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }
}
