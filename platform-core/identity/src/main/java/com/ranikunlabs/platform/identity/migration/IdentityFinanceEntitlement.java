package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;

import java.util.UUID;

/**
 * Finance 이용 자격 이관 규칙(RPL-565 G-7, 계약 문서 §3.19).
 *
 * <p>원천 {@code external_identities}의 {@code provider = 'finance-reference'} 행은 외부 로그인이 아니라 Finance 이용 자격이다.
 * 항목 모양은 회원 서비스 코드가 정본이다({@code DynamoFinanceEntitlementGrantAdapter}, {@code DynamoFinanceEnrollmentAdapter}).
 *
 * <p>회수 판정은 {@link RevocationSource}로만 받는다. 기본 판정은 {@link Verdict#UNKNOWN}이다. 모름이면 그 계정을 쓰지 않는다.
 * 회수 목록을 실제로 읽는 구현은 아직 없다(O-28 미정).
 */
public final class IdentityFinanceEntitlement {

    /** 원천 provider 값. 외부 로그인 provider와 섞이지 않게 이 값만 자격으로 본다. */
    public static final String PROVIDER = "finance-reference";
    /** 회원 서비스 읽기·부여 코드와 같은 정렬 키. */
    public static final String SK = "ENT#FINANCE_HARNESS";
    public static final String STATE = "state";
    public static final String STATE_GRANTED = "GRANTED";
    public static final String STATE_REVOKED = "REVOKED";
    /** 이관이 쓴 자격의 출처. 부여 코드가 쓰는 {@code operator}와 구분한다. */
    public static final String SOURCE = "finance-reference";
    public static final String GRANTED_AT = "grantedAt";
    public static final String GRANTED_AT_MICROS = "grantedAtMicros";
    public static final String SOURCE_ATTRIBUTE = "source";

    /** 회수 판정 세 가지. {@link #UNKNOWN}은 쓰지 않는다는 뜻이다. */
    public enum Verdict {
        REVOKED,
        NOT_REVOKED,
        UNKNOWN
    }

    /** 계정별 회수 판정 입력. 구현이 없으면 호출자가 {@link #UNKNOWN_SOURCE}를 쓴다. */
    @FunctionalInterface
    public interface RevocationSource {
        Verdict verdictFor(UUID accountId);
    }

    /** 기본 판정. 모든 계정이 모름이므로 Finance 행이 있는 계정은 거부된다. */
    public static final RevocationSource UNKNOWN_SOURCE = accountId -> Verdict.UNKNOWN;

    private IdentityFinanceEntitlement() {
    }

    static boolean isFinance(ExternalRow external) {
        return PROVIDER.equals(external.provider());
    }

    /** 자격 상태 값. 판정이 모름이면 null을 돌려주고, 호출자는 계정을 거부한다. */
    static String stateOf(Verdict verdict) {
        return switch (verdict) {
            case REVOKED -> STATE_REVOKED;
            case NOT_REVOKED -> STATE_GRANTED;
            case UNKNOWN -> null;
        };
    }
}
