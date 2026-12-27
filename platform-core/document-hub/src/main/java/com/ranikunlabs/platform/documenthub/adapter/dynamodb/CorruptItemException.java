package com.ranikunlabs.platform.documenthub.adapter.dynamodb;

/** 저장된 항목이 약속한 형식과 다르다. 메시지에는 항목 종류와 속성 이름만 넣고 저장된 값은 넣지 않는다. */
final class CorruptItemException extends RuntimeException {

    CorruptItemException(DocumentHubItems.Type type, String attribute) {
        super(type + "." + attribute);
    }
}
