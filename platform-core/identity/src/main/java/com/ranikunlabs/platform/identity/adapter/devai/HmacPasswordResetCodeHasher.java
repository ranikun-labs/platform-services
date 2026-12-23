package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.PasswordResetCodeHasher;

import java.util.Objects;
import java.util.UUID;

/** 이메일 색인과 같은 키에 재설정 전용 접두를 붙인다. 이메일은 원문 대신 색인 값으로 묶는다. */
public final class HmacPasswordResetCodeHasher implements PasswordResetCodeHasher {

    private final HmacEmailIndexKeyer keyer;

    public HmacPasswordResetCodeHasher(HmacEmailIndexKeyer keyer) {
        this.keyer = Objects.requireNonNull(keyer);
    }

    @Override
    public String hash(UUID accountId, String normalizedEmail, String code) {
        return keyer.hmacHex("password-reset-code\u0000" + accountId + "\u0000" + keyer.indexKey(normalizedEmail) + "\u0000" + code);
    }
}
