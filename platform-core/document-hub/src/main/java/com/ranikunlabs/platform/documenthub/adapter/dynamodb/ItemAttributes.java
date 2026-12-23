package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** 항목의 속성을 형식까지 확인하며 읽는다. 없거나 형식이 다르면 {@link CorruptItemException}이다. */
record ItemAttributes(Map<String, AttributeValue> item, DocumentHubItems.Type type) {

    String string(String name) {
        AttributeValue value = item.get(name);
        if (value == null || value.s() == null) {
            throw corrupt(name);
        }
        return value.s();
    }

    /** 비어 있으면 안 되는 글자. */
    String text(String name) {
        String value = string(name);
        if (value.isEmpty()) {
            throw corrupt(name);
        }
        return value;
    }

    long number(String name, long min) {
        AttributeValue value = item.get(name);
        if (value == null || value.n() == null) {
            throw corrupt(name);
        }
        try {
            long number = Long.parseLong(value.n());
            if (number >= min) {
                return number;
            }
        } catch (NumberFormatException exception) {
            // 정수가 아니다. 아래에서 같은 오류로 끝낸다.
        }
        throw corrupt(name);
    }

    int integer(String name, int min) {
        long number = number(name, min);
        if (number > Integer.MAX_VALUE) {
            throw corrupt(name);
        }
        return (int) number;
    }

    Instant instant(String name) {
        return Instant.ofEpochMilli(number(name, 0));
    }

    UUID uuid(String name) {
        return uuid(name, text(name));
    }

    UUID idAfter(String sortKeyPrefix) {
        String sortKey = text(DocumentHubItems.SK);
        if (!sortKey.startsWith(sortKeyPrefix)) {
            throw corrupt(DocumentHubItems.SK);
        }
        return uuid(DocumentHubItems.SK, sortKey.substring(sortKeyPrefix.length()));
    }

    CorruptItemException corrupt(String name) {
        return new CorruptItemException(type, name);
    }

    /** {@code UUID.fromString}은 줄여 쓴 값도 받는다. 키와 어긋나지 않게 표준 모양만 받는다. */
    private UUID uuid(String name, String value) {
        try {
            UUID uuid = UUID.fromString(value);
            if (uuid.toString().equals(value)) {
                return uuid;
            }
        } catch (IllegalArgumentException exception) {
            // 아래에서 같은 오류로 끝낸다.
        }
        throw corrupt(name);
    }

    /** 저장된 값이 로그에 남지 않게 한다. */
    @Override
    public String toString() {
        return "ItemAttributes[type=" + type + "]";
    }
}
