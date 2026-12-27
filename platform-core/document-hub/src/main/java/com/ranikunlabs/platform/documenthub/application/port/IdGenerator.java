package com.ranikunlabs.platform.documenthub.application.port;

import java.util.UUID;

/** 새 자원의 번호를 만든다. */
@FunctionalInterface
public interface IdGenerator {

    UUID newId();
}
