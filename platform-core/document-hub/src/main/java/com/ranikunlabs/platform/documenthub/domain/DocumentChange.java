package com.ranikunlabs.platform.documenthub.domain;

import java.util.Optional;

/** 문서 수정 내용. 비어 있는 항목은 그대로 둔다. 카테고리가 있으면 이동이다. */
public record DocumentChange(Optional<DisplayText> title, Optional<CategoryId> categoryId,
                             Optional<MarkdownContent> content) {

    public DocumentChange {
        if (title.isEmpty() && categoryId.isEmpty() && content.isEmpty()) {
            throw DocumentHubException.invalid("change");
        }
    }
}
