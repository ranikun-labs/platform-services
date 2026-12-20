package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;

import java.util.Objects;
import java.util.regex.Pattern;

/** 이관 검증이 공통으로 쓰는 입력 가드. */
final class IdentityMigrationGuards {

    /** 런타임 형식: {@code <keyId>#<hex(HMAC-SHA256)>}. HMAC-SHA256 출력은 32바이트라 hex 64자다. */
    private static final Pattern RUNTIME_KEY_FORMAT = Pattern.compile(".+#[0-9a-f]{64}");
    private static final String PROBE_A = "guard-probe-a@example.test";
    private static final String PROBE_B = "guard-probe-b@example.test";

    private IdentityMigrationGuards() {
    }

    /**
     * 런타임과 같은 HMAC 이메일 키 구현만 받는다. {@link EmailIndexKeyer#PLAINTEXT_LEGACY}(평문 키)는
     * 레거시 호출자 전용이라 검증에서는 거부한다. 평문 키로 검증하면 실제 키 불일치를 가린다.
     *
     * <p>참조 동일성만 보면 평문 키와 같은 동작의 다른 람다를 못 막는다. 그래서 샘플 입력의 출력 형식
     * ({@code keyId#<64 hex>})과 입력별 구분을 함께 확인한다. 형식만 맞춘 가짜 구현까지 막지는 못한다.
     */
    static EmailIndexKeyer requireRuntimeKeyer(EmailIndexKeyer keyer) {
        Objects.requireNonNull(keyer, "emailKeyer");
        if (keyer == EmailIndexKeyer.PLAINTEXT_LEGACY) {
            throw new IllegalArgumentException("plaintext legacy email key cannot be used for migration verification");
        }
        String a = keyer.indexKey(PROBE_A);
        String b = keyer.indexKey(PROBE_B);
        if (a == null || b == null || !RUNTIME_KEY_FORMAT.matcher(a).matches() || a.equals(b)) {
            throw new IllegalArgumentException("email key function does not match the runtime HMAC key format");
        }
        return keyer;
    }
}
