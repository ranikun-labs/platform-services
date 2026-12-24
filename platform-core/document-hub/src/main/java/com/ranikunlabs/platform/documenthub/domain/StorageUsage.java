package com.ranikunlabs.platform.documenthub.domain;

import java.util.OptionalLong;

/**
 * 계정 하나의 사용량과 열림 상태. 모든 쓰기는 이 값을 확인하고 같은 거래에서 갱신한다.
 *
 * @param ownLimitBytes 이 계정에만 따로 정한 용량 한도. 없으면 서버 설정값을 쓴다.
 */
public record StorageUsage(long usedBytes, int documentCount, int categoryCount, boolean closed,
                           OptionalLong ownLimitBytes) {

    private static final int NEAR_LIMIT_PERCENT = 90;

    /** 아직 아무것도 저장하지 않은 계정. */
    public static final StorageUsage EMPTY = new StorageUsage(0, 0, 0, false);

    public StorageUsage {
        if (usedBytes < 0 || documentCount < 0 || categoryCount < 0) {
            throw new IllegalArgumentException("Storage usage must not be negative");
        }
        if (ownLimitBytes.isPresent() && ownLimitBytes.getAsLong() < 1) {
            throw new IllegalArgumentException("Storage limit must be positive");
        }
    }

    /** 개별 한도가 없는 계정. */
    public StorageUsage(long usedBytes, int documentCount, int categoryCount, boolean closed) {
        this(usedBytes, documentCount, categoryCount, closed, OptionalLong.empty());
    }

    /** 이 계정에 실제로 적용되는 용량 한도. */
    public long maxBytes(DocumentHubLimits limits) {
        return ownLimitBytes.orElse(limits.maxStorageBytes());
    }

    public void requireOpen() {
        if (closed) {
            throw new DocumentHubException(DocumentHubErrorCode.DOCUMENT_HUB_CLOSED);
        }
    }

    public StorageUsage addDocument(long sizeBytes, DocumentHubLimits limits) {
        if (documentCount >= limits.maxDocuments()) {
            throw new DocumentHubException(DocumentHubErrorCode.DOCUMENT_LIMIT_REACHED);
        }
        requireRoomFor(sizeBytes, limits);
        return new StorageUsage(usedBytes + sizeBytes, documentCount + 1, categoryCount, closed, ownLimitBytes);
    }

    /** 늘어날 때만 한도를 본다. 이미 한도를 넘은 계정도 줄이거나 같은 크기로 고칠 수 있다. */
    public StorageUsage resizeDocument(long fromBytes, long toBytes, DocumentHubLimits limits) {
        long delta = toBytes - fromBytes;
        if (delta > 0) {
            requireRoomFor(delta, limits);
        }
        return new StorageUsage(usedBytes + delta, documentCount, categoryCount, closed, ownLimitBytes);
    }

    public StorageUsage removeDocument(long sizeBytes) {
        return new StorageUsage(usedBytes - sizeBytes, documentCount - 1, categoryCount, closed, ownLimitBytes);
    }

    public StorageUsage addCategory(DocumentHubLimits limits) {
        if (categoryCount >= limits.maxCategories()) {
            throw new DocumentHubException(DocumentHubErrorCode.CATEGORY_LIMIT_REACHED);
        }
        return new StorageUsage(usedBytes, documentCount, categoryCount + 1, closed, ownLimitBytes);
    }

    public StorageUsage removeCategory() {
        return new StorageUsage(usedBytes, documentCount, categoryCount - 1, closed, ownLimitBytes);
    }

    /** 내림한 퍼센트. 한도에 닿기 전에는 99까지만, 닿거나 넘으면 100이다. */
    public int usedPercent(DocumentHubLimits limits) {
        if (usedBytes >= maxBytes(limits)) {
            return 100;
        }
        return (int) (usedBytes * 100 / maxBytes(limits));
    }

    public UsageState state(DocumentHubLimits limits) {
        if (usedBytes == 0) {
            return UsageState.EMPTY;
        }
        if (usedBytes >= maxBytes(limits)) {
            return UsageState.FULL;
        }
        return usedPercent(limits) >= NEAR_LIMIT_PERCENT ? UsageState.NEAR_LIMIT : UsageState.NORMAL;
    }

    private void requireRoomFor(long addedBytes, DocumentHubLimits limits) {
        if (addedBytes > maxBytes(limits) - usedBytes) {
            throw new DocumentHubException(DocumentHubErrorCode.STORAGE_QUOTA_EXCEEDED);
        }
    }
}
