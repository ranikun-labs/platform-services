package com.ranikunlabs.platform.devaigrant;

import com.ranikunlabs.platform.identity.application.accountstatus.DevAiAccessService;

import java.util.Map;
import java.util.Objects;

/**
 * The gates shared by the DynamoDB-mode operator commands ({@link DevAiRevokeCommand}, {@link DevAiStatusCommand}):
 * DynamoDB store mode, trusted SSM target, operator role, STS account, {@code PLATFORM_ENVIRONMENT=dev}, and the
 * account-status feature flag, in this order. It reads no account data and writes nothing.
 */
final class OperatorGate {

    /** Either a verified operator and target, or a denial with its audit outcome and message. */
    record Decision(String operator, TrustedDevTarget target, String deniedOutcome, String message) {

        boolean denied() {
            return deniedOutcome != null;
        }
    }

    private final CallerIdentityPort caller;
    private final TrustedParameterSource parameters;

    OperatorGate(CallerIdentityPort caller, TrustedParameterSource parameters) {
        this.caller = Objects.requireNonNull(caller);
        this.parameters = Objects.requireNonNull(parameters);
    }

    Decision check(Map<String, String> env) {
        if (StoreMode.fromEnvironment(env.get(StoreMode.ENV_IDENTITY_STORE)).orElse(null) != StoreMode.DYNAMODB) {
            return deny("DENIED_CONFIG", null,
                    StoreMode.ENV_IDENTITY_STORE + "가 dynamodb일 때만 실행합니다. 다른 값은 거부합니다.");
        }

        TrustedDevTarget target;
        try {
            target = TrustedDevTarget.load(parameters, StoreMode.DYNAMODB);
        } catch (ParameterUnavailableException refused) {
            return deny("DENIED_CONFIG", null, refused.getMessage());
        } catch (RuntimeException failure) {
            return deny("DENIED_CONFIG", null, "SSM 값을 읽지 못해 거부합니다.");
        }

        CallerIdentityPort.CallerIdentity identity;
        try {
            identity = caller.currentCaller();
        } catch (RuntimeException failure) {
            return deny("DENIED_PRINCIPAL", null, "실행 주체를 확인하지 못해 거부합니다. 인증 상태를 확인하세요.");
        }
        String operator = identity == null || !DevAiAccessService.isValidOperator(identity.arn()) ? null : identity.arn();
        if (operator == null) {
            return deny("DENIED_PRINCIPAL", null, "실행 주체 ARN 형식이 올바르지 않아 거부합니다.");
        }
        if (!OperatorRoleArn.matchesAnyTrustedRole(operator, target.operatorRoleArns())) {
            return deny("DENIED_PRINCIPAL", operator, "허용 목록에 없는 실행 주체라서 거부합니다.");
        }
        if (!target.accountId().equals(identity.account())) {
            return deny("DENIED_TARGET", operator, "STS 계정이 DEV 대상 계정과 달라서 거부합니다.");
        }
        if (!DevAiGrantCommand.ALLOWED_ENVIRONMENT.equals(env.get(DevAiGrantCommand.ENV_ENVIRONMENT))) {
            return deny("DENIED_ENVIRONMENT", operator,
                    "허용되지 않은 환경(" + DevAiGrantCommand.ENV_ENVIRONMENT + ")이라서 거부합니다. dev에서만 실행합니다.");
        }
        if (!"true".equals(env.get(DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED))) {
            return deny("DENIED_FEATURE_OFF", operator,
                    DevAiGrantCommand.ENV_ACCOUNT_STATUS_ENABLED + "가 true가 아니라서 거부합니다.");
        }
        return new Decision(operator, target, null, null);
    }

    private static Decision deny(String outcome, String operator, String message) {
        return new Decision(operator, null, outcome, message);
    }
}
