package com.ranikunlabs.platform.identity.adapter.devai;

/**
 * Secrets Manager 조회 골격. 이 Draft에는 AWS Secrets Manager SDK 의존성을 추가하지 않았다(의존성 추가는 별도 승인 대상).
 * 실제 구현은 {@code GetSecretValue(secretId)} 결과의 SecretString을 UTF-8 바이트로 돌려주면 된다. 호출은 처음 사용할 때만
 * 일어나야 한다({@link LazySecretKeyProvider}가 보장). 값은 로그·예외 메시지에 싣지 않는다.
 * 현재는 항상 실패한다(fail-closed). 연결되기 전에는 이 경로를 활성화할 수 없다.
 */
public final class SecretsManagerSecretFetcher implements LazySecretKeyProvider.SecretFetcher {

    @Override
    public byte[] fetch(String secretId) {
        throw new UnsupportedOperationException("Secrets Manager binding is not implemented in this Draft");
    }
}
