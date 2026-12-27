package com.ranikunlabs.platform.documenthub.domain;

/** 사용량 표시 상태. {@code EMPTY}가 아닌데 0%면 화면은 "1% 미만"으로 보여 준다. */
public enum UsageState {
    EMPTY,
    NORMAL,
    NEAR_LIMIT,
    FULL
}
