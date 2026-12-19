package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import java.util.Locale;

/**
 * 감사 항목 sort key를 만드는 한 곳(RPL-561, Main 결정 O-14-A).
 *
 * <p>형식: {@code AUDIT#} + 10자리 0 패딩 epoch 초 + {@code #} + uuid. 0 패딩이라 문자열 정렬이 시간 순서와 같다.
 * 새 항목부터 이 형식을 쓰며, 기존 항목은 이관하지 않는다. 감사 sk를 만드는 곳은 모두 이 헬퍼를 거친다.
 */
final class DynamoAuditKeys {

    static final String PREFIX = "AUDIT#";

    private DynamoAuditKeys() {
    }

    static String sk(long epochSeconds) {
        if (epochSeconds < 0) {
            throw new IllegalArgumentException("audit epochSeconds must not be negative");
        }
        return String.format(Locale.ROOT, "%s%010d#%s", PREFIX, epochSeconds, SecureTokenGenerator.uuidV4());
    }
}
