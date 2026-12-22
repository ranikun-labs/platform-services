package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorRevokeResult;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusStoreException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;

import java.io.PrintStream;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Operator revoke: {@code revoke --account-id <uuid> --reason <사유> [--execute]} (RPL-611).
 *
 * <p>Without {@code --execute} it is a confirm mode. It passes the same gates, reads the account row once, prints the
 * account id and its status, and writes nothing. With {@code --execute} it calls
 * {@code AccountStatusCommandService.revokeDevAiByOperator} once. That method owns the decision and the audit write.
 *
 * <p>Gates follow {@link DevAiGrantCommand}: exact argument shape, DynamoDB store mode, trusted SSM target, operator
 * role, STS account, {@code PLATFORM_ENVIRONMENT=dev}, and the account-status feature flag. The reason is checked
 * before any gate and is never printed. The email and the reason do not appear in output.
 *
 * <p>Exit codes: 0 REVOKED (confirm mode: GRANTED, a revoke would apply), 1 FAILED (storage failure), 2 usage or input,
 * 3 denied, 4 NOT_FOUND, 5 ALREADY_REVOKED, 6 NOT_GRANTED, 7 CONFLICT (condition retries exhausted, rerun is safe).
 * An empty value of a Dev AI account (for example before email verification) is also revoked by {@code --execute} and exits 0.
 * Execute-mode 6 means nothing was recorded: another product's account, or an unknown value.
 * Each execute result is also written as one {@code dev_ai_audit} line with a grant-style outcome.
 */
public final class DevAiRevokeCommand {

    public static final String COMMAND = "revoke";
    public static final String FLAG_EXECUTE = "--execute";

    public static final int EXIT_REVOKED = 0;
    public static final int EXIT_FAILED = 1;
    public static final int EXIT_USAGE = 2;
    public static final int EXIT_DENIED = 3;
    public static final int EXIT_NOT_FOUND = 4;
    public static final int EXIT_ALREADY_REVOKED = 5;
    public static final int EXIT_NOT_GRANTED = 6;
    public static final int EXIT_CONFLICT = 7;

    static final String USAGE = "사용법: revoke --account-id <UUID> --reason <사유 1~200자> [--execute]";
    static final String OPERATION = "REVOKE";

    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final CallerIdentityPort caller;
    private final RevokeExecutor executor;
    private final DevAiAuditPort audit;
    private final TrustedParameterSource parameters;
    private final PrintStream out;
    private final PrintStream err;

    public DevAiRevokeCommand(
            CallerIdentityPort caller,
            RevokeExecutor executor,
            DevAiAuditPort audit,
            TrustedParameterSource parameters,
            PrintStream out,
            PrintStream err
    ) {
        this.caller = Objects.requireNonNull(caller);
        this.executor = Objects.requireNonNull(executor);
        this.audit = Objects.requireNonNull(audit);
        this.parameters = Objects.requireNonNull(parameters);
        this.out = Objects.requireNonNull(out);
        this.err = Objects.requireNonNull(err);
    }

    /** @return the process exit code */
    public int run(String[] args, Map<String, String> env) {
        Optional<Parsed> parsed = parse(args);
        if (parsed.isEmpty()) {
            err.println(USAGE);
            return EXIT_USAGE;
        }
        UUID accountId = parsed.get().accountId();
        String reason = parsed.get().reason();
        boolean execute = parsed.get().execute();
        try {
            AccountStatusCommandService.checkReason(reason);
        } catch (IllegalArgumentException invalid) {
            // The message names the rule only. The reason text is never echoed.
            err.println("사유 형식이 올바르지 않습니다. 1~200자이며 @, 제어 문자, 글자 방향 문자를 쓸 수 없습니다.");
            return EXIT_USAGE;
        }

        if (StoreMode.fromEnvironment(env.get(StoreMode.ENV_IDENTITY_STORE)).orElse(null) != StoreMode.DYNAMODB) {
            return deny(accountId, "DENIED_CONFIG", null,
                    StoreMode.ENV_IDENTITY_STORE + "가 dynamodb일 때만 회수합니다. 다른 값은 거부합니다.");
        }

        TrustedDevTarget target;
        try {
            target = TrustedDevTarget.load(parameters, StoreMode.DYNAMODB);
        } catch (ParameterUnavailableException refused) {
            return deny(accountId, "DENIED_CONFIG", null, refused.getMessage());
        } catch (RuntimeException failure) {
            return deny(accountId, "DENIED_CONFIG", null, "SSM 값을 읽지 못해 거부합니다.");
        }

        CallerIdentityPort.CallerIdentity identity;
        try {
            identity = caller.currentCaller();
        } catch (RuntimeException failure) {
            return deny(accountId, "DENIED_PRINCIPAL", null, "실행 주체를 확인하지 못해 거부합니다. 인증 상태를 확인하세요.");
        }
        String verifiedOperator = identity == null || !DevAiAccessService.isValidOperator(identity.arn())
                ? null : identity.arn();
        if (verifiedOperator == null) {
            return deny(accountId, "DENIED_PRINCIPAL", null, "실행 주체 ARN 형식이 올바르지 않아 거부합니다.");
        }
        if (!OperatorRoleArn.matchesAnyTrustedRole(verifiedOperator, target.operatorRoleArns())) {
            return deny(accountId, "DENIED_PRINCIPAL", verifiedOperator, "허용 목록에 없는 실행 주체라서 거부합니다.");
        }
        if (!target.accountId().equals(identity.account())) {
            return deny(accountId, "DENIED_TARGET", verifiedOperator, "STS 계정이 DEV 대상 계정과 달라서 거부합니다.");
        }
        if (!DevAiGrantCommand.ALLOWED_ENVIRONMENT.equals(env.get(DevAiGrantCommand.ENV_ENVIRONMENT))) {
            return deny(accountId, "DENIED_ENVIRONMENT", verifiedOperator,
                    "허용되지 않은 환경(" + DevAiGrantCommand.ENV_ENVIRONMENT + ")이라서 거부합니다. dev에서만 실행합니다.");
        }
        if (!"true".equals(env.get(DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED))) {
            return deny(accountId, "DENIED_FEATURE_OFF", verifiedOperator,
                    DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED + "가 true가 아니라서 거부합니다.");
        }

        if (!execute) {
            return confirm(accountId, verifiedOperator, target);
        }
        return execute(accountId, verifiedOperator, reason, target);
    }

    /**
     * Read-only. Exit 0 means GRANTED (a revoke would change it). 5 means already REVOKED, 6 means no grant record (execute
     * still records the revoke when it is a Dev AI account), 4 means no account row. None of these writes. A target mismatch is denied (3) and audited, as in execute mode.
     */
    private int confirm(UUID accountId, String operator, TrustedDevTarget target) {
        Optional<AccountStatusMirror> row;
        try {
            row = executor.inspect(accountId, target);
        } catch (TargetMismatchException mismatch) {
            return deny(accountId, "DENIED_TARGET", operator, mismatch.getMessage());
        } catch (RuntimeException failure) {
            err.println("상태 확인 실패: " + failure.getClass().getSimpleName() + ". 쓰기는 하지 않았습니다.");
            return EXIT_FAILED;
        }
        if (row.isEmpty()) {
            out.println("결과: NOT_FOUND");
            out.println("확인 모드: 쓰지 않았습니다. 계정 상태 행이 없습니다.");
            return EXIT_NOT_FOUND;
        }
        AccountStatusMirror mirror = row.get();
        out.println("accountId=" + accountId);
        out.println("accountStatus=" + mirror.status().name());
        out.println("devAiGranted=" + mirror.devAiGranted());
        if (mirror.devAiGranted()) {
            out.println("상태: GRANTED. 회수 대상입니다.");
            out.println("확인 모드: 쓰지 않았습니다. 회수하려면 " + FLAG_EXECUTE + "를 붙여 다시 실행하세요.");
            return EXIT_REVOKED;
        }
        if ("REVOKED".equals(mirror.devAiAccess())) {
            out.println("상태: 이미 회수됨. 회수 대상이 아닙니다.");
            out.println("확인 모드: 쓰지 않았습니다.");
            return EXIT_ALREADY_REVOKED;
        }
        if (mirror.devAiAccess() == null) {
            out.println("상태: 부여 기록 없음. Dev AI 가입 계정이면 " + FLAG_EXECUTE
                    + "로 회수를 기록할 수 있고, 이후 이메일 인증을 해도 자격이 생기지 않습니다.");
        } else {
            out.println("상태: 부여 기록 없음(알 수 없는 값). 회수 대상이 아닙니다.");
        }
        out.println("확인 모드: 쓰지 않았습니다.");
        return EXIT_NOT_GRANTED;
    }

    private int execute(UUID accountId, String operator, String reason, TrustedDevTarget target) {
        OperatorRevokeResult result;
        try {
            result = executor.revoke(accountId, operator, reason, target);
        } catch (TargetMismatchException mismatch) {
            return deny(accountId, "DENIED_TARGET", operator, mismatch.getMessage());
        } catch (AccountStatusMirrorConflictException conflict) {
            audit.record(OPERATION, accountId, "CONFLICT", operator);
            err.println("경합으로 실패했습니다. 쓰기는 성립하지 않았습니다. 같은 명령을 다시 실행해도 안전합니다.");
            return EXIT_CONFLICT;
        } catch (RuntimeException failure) {
            audit.record(OPERATION, accountId, "FAILED", operator);
            err.println("실행 실패: " + failure.getClass().getSimpleName() + ". 감사 기록과 상태를 확인하세요.");
            return EXIT_FAILED;
        }
        out.println("결과: " + result.name());
        audit.record(OPERATION, accountId, auditOutcome(result), operator);
        return switch (result) {
            case REVOKED -> EXIT_REVOKED;
            case ALREADY_REVOKED -> EXIT_ALREADY_REVOKED;
            case NOT_GRANTED -> EXIT_NOT_GRANTED;
            case NOT_FOUND -> EXIT_NOT_FOUND;
        };
    }

    /** Grant-style outcome words for the dev_ai_audit line. The reason and the email are never part of it. */
    private static String auditOutcome(OperatorRevokeResult result) {
        return switch (result) {
            case REVOKED -> "COMPLETED";
            case ALREADY_REVOKED -> "NO_OP";
            case NOT_GRANTED -> "NOT_GRANTED";
            case NOT_FOUND -> "NOT_FOUND";
        };
    }

    private int deny(UUID accountId, String outcome, String operator, String reason) {
        audit.record(OPERATION, accountId, outcome, operator);
        err.println(reason);
        return EXIT_DENIED;
    }

    private record Parsed(UUID accountId, String reason, boolean execute) {
    }

    /** {@code revoke --account-id <uuid> --reason <text>} with an optional trailing {@code --execute}. */
    static Optional<Parsed> parse(String[] args) {
        if (args == null || (args.length != 5 && args.length != 6)) {
            return Optional.empty();
        }
        if (!COMMAND.equals(args[0]) || !"--account-id".equals(args[1]) || !"--reason".equals(args[3])) {
            return Optional.empty();
        }
        if (!UUID_TEXT.matcher(args[2]).matches()) {
            return Optional.empty();
        }
        boolean execute;
        if (args.length == 6) {
            if (!FLAG_EXECUTE.equals(args[5])) {
                return Optional.empty();
            }
            execute = true;
        } else {
            execute = false;
        }
        return Optional.of(new Parsed(UUID.fromString(args[2]), args[4], execute));
    }
}
