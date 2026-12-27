package com.ranikunlabs.platform.identity.adapter.jdbc;

import com.ranikunlabs.platform.identity.reconciliation.ReconciliationModel.SourceKind;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Connection details for one offline source inspection.
 *
 * <p>The password is retained only as a defensive copy and is never included in the textual
 * representation of this value. This configuration is deliberately not a Spring-managed
 * connection-pool contract so an inspector can be invoked without normal application startup.
 */
public final class JdbcSourceConfiguration {

    private static final Set<String> CREDENTIAL_URL_PROPERTIES = Set.of(
            "password",
            "user",
            "sslpassword",
            "sslkeypassword",
            "gsscredential",
            "oauthaccesstoken"
    );

    /**
     * 주소 쿼리에서 허용하는 이름(소문자로 비교). pgjdbc는 쿼리의 PGHOST·PGDBNAME·PGPORT·service 같은 이름으로
     * 접속 대상을 바꾼다(RPL-565 확인: pgjdbc 42.7.13 parseURL은 PGDBNAME·PGHOST를 경로 값보다 우선해 담는다.
     * 같은 결과를 42.7.5에서도 확인했다).
     * 여기에는 실제로 쓰는 이름만 두고, 접속 대상을 바꾸지 않는 것만 허용한다.
     * sslrootcert는 인증서 파일 경로만 받는다. sslmode 값은 제한하지 않는다. 실제 원본에는 verify-full을 써야 한다(계약 3.2a).
     */
    private static final Set<String> ALLOWED_QUERY_NAMES = Set.of("applicationname", "sslmode", "sslrootcert");

    /** 쿼리 문자는 허용 이름과 인증서 경로에 필요한 것만 받는다. 세미콜론·물음표·공백·퍼센트·샵은 거절한다. */
    private static final Pattern QUERY_CHARS = Pattern.compile("[A-Za-z0-9._=&/-]*");

    /** 호스트(이름 또는 괄호 IPv6)와 DB 이름이 모두 있어야 한다. 쉼표(여러 호스트)와 쿼리로만 지정한 접속 대상은 없다. */
    private static final Pattern TARGET_SHAPE = Pattern.compile(
            "^jdbc:postgresql://(\\[[0-9A-Fa-f:.]+\\]|[A-Za-z0-9._-]+)(:[0-9]{1,5})?/([A-Za-z0-9._-]{1,63})(\\?([^#]*))?$");

    private final String logicalName;
    private final SourceKind sourceKind;
    private final String jdbcUrl;
    private final String username;
    private final char[] password;

    public JdbcSourceConfiguration(
            String logicalName,
            SourceKind sourceKind,
            String jdbcUrl,
            String username,
            char[] password
    ) {
        this.logicalName = requireText(logicalName, "logicalName");
        this.sourceKind = Objects.requireNonNull(sourceKind, "sourceKind must not be null");
        this.jdbcUrl = requireText(jdbcUrl, "jdbcUrl");
        rejectCredentialBearingUrl(this.jdbcUrl);
        rejectTargetChangingUrl(this.jdbcUrl);
        this.username = requireText(username, "username");
        this.password = Objects.requireNonNull(password, "password must not be null").clone();
    }

    public String logicalName() {
        return logicalName;
    }

    public SourceKind sourceKind() {
        return sourceKind;
    }

    /**
     * 원천 식별 지문: 쿼리와 fragment, 사용자 정보를 뺀 JDBC 주소의 SHA-256 앞 16자리 16진수다.
     * 주소 원문과 호스트 원문은 드러나지 않는다. 생성자가 사용자 정보가 든 주소를 이미 거절한다.
     */
    public String sourceFingerprint() {
        String base = jdbcUrl;
        int cut = base.length();
        for (char delimiter : new char[]{'?', '#'}) {
            int at = base.indexOf(delimiter);
            if (at >= 0) {
                cut = Math.min(cut, at);
            }
        }
        base = base.substring(0, cut);
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(base.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 쓸 수 없다");
        }
    }

    String jdbcUrl() {
        return jdbcUrl;
    }

    String username() {
        return username;
    }

    char[] passwordCopy() {
        return password.clone();
    }

    @Override
    public String toString() {
        return "JdbcSourceConfiguration[logicalName=" + logicalName + ", sourceKind=" + sourceKind + "]";
    }

    private static String requireText(String value, String field) {
        Objects.requireNonNull(value, field + " must not be null");
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }

    /** 접속 대상을 바꿀 수 있는 주소는 접속 전에 거절한다. 메시지에는 주소를 넣지 않는다. */
    private static void rejectTargetChangingUrl(String url) {
        IllegalArgumentException rejected = new IllegalArgumentException(
                "원천 주소 형식이 허용 목록과 다르다(주소는 기록하지 않는다)");
        Matcher m = TARGET_SHAPE.matcher(url);
        if (!m.matches()) {
            throw rejected;
        }
        String query = m.group(5);
        if (query == null || query.isEmpty()) {
            return;
        }
        if (!QUERY_CHARS.matcher(query).matches()) {
            throw rejected;
        }
        for (String pair : query.split("&", -1)) {
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            if (name.isEmpty() || !ALLOWED_QUERY_NAMES.contains(name.toLowerCase(Locale.ROOT))) {
                throw rejected;
            }
        }
    }

    private static void rejectCredentialBearingUrl(String url) {
        int authorityStart = url.indexOf("://");
        if (authorityStart >= 0) {
            int authorityEnd = url.length();
            for (char delimiter : new char[]{'/', '?', '#'}) {
                int candidate = url.indexOf(delimiter, authorityStart + 3);
                if (candidate >= 0) {
                    authorityEnd = Math.min(authorityEnd, candidate);
                }
            }
            if (url.substring(authorityStart + 3, authorityEnd).contains("@")) {
                throw credentialUrlRejected();
            }
        }

        int queryStart = url.indexOf('?');
        if (queryStart < 0 || queryStart == url.length() - 1) {
            return;
        }
        String query = url.substring(queryStart + 1);
        int fragmentStart = query.indexOf('#');
        if (fragmentStart >= 0) {
            query = query.substring(0, fragmentStart);
        }
        final String decodedQuery;
        try {
            decodedQuery = URLDecoder.decode(query, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformedEncoding) {
            throw credentialUrlRejected();
        }
        for (String property : decodedQuery.split("[&;]")) {
            int separator = property.indexOf('=');
            String key = separator >= 0 ? property.substring(0, separator) : property;
            if (CREDENTIAL_URL_PROPERTIES.contains(key.trim().toLowerCase(Locale.ROOT))) {
                throw credentialUrlRejected();
            }
        }
    }

    private static IllegalArgumentException credentialUrlRejected() {
        return new IllegalArgumentException(
                "jdbcUrl must not contain credential-bearing properties or user information");
    }
}
