package com.ranikunlabs.platform.identity.adapter.http;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 승인 FE Origin 정확 일치 정책(CSRF·Origin 검증, 계약 부록 J.1). 설정 목록에 와일드카드·null·경로·후행 슬래시가 있으면
 * 기동 때 거부한다(wildcard + credentials 금지). 요청 Origin이 없거나 목록에 없으면 거부한다. 대소문자도 구분한다.
 * http는 localhost·127.0.0.1에서만 허용한다.
 */
public final class DevAiOriginPolicy {

    private static final Pattern HTTPS = Pattern.compile("^https://[a-z0-9]([a-z0-9.-]*[a-z0-9])?(:[0-9]{1,5})?\\z");
    private static final Pattern LOCAL_HTTP = Pattern.compile("^http://(localhost|127\\.0\\.0\\.1)(:[0-9]{1,5})?\\z");

    private final Set<String> allowed;

    public DevAiOriginPolicy(List<String> configured) {
        if (configured == null || configured.isEmpty()) {
            throw new IllegalStateException("at least one approved Origin is required");
        }
        for (String origin : configured) {
            if (origin == null || origin.contains("*") || !origin.equals(origin.toLowerCase(Locale.ROOT))
                    || !(HTTPS.matcher(origin).matches() || LOCAL_HTTP.matcher(origin).matches())) {
                throw new IllegalStateException("approved Origin must be an exact lowercase scheme://host[:port], no wildcard");
            }
        }
        this.allowed = Set.copyOf(configured);
    }

    public boolean permits(String requestOrigin) {
        return requestOrigin != null && allowed.contains(requestOrigin);
    }
}
