package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.devai.HmacEmailIndexKeyer;
import com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration;
import com.ranikunlabs.platform.identity.adapter.jdbc.SourceInspectionProfile;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityFullRecheck;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RollbackCompletedUnlockFailed;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.Source;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.RunStore;
import com.ranikunlabs.platform.identity.migration.IdentityTransferPorts.TransferException;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.Options;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.PreloadCheck;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.PreloadCheckReport;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.PreloadKind;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.RunResult;
import com.ranikunlabs.platform.identity.migration.IdentityTransferRunner.WholeRollbackReport;
import java.io.PrintStream;
import java.net.URI;
import java.util.Map;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
 * <p>종료 코드: 0 완료, 1 미완료, 2 거절(인자·이름·ARN·운영 쓰기·확인 누락, 네트워크 호출 전), 3 오류,
 * 4 되돌리기는 완료됐으나 잠금 해제 실패(잠금이 남아 있음).
 */
public final class IdentityTransferOperator {

    static final String TOOL_VERSION = "identity-transfer-operator/1";
    public static final int EXIT_COMPLETE = 0;
    public static final int EXIT_INCOMPLETE = 1;
    public static final int EXIT_REFUSED = 2;
    public static final int EXIT_ERROR = 3;
    public static final int EXIT_ROLLBACK_UNLOCK_FAILED = 4;

    static final Pattern REHEARSAL = Pattern.compile("[0-9]{1,4}");
    static final Pattern ACCOUNT = Pattern.compile("[0-9]{12}");
    static final Pattern REGION = Pattern.compile("[a-z]{2}(-[a-z]+)+-[0-9]");
    static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    public enum Env { STAGING, OPERATING }

    public enum Command { CHECK, RECOMPARE, STATUS, LOAD, ROLLBACK, UNLOCK }

    /** 구분과 리허설 번호에서 만든 테이블 이름. 사용자가 이름을 직접 넣지 않는다. */
    public record Names(String identity, String accountStatus, String runStore) {
    }

    /** 명령 인자 파싱 결과. */
    public record Request(Env env, String rehearsal, String awsAccount, String region, Command command,
                          List<String> runIds, String owner, boolean confirmWrite, boolean confirmRollback,
                          boolean confirmProcessEnded) {
    }

    /** 실행 전 거절. 종료 코드 2로 끝나며 네트워크 호출은 하지 않았다. */
    public static final class Refused extends RuntimeException {
        public Refused(String message) {
            super(message);
        }
    }

    /** 외부 자원 접근점. 실제 실행은 {@link #awsDeps()}, 시험은 시험 코드가 채운다. */
    public interface Deps {
        DynamoDbClient dynamo(String region);

        Source openSource();

        EmailIndexKeyer keyer();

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

    /** 인자를 파싱하고 규칙을 검사한다. 네트워크를 쓰지 않는다. */
    public static Request parse(String[] args) {
        List<String> positional = new ArrayList<>();
        java.util.Map<String, String> values = new java.util.HashMap<>();
        Set<String> flags = new HashSet<>();
        Set<String> valueOptions = Set.of("--env", "--rehearsal", "--aws-account", "--region", "--run-ids", "--owner");
        Set<String> flagOptions = Set.of("--confirm-write", "--confirm-rollback", "--confirm-process-ended");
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
        return new Request(e, rehearsal, account, region, command, runIds, owner,
                flags.contains("--confirm-write"), flags.contains("--confirm-rollback"),
                flags.contains("--confirm-process-ended"));
    }

    private static Command commandNamed(String word) {
        return switch (word) {
            case "check" -> Command.CHECK;
            case "recompare" -> Command.RECOMPARE;
            case "status" -> Command.STATUS;
            case "load" -> Command.LOAD;
            case "rollback" -> Command.ROLLBACK;
            case "unlock" -> Command.UNLOCK;
            default -> throw new Refused("알 수 없는 명령이다(check, recompare, status, load, rollback, unlock)");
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
        out.println("테이블 이름: " + names.identity() + " / " + names.accountStatus() + " / " + names.runStore());
        // 클라이언트는 여기서 닫지 않는다. 한 번 실행하고 끝나는 프로세스가 종료와 함께 정리하고, 시험 클라이언트는 호출자가 쥔다.
        try {
            DynamoDbClient dynamo = deps.dynamo(req.region());
            verifyTables(dynamo, names, req, deps);
            return execute(req, names, dynamo, deps, out, err);
        } catch (Refused refused) {
            err.println("거절: " + refused.getMessage());
            return EXIT_REFUSED;
        } catch (RollbackCompletedUnlockFailed failed) {
            out.println("되돌리기 완료, 잠금 남음: 소유자 " + failed.owner());
            if (failed.result() instanceof WholeRollbackReport report) {
                out.println("되돌리기 결과: 지운 계정 " + report.rollback().accountsTargeted()
                        + "건 대상, 완료 " + report.complete());
            }
            err.println(failed.getMessage());
            return EXIT_ROLLBACK_UNLOCK_FAILED;
        } catch (TransferException failed) {
            err.println("오류: " + failed.getMessage());
            return EXIT_ERROR;
        } catch (RuntimeException failed) {
            err.println("오류: " + failed.getClass().getSimpleName() + " (세부 내용은 출력하지 않는다)");
            return EXIT_ERROR;
        }
    }

    /** 첫 읽기 전에 세 테이블의 실제 ARN이 계정·리전·이름과 맞는지 본다. 진행 기록 테이블은 상태 보기에서만 없어도 된다. */
    static void verifyTables(DynamoDbClient dynamo, Names names, Request req, Deps deps) {
        verifyOne(dynamo, names.identity(), req, deps, false);
        verifyOne(dynamo, names.accountStatus(), req, deps, false);
        verifyOne(dynamo, names.runStore(), req, deps, req.command() == Command.STATUS);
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
                Source source = deps.openSource();
                try {
                    RunResult result = runner(deps, source, dynamo, names, store)
                            .run(Options.dryRun(TOOL_VERSION));
                    return report(result, out, "점검");
                } finally {
                    close(source);
                }
            }
            case RECOMPARE -> {
                // 설계 4.4: 원천을 처음부터 끝까지 읽고 대상과 양방향으로 맞춘다. 체크포인트를 읽지도 쓰지도 않는다.
                Source source = deps.openSource();
                try {
                    IdentityFullRecheck.RecheckReport recheck = new IdentityFullRecheck(deps.keyer(), source,
                            new DynamoIdentityTransferTarget(dynamo, names.identity(), names.accountStatus()))
                            .run(IdentityTransferRunner.DEFAULT_PAGE_SIZE);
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
            case LOAD -> {
                Source source = deps.openSource();
                try {
                    RunResult result = runner(deps, source, dynamo, names, store).run(
                            Options.write(TOOL_VERSION, PreloadKind.STAGING, List.of()),
                            id -> out.println("실행 ID: " + id));
                    return report(result, out, "적재");
                } finally {
                    close(source);
                }
            }
            case ROLLBACK -> {
                Source source = deps.openSource();
                try {
                    List<MigratedItem> copies = copiesOf(store, req.runIds());
                    PreloadCheck check = new PreloadCheck(new PreloadCheckReport(false, 0L, 0L, 0L, 0L, 0L, 0L,
                            0L, 0L, 0L, 0L, 0L, 0L, 0L, List.of()), copies, true);
                    WholeRollbackReport report = runner(deps, source, dynamo, names, store)
                            .rollbackAllRuns(req.runIds(), check, source, IdentityTransferRunner.DEFAULT_PAGE_SIZE, true, false);
                    out.println("되돌리기 " + (report.complete() ? "완료" : "미완료") + ": 실행 " + report.runIdCount()
                            + "개, 지운 계정 " + report.rollback().accountsTargeted() + "건");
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
                out.println("잠금 해제: 소유자 " + held.owner() + ", 종류 " + held.kind() + ", 잡은 시각 " + held.acquiredAt());
                return EXIT_COMPLETE;
            }
            default -> throw new Refused("알 수 없는 명령이다");
        }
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

    private static IdentityTransferRunner runner(Deps deps, Source source, DynamoDbClient dynamo, Names names,
                                                 DynamoRunStore store) {
        DynamoIdentityTransferTarget target = new DynamoIdentityTransferTarget(dynamo, names.identity(), names.accountStatus());
        return new IdentityTransferRunner(deps.keyer(), source, target, store);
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

    public static void main(String[] args) {
        System.exit(run(args, awsDeps(System.getenv()), System.out, System.err));
    }
}
