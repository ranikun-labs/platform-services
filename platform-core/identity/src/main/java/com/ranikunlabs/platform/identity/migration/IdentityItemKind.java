package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 두 테이블에 있을 수 있는 항목 종류와, 역변환이 그 종류를 어떻게 다루는지의 목록이다(RPL-562).
 *
 * <p>런타임이 쓰는 키 종류를 새로 만들면 여기에도 추가해야 한다. 추가하지 않은 종류는 {@link #UNKNOWN}이 되어
 * 역변환 전체가 실패한다(fail-closed). 추가를 잊으면 IdentityItemKindCoverageTest가 실패한다. 버리는 종류도 조용히 버리지 않고 종류별 건수를 결과에 남긴다.
 */
public enum IdentityItemKind {

    // ---- Aurora로 되돌린다 ----
    PROFILE("ACCT#", "PROFILE", Disposition.RESTORED, "platform_accounts"),
    /** account-status 테이블은 정렬 키가 없고 행 종류가 하나다. */
    ACCOUNT_STATUS(null, null, Disposition.RESTORED, "platform_accounts의 상태·버전·Dev AI 자격"),
    PASSWORD_CREDENTIAL("ACCT#", "CRED#PASSWORD", Disposition.RESTORED, "password_credentials"),
    LOGIN_LOCK("LOGIN#", "OWNER", Disposition.RESTORED, "password_credentials.login_id"),
    EMAIL_LOCK("EMAIL#", "OWNER", Disposition.RESTORED, "platform_accounts.primary_email의 소유자 확인"),
    EXTERNAL_OWNER("EXT#", "OWNER", Disposition.RESTORED, "external_identities"),
    EXTERNAL_BACKREF("ACCT#", "EXT#", Disposition.RESTORED, "external_identities의 짝 확인"),
    FINANCE_ENTITLEMENT("ACCT#", "ENT#FINANCE_HARNESS", Disposition.RESTORED, "external_identities의 Finance 이용 자격 행"),

    // ---- 의도적으로 버린다 ----
    AUDIT("ACCT#", "AUDIT#", Disposition.DISCARDED, "Aurora에 감사 테이블이 없다. 원본 항목을 따로 보관해야 한다"),
    LOGIN_FAILURES("ACCT#", "LOGINFAIL", Disposition.DISCARDED, "로그인 실패 횟수. 짧은 시간만 유효하고 Aurora에 열이 없다"),
    ANONYMOUS_LOGIN_FAILURES("LOGINFAIL-ANON#", "LOGINFAIL", Disposition.DISCARDED, "없는 로그인 ID의 실패 횟수. 짧은 시간만 유효하다"),
    EMAIL_CODE("ACCT#", "EMAILCODE", Disposition.DISCARDED, "이메일 인증 코드. 짧은 시간만 유효하다"),
    EMAIL_CODE_ATTEMPTS("EMAIL#", "CODEATTEMPTS", Disposition.DISCARDED, "이메일별 코드 확인 횟수. 짧은 시간만 유효하다"),
    // 이 브랜치의 기준에는 아직 쓰는 코드가 없다. dev의 하루 발송 상한(RPL-450)이 쓰는 종류라 합치기 전에 먼저 정해 둔다.
    EMAIL_SEND_COUNT("EMAIL#", "CODESENDS", Disposition.DISCARDED, "이메일별 하루 발송 횟수. 짧은 시간만 유효하다"),
    GENERAL_SESSION("GSESS#", "SESSION", Disposition.DISCARDED, "원문 토큰이 없어 refresh_token을 만들 수 없다. 다시 로그인해야 한다"),
    GENERAL_SESSION_TOKEN("GSESS_TOKEN#", "TOKEN", Disposition.DISCARDED, "세션 역참조. 세션과 함께 버린다"),
    DEV_AI_SESSION_FAMILY("ACCT#", "RFAM#", Disposition.DISCARDED, "Aurora에 Dev AI 세션 테이블이 없다. 다시 로그인해야 한다"),
    DEV_AI_REFRESH_TOKEN("RT#", "TOKEN", Disposition.DISCARDED, "Aurora에 Dev AI 세션 테이블이 없다. 다시 로그인해야 한다"),
    CONSENT_TOKEN("CONSENT#", "TOKEN", Disposition.DISCARDED, "한 번만 쓰는 동의 확인 토큰. 짧은 시간만 유효하다"),
    OAUTH_STATE("OAUTHSTATE#", "STATE", Disposition.DISCARDED, "Google 로그인 진행 상태. 짧은 시간만 유효하다"),
    RATE_LIMIT("RL#", "COUNT", Disposition.DISCARDED, "호출 횟수 제한. 짧은 시간만 유효하다"),
    REVOKE_PENDING_RESOLVED("REVOKE_PENDING#", "REVOKE", Disposition.DISCARDED, "이미 끝난 회수의 표식. 결과는 Dev AI 자격 값에 있다"),
    GRANT_PENDING("GRANT_PENDING#", "GRANT", Disposition.DISCARDED, "예전 부여 표식. 아무 코드도 읽지 않고 권한을 만들지 않는다"),

    // ---- 전체를 중단한다 ----
    REVOKE_PENDING_OPEN("REVOKE_PENDING#", "REVOKE", Disposition.STOP, "끝나지 않은 회수. 회수를 마친 뒤 다시 실행해야 한다"),
    FINANCE_ENTITLEMENT_NOT_GRANTED("ACCT#", "ENT#FINANCE_HARNESS", Disposition.STOP,
            "회수됐거나 회수된 적이 있거나 상태를 알 수 없는 Finance 자격. Aurora의 자격 행이 판정에 쓰이지 않음을 확인하는 절차가 정해져야 한다"),
    UNKNOWN(null, null, Disposition.STOP, "모르는 종류. 뜻을 정하기 전에는 버리거나 되돌리지 않는다");

    /** 역변환의 처리 방식. */
    public enum Disposition {
        /** Aurora 행으로 되돌리거나 되돌릴 행의 근거로 확인한다. */
        RESTORED,
        /** 되돌리지 않는다. 건수만 결과에 남긴다. */
        DISCARDED,
        /** 하나라도 있으면 역변환은 실패다. */
        STOP
    }

    private final String pkPrefix;
    private final String sortKey;
    private final Disposition disposition;
    private final String reason;

    /**
     * @param pkPrefix 파티션 키의 앞부분. {@code #}로 끝난다
     * @param sortKey  정렬 키. {@code #}로 끝나면 앞부분만 비교하고, 아니면 전체가 같아야 한다
     */
    IdentityItemKind(String pkPrefix, String sortKey, Disposition disposition, String reason) {
        this.pkPrefix = pkPrefix;
        this.sortKey = sortKey;
        this.disposition = disposition;
        this.reason = reason;
    }

    public Disposition disposition() {
        return disposition;
    }

    /** 되돌리는 대상 또는 버리거나 멈추는 사유. 항목의 값은 담지 않는다. */
    public String reason() {
        return reason;
    }

    /** 키 모양으로 종류를 정한다. pk와 sk가 모두 아는 모양일 때만 그 종류이고, 나머지는 {@link #UNKNOWN}이다. */
    static IdentityItemKind of(MigratedItem item) {
        Objects.requireNonNull(item, "item");
        if (item.table() == Table.ACCOUNT_STATUS) {
            return ACCOUNT_STATUS;
        }
        if (item.table() != Table.IDENTITY || item.pk() == null || item.sk() == null) {
            return UNKNOWN;
        }
        for (IdentityItemKind kind : values()) {
            if (kind.matches(item.pk(), item.sk())) {
                if (kind == FINANCE_ENTITLEMENT) {
                    return FinanceEntitlement.cleanlyGranted(item) ? kind : FINANCE_ENTITLEMENT_NOT_GRANTED;
                }
                // 두 회수 표식은 키가 같다. 끝난 시각이 있는지로 나눈다.
                return kind == REVOKE_PENDING_RESOLVED && !item.has("resolvedAt") ? REVOKE_PENDING_OPEN : kind;
            }
        }
        return UNKNOWN;
    }

    private boolean matches(String pk, String sk) {
        return pkPrefix != null && pk.startsWith(pkPrefix)
                && (sortKey.endsWith("#") ? sk.startsWith(sortKey) : sk.equals(sortKey));
    }

    /** 분류표가 아는 키 조각(파티션 키 앞부분과 정렬 키). 저장 코드와 대조하는 시험이 쓴다. */
    static Set<String> knownKeyParts() {
        Set<String> parts = new TreeSet<>();
        for (IdentityItemKind kind : values()) {
            if (kind.pkPrefix != null) {
                parts.add(kind.pkPrefix);
                parts.add(kind.sortKey);
            }
        }
        return parts;
    }
}
