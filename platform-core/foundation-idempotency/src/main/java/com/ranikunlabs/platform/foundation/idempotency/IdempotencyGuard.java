package com.ranikunlabs.platform.foundation.idempotency;

import java.nio.charset.StandardCharsets;

/**
 * 유일성 guard 규칙. 한 범위({@link IdempotencyScope})당 기록은 최대 한 건이다.
 *
 * <ul>
 *   <li>guard 키 = {@code IDEM#v1#} + SHA-256(길이 접두 인코딩된 범위). 값 안의 {@code #}·{@code :}·{@code |}가
 *       다른 범위와 겹치지 않도록 길이를 앞에 붙인다.</li>
 *   <li>키 저장소는 guard 키에 유일성 제약(PostgreSQL PRIMARY KEY, DynamoDB attribute_not_exists 조건)을 건다.
 *       두 번째 기록은 제약 위반으로 거절되고, 그 거절이 "이미 기록됨"의 판정 근거다.</li>
 *   <li>DynamoDB에서는 guard 항목의 정렬 키가 {@link #DYNAMO_SORT_KEY}이다.</li>
 * </ul>
 */
public final class IdempotencyGuard {

    public static final String PREFIX = "IDEM#v1#";
    public static final String DYNAMO_SORT_KEY = "GUARD";

    private IdempotencyGuard() {
    }

    public static String keyOf(IdempotencyScope scope) {
        String encoded = lengthPrefixed(scope.owner())
                + lengthPrefixed(scope.operation())
                + lengthPrefixed(scope.key());
        return PREFIX + Digests.sha256Hex(encoded.getBytes(StandardCharsets.UTF_8));
    }

    private static String lengthPrefixed(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length + ":" + value + "|";
    }
}
