package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * 정규화된 이메일을 인덱스 키 조각으로 바꾼다: {@code <keyId>#<hex(HMAC-SHA256(K_email, 이메일))>}.
 * 호출자는 앞에 {@code EMAIL#}를 붙인다. 평문 이메일·HMAC 전체값은 로그·감사에 남기지 않는다.
 */
public interface EmailIndexKeyer {

    String indexKey(String normalizedEmail);

    /** 시험·기존 시험용 항등 구현이 아니다. 평문을 키에 쓰는 기존 동작이 필요한 호출자만 쓴다. */
    EmailIndexKeyer PLAINTEXT_LEGACY = normalizedEmail -> normalizedEmail;
}
