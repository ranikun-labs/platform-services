package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;
import com.ranikunlabs.platform.identity.application.port.accountstatus.AccountStatusMirror;
import com.ranikunlabs.platform.identity.application.port.accountstatus.DevAiAuditPort;
import com.ranikunlabs.platform.identity.core.DevAiEmail;

import java.io.PrintStream;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-only operator lookup: {@code find-account --email <이메일>} (RPL-537). It finds the accountId of an email and
 * shows its status: account status, whether Dev AI access is GRANTED, and whether the email is verified.
 *
 * <p>It writes nothing. The email is hashed with the same HMAC index key as the service (no plain-text index).
 * The output is only the accountId and status lines. The email, the HMAC key, and any token are never printed.
 * The gates match {@link DevAiGrantCommand}: the fixed SSM target (DynamoDB mode), the operator role, the STS account,
 * and {@code PLATFORM_ENVIRONMENT=dev}. A successful lookup is audited with the accountRef only.
 *
 * <p>Exit codes: 0 found, 1 lookup failed, 2 usage, 3 denied (gate or configuration), 4 not found.
 */
public final class DevAiAccountLookupCommand {

    public static final String COMMAND = "find-account";
    public static final String ENV_EMAIL_KEY_SECRET_ID = "PLATFORM_IDENTITY_DEVAIAUTH_EMAILKEYSECRETID";
    public static final String ENV_EMAIL_KEY_ID = "PLATFORM_IDENTITY_DEVAIAUTH_EMAILKEYID";

    public static final int EXIT_OK = 0;
    public static final int EXIT_FAILED = 1;
    public static final int EXIT_USAGE = 2;
    public static final int EXIT_DENIED = 3;
    public static final int EXIT_NOT_FOUND = 4;

    static final String USAGE = "사용법: find-account --email <이메일>";
    static final String OPERATION = "LOOKUP";

    /** Read-only lookup port. The production one reads DynamoDB; tests pass a fake. */
    public interface Port extends AutoCloseable {
        /** The EMAIL# lock for the normalized email, or empty when no account holds it. */
        Optional<EmailLock> findEmailLock(String normalizedEmail);

        /** The account-status copy, or empty when the account has no status row. */
        Optional<AccountStatusMirror> readStatus(UUID accountId);

        @Override
        void close();
    }

    /** accountId of the lock holder, and whether the email is verified (the lock carries {@code verifiedAt}). */
    public record EmailLock(UUID accountId, boolean verified) {
    }

    /** Opens the port after every gate has passed. Clients are created here, not before the gates. */
    public interface PortFactory {
        Port open(TrustedDevTarget target, String emailKeySecretId, String emailKeyId);
    }

    private final CallerIdentityPort caller;
    private final TrustedParameterSource parameters;
    private final DevAiAuditPort audit;
    private final PortFactory factory;
    private final PrintStream out;
    private final PrintStream err;

    public DevAiAccountLookupCommand(
            CallerIdentityPort caller,
            TrustedParameterSource parameters,
            DevAiAuditPort audit,
            PortFactory factory,
            PrintStream out,
            PrintStream err
    ) {
        this.caller = Objects.requireNonNull(caller);
        this.parameters = Objects.requireNonNull(parameters);
        this.audit = Objects.requireNonNull(audit);
        this.factory = Objects.requireNonNull(factory);
        this.out = Objects.requireNonNull(out);
        this.err = Objects.requireNonNull(err);
    }

    /** @return the process exit code */
    public int run(String[] args, Map<String, String> env) {
        Optional<String> email = parseEmail(args);
        if (email.isEmpty()) {
            err.println(USAGE);
            return EXIT_USAGE;
        }

        if (!"dev".equals(env.get(DevAiGrantCommand.ENV_ENVIRONMENT))) {
            return deny("허용되지 않은 환경(" + DevAiGrantCommand.ENV_ENVIRONMENT + ")이라서 거부합니다. dev에서만 실행합니다.");
        }

        String emailKeySecretId = env.get(ENV_EMAIL_KEY_SECRET_ID);
        String emailKeyId = env.get(ENV_EMAIL_KEY_ID);
        if (isBlank(emailKeySecretId) || isBlank(emailKeyId)) {
            return deny(ENV_EMAIL_KEY_SECRET_ID + " 또는 " + ENV_EMAIL_KEY_ID + "가 없어서 거부합니다.");
        }

        TrustedDevTarget target;
        try {
            target = TrustedDevTarget.load(parameters, StoreMode.DYNAMODB);
        } catch (ParameterUnavailableException refused) {
            return deny(refused.getMessage());
        } catch (RuntimeException failure) {
            return deny("SSM 값을 읽지 못해 거부합니다.");
        }
        if (!TrustedAwsEndpoints.REGION.id().equals(target.region())) {
            return deny("SSM 리전이 고정 리전과 달라서 거부합니다.");
        }

        CallerIdentityPort.CallerIdentity identity;
        try {
            identity = caller.currentCaller();
        } catch (RuntimeException failure) {
            return deny("실행 주체를 확인하지 못해 거부합니다. 인증 상태를 확인하세요.");
        }
        if (identity == null || !DevAiAccessService.isValidOperator(identity.arn())) {
            return deny("실행 주체 ARN 형식이 올바르지 않아 거부합니다.");
        }
        if (!OperatorRoleArn.matchesAnyTrustedRole(identity.arn(), target.operatorRoleArns())) {
            return deny("허용 목록에 없는 실행 주체라서 거부합니다.");
        }
        if (!target.accountId().equals(identity.account())) {
            return deny("STS 계정이 DEV 대상 계정과 달라서 거부합니다.");
        }
        String operator = identity.arn();

        Port port;
        try {
            port = factory.open(target, emailKeySecretId, emailKeyId);
        } catch (RuntimeException failure) {
            err.println("조회 준비에 실패했습니다: " + failure.getClass().getSimpleName());
            return EXIT_FAILED;
        }
        try (port) {
            Optional<EmailLock> lock = port.findEmailLock(email.get());
            if (lock.isEmpty()) {
                out.println("결과: NOT_FOUND");
                // 색인 키가 서비스와 다르면 계정이 있어도 여기서 없음으로 나온다.
                out.println("확인: 이메일 색인 키(" + ENV_EMAIL_KEY_SECRET_ID + ", " + ENV_EMAIL_KEY_ID
                        + ")가 서비스 설정과 다르면 계정이 있어도 없음으로 나올 수 있다.");
                return EXIT_NOT_FOUND;
            }
            UUID accountId = lock.get().accountId();
            Optional<AccountStatusMirror> status = port.readStatus(accountId);
            audit.record(OPERATION, accountId, "FOUND", operator);
            out.println("accountId=" + accountId);
            out.println("accountStatus=" + status.map(mirror -> mirror.status().name()).orElse("none"));
            out.println("devAiGranted=" + status.map(AccountStatusMirror::devAiGranted).orElse(false));
            out.println("emailVerified=" + lock.get().verified());
            return EXIT_OK;
        } catch (RuntimeException failure) {
            // Report only the exception type. The message can carry a table or key detail, so it is not printed.
            err.println("조회 실패: " + failure.getClass().getSimpleName() + ". 이메일과 키 값은 출력하지 않습니다.");
            return EXIT_FAILED;
        }
    }

    private int deny(String reason) {
        err.println(reason);
        return EXIT_DENIED;
    }

    /** Exactly {@code find-account --email <value>}. The value is normalized here and never echoed back. */
    static Optional<String> parseEmail(String[] args) {
        if (args == null || args.length != 3 || !COMMAND.equals(args[0]) || !"--email".equals(args[1])) {
            return Optional.empty();
        }
        return DevAiEmail.normalize(args[2]);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
