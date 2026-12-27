package com.ranikunlabs.platform.identity.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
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
        public StatusWritePacer pacer() {
            return StatusWritePacer.unpaced();
        }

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
        Files.writeString(file, "ACCOUNT_STATUS\t" + UUID1 + "\t-\n"
                + "ACCOUNT_STATUS\t" + UUID2 + "\t-\n");
        IdentityTransferOperator.Request request = IdentityTransferOperator.parse(load(file, "stg"));
        assertThat(request.syntheticCopies()).containsExactly(
                new MigratedItem(Table.ACCOUNT_STATUS, UUID1, null, java.util.Map.of()),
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
        Files.writeString(unknown, "OTHER_TABLE\t" + UUID1 + "\t-\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(unknown, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("ACCOUNT_STATUS 행만");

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
        // 상태 보기에는 줄 수 없다(준비용 적재와 준비용 점검에서만 받는다).
        err.reset();
        assertThat(run(new String[] {"status", "--env", "stg", "--rehearsal", "7", "--aws-account", "000000000000",
                "--region", "us-east-1", "--synthetic-copies", file.toString()}, new ByteArrayOutputStream(), err))
                .isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("준비용 적재와 준비용 점검에서만");
    }

    @Test
    void unreadableFileIsRefusedWithoutThePath(@TempDir Path dir) {
        Path missing = dir.resolve("no-such-file.tsv");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(missing, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("합성 사본 파일을 읽을 수 없다").doesNotContain("no-such-file");
    }

    /** 계정 상태 행만 받는다. 식별 테이블 행을 적으면 0건 검사에서 실제 잔여물을 숨길 수 있으므로 거절한다(MINOR-F). */
    @Test
    void identityTableRowsAreRefused(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("identity.tsv");
        Files.writeString(file, "IDENTITY\tACCT#" + UUID1 + "\tPROFILE\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(file, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("ACCOUNT_STATUS 행만");
    }

    /** 대문자 UUID는 대상 키와 맞지 않으므로 읽은 뒤 바로 거절한다(NOTE 5). */
    @Test
    void uppercaseUuidIsRefused(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("upper.tsv");
        Files.writeString(file, "ACCOUNT_STATUS\tAAAAAAAA-0000-4000-8000-00000000000A\t-\n");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(file, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("소문자 계정 UUID");
    }

    /** BOM과 CRLF 줄 끝은 받는다. 정렬 키 "-\r"로 조용히 어긋나지 않게 읽는다(NOTE 5). */
    @Test
    void bomAndCrlfAreAccepted(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("bom.tsv");
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = ("ACCOUNT_STATUS\t" + UUID1 + "\t-\r\nACCOUNT_STATUS\t" + UUID2 + "\t-\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(body, 0, all, bom.length, body.length);
        Files.write(file, all);
        assertThat(IdentityTransferOperator.readSyntheticCopies(file.toString())).containsExactly(
                new MigratedItem(Table.ACCOUNT_STATUS, UUID1, null, java.util.Map.of()),
                new MigratedItem(Table.ACCOUNT_STATUS, UUID2, null, java.util.Map.of()));
    }

    /** 크기 상한은 읽기 전에 본다. 상한을 넘는 파일은 내용을 읽지 않고 거절한다(NOTE 5). */
    @Test
    void oversizedFileIsRefusedBeforeItIsRead(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("big.tsv");
        Files.write(file, new byte[(int) IdentityTransferOperator.MAX_SYNTHETIC_COPY_BYTES + 1]);
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(file, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("너무 크다");
    }

    /** UTF-8이 아니면 거절한다. */
    @Test
    void nonUtf8FileIsRefused(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("latin1.tsv");
        Files.write(file, new byte[] {'A', (byte) 0xFF, '\n'});
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(run(load(file, "stg"), new ByteArrayOutputStream(), err)).isEqualTo(IdentityTransferOperator.EXIT_REFUSED);
        assertThat(err.toString()).contains("UTF-8이 아니다");
    }

    /** 처리되지 않은 Error(메모리 부족 등)도 종료 3이고, 그 내용은 출력하지 않는다(NOTE 7). */
    @Test
    void unexpectedErrorExitsThreeWithoutItsMessage() {
        IdentityTransferOperator.Deps boom = new IdentityTransferOperator.Deps() {
            @Override
            public DynamoDbClient dynamo(String region) {
                throw new OutOfMemoryError("SENTINEL-OOM-MESSAGE");
            }

            @Override
            public Source openSource() {
                throw new AssertionError();
            }

            @Override
            public StatusWritePacer pacer() {
                return StatusWritePacer.unpaced();
            }

            public EmailIndexKeyer keyer() {
                throw new AssertionError();
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = IdentityTransferOperator.runGuarded(
                new String[] {"status", "--env", "stg", "--rehearsal", "7", "--aws-account", "000000000000", "--region", "us-east-1"},
                boom, new PrintStream(out, true), new PrintStream(err, true));
        assertThat(code).isEqualTo(IdentityTransferOperator.EXIT_ERROR);
        assertThat(err.toString()).contains("OutOfMemoryError").doesNotContain("SENTINEL");
    }
}
