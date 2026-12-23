package com.ranikunlabs.platform.identity.application.port;

import java.util.UUID;

/**
 * 비밀번호를 확인하기 직전에 읽은 자격증명의 계정과 버전(RPL-559). 세션을 저장할 때 그대로인지 다시 확인한다.
 *
 * @param accountId 자격증명의 계정. 자격증명이 없었으면 null이며 어떤 세션과도 맞지 않는다
 * @param version   자격증명 버전. 버전이 없는 행은 0
 */
public record CredentialCheckpoint(UUID accountId, long version) {

    public static final CredentialCheckpoint NONE = new CredentialCheckpoint(null, 0);
}
