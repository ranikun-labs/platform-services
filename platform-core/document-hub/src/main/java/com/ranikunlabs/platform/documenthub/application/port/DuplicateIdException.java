package com.ranikunlabs.platform.documenthub.application.port;

/** 새로 만든 번호가 이미 쓰이고 있다. 서비스가 새 번호로 한 번 더 시도한다. */
public final class DuplicateIdException extends RuntimeException {

    public DuplicateIdException() {
        super("Generated id is already in use");
    }
}
