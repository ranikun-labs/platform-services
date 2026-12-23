package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusCommand;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.core.AccountStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** suspend, unsuspend, withdraw CLI: argument shape, gates, confirm mode without writes, exit codes, no reason echo. */
class DevAiStatusCommandTest {

    private static final String ACCOUNT = "3f2b8c1e-9d4a-4e6f-8a7b-1c2d3e4f5a6b";
    private static final String REASON = "승인 티켓 DEV-1 기준";

    private final DevAiGrantCommandTest.FakeCaller caller = new DevAiGrantCommandTest.FakeCaller(
            "arn:aws:sts::123456789012:assumed-role/dev-ai-operator/owner-session", "123456789012");
    private final DevAiGrantCommandTest.FakeAudit audit = new DevAiGrantCommandTest.FakeAudit();
    private final Map<String, String> env = new HashMap<>(Map.of(
            StoreMode.ENV_IDENTITY_STORE, "dynamodb",
            DevAiGrantCommand.ENV_ENVIRONMENT, "dev",
            DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED, "true"));
    private final FakeExecutor executor = new FakeExecutor();
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private int run(String command, String... rest) {
        String[] args = new String[5 + rest.length];
        System.arraycopy(new String[] {command, "--account-id", ACCOUNT, "--reason", REASON}, 0, args, 0, 5);
        System.arraycopy(rest, 0, args, 5, rest.length);
        return runRaw(args);
    }

    private int runRaw(String... args) {
        PrintStream stream = new PrintStream(output, true, StandardCharsets.UTF_8);
        return new DevAiStatusCommand(caller, executor, audit,
                new DevAiGrantCommandTest.FakeParameters(new HashMap<>(DevAiGrantCommandTest.DYNAMO_VALUES)), stream, stream)
                .run(args, env);
    }

    private String output() {
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void badShapesAreUsageErrorsAndWithdrawNeedsTheConfirmedVersion() {
        assertThat(run("withdraw", "--execute")).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(run("withdraw", "--execute", "--version", "-1")).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(run("withdraw", "--execute", "--version")).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(run("suspend", "--execute", "--version", "3")).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(run("suspend", "--force")).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(run("activate")).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(runRaw("suspend", "--account-id", "nope", "--reason", REASON)).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(runRaw("suspend", "--account-id", ACCOUNT, "--reason", "a@b.c")).isEqualTo(DevAiStatusCommand.EXIT_USAGE);
        assertThat(caller.calls).isZero();
        assertThat(executor.calls).isZero();
    }

    @ParameterizedTest
    @CsvSource({
            "suspend,ACTIVE,0", "suspend,SUSPENDED,5", "suspend,INACTIVE,6", "suspend,WITHDRAWN,6",
            "unsuspend,SUSPENDED,0", "unsuspend,ACTIVE,5", "unsuspend,INACTIVE,6", "unsuspend,WITHDRAWN,6",
            "withdraw,ACTIVE,0", "withdraw,SUSPENDED,0", "withdraw,WITHDRAWN,5", "withdraw,INACTIVE,6"})
    void confirmModeSaysWhatWouldHappenAndWritesNothing(String command, AccountStatus current, int exit) {
        executor.row = Optional.of(new AccountStatusMirror(current, 7, null, null, "GRANTED"));

        assertThat(run(command)).isEqualTo(exit);

        assertThat(executor.changes).isZero();
        assertThat(audit.records).isEmpty();
        assertThat(output()).contains("쓰지 않았습니다", "version=7", "accountStatus=" + current).doesNotContain(REASON);
    }

    @ParameterizedTest
    @CsvSource({"CHANGED,0,COMPLETED", "ALREADY_DONE,5,NO_OP", "NOT_ALLOWED,6,NOT_ALLOWED", "NOT_FOUND,4,NOT_FOUND",
            "VERSION_CHANGED,7,VERSION_CHANGED"})
    void executeMapsEveryResultToAnExitCodeAndOneAuditLine(OperatorStatusResult result, int exit, String outcome) {
        executor.result = result;

        assertThat(run("withdraw", "--execute", "--version", "7")).isEqualTo(exit);

        assertThat(executor.last).isEqualTo("WITHDRAW|" + caller.arn + "|" + REASON + "|7");
        assertThat(audit.records).containsExactly(outcome + "|" + caller.arn);
        assertThat(output()).doesNotContain(REASON);
    }

    @Test
    void storageFailureAndConflictAreDistinguishedAndAudited() {
        executor.failure = new AccountStatusStoreException("timeout", null);
        assertThat(run("suspend", "--execute")).isEqualTo(DevAiStatusCommand.EXIT_FAILED);
        executor.failure = new AccountStatusMirrorConflictException(3);
        assertThat(run("suspend", "--execute")).isEqualTo(DevAiStatusCommand.EXIT_CONFLICT);
        executor.failure = new TargetMismatchException("mismatch");
        assertThat(run("suspend", "--execute")).isEqualTo(DevAiStatusCommand.EXIT_DENIED);
        assertThat(audit.records).containsExactly(
                "FAILED|" + caller.arn, "CONFLICT|" + caller.arn, "DENIED_TARGET|" + caller.arn);
    }

    @ParameterizedTest
    @CsvSource({StoreMode.ENV_IDENTITY_STORE + ",jpa", DevAiGrantCommand.ENV_ENVIRONMENT + ",prod",
            DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED + ",false"})
    void anyClosedGateDeniesBeforeTheAccountIsRead(String name, String value) {
        env.put(name, value);

        assertThat(run("suspend", "--execute")).isEqualTo(DevAiStatusCommand.EXIT_DENIED);

        assertThat(executor.calls).isZero();
        assertThat(audit.records).hasSize(1);
    }

    @Test
    void anotherRoleOrAnotherAwsAccountIsDenied() {
        for (var other : new DevAiGrantCommandTest.FakeCaller[] {
                new DevAiGrantCommandTest.FakeCaller("arn:aws:sts::123456789012:assumed-role/someone-else/s", "123456789012"),
                new DevAiGrantCommandTest.FakeCaller("arn:aws:sts::123456789012:assumed-role/dev-ai-operator/s", "999999999999")}) {
            PrintStream stream = new PrintStream(output, true, StandardCharsets.UTF_8);
            assertThat(new DevAiStatusCommand(other, executor, audit,
                    new DevAiGrantCommandTest.FakeParameters(new HashMap<>(DevAiGrantCommandTest.DYNAMO_VALUES)), stream, stream)
                    .run(new String[] {"suspend", "--account-id", ACCOUNT, "--reason", REASON, "--execute"}, env))
                    .isEqualTo(DevAiStatusCommand.EXIT_DENIED);
        }
        assertThat(executor.calls).isZero();
    }

    private static final class FakeExecutor implements StatusExecutor {
        Optional<AccountStatusMirror> row = Optional.empty();
        OperatorStatusResult result = OperatorStatusResult.CHANGED;
        RuntimeException failure;
        int calls;
        int changes;
        String last;

        @Override
        public Optional<AccountStatusMirror> inspect(UUID accountId, TrustedDevTarget target) {
            calls++;
            return row;
        }

        @Override
        public OperatorStatusResult changeStatus(UUID accountId, OperatorStatusCommand command, String operator, String reason,
                                                 Long expectedVersion, TrustedDevTarget target) {
            calls++;
            changes++;
            last = command + "|" + operator + "|" + reason + "|" + expectedVersion;
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }
}
