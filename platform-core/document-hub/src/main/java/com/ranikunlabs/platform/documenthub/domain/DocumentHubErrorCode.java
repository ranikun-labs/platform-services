package com.ranikunlabs.platform.documenthub.domain;

/**
 * 문서 허브의 도메인·서비스·저장소가 내는 오류. 이름이 외부 응답 코드와 같다.
 * 인증, 이용 권한, 호출 횟수 제한 오류는 진입 계층의 책임이라 여기에 없다.
 */
public enum DocumentHubErrorCode {
    INVALID_REQUEST,
    INVALID_CURSOR,
    DOCUMENT_TOO_LARGE,
    IDEMPOTENCY_KEY_REUSED,
    DOCUMENT_HUB_CLOSED,
    CATEGORY_NOT_FOUND,
    DOCUMENT_NOT_FOUND,
    VERSION_CONFLICT,
    CATEGORY_NAME_CONFLICT,
    CATEGORY_NOT_EMPTY,
    CATEGORY_LIMIT_REACHED,
    DOCUMENT_LIMIT_REACHED,
    STORAGE_QUOTA_EXCEEDED,
    TEMPORARILY_UNAVAILABLE,
    /** 운영 설정으로 쓰기가 일시 중단됐다. 읽기는 정상이다. 재시도 시각은 알리지 않는다. */
    WRITES_PAUSED
}
