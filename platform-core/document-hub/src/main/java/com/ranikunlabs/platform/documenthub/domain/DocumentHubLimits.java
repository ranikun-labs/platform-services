package com.ranikunlabs.platform.documenthub.domain;

/**
 * 사용 한도. 값은 설정에서 받는다.
 *
 * @param maxStorageBytes  계정 전체 용량(모든 문서의 제목 + 본문 UTF-8 바이트)
 * @param maxContentBytes  문서 하나의 본문 UTF-8 바이트
 */
public record DocumentHubLimits(long maxStorageBytes, int maxCategories, int maxDocuments, int maxContentBytes) {

    public static final DocumentHubLimits APPROVED_CEILING = new DocumentHubLimits(10_485_760L, 30, 200, 102_400);

    public DocumentHubLimits {
        if (maxStorageBytes < 1 || maxCategories < 1 || maxDocuments < 1 || maxContentBytes < 1) {
            throw new IllegalArgumentException("Document hub limits must be positive");
        }
    }
}
