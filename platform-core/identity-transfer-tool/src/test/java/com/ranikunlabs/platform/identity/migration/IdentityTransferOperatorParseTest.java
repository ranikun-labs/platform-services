package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityTransferOperator.Deps;
import com.ranikunlabs.platform.identity.migration.IdentityTransferOperator.Env;
import com.ranikunlabs.platform.identity.migration.IdentityTransferOperator.Refused;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 인자 조합과 이름 규칙은 네트워크 없이 검사한다. 거절 경로에서 클라이언트나 원천을 한 번도 열지 않는다(G-6).
 */
class IdentityTransferOperatorParseTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "ap-northeast-2";

    /** 호출될 때마다 셈한다. 거절 경로에서 0이어야 한다. */
    static final class CountingDeps implements Deps {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public DynamoDbClient dynamo(String region) {
            calls.incrementAndGet();
            throw new AssertionError("거절 경로에서 DynamoDB 클라이언트를 열었다");
        }

        @Override
        public Source openSource() {
            calls.incrementAndGet();
            throw new AssertionError("거절 경로에서 원천을 열었다");
        }

        @Override
        public StatusWritePacer pacer() {
            return StatusWritePacer.unpaced();
        }

        public EmailIndexKeyer keyer() {
            calls.incrementAndGet();
            throw new AssertionError("거절 경로에서 키를 읽었다");
        }
    }

    private static int refuse(String... args) {
        CountingDeps deps = new CountingDeps();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = IdentityTransferOperator.run(args, deps, new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err));
        assertThat(deps.calls.get()).as("네트워크·원천 호출 횟수").isZero();
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        return code;
    }

    private static String[] stg(String... extra) {
        String[] base = {"--env", "stg", "--rehearsal", "41", "--aws-account", ACCOUNT, "--region", REGION};
        return concat(base, extra);
    }

    private static String[] op(String... extra) {
        String[] base = {"--env", "op", "--aws-account", ACCOUNT, "--region", REGION};
        return concat(base, extra);
    }

    private static String[] concat(String[] a, String[] b) {
        String[] out = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void namesComeFromEnvironmentAndRehearsalOnly() {
        assertThat(IdentityTransferOperator.namesFor(Env.STAGING, "41"))
                .isEqualTo(new IdentityTransferOperator.Names("dev-identity-stg-41-identity",
                        "dev-identity-stg-41-account-status", "dev-identity-stg-41-transfer-run"));
        assertThat(IdentityTransferOperator.namesFor(Env.OPERATING, null))
                .isEqualTo(new IdentityTransferOperator.Names("dev-platform-identity",
                        "dev-platform-account-status", "dev-platform-identity-transfer-run"));
    }

    @Test
    void stagingNamesAndOperatingNamesNeverOverlap() {
        IdentityTransferOperator.Names op = IdentityTransferOperator.namesFor(Env.OPERATING, null);
        IdentityTransferOperator.Names stg = IdentityTransferOperator.namesFor(Env.STAGING, "9999");
        assertThat(stg.identity()).isNotEqualTo(op.identity());
        assertThat(stg.accountStatus()).isNotEqualTo(op.accountStatus());
        assertThat(stg.runStore()).isNotEqualTo(op.runStore());
    }

    @Test
    void omittedOrWrongEnvironmentIsRefusedBeforeAnyCall() {
        refuse(concat(new String[] {"--aws-account", ACCOUNT, "--region", REGION}, new String[] {"--rehearsal", "41"}));
        refuse("--env", "dev", "--rehearsal", "41", "--aws-account", ACCOUNT, "--region", REGION);
        refuse("--env", "prod", "--aws-account", ACCOUNT, "--region", REGION);
    }

    @Test
    void stagingNeedsAOneToFourDigitRehearsalNumber() {
        refuse("--env", "stg", "--aws-account", ACCOUNT, "--region", REGION);
        refuse(stg()[0], stg()[1], "--rehearsal", "12345", "--aws-account", ACCOUNT, "--region", REGION);
        refuse("--env", "stg", "--rehearsal", "abc", "--aws-account", ACCOUNT, "--region", REGION);
        refuse("--env", "stg", "--rehearsal", "-1", "--aws-account", ACCOUNT, "--region", REGION);
        refuse("--env", "stg", "--rehearsal", "", "--aws-account", ACCOUNT, "--region", REGION);
    }

    @Test
    void operatingRejectsARehearsalNumber() {
        refuse("--env", "op", "--rehearsal", "41", "--aws-account", ACCOUNT, "--region", REGION);
    }

    @Test
    void operatingWritesAreRefusedWhateverTheArguments() {
        refuse(op("load", "--confirm-write"));
        refuse(op("rollback", "--run-ids", "abc", "--confirm-rollback"));
        refuse(op("unlock", "--owner", "x", "--confirm-process-ended"));
    }

    @Test
    void stagingWritesNeedTheirConfirmation() {
        refuse(stg("load"));
        refuse(stg("rollback", "--run-ids", "abc"));
        refuse(stg("rollback", "--run-ids", "abc", "--confirm-write"));
        refuse(stg("unlock", "--owner", "rollback-x"));
        refuse(stg("unlock", "--confirm-process-ended"));
    }

    @Test
    void rollbackNeedsRunIdsAndNoBadIds() {
        refuse(stg("rollback", "--confirm-rollback"));
        refuse(stg("rollback", "--run-ids", "", "--confirm-rollback"));
        refuse(stg("rollback", "--run-ids", "a,,b", "--confirm-rollback"));
        refuse(stg("rollback", "--run-ids", "a;b", "--confirm-rollback"));
    }

    @Test
    void accountAndRegionAreRequiredAndChecked() {
        refuse("--env", "stg", "--rehearsal", "41", "--region", REGION);
        refuse("--env", "stg", "--rehearsal", "41", "--aws-account", "12345", "--region", REGION);
        refuse("--env", "stg", "--rehearsal", "41", "--aws-account", ACCOUNT);
        refuse("--env", "stg", "--rehearsal", "41", "--aws-account", ACCOUNT, "--region", "NOT A REGION");
    }

    @Test
    void tableNameOptionsDoNotExist() {
        refuse(stg("status", "--identity-table", "dev-platform-identity"));
        refuse(stg("status", "--account-status-table", "x"));
        refuse(stg("status", "--run-table", "x"));
    }

    @Test
    void unknownCommandsAndDuplicateOptionsAreRefused() {
        refuse(stg("destroy"));
        refuse(stg("status", "status"));
        refuse(stg("status", "--rehearsal", "42"));
        refuse(stg("status", "--confirm-write", "--confirm-write"));
    }

    @Test
    void confirmationsOnTheWrongCommandAreRefused() {
        refuse(stg("check", "--confirm-write"));
        refuse(stg("status", "--confirm-rollback"));
        refuse(stg("check", "--confirm-process-ended"));
        refuse(stg("check", "--owner", "x"));
    }

    @Test
    void checkIsTheDefaultCommandAndStatusNeedsNoConfirmation() {
        IdentityTransferOperator.Request req = IdentityTransferOperator.parse(stg());
        assertThat(req.command()).isEqualTo(IdentityTransferOperator.Command.CHECK);
        assertThat(IdentityTransferOperator.parse(op("status")).command())
                .isEqualTo(IdentityTransferOperator.Command.STATUS);
    }

    /** 준비용 동작은 운영 구분에서 인자 단계에서 거절한다(네트워크 호출 0건). */
    @Test
    void rehearsalCommandsAreRefusedForTheOperatingEnvironment() {
        refuse(concat(new String[] {"rehearsal-source"}, op("--confirm-rehearsal")));
        refuse(concat(new String[] {"rehearsal-copies"}, op("--confirm-rehearsal", "--out", "/tmp/x")));
    }

    /** 준비용 동작은 확인 인자와 목록 파일 경로가 필요하고, 다른 명령에는 주지 못한다. */
    @Test
    void rehearsalCommandsNeedTheirConfirmationAndOutputArguments() {
        refuse(concat(new String[] {"rehearsal-source"}, stg()));
        refuse(concat(new String[] {"rehearsal-copies"}, stg("--confirm-rehearsal")));
        refuse(concat(new String[] {"check"}, stg("--confirm-rehearsal")));
        refuse(concat(new String[] {"load"}, stg("--confirm-write", "--out", "/tmp/x")));
        refuse(concat(new String[] {"rehearsal-source"}, stg("--confirm-rehearsal", "--out", "/tmp/x")));
    }

    /** 사본 행 넣기는 합성 사본 목록을 받지 않는다. 목록을 만드는 쪽이다. */
    @Test
    void copiesDoNotAcceptASyntheticCopyListOrRollbackArguments() {
        refuse(concat(new String[] {"rehearsal-copies"},
                stg("--confirm-rehearsal", "--out", "/tmp/x", "--synthetic-copies", "/tmp/y")));
        refuse(concat(new String[] {"rehearsal-copies"}, stg("--confirm-rehearsal", "--out", "/tmp/x", "--run-ids", "a")));
    }

    /** 준비용 번호는 숫자 1~4자리다. */
    @Test
    void rehearsalNumberIsOneToFourDigits() {
        refuse("rehearsal-source", "--env", "stg", "--rehearsal", "12345", "--aws-account", ACCOUNT, "--region", REGION,
                "--confirm-rehearsal");
    }

    /** 역변환 비교는 운영 구분에서 인자 단계에서 거절한다(네트워크 호출 0건). */
    @Test
    void reverseCompareIsRefusedForTheOperatingEnvironment() {
        refuse(concat(new String[] {"reverse-compare"}, op()));
    }
}
