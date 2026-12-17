package com.ranikunlabs.platform.identity.adapter.devai;

import java.util.HashMap;
import java.util.Map;

/**
 * 시험·로컬 통합 E2E 전용 메모리 키 공급원. Secret ID로 바이트를 돌려준다. 키 값은 시험이 자기 안에서 무작위로 만들어
 * 넣는다(코드·설정에 고정 키를 두지 않는다). 운영 설정은 이 클래스를 Bean으로 만들지 않는다. 명시적으로 Bean을
 * 정의한 경우에만 {@code DevAiAuthConfiguration}이 Secrets Manager 골격 대신 이것을 쓴다.
 */
public final class InMemorySecretFetcher implements LazySecretKeyProvider.SecretFetcher {

    private final Map<String, byte[]> secrets = new HashMap<>();

    public InMemorySecretFetcher put(String secretId, byte[] value) {
        secrets.put(secretId, value.clone());
        return this;
    }

    @Override
    public byte[] fetch(String secretId) {
        byte[] value = secrets.get(secretId);
        if (value == null) {
            throw new IllegalStateException("unknown secret id");
        }
        return value.clone();
    }

    @Override
    public String toString() {
        return "InMemorySecretFetcher[redacted]";
    }
}
