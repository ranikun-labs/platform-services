package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * 합성 사본 목록 파일의 형식 검사(MINOR-6). 네트워크와 원천은 한 번도 건드리지 않는다.
 * 시험 접점은 호출되면 실패하므로, 거절이 쓰기·접속 전에 나온다는 것을 함께 확인한다.
 */
class IdentityTransferOperatorCopyFileTest {

    private static final String UUID1 = "00000000-0000-4000-8000-000000000001";
    private static final String UUID2 = "00000000-0000-4000-8000-000000000002";

    /** 어떤 접점이 호출되면 바로 실패한다. 형식 거절은 접점에 닿기 전에 나와야 한다. */
    private static final IdentityTransferOperator.Deps FORBIDDEN = new IdentityTransferOperator.Deps() {
        @Override
        public DynamoDbClient dynamo(String region) {
            throw new AssertionError("네트워크 접점이 호출됐다");
        }

        @Override
        public Source openSource() {
            throw new AssertionError("원천 접점이 호출됐다");
        }

        @Override
        public EmailIndexKeyer keyer() {
            throw new AssertionError("키 접점이 호출됐다");
        }
    };

    private static String[] load(Path file, String env) {
        return new String[] {"load", "--env", env, "--rehearsal", "7", "--aws-account", "000000000000",
                "--region", "us-east-1", "--confirm-write", "--synthetic-copies", file.toString()};
    }

    private static int run(String[] args, ByteArrayOutputStream out, ByteArrayOutputStream err) {
        return IdentityTransferOperator.run(args, FORBIDDEN, new PrintStream(out, true), new PrintStream(err, true));
    }

    @Test
    void wellFormedFileBecomesCopyRowsWithKeysOnly(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("copies.tsv");
        Files.writeString(file, "IDENTITY\tACCT#" + UUID1 + "\tPROFILE\n"
                + "ACCOUNT_STATUS\t" + UUID2 + "\t-\n");
        IdentityTransferOperator.Request request = IdentityTransferOperator.parse(load(file, "stg"));
        assertThat(request.syntheticCopies()).containsExactly(
                new MigratedItem(Table.IDENTITY, "ACCT#" + UUID1, "PROFILE", java.util.Map.of()),
                new MigratedItem(Table.ACCOUNT_STATUS, UUID2, null, java.util.Map.of()));
    }

    @Test
    void wrongColumnCountIsRefusedWithLineNumberOnlyAndNoContent(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("copies.tsv");
        Files.writeString(file, "ACCOUNT_STATUS\t" + UUID1 + "\t-\n"
                + "SENTINEL-COPY-VALUE-9c2e\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(file, "stg"), out, err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("2번째 줄");
        assertThat(out.toString() + err.toString()).doesNotContain("SENTINEL").doesNotContain(UUID1);
    }

    @Test
    void unknownTableAndBadAccountKeyAreRefused(@TempDir Path dir) throws IOException {
        Path unknown = dir.resolve("unknown.tsv");
        Files.writeString(unknown, "OTHER_TABLE\tx\t-\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(unknown, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("테이블 이름");

        Path badKey = dir.resolve("badkey.tsv");
        Files.writeString(badKey, "ACCOUNT_STATUS\tnot-a-uuid\t-\n");
        err.reset();
        assertThat(run(load(badKey, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("파티션 키");
    }

    @Test
    void duplicateKeyIsRefused(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("dup.tsv");
        Files.writeString(file, "ACCOUNT_STATUS\t" + UUID1 + "\t-\nACCOUNT_STATUS\t" + UUID1 + "\t-\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(file, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("2번째 줄이 앞 줄과 같은 키다");
    }

    @Test
    void copyFileIsOnlyAcceptedForStagingFirstLoad(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("copies.tsv");
        Files.writeString(file, "ACCOUNT_STATUS\t" + UUID1 + "\t-\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        // 운영 구분: 적재 자체가 막혀 있으므로 거절된다(파일을 읽기 전).
        assertThat(run(new String[] {"check", "--env", "op", "--aws-account", "000000000000", "--region", "us-east-1",
                "--synthetic-copies", file.toString()}, new ByteArrayOutputStream(), err))
                .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        // 점검 명령에는 줄 수 없다.
        err.reset();
        assertThat(run(new String[] {"check", "--env", "stg", "--rehearsal", "7", "--aws-account", "000000000000",
                "--region", "us-east-1", "--synthetic-copies", file.toString()}, new ByteArrayOutputStream(), err))
                .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("준비용 적재에서만");
    }

    @Test
    void unreadableFileIsRefusedWithoutThePath(@TempDir Path dir) {
        Path missing = dir.resolve("no-such-file.tsv");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(missing, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("합성 사본 파일을 읽을 수 없다").doesNotContain("no-such-file");
    }
}
