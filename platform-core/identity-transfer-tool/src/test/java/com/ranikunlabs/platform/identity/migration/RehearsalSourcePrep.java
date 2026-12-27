package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.AccountRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.CredentialRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.ExternalRow;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;

/**
 * 준비용 합성 원천과 사본 행을 만든다. 시험 소스에만 있고, 운영 도구 배포물에는 들어가지 않는다(새 진입점 없음).
 *
 * <p>가드(모두 접속·쓰기 전에 본다, 어기면 {@link IllegalStateException}):
 * <ul>
 *   <li>환경은 {@code stg}만. {@code op}와 다른 값은 거절한다.</li>
 *   <li>원천 URL은 {@code localhost}, {@code 127.0.0.1}, {@code [::1]}의 단일 호스트이고 DB 이름은 고정 합성 이름
 *       {@value #SOURCE_DB}여야 한다. 자격 증명과 쿼리는 허용하지 않는다(시험 고정 형식과 같다).</li>
 *   <li>원천 DB에 {@code identity} 스키마가 없어야 쓴다(빈 DB만). 있으면 거절한다.</li>
 *   <li>사본 표 이름은 준비용 스테이징 형식({@code dev-identity-stg-<번호>-account-status})만 받는다.</li>
 * </ul>
 * 실제 회원 값, 실제 이메일 키, 실제 원천 주소는 이 클래스에 없다. 예약 도메인 {@code .test}와 가짜 해시만 쓴다.
 */
final class RehearsalSourcePrep {

    /** 고정 합성 원천 DB 이름. 다른 이름이면 거절한다. */
    static final String SOURCE_DB = "identity_rehearsal_src";
    static final int ACCOUNTS = 300;
    static final int COPY_ACCOUNTS = 30;
    private static final Pattern STAGING_STATUS_TABLE = Pattern.compile("^dev-identity-stg-\\d{1,6}-account-status$");

    private RehearsalSourcePrep() {
    }

    /** 환경과 원천 전체 주소(DB 이름 포함)를 본다. 접속하지 않는다. 예외 메시지에 주소를 넣지 않는다. */
    static void assertSourceAllowed(String env, String fullUrl) {
        if (!"stg".equals(env)) {
            throw new IllegalStateException("준비용 원천은 stg 환경에서만 만든다(요청한 환경은 거절)");
        }
        java.util.regex.Matcher m = PostgresSourceFixture.LOCAL_URL.matcher(fullUrl == null ? "" : fullUrl.trim());
        if (!m.matches()) {
            throw new IllegalStateException("준비용 원천은 localhost·127.0.0.1·[::1]의 단일 호스트 주소만 허용한다(접속하지 않는다)");
        }
        if (!SOURCE_DB.equals(m.group(3))) {
            throw new IllegalStateException("준비용 원천 DB 이름은 고정 이름만 허용한다(거절)");
        }
    }

    /**
     * 원천에 합성 데이터를 넣는다. 빈 DB(identity 스키마 없음)에만 쓴다. 마이그레이션 V1~V6을 끝까지 적용한 뒤 넣는다.
     */
    static void seedSource(PostgresSourceFixture pg, String env, String database) throws SQLException {
        assertSourceAllowed(env, pg.url(database));
        try (Connection c = pg.admin(database); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM information_schema.schemata WHERE schema_name = 'identity'")) {
            rs.next();
            if (rs.getLong(1) != 0) {
                throw new IllegalStateException("원천 DB에 identity 스키마가 이미 있다. 빈 DB만 쓴다(거절)");
            }
        }
        pg.migrate(database, null);
        pg.seed(database, synthetic());
    }

    /** 결정적 합성 스냅샷: 계정 300개, 모두 비밀번호 있음, 외부 연결 없음. */
    static Snapshot synthetic() {
        List<AccountRow> accounts = new ArrayList<>();
        List<CredentialRow> credentials = new ArrayList<>();
        String[] statuses = {"ACTIVE", "INACTIVE", "SUSPENDED"};
        for (int i = 0; i < ACCOUNTS; i++) {
            UUID id = syntheticId(i);
            accounts.add(new AccountRow(id, statuses[i % 3], "user" + i + "@example.test",
                    1_700_000_000_000_000L + i, 1_700_000_100_000_000L + i, i % 3, i % 2 == 0 ? "GRANTED" : null));
            credentials.add(new CredentialRow(id, "synthetic-login-" + i, "$2a$SYNTHETIC-HASH-" + i, i % 3));
        }
        return new Snapshot(accounts, credentials, List.<ExternalRow>of());
    }

    /** 결정적 합성 계정 UUID(소문자). */
    static UUID syntheticId(int i) {
        return UUID.nameUUIDFromBytes(("rehearsal-account-" + i).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 스테이징 계정 상태 사본 행을 넣고 키 목록 파일을 쓴다. 원천 스냅샷의 앞 {@value #COPY_ACCOUNTS}개 계정만 쓴다.
     * 일부 행에는 회수 시각(revokedAfter·mcpRevokedAfter 숫자)을 넣는다. 목록 파일 형식은 운영자가 받는 형식과 같다.
     *
     * @return 넣은 사본 행의 원래 값(되돌리기 뒤 비교용). 키는 계정 UUID 문자열.
     */
    static Map<String, Map<String, AttributeValue>> writeCopyRows(DynamoDbClient client, String statusTable, Path keyFile,
            Snapshot source) throws IOException {
        if (!STAGING_STATUS_TABLE.matcher(statusTable).matches()) {
            throw new IllegalStateException("사본 표는 준비용 스테이징 이름 형식만 받는다(거절)");
        }
        Map<String, Map<String, AttributeValue>> inserted = new java.util.LinkedHashMap<>();
        StringBuilder keys = new StringBuilder();
        for (int i = 0; i < COPY_ACCOUNTS; i++) {
            // 사본 행은 원천 계정의 사본이다. 세 값(version·accountStatus·devAiAccess)은 원천과 같아야 점검을 통과한다.
            AccountRow account = source.accounts().get(i);
            String id = account.id().toString();
            java.util.HashMap<String, AttributeValue> row = new java.util.HashMap<>();
            row.put("accountId", AttributeValue.builder().s(id).build());
            row.put("version", AttributeValue.builder().n(String.valueOf(account.version())).build());
            row.put("accountStatus", AttributeValue.builder().s(account.status()).build());
            if (account.devAiAccess() != null) {
                row.put("devAiAccess", AttributeValue.builder().s(account.devAiAccess()).build());
            }
            if (i % 4 == 0) {
                row.put("revokedAfter", AttributeValue.builder().n("1700000500000000").build());
            }
            if (i % 5 == 0) {
                row.put("mcpRevokedAfter", AttributeValue.builder().n("1700000600000000").build());
            }
            client.putItem(PutItemRequest.builder().tableName(statusTable).item(row).build());
            inserted.put(id, Map.copyOf(row));
            keys.append("ACCOUNT_STATUS\t").append(id).append("\t-\n");
        }
        Files.writeString(keyFile, keys.toString(), StandardCharsets.UTF_8);
        return inserted;
    }

    /** 원천 DB의 계정 수(검증용). */
    static long countAccounts(PostgresSourceFixture pg, String database) throws SQLException {
        try (Connection c = pg.admin(database); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM identity.platform_accounts")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
