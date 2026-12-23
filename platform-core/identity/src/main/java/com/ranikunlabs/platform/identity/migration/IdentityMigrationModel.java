package com.ranikunlabs.platform.identity.migration;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * RPL-565 V-02 읽기 전용 이관 검증의 입출력 모델이다. 실제 DB·AWS 접근이 없고, 모든 값은 메모리 안의 합성 데이터다.
 *
 * <p>이 패키지는 운영 Bean으로 등록하지 않는다. 실제 Export(DB 읽기)·Import(DynamoDB 쓰기)는 여기에 없다(Owner Gate).
 *
 * <p>로그 보호: 행과 항목 record의 {@code toString}은 평문 이메일·비밀번호 해시·속성 값을 출력하지 않는다.
 */
public final class IdentityMigrationModel {

    private IdentityMigrationModel() {
    }

    /**
     * platform_accounts 한 행. 시각은 timestamp(6)을 epoch 마이크로초로 옮긴 값이다.
     * {@code primaryEmail}·{@code devAiAccess}는 NULL일 수 있다.
     */
    public record AccountRow(UUID id, String status, String primaryEmail, long createdAtMicros,
                             long updatedAtMicros, long version, String devAiAccess) {
        @Override
        public String toString() {
            return "AccountRow[id=" + id + "]";
        }
    }

    /** password_credentials 한 행. {@code passwordHash}는 비밀 원문이므로 출력하지 않는다. */
    public record CredentialRow(UUID accountId, String loginId, String passwordHash, long credentialRevision) {
        @Override
        public String toString() {
            return "CredentialRow[accountId=" + accountId + "]";
        }
    }

    /** external_identities 한 행. {@code providerSubject}는 외부 계정 식별자이므로 출력하지 않는다. */
    public record ExternalRow(UUID accountId, String provider, String providerSubject, long createdAtMicros) {
        @Override
        public String toString() {
            return "ExternalRow[accountId=" + accountId + "]";
        }
    }

    public record Snapshot(List<AccountRow> accounts, List<CredentialRow> credentials, List<ExternalRow> externals) {
        public Snapshot {
            accounts = List.copyOf(accounts);
            credentials = List.copyOf(credentials);
            externals = List.copyOf(externals);
        }
    }

    public enum Table {
        IDENTITY,
        ACCOUNT_STATUS
    }

    /** 변환 결과 한 항목. {@code sk}는 account-status 테이블에서 null이다. */
    public record MigratedItem(Table table, String pk, String sk, Map<String, Object> attributes) {
        public MigratedItem {
            attributes = Map.copyOf(attributes);
        }

        public Object attribute(String name) {
            return attributes.get(name);
        }

        public boolean has(String name) {
            return attributes.containsKey(name);
        }

        public MigratedItem with(String name, Object value) {
            Map<String, Object> copy = new HashMap<>(attributes);
            copy.put(name, value);
            return new MigratedItem(table, pk, sk, copy);
        }

        public MigratedItem without(String name) {
            Map<String, Object> copy = new HashMap<>(attributes);
            copy.remove(name);
            return new MigratedItem(table, pk, sk, copy);
        }

        /** 출력에는 키 종류(예: EXT#, CRED#)만 남긴다. 외부 subject나 이메일이 든 키 값은 출력하지 않는다. */
        @Override
        public String toString() {
            String kind = sk == null ? "-" : sk.indexOf('#') < 0 ? sk : sk.substring(0, sk.indexOf('#') + 1);
            return "MigratedItem[table=" + table + ", skKind=" + kind + "]";
        }
    }

    public enum Code {
        /** 필수 값이 NULL이거나 비어 있다. */
        MISSING_VALUE,
        /** 값 집합 밖이다. 미매핑 상태(WITHDRAWN 등)와 미지 provider도 여기에 든다. */
        UNKNOWN_ENUM,
        /** 숫자·범위 등 형식이 맞지 않는다. */
        INVALID_VALUE,
        /** 정규화 후에도 이메일 형식이 맞지 않는다. */
        INVALID_EMAIL,
        /** 계정이 없는 행을 참조한다(고아). */
        ORPHAN_REFERENCE,
        /** 부모 계정이 거부되어 함께 제외된다. */
        REJECTED_PARENT,
        /** 같은 키가 둘 이상 생긴다(이메일·로그인 ID 중복, 대소문자·NFC 차이 포함). */
        DUPLICATE_KEY,
        /** 기대한 항목이 없다. */
        MISSING_ITEM,
        /** 이메일 잠금 키가 런타임 규칙(정규화 + HMAC)과 다르다. */
        EMAIL_KEY_MISMATCH,
        /**
         * 이메일 잠금에 legacyUnverified 표식이 없다. 표식이 없으면 이전한 계정의 이메일이 가입 보호를
         * 받지 못하므로 이전을 중단한다(RPL-562).
         */
        LOCK_MARKER_MISSING,
        /** 이메일 잠금에 verifiedAt 또는 pendingExpiresAt이 있다(§1.3a 위반). */
        LOCK_HAS_VERIFIED_OR_PENDING,
        /** 시각이 floor(epoch 초)와 다르거나 숫자가 아니다. */
        TIME_MISMATCH,
        /** 속성 값이 원천과 다르다. 속성 이름만 보고한다. */
        ATTRIBUTE_MISMATCH,
        /** 외부 계정 정방향과 역참조의 accountId가 다르다. */
        EXT_BACKREF_MISMATCH,
        /** 테이블별 항목 수가 원천에서 기대한 수와 다르다. */
        COUNT_MISMATCH,
        /** 끝나지 않은 회수 표식이 있다. 회수를 마친 뒤 다시 실행한다. 계정은 싣지 않는다(역변환). */
        REVOKE_NOT_FINISHED,
        /** 값을 담을 열이 되돌릴 데이터베이스의 스키마에 없다(역변환). 속성 이름만 보고한다. */
        TARGET_SCHEMA_UNSUPPORTED,
        /** 회수 기준 시각이 있는 계정인데 그 시각을 어떻게 지키는지 확인되지 않았다(역변환). */
        REVOCATION_NOT_PRESERVED,
        /** 이미 있는 password_credentials 행을 이 재발급 번호로 맞출 수 없다(역변환). */
        CREDENTIAL_REVISION_CONFLICT,
        /** 자격이 없는 계정인데 되돌릴 데이터베이스에 그 계정의 password_credentials 행이 있다(역변환). */
        TARGET_CREDENTIAL_CONFLICT,
        /** 되돌릴 데이터베이스에만 있는 계정이 있다. 건수만 보고하고 계정은 싣지 않는다(역변환). */
        TARGET_ONLY_ACCOUNT,
        /** 되돌린 결과에 없는 finance-reference 행이 되돌릴 데이터베이스에 남아 있다(역변환). 그대로 두면 자격이 있다고 읽힌다. */
        TARGET_ONLY_FINANCE_ROW,
        /** 뜻을 모르는 속성이 있다. 버리면 무엇을 잃는지 알 수 없어 되돌리지 않는다(역변환). */
        UNKNOWN_ATTRIBUTE
    }

    /**
     * 위반 또는 거부 한 건. 식별자는 계정 UUID만 담고, 이메일·IP·해시 값은 담지 않는다.
     * {@code attribute}는 속성·컬럼 이름이다.
     */
    public record Issue(Code code, List<String> accountIds, String attribute) {
        public Issue {
            accountIds = List.copyOf(accountIds);
        }

        public static Issue of(Code code, String attribute, String... accountIds) {
            return new Issue(code, Arrays.asList(accountIds), attribute);
        }
    }

    /**
     * 변환 결과. {@code acceptedAccountIds}에 든 계정만 항목을 가진다.
     *
     * @param revokedWithoutFinanceRow 회수 목록에 있고 계정도 있지만 Finance 자격 행이 없는 계정 수. 행을 이미 정리했으면 정상이라
     *                                 실패로 보지 않고 건수만 남긴다
     */
    public record ConversionResult(List<MigratedItem> items, List<Issue> issues, Set<UUID> acceptedAccountIds,
                                   int revokedWithoutFinanceRow) {
        public ConversionResult(List<MigratedItem> items, List<Issue> issues, Set<UUID> acceptedAccountIds) {
            this(items, issues, acceptedAccountIds, 0);
        }

        public ConversionResult {
            items = List.copyOf(items);
            issues = List.copyOf(issues);
            acceptedAccountIds = Set.copyOf(acceptedAccountIds);
        }
    }

    public record VerificationReport(List<Issue> violations) {
        public VerificationReport {
            violations = List.copyOf(violations);
        }

        public boolean passed() {
            return violations.isEmpty();
        }

        public boolean has(Code code) {
            return violations.stream().anyMatch(v -> v.code() == code);
        }
    }
}
