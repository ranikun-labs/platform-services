package com.ranikunlabs.platform.documenthub.application.port;

/**
 * 생성 결과.
 *
 * @param replayed 새로 만들지 않고 앞서 만든 자원을 돌려줬으면 true
 */
public record Created<T>(T value, boolean replayed) {
}
