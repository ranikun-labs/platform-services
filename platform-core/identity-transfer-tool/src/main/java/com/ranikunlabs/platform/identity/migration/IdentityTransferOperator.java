package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration;
import com.ranikunlabs.platform.identity.adapter.jdbc.SourceInspectionProfile;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;
import com.ranikunlabs.platform.identity.migration.IdentityFullRecheck;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RefusalBeforeWrite;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RollbackCompletedUnlockFailed;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RollbackRefusal;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Options;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.PreloadCheck;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.PreloadCheckReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.PreloadKind;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RunResult;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.WholeRollbackReport;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ConversionResult;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import java.nio.file.Path;
import java.util.Map;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.Optional;
import java.util.regex.Pattern;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

/**
 * 운영자용 실행 명령(G-6). 점검, 적재, 재비교, 상태 보기, 되돌리기, 잠금 풀기를 한 진입점으로 묶는다.
 *
 * <p>판정 규칙은 새로 만들지 않고 {@link IdentityTransferRunner}와 {@link DynamoRunStore}를 그대로 부른다.
 * 테이블 이름은 사용자가 넣지 않고 구분과 리허설 번호에서만 만든다(준비용은 {@code dev-identity-stg-<번호>-*},
 * 운영은 {@code dev-platform-*}). 근거: 계획 문서 2.1단계와 14행, platform-infra 커밋 1d773364의
 * {@code dynamodb-platform.tf}, {@code identity-lambda/variables.tf}, {@code dev-pinned.tfvars}.
 *
 * <p>운영 구분에서는 점검, 재비교, 상태 보기만 된다. 적재, 되돌리기, 잠금 풀기는 어떤 인자로도 실행하지 않는다(설계 7.2 전).
 * 엔드포인트 지정은 이 명령의 인자나 환경 변수로 열지 않는다. 시험 코드가 {@link Deps}로 클라이언트를 넣는다.
 *
 * <p>종료 코드: 0 완료, 1 미완료(점검은 판정 불가 포함), 2 거절(쓰기 전에 낸 거절. 인자·이름·ARN·운영 쓰기·확인 누락·
 * 실행기의 쓰기 전 거절), 3 오류(쓰기가 시작된 뒤 실패, 원천·저장소 예외, 잠금 해제 확인 실패),
 * 4 되돌리기는 완료됐으나 잠금 해제 실패(잠금 남음), 5 되돌리기는 미완료이고 잠금도 남음.
 * 실행 방법과 시험 결과는 계약 3.13에 적는다.
 */
public final class IdentityTransferOperator {

    static final String TOOL_VERSION = "identity-transfer-operator/1";
    public static final int EXIT_COMPLETE = 0;
    public static final int EXIT_INCOMPLETE = 1;
    public static final int EXIT_REFUSED = 2;
    public static final int EXIT_ERROR = 3;
    public static final int EXIT_ROLLBACK_UNLOCK_FAILED = 4;
    public static final int EXIT_ROLLBACK_INCOMPLETE_LOCKED = 5;
    /**
     * 잠금 풀기 뒤 지금 잠금이 다른 실행의 것이다. 내 잠금은 없다. 풀지 않았다(MINOR-2). 2(쓰기 전 거절)와 구분한다.
     * 이 값은 "풀렸다"가 아니라 "다른 실행이 잠금을 쥐고 있다"는 뜻이므로 운영자는 그 잠금을 다시 풀면 안 된다.
     */
    public static final int EXIT_LOCK_HELD_BY_OTHER = 6;

    static final Pattern REHEARSAL = Pattern.compile("[0-9]{1,4}");
    static final Pattern ACCOUNT = Pattern.compile("[0-9]{12}");
    static final Pattern REGION = Pattern.compile("[a-z]{2}(-[a-z]+)+-[0-9]");
    static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** 합성 사본 목록의 줄 수 상한. 준비용 시험 목적이라 넉넉하지만 무제한은 아니다. */
    static final int MAX_SYNTHETIC_COPY_LINES = 1000;

    public enum Env { STAGING, OPERATING }

    public enum Command { CHECK, RECOMPARE, STATUS, LOAD, ROLLBACK, UNLOCK, REHEARSAL_SOURCE, REHEARSAL_COPIES, REVERSE_COMPARE }

    /** 구분과 리허설 번호에서 만든 테이블 이름. 사용자가 이름을 직접 넣지 않는다. */
    public record Names(String identity, String accountStatus, String runStore) {
    }

    /** 명령 인자 파싱 결과. {@code syntheticCopies}는 준비용 첫 적재에서만 채운다(계약 3.13). */
    public record Request(Env env, String rehearsal, String awsAccount, String region, Command command,
                          List<String> runIds, String owner, boolean confirmWrite, boolean confirmRollback,
                          boolean confirmProcessEnded, List<MigratedItem> syntheticCopies,
                          boolean confirmRehearsal, String outPath) {
    }

    /** 실행 전 거절. 종료 코드 2로 끝난다. 쓰기는 하지 않았다(일부 거절은 읽기 뒤에 난다). 메시지는 고정 문구만 쓴다. */
    public static final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    /** 외부 자원 접근점. 실제 실행은 {@link #awsDeps(Map)}, 시험은 시험 코드가 채운다. */
    public interface Deps {
        DynamoDbClient dynamo(String region);

        Source openSource();

        EmailIndexKeyer keyer();

        /** 상태 테이블 쓰기 속도 상한(RPL-565 write pace). 운영·준비용 접점은 실제 시계를 쓴다. 시험은 끈 상태로 바꾼다. */
        default StatusWritePacer pacer() {
            return StatusWritePacer.realTime();
        }

        /** 준비용 원천 접속 값(준비용 원천 만들기와 사본 행 넣기). 운영 접점은 환경 값에서 읽는다. */
        default RehearsalSourceGuard.Endpoint sourceEndpoint() {
            throw new Refused("준비용 원천 접속 값이 없다");
        }

        /** 준비용 적재와 사본 행 넣기 전의 원천 서버 확인(계약 3.14). 기본은 아무것도 하지 않는다. */
        default void verifySourceServer() {
        }

        /** 실제 ARN의 리전 부분. 운영 접점은 요청한 리전을 그대로 쓴다. 시험 접점만 로컬 서버의 표기를 맞춘다. */
        default String arnRegion(String region) {
            return region;
        }
    }

    /** 구분과 리허설 번호로 이름을 만든다. 준비용 번호는 1~4자리 숫자만 받는다. */
    public static Names namesFor(Env env, String rehearsal) {
        if (env == Env.OPERATING) {
            if (rehearsal != null) {
                throw new Refused("운영 구분에는 리허설 번호를 줄 수 없다");
            }
            return new Names("dev-platform-identity", "dev-platform-account-status", "dev-platform-identity-transfer-run");
        }
        if (rehearsal == null || !REHEARSAL.matcher(rehearsal).matches()) {
            throw new Refused("준비용 구분에는 리허설 번호(숫자 1~4자리)가 필요하다");
        }
        String stem = "dev-identity-stg-" + rehearsal;
        return new Names(stem + "-identity", stem + "-account-status", stem + "-transfer-run");
    }

    /**
     * 인자를 파싱하고 규칙을 검사한다. 네트워크를 쓰지 않는다. 합성 사본 파일은 이 단계에서 형식만 읽고 검사한다.
     * 파일 내용과 줄 내용은 출력하지 않고, 잘못된 줄은 줄 번호만 알린다.
     */
    public static Request parse(String[] args) {
        List<String> positional = new ArrayList<>();
        java.util.Map<String, String> values = new java.util.HashMap<>();
        Set<String> flags = new HashSet<>();
        Set<String> valueOptions = Set.of("--env", "--rehearsal", "--aws-account", "--region", "--run-ids", "--owner",
                "--synthetic-copies", "--out");
        Set<String> flagOptions = Set.of("--confirm-write", "--confirm-rollback", "--confirm-process-ended",
                "--confirm-rehearsal");
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--")) {
                if (valueOptions.contains(a)) {
                    if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                        throw new Refused(a + " 값이 없다");
                    }
                    if (values.put(a, args[++i]) != null) {
                        throw new Refused(a + " 가 두 번 주어졌다");
                    }
                } else if (flagOptions.contains(a)) {
                    if (!flags.add(a)) {
                        throw new Refused(a + " 가 두 번 주어졌다");
                    }
                } else {
                    throw new Refused("알 수 없는 옵션이다");
                }
            } else {
                positional.add(a);
            }
        }
        if (positional.size() > 1) {
            throw new Refused("명령은 하나만 줄 수 있다");
        }
        Command command = positional.isEmpty() ? Command.CHECK : commandNamed(positional.get(0));

        String env = values.get("--env");
        if (env == null) {
            throw new Refused("구분(--env stg|op)을 생략할 수 없다");
        }
        Env e = switch (env) {
            case "stg" -> Env.STAGING;
            case "op" -> Env.OPERATING;
            default -> throw new Refused("구분은 stg 또는 op만 받는다. 다른 환경 이름은 만들지 않는다");
        };
        String rehearsal = values.get("--rehearsal");
        namesFor(e, rehearsal);

        String account = values.get("--aws-account");
        if (account == null || !ACCOUNT.matcher(account).matches()) {
            throw new Refused("AWS 계정 번호(12자리 숫자, --aws-account)가 필요하다");
        }
        String region = values.get("--region");
        if (region == null || !REGION.matcher(region).matches()) {
            throw new Refused("리전(--region, 예: ap-northeast-2)이 필요하다");
        }

        boolean rehearsalCommand = command == Command.REHEARSAL_SOURCE || command == Command.REHEARSAL_COPIES;
        if (rehearsalCommand && e != Env.STAGING) {
            throw new Refused("준비용 동작(rehearsal-source, rehearsal-copies)은 stg에서만 쓴다. 운영 구분은 거절한다");
        }
        if (command == Command.REVERSE_COMPARE && e != Env.STAGING) {
            // 역변환 비교는 읽기만 하지만, 연습용 원천과 연습용 표에서만 돌린다(계약 3.15).
            throw new Refused("역변환 비교(reverse-compare)는 stg에서만 쓴다. 운영 구분은 거절한다");
        }
        if (rehearsalCommand && !flags.contains("--confirm-rehearsal")) {
            throw new Refused("준비용 동작은 --confirm-rehearsal 확인 인자가 필요하다");
        }
        if (!rehearsalCommand && flags.contains("--confirm-rehearsal")) {
            throw new Refused("--confirm-rehearsal 은 준비용 동작에서만 쓴다");
        }
        String outPath = values.get("--out");
        if (command == Command.REHEARSAL_COPIES && (outPath == null || outPath.isBlank())) {
            throw new Refused("rehearsal-copies는 목록 파일 경로(--out)가 필요하다");
        }
        if (command != Command.REHEARSAL_COPIES && outPath != null) {
            throw new Refused("--out 은 rehearsal-copies에서만 쓴다");
        }
        List<String> runIds = List.of();
        String owner = values.get("--owner");
        boolean writeCommand = command == Command.LOAD || command == Command.ROLLBACK || command == Command.UNLOCK;
        if (e == Env.OPERATING && writeCommand) {
            throw new Refused("운영 구분에서는 점검, 재비교, 상태 보기만 가능하다. 적재·되돌리기·잠금 풀기는 설계 7.2가 정해지기 전까지 실행할 수 없다");
        }
        if (command == Command.ROLLBACK) {
            String raw = values.get("--run-ids");
            if (raw == null || raw.isBlank()) {
                throw new Refused("되돌리기는 실행 ID 목록(--run-ids a,b)이 필요하다");
            }
            List<String> ids = Arrays.asList(raw.split(",", -1));
            for (String id : ids) {
                if (!RUN_ID.matcher(id).matches()) {
                    throw new Refused("실행 ID 형식이 아니다");
                }
            }
            runIds = List.copyOf(ids);
            if (!flags.contains("--confirm-rollback")) {
                throw new Refused("되돌리기는 --confirm-rollback 확인 인자가 필요하다");
            }
        } else if (values.containsKey("--run-ids")) {
            throw new Refused("--run-ids 는 되돌리기에서만 쓴다");
        }
        if (command == Command.UNLOCK) {
            if (owner == null || owner.isBlank()) {
                throw new Refused("잠금 풀기는 현재 소유자 값(--owner)이 필요하다");
            }
            if (!flags.contains("--confirm-process-ended")) {
                throw new Refused("잠금 풀기는 --confirm-process-ended(프로세스가 끝난 것을 확인했다) 인자가 필요하다");
            }
        } else if (owner != null) {
            throw new Refused("--owner 는 잠금 풀기에서만 쓴다");
        }
        if (command == Command.LOAD && !flags.contains("--confirm-write")) {
            throw new Refused("적재는 --confirm-write 확인 인자가 필요하다");
        }
        if (command != Command.LOAD && flags.contains("--confirm-write")) {
            throw new Refused("--confirm-write 는 적재에서만 쓴다");
        }
        if (command != Command.ROLLBACK && flags.contains("--confirm-rollback")) {
            throw new Refused("--confirm-rollback 은 되돌리기에서만 쓴다");
        }
        if (command != Command.UNLOCK && flags.contains("--confirm-process-ended")) {
            throw new Refused("--confirm-process-ended 는 잠금 풀기에서만 쓴다");
        }
        List<MigratedItem> copies = List.of();
        String copiesPath = values.get("--synthetic-copies");
        if (copiesPath != null) {
            if ((command != Command.LOAD && command != Command.CHECK) || e != Env.STAGING) {
                throw new Refused("--synthetic-copies 는 준비용 적재와 준비용 점검에서만 쓴다");
            }
            copies = readSyntheticCopies(copiesPath);
        }
        return new Request(e, rehearsal, account, region, command, runIds, owner,
                flags.contains("--confirm-write"), flags.contains("--confirm-rollback"),
                flags.contains("--confirm-process-ended"), copies, flags.contains("--confirm-rehearsal"),
                outPath == null ? null : Path.of(outPath).toAbsolutePath().normalize().toString());
    }

    /**
     * 합성 사본 목록을 읽는다. 한 줄은 탭으로 나눈 세 칸이다: 테이블({@code IDENTITY} 또는 {@code ACCOUNT_STATUS}),
     * 파티션 키, 정렬 키({@code -}이면 없음). 키 비교만 하므로 속성은 담지 않는다(NOTE 4, 계약 3.12).
     * 오류 메시지에는 줄 번호만 담는다.
     */
    /** 합성 사본 파일의 상한(바이트). 읽기 전에 크기부터 본다(계약 3.13). */
    static final long MAX_SYNTHETIC_COPY_BYTES = 1L << 20;
    static final Pattern LOWER_UUID = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /**
     * 합성 사본 목록을 읽는다. 줄은 탭으로 나눈 세 칸이다: 테이블({@code ACCOUNT_STATUS}만), 소문자 계정 UUID, 정렬 키({@code -}).
     * 읽기 전에 크기를 보고, BOM은 건너뛰며, UTF-8이 아니면 거절한다. CRLF 줄 끝을 받는다.
     * 오류 메시지에는 줄 번호만 담는다(내용·경로는 담지 않는다).
     */
    static List<MigratedItem> readSyntheticCopies(String path) {
        long size;
        byte[] bytes;
        try {
            size = Files.size(Path.of(path));
        } catch (IOException | RuntimeException unreadable) {
            throw new Refused("합성 사본 파일을 읽을 수 없다");
        }
        if (size > MAX_SYNTHETIC_COPY_BYTES) {
            throw new Refused("합성 사본 파일이 너무 크다(상한 1MiB)");
        }
        try {
            bytes = Files.readAllBytes(Path.of(path));
        } catch (IOException | RuntimeException unreadable) {
            throw new Refused("합성 사본 파일을 읽을 수 없다");
        }
        int start = bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF
                ? 3 : 0;
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes, start, bytes.length - start)).toString();
        } catch (CharacterCodingException notUtf8) {
            throw new Refused("합성 사본 파일이 UTF-8이 아니다");
        }
        String[] lines = text.split("\\r?\\n", -1);
        List<MigratedItem> copies = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            int number = i + 1;
            String[] cells = line.split("\t", -1);
            if (cells.length != 3) {
                throw new Refused("합성 사본 " + number + "번째 줄 형식이 틀리다(탭으로 세 칸)");
            }
            if (!"ACCOUNT_STATUS".equals(cells[0])) {
                throw new Refused("합성 사본 " + number + "번째 줄: 합성 사본은 ACCOUNT_STATUS 행만 받는다");
            }
            String pk = cells[1];
            if (!LOWER_UUID.matcher(pk).matches()) {
                throw new Refused("합성 사본 " + number + "번째 줄의 파티션 키가 소문자 계정 UUID가 아니다");
            }
            if (!"-".equals(cells[2])) {
                throw new Refused("합성 사본 " + number + "번째 줄의 정렬 키는 -만 받는다");
            }
            if (!seen.add(pk)) {
                throw new Refused("합성 사본 " + number + "번째 줄이 앞 줄과 같은 키다");
            }
            copies.add(new MigratedItem(Table.ACCOUNT_STATUS, pk, null, Map.of()));
            if (copies.size() > MAX_SYNTHETIC_COPY_LINES) {
                throw new Refused("합성 사본 줄 수가 상한(" + MAX_SYNTHETIC_COPY_LINES + ")을 넘는다");
            }
        }
        return List.copyOf(copies);
    }

    private static Command commandNamed(String word) {
        return switch (word) {
            case "check" -> Command.CHECK;
            case "recompare" -> Command.RECOMPARE;
            case "status" -> Command.STATUS;
            case "load" -> Command.LOAD;
            case "rollback" -> Command.ROLLBACK;
            case "unlock" -> Command.UNLOCK;
            case "rehearsal-source" -> Command.REHEARSAL_SOURCE;
            case "rehearsal-copies" -> Command.REHEARSAL_COPIES;
            case "reverse-compare" -> Command.REVERSE_COMPARE;
            default -> throw new Refused("알 수 없는 명령이다(check, recompare, status, load, rollback, unlock, rehearsal-source, rehearsal-copies, reverse-compare)");
        };
    }

    /** 실행. 종료 코드를 돌려준다. 출력과 예외에는 계정 번호, 이메일, 접속 정보, 비밀값을 넣지 않는다. */
    public static int run(String[] args, Deps deps, PrintStream out, PrintStream err) {
        Request req;
        Names names;
        try {
            req = parse(args);
            names = namesFor(req.env(), req.rehearsal());
        } catch (Refused refused) {
            err.println("거절: " + refused.getMessage());
            return EXIT_REFUSED;
        }
        // 점검은 판정 줄을 첫 줄로 쓰므로 이름 줄은 execute에서 쓴다.
        if (req.command() != Command.CHECK && req.command() != Command.REHEARSAL_SOURCE) {
            out.println("테이블 이름: " + names.identity() + " / " + names.accountStatus() + " / " + names.runStore());
        }
        // 클라이언트는 여기서 닫지 않는다. 한 번 실행하고 끝나는 프로세스가 종료와 함께 정리하고, 시험 클라이언트는 호출자가 쥔다.
        try {
            if (req.command() == Command.REHEARSAL_SOURCE) {
                // 준비용 원천은 원천 DB에만 쓴다. 대상 DynamoDB 표는 열지 않는다.
                return rehearsalSource(deps, out);
            }
            DynamoDbClient dynamo = deps.dynamo(req.region());
            verifyTables(dynamo, names, req, deps);
            return execute(req, names, dynamo, deps, out, err);
        } catch (Refused refused) {
            err.println("거절: " + refused.getMessage());
            return EXIT_REFUSED;
        } catch (RefusalBeforeWrite refused) {
            err.println("거절(쓰기 전, 아무것도 쓰지 않음): 사유 코드 " + refused.code());
            return EXIT_REFUSED;
        } catch (RollbackRefusal refused) {
            err.println("거절(쓰기 전, 아무것도 지우지 않음): 사유 코드 " + refused.code());
            return EXIT_REFUSED;
        } catch (RollbackCompletedUnlockFailed failed) {
            boolean complete = failed.result() instanceof WholeRollbackReport report && report.complete();
            if (failed.result() instanceof WholeRollbackReport report) {
                out.println("되돌리기 결과: 지운 계정 " + report.rollback().accountsTargeted()
                        + "건 대상, 완료 " + report.complete());
            }
            boolean mine = RollbackCompletedUnlockFailed.MINE.equals(failed.state());
            if (complete) {
                out.println(mine ? "되돌리기 완료, 잠금 남음: 소유자 " + failed.owner()
                        : "되돌리기 완료, 잠금 상태 확인 불가: 소유자 " + failed.owner());
                err.println("잠금 해제에 실패했다. 되돌리기 결과는 완료다. 잠금은 상태 보기로 확인한다");
                return EXIT_ROLLBACK_UNLOCK_FAILED;
            }
            out.println(mine ? "되돌리기 미완료, 잠금 남음: 소유자 " + failed.owner()
                    : "되돌리기 미완료, 잠금 상태 확인 불가: 소유자 " + failed.owner());
            err.println("되돌리기가 끝나지 않았고 잠금도 남았거나 확인되지 않았다. 잠금을 풀기 전에 상태 보기로 확인한다");
            return EXIT_ROLLBACK_INCOMPLETE_LOCKED;
        } catch (TransferException failed) {
            err.println("오류: " + failed.getMessage());
            return EXIT_ERROR;
        } catch (RuntimeException failed) {
            err.println("오류: " + failed.getClass().getSimpleName() + " (세부 내용은 출력하지 않는다)");
            return EXIT_ERROR;
        }
    }

    /**
     * 첫 읽기 전에 세 테이블의 실제 ARN이 계정·리전·이름과 맞는지 본다. 진행 기록 테이블은 상태 보기와 점검,
     * 재비교에서는 없어도 된다(점검과 재비교는 그 사실을 판정 불가로 알린다). 적재, 되돌리기, 잠금 풀기는 있어야 한다.
     */
    static void verifyTables(DynamoDbClient dynamo, Names names, Request req, Deps deps) {
        verifyOne(dynamo, names.identity(), req, deps, false);
        verifyOne(dynamo, names.accountStatus(), req, deps, false);
        Command c = req.command();
        boolean runStoreOptional = c == Command.STATUS || c == Command.CHECK || c == Command.RECOMPARE;
        verifyOne(dynamo, names.runStore(), req, deps, runStoreOptional);
    }

    private static void verifyOne(DynamoDbClient dynamo, String table, Request req, Deps deps, boolean mayBeMissing) {
        String arn;
        try {
            arn = dynamo.describeTable(DescribeTableRequest.builder().tableName(table).build()).table().tableArn();
        } catch (ResourceNotFoundException missing) {
            if (mayBeMissing) {
                return;
            }
            throw new Refused("테이블이 없다(" + table + ")");
        }
        String expected = "arn:aws:dynamodb:" + deps.arnRegion(req.region()) + ":" + req.awsAccount() + ":table/" + table;
        if (!expected.equals(arn)) {
            throw new Refused("테이블 ARN이 계정·리전·구분과 맞지 않는다(" + table + ")");
        }
    }

    private static int execute(Request req, Names names, DynamoDbClient dynamo, Deps deps,
                               PrintStream out, PrintStream err) {
        DynamoRunStore store = new DynamoRunStore(dynamo, names.runStore(), names.identity(), names.accountStatus());
        switch (req.command()) {
            case STATUS -> {
                return status(store, out);
            }
            case CHECK -> {
                return check(req, names, dynamo, deps, store, out);
            }
            case RECOMPARE -> {
                // 설계 4.4: 원천을 처음부터 끝까지 읽고 대상과 양방향으로 맞춘다. 체크포인트를 읽지도 쓰지도 않는다.
                // 진행 기록 테이블이 없어도 된다(재비교는 그 테이블을 쓰지 않는다).
                EmailIndexKeyer keyer = deps.keyer();
                Source source = deps.openSource();
                try {
                    IdentityFullRecheck.RecheckReport recheck = new IdentityFullRecheck(keyer, source,
                            new DynamoIdentityTransferTarget(dynamo, names.identity(), names.accountStatus()))
                            .run(IdentityTransferRunner.DEFAULT_PAGE_SIZE, expectedTargetOnly(store, names),
                                    t -> targetOnlyDigest(keyer, t));
                    out.println("재비교 " + (recheck.complete() ? "완료(일치)" : "미완료") + ": 원천 계정 "
                            + recheck.accountsRead() + "건, 발견 " + recheck.findingLines());
                    if (!recheck.complete() && req.env() == Env.OPERATING) {
                        out.println("주의: 회원 서비스가 쓰는 계정은 원천에 없어 이 재비교를 통과하지 못한다(G-5 한계, 계약 3.13).");
                    }
                    return recheck.complete() ? EXIT_COMPLETE : EXIT_INCOMPLETE;
                } finally {
                    close(source);
                }
            }
            case REVERSE_COMPARE -> {
                return reverseCompare(names, dynamo, deps, store, out);
            }
            case LOAD -> {
                if (req.env() == Env.STAGING) {
                    // 계약 3.14: 준비용 적재의 원천도 쓰기 전에 같은 서버 확인을 거친다(준비용 표에 실제 회원 값이 들어가지 않게).
                    deps.verifySourceServer();
                }
                EmailIndexKeyer keyer = deps.keyer();
                Source source = deps.openSource();
                try {
                    if (!req.syntheticCopies().isEmpty() && store.load().isPresent()) {
                        // 계약 3.12: 합성 사본은 첫 적재에서만 쓴다. 재개에서 주면 쓰기 전에 거절한다.
                        throw new RefusalBeforeWrite("SYNTHETIC_COPIES_ON_RESUME",
                                "체크포인트가 있는 재개에는 합성 사본 목록을 줄 수 없다");
                    }
                    if (store.load().isEmpty()) {
                        // 계약 3.18: 첫 적재의 쓰기 전에 적재 전 점검을 통과하고, 대상 전용 계정 목록을 저장해 확인한 뒤에만 쓴다.
                        PreloadCheck pre = runner(keyer, source, dynamo, names, store, deps.pacer())
                                .preloadCheck(PreloadKind.STAGING, req.syntheticCopies());
                        if (!pre.report().clear()) {
                            // 사유 코드만 낸다(계정 식별자와 값은 없다). check와 같은 사유를 보여 준다.
                            err.println("적재 전 점검 사유: " + String.join(", ", pre.report().reasons()));
                            throw new RefusalBeforeWrite("PRELOAD_CHECK_FAILED", "적재 전 점검 실패: " + String.join(", ", pre.report().reasons()));
                        }
                        Map<String, String> digests = targetOnlyDigests(names, dynamo, deps, keyer);
                        refuseStagingTargetOnly(digests);
                        writeTargetOnlyList(names, store, digests);
                    }
                    RunResult result = runner(keyer, source, dynamo, names, store, deps.pacer()).run(
                            Options.write(TOOL_VERSION, PreloadKind.STAGING, req.syntheticCopies()),
                            id -> out.println("실행 ID: " + id));
                    return report(result, out, "적재");
                } finally {
                    close(source);
                }
            }
            case ROLLBACK -> {
                EmailIndexKeyer keyer = deps.keyer();
                Source source = deps.openSource();
                try {
                    List<MigratedItem> copies = copiesOf(store, req.runIds());
                    PreloadCheck check = new PreloadCheck(new PreloadCheckReport(false, 0L, 0L, 0L, 0L, 0L, 0L,
                            0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of()), copies, true);
                    WholeRollbackReport report = runner(keyer, source, dynamo, names, store, deps.pacer())
                            .rollbackAllRuns(req.runIds(), check, source, IdentityTransferRunner.DEFAULT_PAGE_SIZE, true, false);
                    out.println("되돌리기 " + (report.complete() ? "완료" : "미완료") + ": 실행 " + report.runIdCount()
                            + "개, 지운 계정 " + report.rollback().accountsTargeted() + "건");
                    // 되돌리기가 끝난 뒤 지금 잠금이 다른 실행의 것이면 한 줄로 알린다. 이 되돌리기의 결과와는 별개다(MINOR-3).
                    try {
                        RunStore.LockInfo now = store.lockHolder();
                        if (now != null) {
                            out.println("지금 잠금: 다른 실행(종류 " + now.kind() + ", 잡은 시각 " + now.acquiredAt()
                                    + "). 이 되돌리기의 결과와 별개다");
                        }
                    } catch (RuntimeException unreadable) {
                        out.println("지금 잠금: 확인 불가(이 되돌리기의 결과와 별개다)");
                    }
                    return report.complete() ? EXIT_COMPLETE : EXIT_INCOMPLETE;
                } finally {
                    close(source);
                }
            }
            case UNLOCK -> {
                RunStore.LockInfo held = store.lockHolder();
                if (held == null) {
                    throw new Refused("잠금이 없다");
                }
                if (!held.owner().equals(req.owner())) {
                    throw new Refused("현재 잠금 소유자 값과 다르다. 아무것도 풀지 않았다");
                }
                store.releaseRunLock(req.owner());
                // 해제 명령은 조건 실패를 삼키므로 다시 읽어 누구의 잠금이 남았는지 본다(계약 3.13 unlock 확인).
                RunStore.LockInfo after;
                try {
                    after = store.lockHolder();
                } catch (RuntimeException unknown) {
                    err.println("오류: 잠금 해제 뒤 상태를 확인하지 못했다(확인 불가). 상태 보기로 다시 본다");
                    return EXIT_ERROR;
                }
                if (after == null) {
                    out.println("잠금 해제 확인: 소유자 " + held.owner() + ", 종류 " + held.kind() + ", 잡은 시각 " + held.acquiredAt());
                    return EXIT_COMPLETE;
                }
                if (after.owner() != null && after.owner().equals(req.owner())) {
                    err.println("오류: 내 잠금이 남아 있다(해제 실패). 잠금 값은 출력하지 않는다");
                    return EXIT_ERROR;
                }
                // 내 잠금은 해제됐거나 이미 없다. 지금 잠금은 다른 실행의 것이다. 이 출력으로 그 잠금을 풀면 살아 있는 실행을 깬다.
                out.println("내 잠금은 없다(해제됐거나 이미 없다). 지금 잠금은 다른 실행의 것이다(종류 " + after.kind()
                        + ", 잡은 시각 " + after.acquiredAt() + "). 풀지 않는다");
                err.println("거절: 지금 잠금은 다른 실행의 것이다. 풀지 않는다. 그 실행이 끝났는지 확인한 뒤 상태 보기로 다시 본다");
                return EXIT_LOCK_HELD_BY_OTHER;
            }
            case REHEARSAL_COPIES -> {
                return rehearsalCopies(req, names, dynamo, deps, out);
            }
            default -> throw new Refused("알 수 없는 명령이다");
        }
    }

    /**
     * 점검. 체크포인트가 없으면 적재 전 검사(설계 4.2)의 결과와 사유 코드를 보이고, 있으면 전환 판정(설계 4.4 {@code switchable})을 낸다.
     * 판정 대상은 첫 줄에 쓴다. 진행 기록 테이블이 없으면 두 판정 모두 판정 불가로 쓰고 종료 1이다. 쓰기는 0건이다.
     */
    private static int check(Request req, Names names, DynamoDbClient dynamo, Deps deps, DynamoRunStore store,
                             PrintStream out) {
        PreloadKind kind = req.env() == Env.STAGING ? PreloadKind.STAGING : PreloadKind.OPERATING;
        Optional<?> saved;
        try {
            saved = store.load();
        } catch (ResourceNotFoundException missing) {
            out.println("판정: 적재 전 검사와 전환 판정 모두 판정 불가(진행 기록 테이블이 없다. 쓰지 않음)");
            printNames(out, names);
            out.println("적재 전 검사: 판정 불가");
            out.println("전환 판정: 판정 불가");
            return EXIT_INCOMPLETE;
        }
        if (!req.syntheticCopies().isEmpty() && saved.isPresent()) {
            throw new RefusalBeforeWrite("SYNTHETIC_COPIES_ON_RESUME", "체크포인트가 있는 재개에는 합성 사본 목록을 줄 수 없다");
        }
        RunStore.LockInfo held = store.lockHolder();
        if (held != null) {
            out.println("판정: 잠금이 잡혀 있어 판정하지 않는다(쓰지 않음)");
            printNames(out, names);
            out.println("잠금: 종류 " + held.kind() + ", 잡은 시각 " + held.acquiredAt());
            return EXIT_INCOMPLETE;
        }
        // 판정 전후로 체크포인트와 실행 ID 색인을 비교한다. 판정 중에 잠금이 잡혔다 풀리거나 다른 실행이 저장했으면 0을 내지 않는다(MINOR-1).
        List<String> indexBefore = store.indexedRunIds();
        int code;
        // 판정 줄은 재확인을 통과한 뒤에만 보인다. 판정 도중 바뀌었으면 "적재 가능" 같은 말을 내지 않는다(MINOR-1).
        java.io.ByteArrayOutputStream judged = new java.io.ByteArrayOutputStream();
        PrintStream j = new PrintStream(judged, true, StandardCharsets.UTF_8);
        if (saved.isEmpty()) {
            j.println("판정: 적재 전 검사(체크포인트 없음, 쓰지 않음)");
            printNames(j, names);
            EmailIndexKeyer keyer = deps.keyer();
            Source source = deps.openSource();
            try {
                PreloadCheck check = runner(keyer, source, dynamo, names, store, deps.pacer()).preloadCheck(kind, req.syntheticCopies());
                boolean clear = check.report().clear();
                List<String> reasons = check.report().reasons();
                if (!clear) {
                    j.println("적재 전 검사 결과: 적재 불가");
                } else if (kind == PreloadKind.STAGING) {
                    j.println("적재 전 검사 결과: 적재 가능");
                } else {
                    j.println("적재 전 검사 결과: 검사 통과(운영 적재는 7.2 전 불가)");
                }
                j.println("사유 코드: " + (reasons.isEmpty() ? "없음" : String.join(", ", reasons)));
                code = clear ? EXIT_COMPLETE : EXIT_INCOMPLETE;
            } finally {
                close(source);
            }
        } else {
            j.println("판정: 전환 가능 여부(체크포인트 있음, 쓰지 않음)");
            printNames(j, names);
            EmailIndexKeyer keyer = deps.keyer();
            Source source = deps.openSource();
            try {
                RunResult result = runner(keyer, source, dynamo, names, store, deps.pacer()).run(Options.dryRun(TOOL_VERSION));
                boolean first = result.report().switchable();
                j.println(first
                        ? "전환 판정: 4.4 첫 조건 통과(전체 재비교 recompare가 더 필요하다)"
                        : "전환 판정: 전환 불가(4.4 첫 조건 불충족)");
                j.println("사유 코드: " + (first ? "없음" : "완료 여부 " + result.report().complete()
                        + ", 읽기 시작 위치 " + (result.report().readFromStart() ? "처음" : "중간")));
                code = first ? EXIT_COMPLETE : EXIT_INCOMPLETE;
            } finally {
                close(source);
            }
        }
        // 판정 중에 잠금이 잡혔으면 그 사이의 읽기는 믿을 수 없다. 0을 내지 않는다.
        RunStore.LockInfo after = store.lockHolder();
        if (after != null) {
            out.println("잠금: 판정 중에 잡혔다(종류 " + after.kind() + ", 잡은 시각 " + after.acquiredAt() + "). 판정 결과를 쓰지 않는다");
            return EXIT_INCOMPLETE;
        }
        if (!Objects.equals(store.load(), saved) || !store.indexedRunIds().equals(indexBefore)) {
            out.println("체크포인트: 판정 중에 바뀌었다(다른 실행이 쓰거나 되돌리기가 지웠다). 판정 결과를 쓰지 않는다");
            return EXIT_INCOMPLETE;
        }
        out.print(judged.toString(StandardCharsets.UTF_8));
        return code;
    }

    private static void printNames(PrintStream out, Names names) {
        out.println("테이블 이름: " + names.identity() + " / " + names.accountStatus() + " / " + names.runStore());
    }

    private static int status(DynamoRunStore store, PrintStream out) {
        List<String> ids;
        try {
            ids = store.indexedRunIds();
        } catch (ResourceNotFoundException missing) {
            out.println("진행 기록: 없음");
            out.println("잠금: 없음(진행 기록 테이블이 없다)");
            return EXIT_COMPLETE;
        }
        out.println("실행 ID " + ids.size() + "개: " + String.join(",", ids));
        out.println("체크포인트: " + (store.load().isPresent() ? "있음" : "없음"));
        RunStore.LockInfo held = store.lockHolder();
        out.println(held == null ? "잠금: 없음"
                : "잠금: 소유자 " + held.owner() + ", 종류 " + held.kind() + ", 잡은 시각 " + held.acquiredAt());
        return EXIT_COMPLETE;
    }

    private static int report(RunResult result, PrintStream out, String what) {
        boolean complete = result.report().complete();
        out.println(what + " " + (complete ? "완료" : "미완료") + ": 실행 " + result.report().runId()
                + (result.report().dryRun() ? " (쓰지 않음)" : ""));
        return complete ? EXIT_COMPLETE : EXIT_INCOMPLETE;
    }

    private static List<MigratedItem> copiesOf(RunStore store, List<String> ids) {
        RunStore.FirstRunLookup lookup = store.lookupFirstRun(ids);
        if (lookup.refusal() != null) {
            throw new Refused("되돌리기 목록을 판정할 수 없다: " + lookup.refusal());
        }
        return lookup.copies();
    }

    private static IdentityTransferRunner runner(EmailIndexKeyer keyer, Source source, DynamoDbClient dynamo, Names names,
                                                 DynamoRunStore store, StatusWritePacer pacer) {
        DynamoIdentityTransferTarget target = new DynamoIdentityTransferTarget(dynamo, names.identity(), names.accountStatus());
        // 상태 테이블 쓰기·삭제 앞에만 속도 예약을 넣는다. 읽기와 결과는 그대로 위임한다(RPL-565 write pace).
        IdentityTransferPorts.Target paced = new PacedIdentityTransferTarget(target, pacer);
        return new IdentityTransferRunner(keyer, source, paced, store);
    }

    /** 실제 실행 접점. 자격 증명은 기본 체인을 쓰고, 접속 정보는 환경 변수에서 읽어 출력하지 않는다. */
    public static Deps awsDeps(Map<String, String> environment) {
        return new Deps() {
            @Override
            public DynamoDbClient dynamo(String region) {
                // 엔드포인트를 빌더에 고정한다. AWS_ENDPOINT_URL, 프로필의 endpoint_url로 다른 주소에 보내지 못하게 한다(TrustedAwsEndpoints와 같은 방식).
                return DynamoDbClient.builder().region(Region.of(region))
                        .endpointOverride(URI.create("https://dynamodb." + region + ".amazonaws.com"))
                        .build();
            }

            @Override
            public Source openSource() {
                String url = env(environment, "IDENTITY_TRANSFER_SOURCE_JDBC_URL");
                String user = env(environment, "IDENTITY_TRANSFER_SOURCE_USER");
                String password = env(environment, "IDENTITY_TRANSFER_SOURCE_PASSWORD");
                JdbcSourceConfiguration config = new JdbcSourceConfiguration("identity-source",
                        com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel.SourceKind.TARGET_IDENTITY,
                        url, user, password.toCharArray());
                return JdbcIdentitySource.open(config, SourceInspectionProfile.canonicalTarget());
            }

            @Override
            public RehearsalSourceGuard.Endpoint sourceEndpoint() {
                return RehearsalSourceGuard.endpoint(env(environment, "IDENTITY_TRANSFER_SOURCE_JDBC_URL"),
                        env(environment, "IDENTITY_TRANSFER_SOURCE_USER"), env(environment, "IDENTITY_TRANSFER_SOURCE_PASSWORD"));
            }

            @Override
            public void verifySourceServer() {
                RehearsalSourceGuard.verifyServer(sourceEndpoint(), false);
            }

            @Override
            public EmailIndexKeyer keyer() {
                String keyId = env(environment, "IDENTITY_TRANSFER_EMAIL_KEY_ID");
                byte[] key;
                try {
                    key = Base64.getDecoder().decode(env(environment, "IDENTITY_TRANSFER_EMAIL_KEY"));
                } catch (IllegalArgumentException invalid) {
                    // 값은 예외에 담지 않는다. 형식이 틀렸다는 사실만 알린다.
                    throw new Refused("이메일 키 값의 형식이 base64가 아니다");
                }
                EmailIndexKeyProvider provider = new EmailIndexKeyProvider() {
                    @Override
                    public String keyId() {
                        return keyId;
                    }

                    @Override
                    public byte[] hmacKey() {
                        return key.clone();
                    }
                };
                return new HmacEmailIndexKeyer(provider);
            }
        };
    }

    /** 준비용 원천 만들기(계약 3.14). 원천 DB에만 쓴다. 원천 DB 자체는 만들거나 지우지 않는다. */
    private static int rehearsalSource(Deps deps, PrintStream out) {
        RehearsalSourcePrep.createSynthetic(deps.sourceEndpoint());
        out.println("준비용 원천 만들기 완료: 계정 " + RehearsalSourcePrep.ACCOUNTS
                + "개(예약 도메인, 가짜 해시). 사본 행은 rehearsal-copies로 넣는다");
        return EXIT_COMPLETE;
    }

    /**
     * 준비용 사본 행 넣기(계약 3.14). 원천 계정 앞 {@value RehearsalSourcePrep#COPY_ACCOUNTS}개의 변환 결과를
     * 준비용 계정 상태 표에 조건부로 넣고, 목록 파일을 새로 쓴다. 같은 값의 행이 이미 있으면 넣은 것으로 보고 건너뛴다.
     */
    private static int rehearsalCopies(Request req, Names names, DynamoDbClient dynamo, Deps deps, PrintStream out) {
        Path target = Path.of(req.outPath());
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new Refused("--out 파일이 이미 있다. 덮어쓰지 않는다");
        }
        DynamoRunStore store = new DynamoRunStore(dynamo, names.runStore(), names.identity(), names.accountStatus());
        if (store.load().isPresent()) {
            throw new Refused("체크포인트가 있다. 사본 행은 첫 적재 전에만 넣는다");
        }
        if (store.lockHolder() != null) {
            throw new Refused("잠금이 잡혀 있다. 사본 행을 넣지 않는다");
        }
        deps.verifySourceServer();
        List<MigratedItem> copies;
        Source source = deps.openSource();
        try {
            Snapshot page = source.readPage("", RehearsalSourcePrep.COPY_ACCOUNTS);
            ConversionResult conversion = new IdentityItemConverter(deps.keyer()).convert(page);
            if (!conversion.issues().isEmpty()) {
                throw new Refused("사본 대상 계정의 변환에 문제가 있다. 아무것도 넣지 않았다");
            }
            copies = conversion.items().stream().filter(i -> i.table() == Table.ACCOUNT_STATUS)
                    .sorted(Comparator.comparing(MigratedItem::pk)).toList();
            if (copies.size() != RehearsalSourcePrep.COPY_ACCOUNTS) {
                throw new Refused("사본 대상 계정 수가 맞지 않는다");
            }
        } finally {
            close(source);
        }
        int written = 0;
        int same = 0;
        StatusWritePacer pacer = deps.pacer();
        for (MigratedItem item : copies) {
            Map<String, AttributeValue> row = DynamoIdentityTransferTarget.statusRowOf(item);
            // PutItem도 상태 테이블 쓰기다. 같은 간격을 쓴다(RPL-565 write pace).
            pacer.reserve(1);
            try {
                dynamo.putItem(PutItemRequest.builder().tableName(names.accountStatus()).item(row)
                        .conditionExpression("attribute_not_exists(#k)").expressionAttributeNames(Map.of("#k", "accountId"))
                        .build());
                written++;
            } catch (ConditionalCheckFailedException exists) {
                Map<String, AttributeValue> now = dynamo.getItem(GetItemRequest.builder().tableName(names.accountStatus())
                        .key(Map.of("accountId", row.get("accountId"))).consistentRead(true).build()).item();
                if (!sameCopyValues(row, now)) {
                    String msg = "같은 계정의 상태 행이 다른 값으로 있다. 덮어쓰지 않았다";
                    if (written == 0 && same == 0) {
                        throw new Refused(msg);
                    }
                    throw new TransferException(msg + ". 이 실행이 넣은 " + written + "건은 남는다. 같은 값이면 다시 실행해 이어 간다");
                }
                same++;
            }
        }
        StringBuilder keys = new StringBuilder();
        for (MigratedItem item : copies) {
            keys.append("ACCOUNT_STATUS\t").append(item.pk()).append("\t-\n");
        }
        writeKeyFileNoOverwrite(target, keys.toString());
        out.println("사본 행: 새로 넣은 " + written + "건, 이미 같은 값인 " + same + "건");
        out.println("목록 파일: 줄 " + copies.size() + "개, 권한은 본인만 읽기·쓰기");
        return EXIT_COMPLETE;
    }

    /** 사본 행의 다섯 값이 같은지. 되돌리기와 같은 다섯 값(DynamoRunStore의 COPY_VALUES)만 본다. */
    private static boolean sameCopyValues(Map<String, AttributeValue> want, Map<String, AttributeValue> now) {
        if (now == null) {
            return false;
        }
        // 이관 실행 표식(xferRunId)이 있는 행은 이관이 쓴 행이다. 같은 값이어도 사본 행으로 세지 않는다(다른 값과 같이 거절).
        if (now.containsKey("xferRunId")) {
            return false;
        }
        for (String name : List.of("version", "accountStatus", "devAiAccess", "revokedAfter", "mcpRevokedAfter")) {
            if (!Objects.equals(want.get(name), now.get(name))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 목록 파일을 새로 쓴다. 임시 파일(본인만 읽기·쓰기)을 쓴 뒤 하드 링크로 이름을 붙인다. 링크는 대상이 있으면 실패하므로 덮어쓰지 않는다.
     */
    private static void writeKeyFileNoOverwrite(Path target, String text) {
        Path dir = target.toAbsolutePath().getParent();
        Path tmp = null;
        try {
            tmp = Files.createTempFile(dir, ".rehearsal-copies-", ".tmp",
                    PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.createLink(target, tmp);
        } catch (FileAlreadyExistsException exists) {
            throw new TransferException("목록 파일이 그 사이 생겼다. 덮어쓰지 않았다. 사본 행은 이미 넣었다");
        } catch (IOException | UnsupportedOperationException failed) {
            throw new TransferException("목록 파일을 쓰지 못했다. 사본 행은 이미 넣었다. 같은 명령을 다시 실행하면 같은 값은 건너뛴다");
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 임시 파일 정리 실패는 결과를 바꾸지 않는다. 목록 파일은 이미 이름을 얻었거나 쓰이지 않았다.
                }
            }
        }
    }

    /**
     * 역변환 비교(계약 3.15, M5). 대상 항목을 전부 읽어 역변환하고 원천 스냅샷과 계정 단위로 센다. 아무 데도 쓰지 않는다.
     * 일치로 답하려면 잠금이 없고, 체크포인트가 있고, 읽는 동안 진행 기록이 바뀌지 않았고, 정방향 전체 재비교가 완료여야 한다.
     * 출력은 건수뿐이다(계정 번호·이메일·해시·외부 식별자는 쓰지 않는다).
     */
    private static int reverseCompare(Names names, DynamoDbClient dynamo, Deps deps, DynamoRunStore store, PrintStream out) {
        deps.verifySourceServer();
        // 진행 기록을 맨 먼저 한 번 읽고, 잠금과 체크포인트 유무는 이 시점 값으로 판정한다.
        RunRecord before = RunRecord.read(store);
        if (before.lock() != null) {
            out.println("판정 불가: 잠금이 잡혀 있다(진행 중이거나 끊긴 실행). 일치로 답하지 않는다");
            return EXIT_INCOMPLETE;
        }
        if (before.checkpoint() == null) {
            out.println("판정 불가: 체크포인트가 없다(적재가 시작되지 않았다). 일치로 답하지 않는다");
            return EXIT_INCOMPLETE;
        }
        DynamoIdentityTransferTarget target = new DynamoIdentityTransferTarget(dynamo, names.identity(), names.accountStatus());
        List<MigratedItem> targetItems = target.scanAllItems();
        Snapshot source = readAllSource(deps);
        IdentityReverseItemConverter.ReverseResult reversed = new IdentityReverseItemConverter().reverse(targetItems);
        ReverseComparison.Counts c = ReverseComparison.compare(source, reversed.snapshot(), copyOriginAccounts(targetItems),
                reversed.revokedFinance());
        IdentityFullRecheck.RecheckReport recheck;
        Source forwardSource = deps.openSource();
        try {
            recheck = new IdentityFullRecheck(deps.keyer(), forwardSource, target).run(IdentityTransferRunner.DEFAULT_PAGE_SIZE,
                    expectedTargetOnly(store, names), t -> targetOnlyDigest(deps.keyer(), t));
        } finally {
            close(forwardSource);
        }
        // 재비교가 끝난 뒤에도 같은 진행 기록인지 본다(재비교 도중 되돌리기나 적재가 시작됐으면 판정하지 않는다).
        if (!before.equals(RunRecord.read(store))) {
            out.println("판정 불가: 읽고 재비교하는 동안 진행 기록이 바뀌었다. 일치로 답하지 않는다");
            return EXIT_INCOMPLETE;
        }
        Map<String, Integer> issueCounts = new TreeMap<>();
        for (IdentityMigrationModel.Issue issue : reversed.issues()) {
            issueCounts.merge(issue.code().name(), 1, Integer::sum);
        }
        out.println("원천 계정 " + c.sourceAccounts() + "건, 대상 계정 " + c.targetAccounts() + "건(역변환 뒤)");
        out.println("빠진 행 " + c.missing() + "건, 남는 행 " + c.extra() + "건");
        out.println("값 차이 " + c.fieldDiffTotal() + "건: " + c.fieldDiffs());
        out.println("자격 증명 차이 " + c.credentialDiffs() + "건, 외부 계정 차이 " + c.externalDiffs() + "건");
        out.println("회수로 빠진 Finance 자격 " + c.revokedFinanceOmitted() + "건(일치로 세지 않는다)");
        out.println("사본 행 계정의 갱신 시각 차이 " + c.copyUpdatedAtDiffs() + "건(따로 센다. 설계가 판정 규칙을 정하기 전이라 일치로 보지 않는다)");
        out.println("역변환 문제 " + (issueCounts.isEmpty() ? "없음" : issueCounts.toString()));
        out.println("되살리지 못하는 것: 이메일 대소문자 원문, 마이크로초 보조 속성이 없는 시각(초 단위로 읽힌다)");
        out.println("정방향 전체 재비교: " + (recheck.complete() ? "완료(일치)" : "미완료"));
        boolean clean = reversed.passed() && c.clean() && recheck.complete();
        out.println("판정: " + (clean ? "일치" : "차이 있음 또는 판정 불가"));
        return clean ? EXIT_COMPLETE : EXIT_INCOMPLETE;
    }

    /**
     * 진행 기록 한 시점의 모습(잠금, 체크포인트 내용, 체크포인트 버전, 실행 ID 목록). 두 시점이 같은지 비교한다.
     * 한계: 잠금을 잡았다 푸는 동작은 체크포인트 버전을 바꾸지 않으면 두 시점 사이에서 보이지 않는다(계약 3.15).
     */
    private record RunRecord(Object lock, Object checkpoint, long version, List<String> runIds) {
        static RunRecord read(DynamoRunStore store) {
            Object lock = store.lockHolder();
            Object checkpoint = store.load().orElse(null);
            return new RunRecord(lock, checkpoint, store.loadedVersion(), store.indexedRunIds());
        }
    }

    /** 대상 PROFILE 항목의 출처 표식이 사본 행(COPY)인 계정 번호. 역변환은 출처를 버리므로 대상 항목에서 직접 읽는다. */
    static Set<UUID> copyOriginAccounts(List<MigratedItem> items) {
        Set<UUID> out = new HashSet<>();
        for (MigratedItem item : items) {
            if (item.table() == Table.IDENTITY && item.pk().startsWith("ACCT#") && "PROFILE".equals(item.sk())
                    && IdentityTransferRunner.ORIGIN_COPY.equals(item.attribute(IdentityTransferRunner.ORIGIN_ATTR))) {
                out.add(UUID.fromString(item.pk().substring("ACCT#".length())));
            }
        }
        return out;
    }

    /** 실행 표식 속성 세 개(계약 3.18). 하나라도 있으면 실행이 쓴 계정이다. 실행기의 상수를 그대로 쓴다. */
    static final List<String> RUN_MARK_ATTRS = List.of(IdentityTransferRunner.RUN_ID_ATTR,
            IdentityTransferRunner.RUN_VERSION_ATTR, IdentityTransferRunner.ORIGIN_ATTR);
    private static final String RUN_MARKED_DIGEST = IdentityFullRecheck.RUN_MARKED_DIGEST;

    /**
     * 대상 전용 계정 하나의 요약값(계약 3.18). 계정 묶음을 정규형으로 만든 뒤 HMAC 키 함수에 도메인 접두를 붙여 넣는다.
     * 정규형은 모든 문자열을 길이 접두로 적고, 값의 종류(문자열·숫자·불리언·그 밖)도 앞에 붙인다.
     * 그래서 구분자나 줄바꿈이 들어가도, 숫자와 같은 모양의 문자열이어도 서로 다른 항목이 같은 정규형이 되지 않는다.
     */
    static String targetOnlyDigest(EmailIndexKeyer keyer, List<MigratedItem> items) {
        for (MigratedItem item : items) {
            if (RUN_MARK_ATTRS.stream().anyMatch(attr -> item.attribute(attr) != null)) {
                return RUN_MARKED_DIGEST;
            }
        }
        List<String> lines = new ArrayList<>();
        for (MigratedItem item : items) {
            StringBuilder line = new StringBuilder();
            line.append(encodeValue(item.table().name())).append(encodeValue(item.pk())).append(encodeValue(item.sk()));
            Map<String, Object> attributes = new TreeMap<>(item.attributes());
            line.append(attributes.size()).append('#');
            attributes.forEach((name, value) -> line.append(encodeText(name)).append(encodeValue(value)));
            lines.add(line.toString());
        }
        Collections.sort(lines);
        StringBuilder canonical = new StringBuilder().append(lines.size()).append('#');
        for (String line : lines) {
            canonical.append(encodeText(line));
        }
        return keyer.indexKey("target-only-digest\u0000" + canonical);
    }

    private static String encodeText(String text) {
        return text.length() + ":" + text;
    }

    /** 값의 종류를 앞에 붙인다. null은 Z다. 문자열 "1"과 숫자 1, 문자열 "true"와 불리언 true가 다른 값이 된다. */
    private static String encodeValue(Object value) {
        if (value == null) {
            return "Z";
        }
        if (value instanceof String text) {
            return "S" + encodeText(text);
        }
        if (value instanceof Boolean bool) {
            return "B" + encodeText(bool.toString());
        }
        if (value instanceof Number number) {
            return "N" + encodeText(number.toString());
        }
        return "O" + encodeText(String.valueOf(value));
    }

    static String targetId(Names names) {
        return names.identity() + "|" + names.accountStatus();
    }

    /** 재비교에 쓸 저장된 목록. 없거나 깨졌거나 다른 대상의 것이면 null이다(재비교는 실패한다). 진행 기록 표가 없어도 null이다. */
    static Map<String, String> expectedTargetOnly(DynamoRunStore store, Names names) {
        try {
            return store.loadTargetOnlyList()
                    .filter(list -> list.targetId().equals(targetId(names)))
                    .map(DynamoRunStore.TargetOnlyList::digests)
                    .orElse(null);
        } catch (software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException noTable) {
            return null;
        }
    }

    /**
     * 첫 적재 전 대상 전용 계정 요약값을 계산한다(계약 3.18). 표식이 붙은 계정이 있으면 쓰기 전에 거절한다(방어 1).
     */
    static Map<String, String> targetOnlyDigests(Names names, DynamoDbClient dynamo, Deps deps, EmailIndexKeyer keyer) {
        DynamoIdentityTransferTarget target = new DynamoIdentityTransferTarget(dynamo, names.identity(), names.accountStatus());
        Map<String, List<MigratedItem>> groups = target.scanAccountGroups();
        Set<String> sourceIds = new HashSet<>();
        for (var account : readAllSource(deps).accounts()) {
            sourceIds.add(account.id().toString());
        }
        Map<String, String> digests = new TreeMap<>();
        for (String id : target.listAccountIds()) {
            if (!sourceIds.contains(id)) {
                digests.put(id, targetOnlyDigest(keyer, groups.getOrDefault(id, List.of())));
            }
        }
        if (digests.containsValue(RUN_MARKED_DIGEST)) {
            throw new RefusalBeforeWrite("TARGET_ONLY_RUN_MARKED", "실행 표식이 붙은 대상 전용 계정이 있다. 목록을 쓰지 않고 쓰기 전에 멈춘다");
        }
        return digests;
    }

    /**
     * 준비용 첫 적재는 대상 전용 계정이 없어야 한다(계약 3.18, MAJOR-1 (a)). 있으면 목록을 쓰지 않고 쓰기 전에 거절한다.
     * 저장 함수 자체는 이 검사를 하지 않는다(저장 함수 수준 시험은 목록을 그대로 쓴다).
     */
    static void refuseStagingTargetOnly(Map<String, String> digests) {
        if (!digests.isEmpty()) {
            throw new RefusalBeforeWrite("TARGET_ONLY_IN_STAGING",
                    "준비용 첫 적재인데 대상 전용 계정이 있다. 목록을 쓰지 않고 쓰기 전에 멈춘다");
        }
    }

    /** 시험과 저장 함수 수준용: 계산한 요약값을 목록으로 저장하고 확인한다(계약 3.18). */
    static void saveTargetOnlyListBeforeLoad(Names names, DynamoDbClient dynamo, Deps deps, DynamoRunStore store,
                                             EmailIndexKeyer keyer) {
        writeTargetOnlyList(names, store, targetOnlyDigests(names, dynamo, deps, keyer));
    }

    /** 목록을 쓰고 다시 읽어 확인한다. 이미 있으면 같은지만 본다. 같지 않으면 쓰지 않고 거절한다(계약 3.18). */
    static void writeTargetOnlyList(Names names, DynamoRunStore store, Map<String, String> digests) {
        String id = targetId(names);
        Optional<DynamoRunStore.TargetOnlyList> existing = store.loadTargetOnlyList();
        if (existing.isPresent()) {
            if (!existing.get().targetId().equals(id) || !existing.get().digests().equals(digests)) {
                throw new RefusalBeforeWrite("TARGET_ONLY_LIST_DIFFERS", "저장된 대상 전용 계정 목록이 지금과 다르다. 쓰지 않는다");
            }
            return;
        }
        store.saveTargetOnlyList(id, digests);
        Optional<DynamoRunStore.TargetOnlyList> saved = store.loadTargetOnlyList();
        if (saved.isEmpty() || !saved.get().targetId().equals(id) || !saved.get().digests().equals(digests)) {
            throw new RefusalBeforeWrite("TARGET_ONLY_LIST_NOT_SAVED", "대상 전용 계정 목록을 저장하지 못했다. 적재를 시작하지 않는다");
        }
    }

    /** 원천 계정 전부를 읽는다. 커서가 줄지 않으면 예외다(끝없는 읽기 방지). */
    private static Snapshot readAllSource(Deps deps) {
        Source source = deps.openSource();
        try {
            List<IdentityMigrationModel.AccountRow> accounts = new ArrayList<>();
            List<IdentityMigrationModel.CredentialRow> credentials = new ArrayList<>();
            List<IdentityMigrationModel.ExternalRow> externals = new ArrayList<>();
            String after = "";
            while (true) {
                Snapshot page = source.readPage(after, IdentityTransferRunner.DEFAULT_PAGE_SIZE);
                if (page.accounts().isEmpty()) {
                    break;
                }
                accounts.addAll(page.accounts());
                credentials.addAll(page.credentials());
                externals.addAll(page.externals());
                String next = page.accounts().get(page.accounts().size() - 1).id().toString();
                if (next.compareTo(after) <= 0) {
                    throw new TransferException("원천 읽기 커서가 앞으로 가지 않는다. 판정하지 않는다");
                }
                after = next;
            }
            return new Snapshot(accounts, credentials, externals);
        } finally {
            close(source);
        }
    }

    private static void close(Source source) {
        if (source instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // 읽기 전용 연결 정리 실패는 결과를 바꾸지 않는다. 연결은 프로세스 종료와 함께 닫힌다.
            }
        }
    }

    private static String env(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            throw new Refused("환경 변수 " + name + " 가 없다");
        }
        return value;
    }

    /** {@link #run}을 감싼다. 처리되지 않은 Error(메모리 부족 등)도 종료 3으로 바꾸고, 내용은 출력하지 않는다(NOTE 7). */
    public static int runGuarded(String[] args, Deps deps, PrintStream out, PrintStream err) {
        try {
            return run(args, deps, out, err);
        } catch (Throwable unexpected) {
            err.println("오류: " + unexpected.getClass().getSimpleName() + " (세부 내용은 출력하지 않는다)");
            return EXIT_ERROR;
        }
    }

    public static void main(String[] args) {
        System.exit(runGuarded(args, awsDeps(System.getenv()), System.out, System.err));
    }
}
