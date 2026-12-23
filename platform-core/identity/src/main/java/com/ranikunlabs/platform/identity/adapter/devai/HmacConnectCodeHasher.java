package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.ConnectCodeHasher;

import java.util.Objects;
import java.util.UUID;

/** 이메일 색인과 같은 키에 연결 확인 전용 접두를 붙인다. */
public final class HmacConnectCodeHasher implements ConnectCodeHasher {

    private final HmacEmailIndexKeyer keyer;

    public HmacConnectCodeHasher(HmacEmailIndexKeyer keyer) {
        this.keyer = Objects.requireNonNull(keyer);
    }

    @Override
    public String hash(UUID accountId, String interactionUid, String clientId, String loginRef, String code) {
        return keyer.hmacHex(String.join("\u0000", "connect-code", accountId.toString(), interactionUid, clientId, loginRef, code));
    }
}
