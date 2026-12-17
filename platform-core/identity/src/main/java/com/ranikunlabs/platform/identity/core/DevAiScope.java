package com.ranikunlabs.platform.identity.core;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.TreeSet;

/**
 * OAuth scope 정규화(계약 §10.2 #116 통합 블록 G5 "정규화", 미발효). oh-my-ai {@code server/oauth/scope-normalize.mjs}와
 * 같은 규칙이어야 한다(계약: "OAuth와 Identity가 같은 함수로 구현"). 같은 사례를 {@code DevAiScopeTest}가 고정한다.
 *
 * <p>규칙: (a) 공백 하나로 구분한 토큰 문자열 (b) 토큰은 1~64자, 문자 {@code [A-Za-z0-9_.:-]} (c) 빈 토큰·빈 문자열 거부
 * (앞뒤·연속 공백 포함) (d) 중복 제거 (e) 바이트 오름차순 정렬 (f) 단일 공백으로 잇기 (g) 토큰 16개 이하, 결과 256바이트 이하.
 * 규칙을 어기면 비어 있다. 고쳐 받지 않는다.
 *
 * <p>아래 상수는 계약상 제안값이며 Owner 확정 전이다. 바꿀 곳은 이 클래스의 상수 한 곳뿐이다.
 */
public final class DevAiScope {

    /** 제안값: 토큰 최대 길이. */
    public static final int MAX_TOKEN_LENGTH = 64;
    /** 제안값: 토큰 최대 개수(중복 제거 뒤). */
    public static final int MAX_TOKENS = 16;
    /** 제안값: 정규화 결과 최대 바이트. */
    public static final int MAX_BYTES = 256;

    private DevAiScope() {
    }

    /** 정규화한 값. 규칙 위반이면 비어 있다. 같은 집합은 입력 순서·중복과 무관하게 같은 문자열이다. */
    public static Optional<String> normalize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Optional.empty();
        }
        // split의 limit -1: 뒤쪽 빈 토큰도 남겨서 거부한다.
        String[] tokens = raw.split(" ", -1);
        // ASCII 문자만 허용하므로 문자열 사전순이 바이트 오름차순과 같다.
        TreeSet<String> sorted = new TreeSet<>();
        for (String token : tokens) {
            if (!validToken(token)) {
                return Optional.empty();
            }
            sorted.add(token);
        }
        if (sorted.size() > MAX_TOKENS) {
            return Optional.empty();
        }
        String joined = String.join(" ", sorted);
        return joined.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES ? Optional.of(joined) : Optional.empty();
    }

    /** 이미 정규 형태인지(정규화해도 바뀌지 않는지). 외부 입력은 이 검사를 통과한 값만 받는다. */
    public static boolean isCanonical(String raw) {
        return raw != null && normalize(raw).filter(raw::equals).isPresent();
    }

    private static boolean validToken(String token) {
        int length = token.length();
        if (length < 1 || length > MAX_TOKEN_LENGTH) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == ':' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
