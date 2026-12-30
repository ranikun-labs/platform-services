package com.ranikunlabs.platform.documenthub.domain;

/**
 * 횟수를 따로 세는 요청 종류. 읽기는 웹과 AI가 같은 횟수를 나눠 쓴다.
 * 순서는 배포된 삭제 도구({@code scripts/dev_ai_account_erasure.py}의 {@code HUB_REQUEST_KINDS})와 같아야 한다.
 */
public enum RequestKind {
    READ,
    WEB_WRITE,
    AI_CREATE,
    AI_UPDATE,
    AI_DELETE
}
