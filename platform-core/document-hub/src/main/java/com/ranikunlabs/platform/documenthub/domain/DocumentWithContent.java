package com.ranikunlabs.platform.documenthub.domain;

/** 같은 판의 문서 정보와 본문. */
public record DocumentWithContent(Document document, String content) {

    @Override
    public String toString() {
        return "DocumentWithContent[" + document + "]";
    }
}
