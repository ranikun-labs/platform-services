package com.ranikunlabs.platform.foundation.idempotency;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * 요청 내용의 지문. 형식은 {@code v1:sha256:<소문자 hex 64자>}이다.
 *
 * <p>입력은 호출자가 만든 <b>정규형</b> 문자열이다(예: 키 정렬·공백 제거된 JSON). 이 클래스는 정규화하지 않는다.
 * 정규형이 바뀌면 같은 요청도 다른 지문이 되어 재생 대신 충돌(409)이 난다. 그래서 정규형 규칙은 버전으로 올린다.
 */
public final class RequestFingerprint {

    public static final String PREFIX = "v1:sha256:";

    private static final Pattern WELL_FORMED = Pattern.compile("v1:sha256:[0-9a-f]{64}");

    private RequestFingerprint() {
    }

    /** 정규형 요청 문자열의 UTF-8 바이트에서 지문을 만든다. */
    public static String of(String canonicalRequest) {
        if (canonicalRequest == null) {
            throw new NullPointerException("canonicalRequest");
        }
        return PREFIX + Digests.sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean isWellFormed(String fingerprint) {
        return fingerprint != null && WELL_FORMED.matcher(fingerprint).matches();
    }

    /** 형식이 맞지 않으면 {@link IllegalArgumentException}. 저장소 구현은 저장 전에 이 검사를 호출한다. */
    public static void requireWellFormed(String fingerprint) {
        if (!isWellFormed(fingerprint)) {
            throw new IllegalArgumentException("request fingerprint must match v1:sha256:<64 lowercase hex>");
        }
    }
}
