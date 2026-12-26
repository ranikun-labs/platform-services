package com.ranikunlabs.platform.documenthub.domain;

/** 횟수를 따로 세는 요청 종류. 읽기는 웹과 AI가 같은 횟수를 나눠 쓴다. */
public enum RequestKind {
    READ,
    WEB_WRITE,
    AI_CREATE
}
