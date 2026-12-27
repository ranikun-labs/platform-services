package com.ranikunlabs.platform.documenthub.application.port;

import java.time.Instant;

/**
 * 중복 생성 방지 기록.
 *
 * @param keyHash     호출자가 준 키의 해시. 원문은 저장소에 넘기지 않는다.
 * @param fingerprint 요청 내용의 해시. 같은 키를 다른 내용에 다시 쓰는 것을 찾는다.
 * @param expiresAt   이 시각부터 기록이 없는 것으로 본다. 저장소의 자동 삭제 시점에 기대지 않는다.
 */
public record DuplicateGuard(String keyHash, String fingerprint, Instant expiresAt) {
}
