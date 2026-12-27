package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.adapter.jdbc.JdbcSourceConfiguration;
import com.ranikunlabs.platform.identity.migration.IdentityTransferOperator.Refused;
import com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 준비용 원천 서버 확인. 접속한 뒤 쓰기 전에 본다(계약 3.14).
 *
 * <p>확인하는 것: 고정 DB 이름, Aurora·RDS 표시(함수, 설정, 역할, 확장), 사용자 객체(빈 DB를 요구할 때만).
 * 하나라도 있거나 질의가 실패하면 거절한다. 거절 메시지에는 주소, 사용자, 비밀번호, 서버 응답 원문을 담지 않는다.
 *
 * <p>막지 못하는 것: 표시를 감춘 관리형 서버, 이름을 바꾼 서버, 프록시가 다른 서버로 보내는 경우. 서버 주소(루프백 여부)는 판단에 쓰지 않는다.
 * 컨테이너 포트 연결에서는 주소가 루프백이 아닐 수 있기 때문이다.
 */
public final class RehearsalSourceGuard {

    /** 준비용 원천의 고정 DB 이름. 운영자가 미리 만든 빈 DB를 이 이름으로 받는다. */
    public static final String SOURCE_DB = "identity_rehearsal_src";

    private static final Pattern DB_IN_URL = Pattern.compile("^jdbc:postgresql://[^/?#]+/([^/?#]+)(\\?[^#]*)?$");

    private RehearsalSourceGuard() {
    }

    /** 원천 접속 값. 비밀번호는 복사본이고, 출력 문자열에 나오지 않는다. */
    public record Endpoint(String url, String user, char[] password) {
        public Endpoint {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(user, "user");
            Objects.requireNonNull(password, "password");
            password = password.clone();
        }

        @Override
        public char[] password() {
            return password.clone();
        }

        @Override
        public String toString() {
            return "Endpoint[원천 접속 값은 출력하지 않는다]";
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Endpoint e && url.equals(e.url) && user.equals(e.user)
                    && Arrays.equals(password, e.password);
        }

        @Override
        public int hashCode() {
            return Objects.hash(url, user, Arrays.hashCode(password));
        }
    }

    /** 환경 값을 받아 접속 값을 만든다. 형식과 고정 DB 이름을 접속 전에 본다. */
    public static Endpoint endpoint(String url, String user, String password) {
        if (url == null || url.isBlank() || user == null || user.isBlank() || password == null || password.isEmpty()) {
            throw new Refused("원천 접속 값(주소·사용자·비밀번호)이 없다");
        }
        String trimmed = url.trim();
        Matcher m = DB_IN_URL.matcher(trimmed);
        if (!m.matches()) {
            throw new Refused("원천 주소 형식이 틀리다(DB 이름을 포함한 jdbc:postgresql 주소)");
        }
        if (!SOURCE_DB.equals(m.group(1))) {
            throw new Refused("원천 DB 이름은 고정 이름만 받는다");
        }
        try {
            // 자격 증명이나 접속 대상을 바꾸는 주소는 설정 생성자가 거절한다. 예외 메시지는 버린다.
            new JdbcSourceConfiguration("rehearsal-source", ReconciliationModel.SourceKind.TARGET_IDENTITY, trimmed, user,
                    password.toCharArray());
        } catch (RuntimeException rejected) {
            throw new Refused("원천 주소가 허용 형식이 아니다(자격 증명이나 접속 대상 변경 값 포함)");
        }
        return new Endpoint(trimmed, user, password.toCharArray());
    }

    /**
     * 서버를 확인한다. {@code requireEmpty}가 참이면 사용자 객체가 하나도 없어야 한다(준비용 원천 만들기).
     * 거절은 {@link Refused}다. 접속 자체가 안 되면 역시 거절한다.
     */
    public static void verifyServer(Endpoint endpoint, boolean requireEmpty) {
        try (Connection c = DriverManager.getConnection(endpoint.url(), endpoint.user(), new String(endpoint.password()));
             Statement s = c.createStatement()) {
            String db;
            try (ResultSet rs = s.executeQuery("SELECT current_database()")) {
                rs.next();
                db = rs.getString(1);
            }
            // 접속한 DB가 주소에 적힌 DB인지 본다. 준비용 원천 주소의 고정 이름은 endpoint()가 이미 받았다.
            Matcher m = DB_IN_URL.matcher(endpoint.url());
            if (!m.matches() || !m.group(1).equals(db)) {
                throw new Refused("접속한 DB가 주소에 적힌 DB와 다르다");
            }
            // Aurora·RDS 표시. 하나라도 있으면 준비용 원천이 아니다.
            refuseIf(s, "SELECT to_regproc('aurora_version') IS NOT NULL", "Aurora 표시(aurora_version)가 있다");
            refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_settings WHERE name LIKE 'rds.%')", "RDS 설정 표시가 있다");
            // 데이터베이스·역할 수준으로 저장된 rds.* 설정은 새 세션의 pg_settings에 안 보일 수 있어 따로 본다.
            refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_db_role_setting r LEFT JOIN pg_database d ON d.oid = r.setdatabase,"
                    + " unnest(r.setconfig) AS c WHERE (r.setdatabase = 0 OR d.datname = current_database())"
                    + " AND c LIKE 'rds.%')", "RDS 설정 표시가 있다(데이터베이스·역할 수준)");
            refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname LIKE 'rds%' OR rolname LIKE 'rdsadmin%')",
                    "RDS 역할 표시가 있다");
            refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname IN ('aurora_stat_utils', 'rds_tools'))",
                    "Aurora·RDS 확장 표시가 있다");
            refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_proc WHERE proname LIKE 'aurora%' OR proname LIKE 'rds%')",
                    "Aurora·RDS 함수 표시가 있다");
            if (requireEmpty) {
                refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'identity')",
                        "identity 스키마가 이미 있다(빈 DB만 쓴다)");
                refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace"
                        + " WHERE n.nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast')"
                        + " AND c.relkind IN ('r', 'p', 'v', 'm', 'f'))", "사용자 표나 뷰가 있다(빈 DB만 쓴다)");
                refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
                        + " WHERE n.nspname NOT IN ('pg_catalog', 'information_schema'))", "사용자 함수가 있다(빈 DB만 쓴다)");
                refuseIf(s, "SELECT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname NOT LIKE 'pg\\_%'"
                        + " AND nspname NOT IN ('information_schema', 'public'))", "사용자 스키마가 있다(빈 DB만 쓴다)");
            }
        } catch (SQLException unverifiable) {
            // 접속 실패와 질의 실패를 구분하지 않는다. 확인하지 못했으면 쓰지 않는다.
            throw new Refused("원천 서버를 확인하지 못했다(접속 또는 질의 실패). 쓰지 않는다");
        }
    }

    private static void refuseIf(Statement s, String sql, String reason) throws SQLException {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            if (rs.getBoolean(1)) {
                throw new Refused("원천이 준비용이 아니다: " + reason);
            }
        }
    }
}
