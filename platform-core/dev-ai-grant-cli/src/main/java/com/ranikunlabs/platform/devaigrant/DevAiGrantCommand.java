package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService.GrantResult;
import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;

import java.io.PrintStream;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The whole operator command: {@code grant --account-id <uuid>}. The order is fixed and fail-closed.
 *
 * <ol>
 *   <li>Argument check. Exactly one canonical UUID. No other operation exists.</li>
 *   <li>Trusted values. The seven SSM values are read first. Any read failure, missing value, or blank value is
 *       {@code DENIED_CONFIG}, and no STS call or grant follows.</li>
 *   <li>Principal check. The caller's ARN comes from {@link CallerIdentityPort}. It must match the operator role
 *       read from SSM. Environment variables cannot add a role.</li>
 *   <li>Account check. The STS account must be the trusted DEV account read from SSM.</li>
 *   <li>Environment label. {@code PLATFORM_ENVIRONMENT} must be exactly {@code dev}. This is a guard against
 *       accidental runs only. The real boundary is the target check in {@link SpringGrantExecutor}.</li>
 *   <li>Feature check. {@code PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED} must be {@code true}.</li>
 *   <li>Grant. The Aurora and DynamoDB targets are checked before the only write, {@link DevAiAccessService#grant}.
 *       Exit 0 only for COMPLETED or NO_OP.</li>
 * </ol>
 *
 * <p>Each denial after the account id is valid writes one audit line with the outcome {@code DENIED_*}. The
 * operator field is the verified ARN when it is known, and {@code -} otherwise. The account id and any secret are
 * never printed.
 */
public final class DevAiGrantCommand {

    public static final String ENV_ENVIRONMENT = "PLATFORM_ENVIRONMENT";
    public static final String ENV_ACCOUNT_STATUS_ENABLED = "PLATFORM_IDENTITY_ACCOUNT_STATUS_ENABLED";
    /** The only environment label this CLI accepts. Everything else is refused, including prod (fail-closed). */
    public static final String ALLOWED_ENVIRONMENT = "dev";

    public static final int EXIT_OK = 0;
    public static final int EXIT_NOT_GRANTED = 1;
    public static final int EXIT_USAGE = 2;
    public static final int EXIT_DENIED = 3;

    static final String USAGE = "사용법: grant --account-id <UUID>";

    private static final String OPERATION = "GRANT";
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final String ASSUMED_ROLE_MARKER = ":assumed-role/";

    private final CallerIdentityPort caller;
    private final GrantExecutor executor;
    private final DevAiAuditPort audit;
    private final TrustedParameterSource parameters;
    private final PrintStream out;
    private final PrintStream err;

    public DevAiGrantCommand(
            CallerIdentityPort caller,
            GrantExecutor executor,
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
        Optional<UUID> parsed = parseAccountId(args);
        if (parsed.isEmpty()) {
            err.println(USAGE);
            return EXIT_USAGE;
        }
        UUID accountId = parsed.get();

        TrustedDevTarget target;
        try {
            target = TrustedDevTarget.load(parameters);
        } catch (ParameterUnavailableException refused) {
            return deny(accountId, "DENIED_CONFIG", null, refused.getMessage());
        } catch (RuntimeException failure) {
            return deny(accountId, "DENIED_CONFIG", null, "SSM 값을 읽지 못해 거부합니다.");
        }

        CallerIdentityPort.CallerIdentity identity;
        try {
            identity = caller.currentCaller();
        } catch (RuntimeException failure) {
            return deny(accountId, "DENIED_PRINCIPAL", null,
                    "실행 주체를 확인하지 못해 거부합니다. 인증 상태를 확인하세요.");
        }
        String verifiedOperator = identity == null || !DevAiAccessService.isValidOperator(identity.arn())
                ? null : identity.arn();
        if (verifiedOperator == null) {
            return deny(accountId, "DENIED_PRINCIPAL", null, "실행 주체 ARN 형식이 올바르지 않아 거부합니다.");
        }

        if (!target.operatorRoleArns().contains(roleLevel(verifiedOperator))) {
            return deny(accountId, "DENIED_PRINCIPAL", verifiedOperator,
                    "허용 목록에 없는 실행 주체라서 거부합니다.");
        }
        if (!target.accountId().equals(identity.account())) {
            return deny(accountId, "DENIED_TARGET", verifiedOperator,
                    "STS 계정이 DEV 대상 계정과 달라서 거부합니다.");
        }

        if (!ALLOWED_ENVIRONMENT.equals(env.get(ENV_ENVIRONMENT))) {
            return deny(accountId, "DENIED_ENVIRONMENT", verifiedOperator,
                    "허용되지 않은 환경(" + ENV_ENVIRONMENT + ")이라서 거부합니다. dev에서만 실행합니다.");
        }
        if (!"true".equals(env.get(ENV_ACCOUNT_STATUS_ENABLED))) {
            return deny(accountId, "DENIED_FEATURE_OFF", verifiedOperator,
                    ENV_ACCOUNT_STATUS_ENABLED + "가 true가 아니라서 거부합니다.");
        }

        GrantResult result;
        try {
            result = executor.grant(accountId, verifiedOperator, target);
        } catch (TargetMismatchException mismatch) {
            // Thrown before any write, when a connection setting is not the trusted DEV target.
            return deny(accountId, "DENIED_TARGET", verifiedOperator, mismatch.getMessage());
        } catch (RuntimeException failure) {
            // The service already audited FAILED for phase-1 failures. Report only the exception type.
            err.println("실행 실패: " + failure.getClass().getSimpleName() + ". 감사 기록을 확인하세요.");
            return EXIT_NOT_GRANTED;
        }
        out.println("결과: " + result.name());
        boolean granted = result == GrantResult.COMPLETED || result == GrantResult.NO_OP;
        if (!granted) {
            err.println("GRANTED로 보고하지 않습니다.");
            if (result == GrantResult.REFUSED_MIRROR_ONLY_GRANTED) {
                // Re-running cannot help here: the same mismatch is refused again. Only the mismatch review resolves it.
                err.println("사본만 GRANTED인 상태 불일치라 쓰기 없이 거부했습니다. 같은 명령을 재실행하지 말고 재조정 경보를 확인하세요.");
            } else {
                err.println("재조정 경보를 확인하고 같은 명령을 1회 재실행하세요.");
            }
        }
        return granted ? EXIT_OK : EXIT_NOT_GRANTED;
    }

    private int deny(UUID accountId, String outcome, String operator, String reason) {
        audit.record(OPERATION, accountId, outcome, operator);
        err.println(reason);
        return EXIT_DENIED;
    }

    static Optional<UUID> parseAccountId(String[] args) {
        if (args == null || args.length != 3 || !"grant".equals(args[0]) || !"--account-id".equals(args[1])) {
            return Optional.empty();
        }
        String text = args[2];
        if (!UUID_TEXT.matcher(text).matches()) {
            return Optional.empty();
        }
        return Optional.of(UUID.fromString(text));
    }

    /**
     * Assumed-role sessions have a different session name on each login. The allowlist matches the role, and the
     * audit line keeps the full verified ARN. For any other ARN the value is returned unchanged.
     */
    static String roleLevel(String arn) {
        int marker = arn.indexOf(ASSUMED_ROLE_MARKER);
        if (marker < 0) {
            return arn;
        }
        int lastSlash = arn.lastIndexOf('/');
        if (lastSlash <= marker + ASSUMED_ROLE_MARKER.length() - 1) {
            return arn;
        }
        return arn.substring(0, lastSlash);
    }
}
