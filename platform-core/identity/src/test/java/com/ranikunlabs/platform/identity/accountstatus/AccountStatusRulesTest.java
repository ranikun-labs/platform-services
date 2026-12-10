package com.ranikunlabs.platform.identity.accountstatus;

import com.ranikunlabs.platform.identity.core.AccountStatus;
import com.ranikunlabs.platform.identity.core.AccountStatusRules;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;

class AccountStatusRulesTest {

    @ParameterizedTest
    @EnumSource(value = AccountStatus.class, names = "ACTIVE", mode = EnumSource.Mode.EXCLUDE)
    void everyStatusOtherThanActiveDeniesAuthentication(AccountStatus status) {
        assertThat(AccountStatusRules.allowsAuthentication(status)).isFalse();
    }

    @Test
    void onlyExactlyActiveAllowsAuthentication() {
        assertThat(AccountStatusRules.allowsAuthentication(AccountStatus.ACTIVE)).isTrue();
        assertThat(AccountStatusRules.allowsAuthentication(null)).isFalse();
    }

    @Test
    void onlyBlockAndUnblockTransitionsAreOpen() {
        for (AccountStatus from : AccountStatus.values()) {
            for (AccountStatus to : AccountStatus.values()) {
                boolean expected = (from == AccountStatus.ACTIVE && to == AccountStatus.SUSPENDED)
                        || (from == AccountStatus.SUSPENDED && to == AccountStatus.ACTIVE);
                assertThat(AccountStatusRules.isAllowedTransition(from, to))
                        .as("%s -> %s", from, to)
                        .isEqualTo(expected);
            }
        }
    }

    @Test
    void withdrawnHasNoTransitionPathAndNullIsDenied() {
        assertThat(AccountStatusRules.isAllowedTransition(AccountStatus.ACTIVE, AccountStatus.WITHDRAWN)).isFalse();
        assertThat(AccountStatusRules.isAllowedTransition(AccountStatus.SUSPENDED, AccountStatus.WITHDRAWN)).isFalse();
        assertThat(AccountStatusRules.isAllowedTransition(null, AccountStatus.ACTIVE)).isFalse();
    }
}
