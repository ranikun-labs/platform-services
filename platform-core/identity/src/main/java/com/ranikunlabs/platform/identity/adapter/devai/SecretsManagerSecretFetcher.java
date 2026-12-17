package com.ranikunlabs.platform.identity.adapter.devai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * AWS Secrets Manager 조회(SDK v2 {@link SecretsManagerClient}). SnapStart 경계를 지킨다: 클라이언트도 첫 {@link #fetch} 때 만들고
 * (기동·스냅샷 init 중에는 만들지도 호출하지도 않는다), 값 조회는 {@link LazySecretKeyProvider}가 첫 사용 때만 부른다.
 *
 * <p>값 형식(Owner 확정 전 추천안): SecretBinary로 32바이트 이상 무작위 값. SecretString이면 Base64 디코딩한 바이트이고, 디코딩 실패나
 * 32바이트 미만이면 실패한다(fail-closed). 둘 다 없어도 실패한다. 값은 로그·예외 메시지에 싣지 않고
 * 실패 로그에는 SDK 예외 종류만 남긴다(메시지에 Secret 이름·값이 섞일 수 있다). 필요한 IAM은 {@code secretsmanager:GetSecretValue}이고
 * 해당 Secret ARN 두 개로만 한정한다. 키 회전 후 반영 정책(캐시 만료)은 UNKNOWN이다(현재는 프로세스 안에서 한 번만 가져온다).
 */
public final class SecretsManagerSecretFetcher implements LazySecretKeyProvider.SecretFetcher {

    private static final Logger LOG = LoggerFactory.getLogger(SecretsManagerSecretFetcher.class);

    /** 키 값 최소 길이(HS256 서명·HMAC-SHA256 기준). */
    static final int MIN_KEY_BYTES = 32;

    private final Supplier<SecretsManagerClient> clientFactory;
    private volatile SecretsManagerClient client;

    /** 운영용: 지역·자격증명은 실행 환경에서 SDK가 찾는다(첫 사용 때). */
    public SecretsManagerSecretFetcher() {
        this(SecretsManagerClient::create);
    }

    /** 시험용: 클라이언트 공급자를 넣는다(모의 객체). */
    public SecretsManagerSecretFetcher(Supplier<SecretsManagerClient> clientFactory) {
        this.clientFactory = Objects.requireNonNull(clientFactory);
    }

    @Override
    public byte[] fetch(String secretId) {
        if (secretId == null || secretId.isBlank()) {
            throw new IllegalArgumentException("secret id must not be blank");
        }
        GetSecretValueResponse response;
        try {
            response = client().getSecretValue(GetSecretValueRequest.builder().secretId(secretId).build());
        } catch (SdkException failure) {
            LOG.warn("secret fetch failed ({})", failure.getClass().getSimpleName());
            throw new IllegalStateException("secret could not be loaded", null);
        }
        byte[] value;
        if (response.secretBinary() != null) {
            value = response.secretBinary().asByteArray();
        } else if (response.secretString() != null) {
            // SecretString은 Base64 문자열이어야 한다(추천 형식은 SecretBinary). 디코딩 실패는 fail-closed다. 값은 메시지에 싣지 않는다.
            try {
                value = Base64.getDecoder().decode(response.secretString().trim().getBytes(StandardCharsets.UTF_8));
            } catch (IllegalArgumentException notBase64) {
                throw new IllegalStateException("secret string is not valid Base64", null);
            }
        } else {
            throw new IllegalStateException("secret has no value");
        }
        if (value.length < MIN_KEY_BYTES) {
            throw new IllegalStateException("secret is shorter than " + MIN_KEY_BYTES + " bytes");
        }
        return value;
    }

    private SecretsManagerClient client() {
        SecretsManagerClient value = client;
        if (value == null) {
            synchronized (this) {
                value = client;
                if (value == null) {
                    client = value = clientFactory.get();
                }
            }
        }
        return value;
    }

    @Override
    public String toString() {
        return "SecretsManagerSecretFetcher[redacted]";
    }
}
