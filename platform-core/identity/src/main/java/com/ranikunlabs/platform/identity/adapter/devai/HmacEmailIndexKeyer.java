package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyer;
import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeHasher;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * 이메일 인덱스 키(DEC-167)와 인증 코드 해시. 둘 다 HMAC-SHA256이며 키 공급자에서 호출 시점에 키를 읽는다.
 * 이메일 키: {@code <keyId>#<hex(HMAC(K_email, 정규화 이메일))>}. 코드 해시는 같은 키에 도메인 접두를 붙여 입력을 분리한다
 * (코드용 별도 키 여부는 Owner 확인 대상). 평문 이메일·코드·HMAC 값은 예외 메시지에 싣지 않는다.
 */
public final class HmacEmailIndexKeyer implements EmailIndexKeyer, VerificationCodeHasher {

    private static final String ALGORITHM = "HmacSHA256";
    private final EmailIndexKeyProvider keys;

    public HmacEmailIndexKeyer(EmailIndexKeyProvider keys) {
        this.keys = Objects.requireNonNull(keys);
    }

    @Override
    public String indexKey(String normalizedEmail) {
        return keys.keyId() + "#" + hmacHex("email-index\u0000" + normalizedEmail);
    }

    @Override
    public String hash(UUID accountId, String code) {
        return hmacHex("email-code\u0000" + accountId + "\u0000" + code);
    }

    private String hmacHex(String input) {
        byte[] key = keys.hmacKey();
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", null);
        } finally {
            java.util.Arrays.fill(key, (byte) 0);
        }
    }
}
