package com.ranikunlabs.platform.documenthub.application;

import com.ranikunlabs.platform.documenthub.application.port.DuplicateGuard;
import com.ranikunlabs.platform.documenthub.application.port.DuplicateIdException;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubErrorCode;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubException;
import com.ranikunlabs.platform.documenthub.domain.Sha256;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** 두 서비스가 함께 쓰는 입력 확인과 생성 규칙. */
final class ServiceSupport {

    private static final Duration KEY_RETENTION = Duration.ofHours(24);
    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}");

    private ServiceSupport() {
    }

    /** 저장소마다 시각 정밀도가 달라 정렬과 커서가 어긋나지 않도록 밀리초로 맞춘다. */
    static Instant now(Clock clock) {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    static DuplicateGuard duplicateGuard(String idempotencyKey, Instant now, String... requestParts) {
        if (idempotencyKey == null || !KEY_PATTERN.matcher(idempotencyKey).matches()) {
            throw DocumentHubException.invalid("idempotencyKey");
        }
        return new DuplicateGuard(Sha256.hexOf(idempotencyKey), Sha256.hexOf(requestParts), now.plus(KEY_RETENTION));
    }

    /** 새 번호가 겹치면 새 번호로 한 번만 더 시도한다. */
    static <T> T withFreshIdRetry(Supplier<T> attempt) {
        try {
            return attempt.get();
        } catch (DuplicateIdException first) {
            try {
                return attempt.get();
            } catch (DuplicateIdException second) {
                throw new DocumentHubException(DocumentHubErrorCode.TEMPORARILY_UNAVAILABLE);
            }
        }
    }

    static <T> T require(T value, String field) {
        if (value == null) {
            throw DocumentHubException.invalid(field);
        }
        return value;
    }

    static int requireVersion(int expectedVersion) {
        if (expectedVersion < 1) {
            throw DocumentHubException.invalid("expectedVersion");
        }
        return expectedVersion;
    }
}
