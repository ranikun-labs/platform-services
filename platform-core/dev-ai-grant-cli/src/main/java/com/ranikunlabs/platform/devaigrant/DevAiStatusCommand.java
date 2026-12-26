package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusCommand;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.OperatorStatusResult;
import com.ranikunlabs.platform.identity.application.accountstatus.AccountStatusCommandService.RestoredWithdrawal;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirrorConflictException;
import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;

import java.io.PrintStream;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Operator account status change (RPL-626):
 * {@code suspend|unsuspend|withdraw --account-id <uuid> --reason <사유> [--execute [--version <n>]]}.
 *
 * <p>Works like {@link DevAiRevokeCommand}: same gates, confirm mode by default (one read, no write), and only
 * {@code --execute} writes, through {@code AccountStatusCommandService.changeStatusByOperator}. {@code withdraw} cannot be
 * undone, so its execute form also needs the version printed by confirm mode. The reason is never printed.
 *
 * <p>After a backup restore, {@code withdraw} also takes {@code --restored --ticket <접수 번호> --withdrawn-at <epoch 초>} at the
 * end, all three or none, and writes the first withdrawal time from the erasure ledger instead of the current time.
 *
 * <p>Exit codes: 0 changed (confirm mode: a change would apply), 1 storage failure (rerun is safe), 2 usage or input,
 * 3 denied, 4 no account row, 5 already in the target state, 6 not allowed from this state or not a Dev AI account,
 * 7 conflict or the version changed since confirm mode.
 */
public final class DevAiStatusCommand {

    public static final int EXIT_CHANGED = 0;
    public static final int EXIT_FAILED = 1;
    public static final int EXIT_USAGE = 2;
    public static final int EXIT_DENIED = 3;
    public static final int EXIT_NOT_FOUND = 4;
    public static final int EXIT_ALREADY_DONE = 5;
    public static final int EXIT_NOT_ALLOWED = 6;
    public static final int EXIT_CONFLICT = 7;

    static final String USAGE = """
            사용법: suspend|unsuspend --account-id <UUID> --reason <사유 1~200자> [--execute]
                    withdraw --account-id <UUID> --reason <사유 1~200자> [--execute --version <확인 모드에서 본 version>]
                    백업 복원 뒤에만: withdraw ... --restored --ticket <DSR-YYYYMMDD-NNNN> --withdrawn-at <대장의 처음 withdrawn_at>""";

    private static final Map<String, OperatorStatusCommand> COMMANDS = Map.of(
            "suspend", OperatorStatusCommand.SUSPEND,
            "unsuspend", OperatorStatusCommand.UNSUSPEND,
            "withdraw", OperatorStatusCommand.WITHDRAW);
    private static final Pattern VERSION_TEXT = Pattern.compile("[0-9]{1,18}");
    private static final Pattern EPOCH_SECONDS = Pattern.compile("[1-9][0-9]{9}");

    private final OperatorGate gate;
    private final StatusExecutor executor;
    private final DevAiAuditPort audit;
    private final PrintStream out;
    private final PrintStream err;

    public DevAiStatusCommand(
            CallerIdentityPort caller,
            StatusExecutor executor,
            DevAiAuditPort audit,
            TrustedParameterSource parameters,
            PrintStream out,
            PrintStream err
    ) {
        this.gate = new OperatorGate(caller, parameters);
        this.executor = Objects.requireNonNull(executor);
        this.audit = Objects.requireNonNull(audit);
        this.out = Objects.requireNonNull(out);
        this.err = Objects.requireNonNull(err);
    }

    public static boolean handles(String command) {
        return COMMANDS.containsKey(command);
    }

    /** @return the process exit code */
    public int run(String[] args, Map<String, String> env) {
        Optional<Parsed> parsed = parse(args);
        if (parsed.isEmpty()) {
            err.println(USAGE);
            return EXIT_USAGE;
        }
        Parsed request = parsed.get();
        try {
            AccountStatusCommandService.checkReason(request.reason());
        } catch (IllegalArgumentException invalid) {
            err.println("사유 형식이 올바르지 않습니다. 1~200자이며 @, 제어 문자, 글자 방향 문자를 쓸 수 없습니다.");
            return EXIT_USAGE;
        }
        if (request.restored() != null && !request.restored().withdrawnAt().isBefore(Instant.now())) {
            err.println("--withdrawn-at은 지난 시각이어야 합니다.");
            return EXIT_USAGE;
        }
        OperatorGate.Decision decision = gate.check(env);
        if (decision.denied()) {
            return deny(request, decision.deniedOutcome(), decision.operator(), decision.message());
        }
        return request.execute()
                ? execute(request, decision.operator(), decision.target())
                : confirm(request, decision.operator(), decision.target());
    }

    private int confirm(Parsed request, String operator, TrustedDevTarget target) {
        Optional<AccountStatusMirror> row;
        try {
            row = executor.inspect(request.accountId(), target);
        } catch (TargetMismatchException mismatch) {
            return deny(request, "DENIED_TARGET", operator, mismatch.getMessage());
        } catch (RuntimeException failure) {
            err.println("상태 확인 실패: " + failure.getClass().getSimpleName() + ". 쓰기는 하지 않았습니다.");
            return EXIT_FAILED;
        }
        out.println("확인 모드: 쓰지 않았습니다.");
        if (row.isEmpty()) {
            out.println("결과: NOT_FOUND");
            return EXIT_NOT_FOUND;
        }
        OperatorStatusResult expected = request.command().judge(row.get().status());
        out.println("accountId=" + request.accountId());
        out.println("accountStatus=" + row.get().status().name());
        out.println("devAiGranted=" + row.get().devAiGranted());
        out.println("version=" + row.get().version());
        if (expected == OperatorStatusResult.CHANGED) {
            out.println("변경할 수 있습니다. 실행하려면 --execute를 붙이세요.");
            if (request.restored() != null) {
                out.println("복원 재적용: 탈퇴 시각을 " + request.restored().withdrawnAt() + "(UTC)로 씁니다. 대장의 처음 값과 같은지 확인하세요.");
            }
            if (request.command() == OperatorStatusCommand.WITHDRAW) {
                out.println("탈퇴 처리는 되돌릴 수 없습니다. 실행할 때 --execute --version " + row.get().version() + "을 붙이세요.");
            }
        } else {
            out.println("결과: " + expected.name());
        }
        return exitCode(expected);
    }

    private int execute(Parsed request, String operator, TrustedDevTarget target) {
        String operation = request.operation();
        OperatorStatusResult result;
        try {
            result = executor.changeStatus(
                    request.accountId(), request.command(), operator, request.reason(), request.version(),
                    request.restored(), target);
        } catch (TargetMismatchException mismatch) {
            return deny(request, "DENIED_TARGET", operator, mismatch.getMessage());
        } catch (AccountStatusMirrorConflictException conflict) {
            audit.record(operation, request.accountId(), "CONFLICT", operator);
            err.println("경합으로 실패했습니다. 쓰기는 성립하지 않았습니다. 확인 모드부터 다시 실행하세요.");
            return EXIT_CONFLICT;
        } catch (RuntimeException failure) {
            audit.record(operation, request.accountId(), "FAILED", operator);
            err.println("실행 실패: " + failure.getClass().getSimpleName()
                    + ". 결과를 모를 수 있습니다. 같은 명령을 다시 실행해 확인하세요.");
            return EXIT_FAILED;
        }
        out.println("결과: " + result.name());
        audit.record(operation, request.accountId(), switch (result) {
            case CHANGED -> "COMPLETED";
            case ALREADY_DONE -> "NO_OP";
            default -> result.name();
        }, operator);
        return exitCode(result);
    }

    private static int exitCode(OperatorStatusResult result) {
        return switch (result) {
            case CHANGED -> EXIT_CHANGED;
            case ALREADY_DONE -> EXIT_ALREADY_DONE;
            case NOT_ALLOWED -> EXIT_NOT_ALLOWED;
            case NOT_FOUND -> EXIT_NOT_FOUND;
            case VERSION_CHANGED -> EXIT_CONFLICT;
        };
    }

    private int deny(Parsed request, String outcome, String operator, String message) {
        audit.record(request.operation(), request.accountId(), outcome, operator);
        err.println(message);
        return EXIT_DENIED;
    }

    private record Parsed(OperatorStatusCommand command, UUID accountId, String reason, boolean execute, Long version,
                          RestoredWithdrawal restored) {

        String operation() {
            return restored == null ? command.name() : command.name() + "_RESTORED";
        }
    }

    static Optional<Parsed> parse(String[] args) {
        if (args == null || args.length < 5 || !handles(args[0])
                || !"--account-id".equals(args[1]) || !DevAiRevokeCommand.UUID_TEXT.matcher(args[2]).matches()
                || !"--reason".equals(args[3])) {
            return Optional.empty();
        }
        OperatorStatusCommand command = COMMANDS.get(args[0]);
        UUID accountId = UUID.fromString(args[2]);
        RestoredWithdrawal restored = null;
        int tail = args.length - 5;
        if (command == OperatorStatusCommand.WITHDRAW && tail >= 5 && "--restored".equals(args[tail])) {
            if (!"--ticket".equals(args[tail + 1]) || !"--withdrawn-at".equals(args[tail + 3])
                    || !EPOCH_SECONDS.matcher(args[tail + 4]).matches()) {
                return Optional.empty();
            }
            try {
                restored = new RestoredWithdrawal(args[tail + 2], Instant.ofEpochSecond(Long.parseLong(args[tail + 4])));
            } catch (IllegalArgumentException badTicket) {
                return Optional.empty();
            }
            args = Arrays.copyOf(args, tail);
        }
        if (args.length == 5) {
            return Optional.of(new Parsed(command, accountId, args[4], false, null, restored));
        }
        if (!DevAiRevokeCommand.FLAG_EXECUTE.equals(args[5])) {
            return Optional.empty();
        }
        if (command != OperatorStatusCommand.WITHDRAW) {
            return args.length == 6 ? Optional.of(new Parsed(command, accountId, args[4], true, null, null)) : Optional.empty();
        }
        if (args.length != 8 || !"--version".equals(args[6]) || !VERSION_TEXT.matcher(args[7]).matches()) {
            return Optional.empty();
        }
        return Optional.of(new Parsed(command, accountId, args[4], true, Long.parseLong(args[7]), restored));
    }
}
