package com.ranikunlabs.platform.foundation.outbox;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 발행 대기 이벤트 한 건. 업무 변경과 같은 트랜잭션에 기록되고, 릴레이가 나중에 발행한다.
 *
 * <ul>
 *   <li>{@code eventId}는 생성 시점에 정하고 재발행 때 바꾸지 않는다. 소비자 멱등성의 키다.</li>
 *   <li>{@code partitionKey}는 순서 힌트일 뿐이다. 이 모듈은 순서를 보장하지 않는다(README "보장하지 않는 것").</li>
 *   <li>{@code payload}는 불투명한 문자열이다. 형식(JSON 등)과 크기 상한은 호출자 계약이다.</li>
 *   <li>시각은 밀리초 단위로 맞춘다. 저장소 어댑터가 밀리초로 저장하므로 더 세밀한 값은 생성 시 잘린다.</li>
 * </ul>
 */
public record OutboxEvent(String eventId, String eventType, String partitionKey, String payload, Instant createdAt) {

    /** 키 문자열은 정렬 가능한 ASCII만 쓴다. DynamoDB 정렬 키 상한(bound) 계산이 이 전제에 기댄다. */
    static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    public OutboxEvent {
        if (eventId == null || !ID_PATTERN.matcher(eventId).matches()) {
            throw new IllegalArgumentException("eventId must match [A-Za-z0-9._-]{1,128}");
        }
        requireText(eventType, "eventType");
        requireText(partitionKey, "partitionKey");
        Objects.requireNonNull(payload, "payload");
        Objects.requireNonNull(createdAt, "createdAt");
        createdAt = createdAt.truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * 내용 지문. 같은 eventId로 다시 기록할 때 "같은 내용인가"를 판정한다.
     * 각 필드를 길이 접두사로 이어 붙여 필드 경계가 모호해지지 않게 하고 SHA-256을 쓴다.
     */
    public String contentHash() {
        String canonical = field(eventType) + field(partitionKey) + field(createdAt.toString()) + field(payload);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            // 모든 JDK는 SHA-256을 제공한다. 여기 오면 런타임이 깨진 것이다.
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private static String field(String value) {
        return value.length() + ":" + value + ";";
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
