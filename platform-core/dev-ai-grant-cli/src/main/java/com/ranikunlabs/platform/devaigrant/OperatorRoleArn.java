package com.ranikunlabs.platform.devaigrant;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses the two ARN shapes that the operator check compares (RPL-447).
 *
 * <ul>
 *   <li>SSM value: {@code arn:<partition>:iam::<acct>:role/<path/>RoleName}. The path may be empty or nested.</li>
 *   <li>Caller: {@code arn:<partition>:sts::<acct>:assumed-role/RoleName/<session>}. An assumed-role ARN has no path.</li>
 * </ul>
 *
 * <p>Two ARNs match only when partition, account, and RoleName are all equal. The role path is ignored on the SSM side.
 * The session name cannot contain {@code /}, so a session name cannot move the role name. Every other shape is
 * rejected: an IAM user, a federated user, another service, or a malformed value.
 */
record OperatorRoleArn(String partition, String account, String roleName) {

    private static final String NAME = "[A-Za-z0-9_+=,.@-]{1,64}";
    private static final Pattern IAM_ROLE = Pattern.compile(
            "arn:(aws(?:-[a-z]+)*):iam::([0-9]{12}):role/(?:" + NAME + "/)*(" + NAME + ")");
    private static final Pattern ASSUMED_ROLE = Pattern.compile(
            "arn:(aws(?:-[a-z]+)*):sts::([0-9]{12}):assumed-role/(" + NAME + ")/(" + NAME + ")");

    /** Parses an SSM operator role value. Empty for anything that is not an IAM role ARN. */
    static Optional<OperatorRoleArn> ofIamRole(String arn) {
        return parse(IAM_ROLE, arn);
    }

    /** Parses a verified caller ARN. Empty for anything that is not an assumed-role session ARN. */
    static Optional<OperatorRoleArn> ofAssumedRoleSession(String arn) {
        return parse(ASSUMED_ROLE, arn);
    }

    /** True when the caller's assumed role is the same role as one of the trusted SSM role ARNs. */
    static boolean matchesAnyTrustedRole(String callerArn, Set<String> trustedRoleArns) {
        Optional<OperatorRoleArn> caller = ofAssumedRoleSession(callerArn);
        if (caller.isEmpty()) {
            return false;
        }
        return trustedRoleArns.stream()
                .map(OperatorRoleArn::ofIamRole)
                .flatMap(Optional::stream)
                .anyMatch(caller.get()::equals);
    }

    private static Optional<OperatorRoleArn> parse(Pattern pattern, String arn) {
        if (arn == null) {
            return Optional.empty();
        }
        Matcher matcher = pattern.matcher(arn);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        // The assumed-role pattern has the session group at index 4, which is not part of the identity.
        return Optional.of(new OperatorRoleArn(matcher.group(1), matcher.group(2), matcher.group(3)));
    }
}
