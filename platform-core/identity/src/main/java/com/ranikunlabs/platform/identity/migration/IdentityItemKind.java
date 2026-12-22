package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.Objects;

/**
 * 두 테이블에 있을 수 있는 항목 종류와, 역변환이 그 종류를 어떻게 다루는지의 목록이다(RPL-562).
 *
 * <p>런타임이 쓰는 키 종류를 새로 만들면 여기에도 추가해야 한다. 추가하지 않은 종류는 {@link #UNKNOWN}이 되어
 * 역변환 전체가 실패한다(fail-closed). 버리는 종류도 조용히 버리지 않고 종류별 건수를 결과에 남긴다.
 */
public enum IdentityItemKind {

    // ---- Aurora로 되돌린다 ----
    PROFILE(Disposition.RESTORED, "platform_accounts"),
    ACCOUNT_STATUS(Disposition.RESTORED, "platform_accounts의 상태·버전·Dev AI 자격"),
    PASSWORD_CREDENTIAL(Disposition.RESTORED, "password_credentials"),
    LOGIN_LOCK(Disposition.RESTORED, "password_credentials.login_id"),
    EMAIL_LOCK(Disposition.RESTORED, "platform_accounts.primary_email의 소유자 확인"),
    EXTERNAL_OWNER(Disposition.RESTORED, "external_identities"),
    EXTERNAL_BACKREF(Disposition.RESTORED, "external_identities의 짝 확인"),

    // ---- 의도적으로 버린다 ----
    AUDIT(Disposition.DISCARDED, "Aurora에 감사 테이블이 없다. 원본 항목을 따로 보관해야 한다"),
    LOGIN_FAILURES(Disposition.DISCARDED, "로그인 실패 횟수. 짧은 시간만 유효하고 Aurora에 열이 없다"),
    ANONYMOUS_LOGIN_FAILURES(Disposition.DISCARDED, "없는 로그인 ID의 실패 횟수. 짧은 시간만 유효하다"),
    EMAIL_CODE(Disposition.DISCARDED, "이메일 인증 코드. 짧은 시간만 유효하다"),
    EMAIL_CODE_ATTEMPTS(Disposition.DISCARDED, "이메일별 코드 확인 횟수. 짧은 시간만 유효하다"),
    EMAIL_SEND_COUNT(Disposition.DISCARDED, "이메일별 하루 발송 횟수. 짧은 시간만 유효하다"),
    GENERAL_SESSION(Disposition.DISCARDED, "원문 토큰이 없어 refresh_token을 만들 수 없다. 다시 로그인해야 한다"),
    GENERAL_SESSION_TOKEN(Disposition.DISCARDED, "세션 역참조. 세션과 함께 버린다"),
    DEV_AI_SESSION_FAMILY(Disposition.DISCARDED, "Aurora에 Dev AI 세션 테이블이 없다. 다시 로그인해야 한다"),
    DEV_AI_REFRESH_TOKEN(Disposition.DISCARDED, "Aurora에 Dev AI 세션 테이블이 없다. 다시 로그인해야 한다"),
    CONSENT_TOKEN(Disposition.DISCARDED, "한 번만 쓰는 동의 확인 토큰. 짧은 시간만 유효하다"),
    OAUTH_STATE(Disposition.DISCARDED, "Google 로그인 진행 상태. 짧은 시간만 유효하다"),
    RATE_LIMIT(Disposition.DISCARDED, "호출 횟수 제한. 짧은 시간만 유효하다"),
    REVOKE_PENDING_RESOLVED(Disposition.DISCARDED, "이미 끝난 회수의 표식. 결과는 Dev AI 자격 값에 있다"),
    GRANT_PENDING(Disposition.DISCARDED, "예전 부여 표식. 아무 코드도 읽지 않고 권한을 만들지 않는다"),

    // ---- 전체를 중단한다 ----
    REVOKE_PENDING_OPEN(Disposition.STOP, "끝나지 않은 회수. 회수를 마친 뒤 다시 실행해야 한다"),
    UNKNOWN(Disposition.STOP, "모르는 종류. 뜻을 정하기 전에는 버리거나 되돌리지 않는다");

    /** 역변환의 처리 방식. */
    public enum Disposition {
        /** Aurora 행으로 되돌리거나 되돌릴 행의 근거로 확인한다. */
        RESTORED,
        /** 되돌리지 않는다. 건수만 결과에 남긴다. */
        DISCARDED,
        /** 하나라도 있으면 역변환은 실패다. */
        STOP
    }

    private final Disposition disposition;
    private final String reason;

    IdentityItemKind(Disposition disposition, String reason) {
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
        String pk = item.pk();
        String sk = item.sk();
        if (item.table() != Table.IDENTITY || pk == null || sk == null || pk.indexOf('#') < 0) {
            return UNKNOWN;
        }
        return switch (pk.substring(0, pk.indexOf('#') + 1)) {
            case "ACCT#" -> ofAccountItem(sk);
            case "EMAIL#" -> switch (sk) {
                case "OWNER" -> EMAIL_LOCK;
                case "CODEATTEMPTS" -> EMAIL_CODE_ATTEMPTS;
                case "CODESENDS" -> EMAIL_SEND_COUNT;
                default -> UNKNOWN;
            };
            case "LOGIN#" -> when(sk, "OWNER", LOGIN_LOCK);
            case "EXT#" -> when(sk, "OWNER", EXTERNAL_OWNER);
            case "LOGINFAIL-ANON#" -> when(sk, "LOGINFAIL", ANONYMOUS_LOGIN_FAILURES);
            case "GSESS#" -> when(sk, "SESSION", GENERAL_SESSION);
            case "GSESS_TOKEN#" -> when(sk, "TOKEN", GENERAL_SESSION_TOKEN);
            case "RT#" -> when(sk, "TOKEN", DEV_AI_REFRESH_TOKEN);
            case "CONSENT#" -> when(sk, "TOKEN", CONSENT_TOKEN);
            case "OAUTHSTATE#" -> when(sk, "STATE", OAUTH_STATE);
            case "RL#" -> when(sk, "COUNT", RATE_LIMIT);
            case "GRANT_PENDING#" -> when(sk, "GRANT", GRANT_PENDING);
            case "REVOKE_PENDING#" -> when(sk, "REVOKE",
                    item.has("resolvedAt") ? REVOKE_PENDING_RESOLVED : REVOKE_PENDING_OPEN);
            default -> UNKNOWN;
        };
    }

    private static IdentityItemKind ofAccountItem(String sk) {
        return switch (sk) {
            case "PROFILE" -> PROFILE;
            case "CRED#PASSWORD" -> PASSWORD_CREDENTIAL;
            case "EMAILCODE" -> EMAIL_CODE;
            case "LOGINFAIL" -> LOGIN_FAILURES;
            default -> {
                if (sk.startsWith("EXT#")) {
                    yield EXTERNAL_BACKREF;
                }
                if (sk.startsWith("RFAM#")) {
                    yield DEV_AI_SESSION_FAMILY;
                }
                yield sk.startsWith("AUDIT#") ? AUDIT : UNKNOWN;
            }
        };
    }

    private static IdentityItemKind when(String sk, String expected, IdentityItemKind kind) {
        return expected.equals(sk) ? kind : UNKNOWN;
    }
}
