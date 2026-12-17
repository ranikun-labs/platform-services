package com.ranikunlabs.platform.identity.adapter.devai;

import com.ranikunlabs.platform.identity.application.port.devai.EmailIndexKeyProvider;
import com.ranikunlabs.platform.identity.application.port.devai.SigningKeyProvider;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * 키 값을 처음 사용할 때만 가져오는 공급자(SnapStart 스냅샷 init에서 읽지 않는다). 설정에는 Secret 이름·ARN만 두고,
 * 값 조회는 {@link SecretFetcher}가 한다. 한 번 가져온 값은 프로세스 안에서만 캐시한다. 회전 후 반영 정책은 UNKNOWN이다.
 * 값은 로그·예외 메시지·toString에 싣지 않는다.
 */
public final class LazySecretKeyProvider implements SigningKeyProvider, EmailIndexKeyProvider {

    /** Secret 조회 경계. 실제 Secrets Manager 구현은 골격({@link SecretsManagerSecretFetcher})이다. */
    @FunctionalInterface
    public interface SecretFetcher {
        /** @param secretId Secret 이름 또는 ARN(값이 아니다). */
        byte[] fetch(String secretId);
    }

    private final String secretId;
    private final String keyId;
    private final SecretFetcher fetcher;
    private final int minBytes;
    private volatile byte[] cached;
    private volatile LazySecretKeyProvider distinctPeer;

    public LazySecretKeyProvider(String secretId, String keyId, SecretFetcher fetcher, int minBytes) {
        if (secretId == null || secretId.isBlank()) {
            throw new IllegalArgumentException("secret id must not be blank");
        }
        this.secretId = secretId;
        this.keyId = keyId;
        this.fetcher = Objects.requireNonNull(fetcher);
        this.minBytes = minBytes;
    }

    /** 서명 키용(keyId 없음). */
    public static LazySecretKeyProvider forSigning(String secretId, SecretFetcher fetcher) {
        return new LazySecretKeyProvider(secretId, null, fetcher, 32);
    }

    /** 이메일 HMAC 키용. */
    public static LazySecretKeyProvider forEmailIndex(String secretId, String keyId, SecretFetcher fetcher) {
        if (keyId == null || keyId.isBlank() || !keyId.matches("[A-Za-z0-9_-]{1,32}")) {
            throw new IllegalArgumentException("email index keyId must match [A-Za-z0-9_-]{1,32}");
        }
        return new LazySecretKeyProvider(secretId, keyId, fetcher, 32);
    }

    /**
     * 두 공급자의 키 값이 같으면 처음 로드할 때 실패한다(fail-closed). 서명 키와 이메일 HMAC 키를 Secret ID 문자열만으로
     * 분리했다고 믿지 않고 값 수준에서도 확인한다. 양쪽에 서로 걸어 둔다.
     */
    public static void requireDistinct(LazySecretKeyProvider a, LazySecretKeyProvider b) {
        a.distinctPeer = Objects.requireNonNull(b);
        b.distinctPeer = Objects.requireNonNull(a);
    }

    private byte[] load() {
        byte[] value = loadUnchecked();
        LazySecretKeyProvider peer = distinctPeer;
        if (peer != null && java.security.MessageDigest.isEqual(value, peer.loadUnchecked())) {
            throw new IllegalStateException("signing key and email index key must not have the same value");
        }
        return value;
    }

    private byte[] loadUnchecked() {
        byte[] value = cached;
        if (value == null) {
            synchronized (this) {
                value = cached;
                if (value == null) {
                    byte[] fetched;
                    try {
                        fetched = fetcher.fetch(secretId);
                    } catch (RuntimeException failure) {
                        // 원인 메시지에 값이 있을 수 있어 싣지 않는다.
                        throw new IllegalStateException("secret could not be loaded", null);
                    }
                    if (fetched == null || fetched.length < minBytes) {
                        throw new IllegalStateException("secret is missing or shorter than " + minBytes + " bytes");
                    }
                    cached = value = fetched.clone();
                }
            }
        }
        return value;
    }

    @Override
    public byte[] signingKey() {
        return load().clone();
    }

    @Override
    public String keyId() {
        return keyId;
    }

    @Override
    public byte[] hmacKey() {
        return load().clone();
    }

    @Override
    public String toString() {
        return "LazySecretKeyProvider[redacted]";
    }
}
