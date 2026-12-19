package com.ranikunlabs.platform.identity.application.port.devai;

/**
 * IP 단위 요청 제한 포트(RPL-450). 한 요청을 세고 한도 안이면 허용, 넘으면 거부한다.
 * 구현은 원자적으로 판정해야 한다(동시 요청이 한도를 넘지 못하게). 저장소 장애는 RuntimeException으로 알리고,
 * 호출자는 이를 fail-closed(503)로 처리한다.
 */
public interface DevAiIpRateLimiter {

    /** 제한이 꺼졌을 때 쓰는 구현. 항상 허용하고 아무것도 저장하지 않는다. */
    DevAiIpRateLimiter ALLOW_ALL = (bucket, clientAddress, limit, windowSeconds) -> Decision.ALLOWED;

    /**
     * @param bucket        버킷 이름(예: login). 키의 일부다.
     * @param clientAddress 신뢰하는 클라이언트 주소(API Gateway sourceIp). 원문은 저장하지 않는다.
     */
    Decision check(String bucket, String clientAddress, int limit, long windowSeconds);

    /**
     * @param allowed           true면 통과
     * @param retryAfterSeconds 거부 때 다시 시도할 때까지 초(Retry-After). 허용이면 0
     */
    record Decision(boolean allowed, long retryAfterSeconds) {
        public static final Decision ALLOWED = new Decision(true, 0);
    }
}
