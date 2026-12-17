package com.ranikunlabs.platform.identity.adapter.dynamodb;

import java.util.Map;

/**
 * DynamoDB 요청의 식 맵 정규화. 빈 ExpressionAttributeNames/Values 맵은 실제 엔진이 ValidationException으로 거부한다
 * ("must not be empty"). 식이 쓰지 않는 맵은 요청에서 생략해야 하므로 빈 맵을 null로 바꾼다.
 * 인메모리 대체는 이 차이를 몰라서 통과시켰다(RPL-446 실제 엔진 시험에서 확인).
 */
final class DynamoRequestMaps {

    private DynamoRequestMaps() {
    }

    /** 비어 있으면 null을 돌려준다. SDK 빌더는 null이면 필드를 생략한다. */
    static <K, V> Map<K, V> nullIfEmpty(Map<K, V> map) {
        return map == null || map.isEmpty() ? null : map;
    }
}
