package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;

import java.util.Objects;

/** 이관 검증이 공통으로 쓰는 입력 가드. */
final class IdentityMigrationGuards {

    private IdentityMigrationGuards() {
    }

    /**
     * 런타임과 같은 HMAC 이메일 키 구현만 받는다. {@link EmailIndexKeyer#PLAINTEXT_LEGACY}(평문 키)는
     * 레거시 호출자 전용이라 검증에서는 거부한다. 평문 키로 검증하면 실제 키 불일치를 가린다.
     */
    static EmailIndexKeyer requireRuntimeKeyer(EmailIndexKeyer keyer) {
        Objects.requireNonNull(keyer, "emailKeyer");
        if (keyer == EmailIndexKeyer.PLAINTEXT_LEGACY) {
            throw new IllegalArgumentException("plaintext legacy email key cannot be used for migration verification");
        }
        return keyer;
    }
}
